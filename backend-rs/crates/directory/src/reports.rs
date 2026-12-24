//! User reports and moderation actions (contract 09 §1–§3).
//!
//! A report is validated, stored as the JSON the moderation service receives, and handed over by the server's
//! delivery loop. The service answers with signed actions that suspend or reinstate an account.

use crate::{DAY_MS, Windows};
use aether_auth::SessionRevoker;
use aether_core::http::{ApiError, Request, Response, json, parse_json, read_body, read_json, status};
use aether_core::{Authenticator, Clock, Params, Router, Ulid};
use aether_store::{MAX_DEVICES, QueuedReport, Store, StoreError};
use hmac::{Hmac, KeyInit, Mac};
use http::StatusCode;
use serde::{Deserialize, Serialize};
use sha2::Sha256;
use std::sync::Arc;
use subtle::ConstantTimeEq;

/// Reports per account per day.
pub const REPORTS_PER_DAY: u32 = 20;
/// Messages one report may disclose.
pub const MAX_MESSAGES: usize = 5;
/// Characters of the reporter's note.
pub const MAX_NOTE: usize = 1000;
/// Characters of one disclosed message.
pub const MAX_TEXT: usize = 2000;
/// How far an action's `issued_at` may be from the gateway's clock.
const ACTION_SKEW_MS: i64 = 5 * 60_000;

#[derive(Serialize, Deserialize)]
#[serde(rename_all = "snake_case")]
enum Reason {
    Spam,
    Scam,
    Harassment,
    Hate,
    Violence,
    Sexual,
    ChildSafety,
    SelfHarm,
    Impersonation,
    Illegal,
    Other,
}

#[derive(Serialize, Deserialize)]
#[serde(rename_all = "snake_case")]
enum Context {
    Direct,
    Group,
    Channel,
    Story,
    Call,
    Profile,
}

#[derive(Serialize, Deserialize)]
#[serde(rename_all = "snake_case")]
enum Kind {
    Text,
    Image,
    Video,
    VoiceNote,
    Audio,
    File,
    Sticker,
    VideoCircle,
    Gif,
    Location,
    Contact,
    Poll,
    Story,
    Other,
}

#[derive(Serialize, Deserialize)]
#[serde(deny_unknown_fields)]
struct Message {
    id: Ulid,
    sent_at: i64,
    kind: Kind,
    #[serde(default)]
    text: String,
}

#[derive(Serialize, Deserialize)]
#[serde(deny_unknown_fields)]
struct Report {
    id: Ulid,
    reported_user: Ulid,
    reason: Reason,
    context: Context,
    #[serde(default, skip_serializing_if = "Option::is_none")]
    group_id: Option<Ulid>,
    #[serde(default)]
    note: String,
    #[serde(default)]
    messages: Vec<Message>,
}

/// What the moderation service receives.
#[derive(Serialize)]
struct Delivery<'a> {
    #[serde(flatten)]
    report: &'a Report,
    reporter: Ulid,
    received_at: i64,
}

#[derive(Deserialize)]
#[serde(rename_all = "snake_case")]
enum Verb {
    Suspend,
    Reinstate,
}

#[derive(Deserialize)]
#[serde(deny_unknown_fields)]
struct Action {
    user: Ulid,
    action: Verb,
    until: i64,
    issued_at: i64,
}

/// The `X-Aether-Signature` of a webhook body: lower-case hex HMAC-SHA256.
pub fn signature(secret: &[u8], body: &[u8]) -> String {
    let Ok(mut mac) = <Hmac<Sha256> as KeyInit>::new_from_slice(secret) else { return String::new() };
    mac.update(body);
    aether_auth::phone::hex(&mac.finalize().into_bytes())
}

/// The report and moderation service.
pub struct ReportService {
    store: Store,
    authn: Authenticator,
    clock: Clock,
    /// Shared with the moderation service; `None` disables its actions.
    secret: Option<Vec<u8>>,
    revoker: Arc<dyn SessionRevoker>,
    quota: Windows,
}

impl ReportService {
    pub fn new(
        store: Store,
        authn: Authenticator,
        clock: Clock,
        secret: Option<Vec<u8>>,
        revoker: Arc<dyn SessionRevoker>,
    ) -> Arc<Self> {
        Arc::new(ReportService { store, authn, clock, secret, revoker, quota: Windows::new(DAY_MS) })
    }

    async fn report(self: Arc<Self>, req: Request, _: Params) -> Response {
        self.accept(req).await.unwrap_or_else(ApiError::into_response)
    }

    async fn accept(&self, req: Request) -> Result<Response, ApiError> {
        let p = self.authn.require(&req)?;
        let r: Report = read_json(req).await?;
        if r.reported_user == p.user_id {
            return Err(ApiError::invalid("you cannot report yourself"));
        }
        if r.note.chars().count() > MAX_NOTE {
            return Err(ApiError::invalid("note is at most 1000 characters"));
        }
        if r.messages.len() > MAX_MESSAGES {
            return Err(ApiError::invalid("at most 5 messages"));
        }
        if r.messages.iter().any(|m| m.sent_at <= 0 || m.text.chars().count() > MAX_TEXT) {
            return Err(ApiError::invalid("a message needs sent_at and at most 2000 characters of text"));
        }
        let received_at = self.clock.now_ms();
        let allowed = self.quota.with(p.user_id, received_at, |w| {
            w.count = w.count.saturating_add(1);
            w.count <= REPORTS_PER_DAY
        });
        if !allowed {
            return Err(ApiError::new(StatusCode::TOO_MANY_REQUESTS, "rate_limited", "too many reports today"));
        }
        let body = serde_json::to_vec(&Delivery { report: &r, reporter: p.user_id, received_at })
            .map_err(|_| ApiError::internal())?;
        let queued = QueuedReport { id: r.id, reporter: p.user_id, received_at, body };
        let received_at = self.store.queue_report(queued, r.reported_user).await.map_err(store_error)?;
        #[derive(Serialize)]
        struct Out {
            id: Ulid,
            received_at: i64,
        }
        Ok(json(StatusCode::CREATED, &Out { id: r.id, received_at }))
    }

    async fn action(self: Arc<Self>, req: Request, _: Params) -> Response {
        self.apply(req).await.unwrap_or_else(ApiError::into_response)
    }

    async fn apply(&self, req: Request) -> Result<Response, ApiError> {
        let secret = self.secret.as_deref().ok_or_else(|| {
            ApiError::new(StatusCode::SERVICE_UNAVAILABLE, "moderation_unavailable", "moderation is not configured")
        })?;
        let denied = || ApiError::new(StatusCode::UNAUTHORIZED, "unauthorized", "bad signature or stale issued_at");
        let (parts, body) = req.into_parts();
        let body = read_body(&parts.headers, body, 1024).await.map_err(|e| ApiError::invalid(e.to_string()))?;
        let given = parts.headers.get("x-aether-signature").map(|v| v.as_bytes()).unwrap_or_default();
        if !bool::from(signature(secret, &body).as_bytes().ct_eq(given)) {
            return Err(denied());
        }
        let a: Action = parse_json(&body)?;
        if a.issued_at.abs_diff(self.clock.now_ms()) > ACTION_SKEW_MS as u64 {
            return Err(denied());
        }
        let until = match a.action {
            Verb::Suspend if a.until >= 0 => Some(a.until),
            Verb::Reinstate if a.until == 0 => None,
            _ => return Err(ApiError::invalid("until must be 0 or, for suspend, a time")),
        };
        self.store.set_suspension(a.user, until, a.issued_at).await.map_err(store_error)?;
        if until.is_some() {
            let devices: Vec<u8> = (1..=MAX_DEVICES).collect();
            self.revoker.revoke(a.user, &devices);
        }
        tracing::info!(suspended = until.is_some(), "moderation action applied");
        Ok(status(StatusCode::NO_CONTENT))
    }
}

fn store_error(e: StoreError) -> ApiError {
    match e {
        StoreError::NotFound => ApiError::not_found(),
        StoreError::Conflict => ApiError::new(StatusCode::CONFLICT, "conflict", "superseded or already used"),
        StoreError::Full => ApiError::storage_full(),
        e => {
            tracing::error!(error = %e, "reports: store failure");
            ApiError::internal()
        }
    }
}

/// Registers the report and moderation routes.
pub fn routes(svc: &Arc<ReportService>, r: &mut Router) {
    let s = svc.clone();
    r.route("POST /v1/reports", move |req, params| s.clone().report(req, params));
    let s = svc.clone();
    r.route("POST /v1/moderation/actions", move |req, params| s.clone().action(req, params));
}
