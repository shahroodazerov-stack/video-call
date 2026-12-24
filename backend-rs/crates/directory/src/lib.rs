//! The directory (contract 05 §6–§7): claimable usernames with a per-account lookup limiter, and OPRF-based
//! private contact discovery over P-256 with a per-account daily quota.
//!
//! The server never sees a phone number in a discovery request: only 16-bit buckets and blinded points.
//! [`reports`] takes user reports and applies the moderation service's decisions (contract 09).
//!
//! Limiter state is a small in-process map per account, swept as it grows, so it stays bounded by the number of
//! accounts active within one window.

pub mod oprf;
pub mod p256;
pub mod reports;
pub mod username;

use aether_core::http::{ApiError, Request, Response, json, read_json, status};
use aether_core::{Authenticator, Clock, Params, Principal, Router, Ulid};
use aether_store::{Store, StoreError};
use base64::Engine;
use base64::engine::{DecodePaddingMode, GeneralPurpose, GeneralPurposeConfig};
use http::StatusCode;
use oprf::Oprf;
use serde::{Deserialize, Serialize};
use std::collections::HashMap;
use std::sync::{Arc, Mutex};

/// Lookups per account per minute.
pub const LOOKUPS_PER_MINUTE: u32 = 30;
/// Discovery evaluations per account per day.
pub const DISCOVERY_PER_DAY: u32 = 5000;
/// Items per discovery request.
pub const MAX_DISCOVERY_BATCH: usize = 500;

const MINUTE_MS: i64 = 60_000;
const DAY_MS: i64 = 24 * 3600 * 1000;
/// Sweep a limiter map once it holds this many accounts.
const SWEEP_AT: usize = 4096;

/// Go `base64.StdEncoding`: padding required, non-canonical trailing bits accepted.
const STD_LENIENT: GeneralPurpose = GeneralPurpose::new(
    &base64::alphabet::STANDARD,
    GeneralPurposeConfig::new()
        .with_decode_allow_trailing_bits(true)
        .with_decode_padding_mode(DecodePaddingMode::RequireCanonical),
);

/// Limits for tests (0 = the production default).
#[derive(Debug, Clone, Copy, Default)]
pub struct Limits {
    pub lookups_per_minute: u32,
    pub discovery_per_day: u32,
}

#[derive(Clone, Copy)]
struct Window {
    start: i64,
    count: u32,
}

/// A fixed-window counter per account.
struct Windows {
    span: i64,
    map: Mutex<HashMap<Ulid, Window>>,
}

impl Windows {
    fn new(span: i64) -> Windows {
        Windows { span, map: Mutex::new(HashMap::new()) }
    }

    /// Applies `f` to the account's current window (reset when `span` has elapsed).
    fn with<R>(&self, user: Ulid, now: i64, f: impl FnOnce(&mut Window) -> R) -> R {
        let mut map = self.map.lock().unwrap_or_else(std::sync::PoisonError::into_inner);
        if map.len() >= SWEEP_AT {
            let span = self.span;
            map.retain(|_, w| now - w.start < span);
        }
        let w = map.entry(user).or_insert(Window { start: now, count: 0 });
        if now - w.start >= self.span {
            *w = Window { start: now, count: 0 };
        }
        f(w)
    }
}

/// The username + discovery service.
pub struct DirectoryService {
    store: Store,
    authn: Authenticator,
    clock: Clock,
    oprf: Arc<Oprf>,
    lookup_limit: u32,
    discovery_limit: u32,
    lookups: Windows,
    quota: Windows,
}

impl DirectoryService {
    pub fn new(store: Store, authn: Authenticator, clock: Clock, oprf: Arc<Oprf>, limits: Limits) -> Arc<Self> {
        Arc::new(DirectoryService {
            store,
            authn,
            clock,
            oprf,
            lookup_limit: if limits.lookups_per_minute == 0 { LOOKUPS_PER_MINUTE } else { limits.lookups_per_minute },
            discovery_limit: if limits.discovery_per_day == 0 { DISCOVERY_PER_DAY } else { limits.discovery_per_day },
            lookups: Windows::new(MINUTE_MS),
            quota: Windows::new(DAY_MS),
        })
    }

    fn principal(&self, req: &Request) -> Result<Principal, Response> {
        self.authn.require(req).map_err(ApiError::into_response)
    }

    async fn claim(self: Arc<Self>, req: Request, _: Params) -> Response {
        #[derive(Deserialize, Default)]
        #[serde(deny_unknown_fields, default)]
        struct Body {
            username: String,
        }
        let p = match self.principal(&req) {
            Ok(p) => p,
            Err(r) => return r,
        };
        let body: Body = match read_json(req).await {
            Ok(b) => b,
            Err(e) => return e.into_response(),
        };
        let Some(name) = username::normalize(&body.username) else {
            return ApiError::new(
                StatusCode::BAD_REQUEST,
                "invalid_username",
                "3-32 characters: a-z, 0-9 and _, starting with a letter",
            )
            .into_response();
        };
        match self.store.set_username(p.user_id, &name).await {
            Ok(()) => {
                #[derive(Serialize)]
                struct Out<'a> {
                    username: &'a str,
                }
                json(StatusCode::OK, &Out { username: &name })
            }
            Err(e) => username_error(e),
        }
    }

    async fn release(self: Arc<Self>, req: Request, _: Params) -> Response {
        let p = match self.principal(&req) {
            Ok(p) => p,
            Err(r) => return r,
        };
        match self.store.set_username(p.user_id, "").await {
            Ok(()) => status(StatusCode::NO_CONTENT),
            Err(e) => username_error(e),
        }
    }

    async fn lookup(self: Arc<Self>, req: Request, params: Params) -> Response {
        let p = match self.principal(&req) {
            Ok(p) => p,
            Err(r) => return r,
        };
        let limit = self.lookup_limit;
        let allowed = self.lookups.with(p.user_id, self.clock.now_ms(), |w| {
            w.count = w.count.saturating_add(1);
            w.count <= limit
        });
        if !allowed {
            return ApiError::new(StatusCode::TOO_MANY_REQUESTS, "rate_limited", "too many lookups").into_response();
        }
        let Some(name) = username::normalize(params.get("username")) else {
            return ApiError::not_found().into_response();
        };
        match self.store.user_by_username(&name) {
            Ok(user) => {
                #[derive(Serialize)]
                struct Out<'a> {
                    user_id: Ulid,
                    username: &'a str,
                }
                json(StatusCode::OK, &Out { user_id: user, username: &name })
            }
            Err(StoreError::NotFound) => ApiError::not_found().into_response(),
            Err(e) => {
                tracing::error!(error = %e, "username lookup failed");
                ApiError::internal().into_response()
            }
        }
    }

    async fn discover(self: Arc<Self>, req: Request, _: Params) -> Response {
        #[derive(Deserialize, Default)]
        #[serde(deny_unknown_fields, default)]
        struct Item {
            b: i64,
            p: String,
        }
        #[derive(Deserialize, Default)]
        #[serde(deny_unknown_fields, default)]
        struct Body {
            items: Option<Vec<Item>>,
        }
        #[derive(Serialize)]
        struct Match {
            b: i32,
            t: String,
            u: Ulid,
        }
        #[derive(Serialize)]
        struct Out {
            evaluated: Vec<String>,
            entries: Vec<Match>,
        }

        let p = match self.principal(&req) {
            Ok(p) => p,
            Err(r) => return r,
        };
        let body: Body = match read_json(req).await {
            Ok(b) => b,
            Err(e) => return e.into_response(),
        };
        let items = body.items.unwrap_or_default();
        if items.is_empty() || items.len() > MAX_DISCOVERY_BATCH {
            return ApiError::invalid("1-500 items per request").into_response();
        }
        // Charged before item validation, like Go (a refused request is not charged).
        let n = items.len() as u32;
        let limit = self.discovery_limit;
        let allowed = self.quota.with(p.user_id, self.clock.now_ms(), |w| {
            if w.count.saturating_add(n) > limit {
                return false;
            }
            w.count += n;
            true
        });
        if !allowed {
            return ApiError::new(StatusCode::TOO_MANY_REQUESTS, "rate_limited", "daily discovery quota exhausted")
                .into_response();
        }

        let mut evaluated = Vec::with_capacity(items.len());
        let mut buckets: Vec<i32> = Vec::new();
        let mut point = String::new();
        for item in &items {
            if !(0..65536).contains(&item.b) {
                return ApiError::invalid("bucket out of range").into_response();
            }
            point.clear();
            point.extend(item.p.chars().filter(|c| *c != '\r' && *c != '\n'));
            let Ok(bytes) = STD_LENIENT.decode(&point) else {
                return ApiError::invalid("point encoding").into_response();
            };
            let Ok(x) = self.oprf.evaluate(&bytes) else {
                return ApiError::invalid("not a P-256 point").into_response();
            };
            evaluated.push(aether_core::b64::encode(&x));
            let b = item.b as i32;
            if !buckets.contains(&b) {
                buckets.push(b);
            }
        }
        let entries = match self.store.discovery_entries(&buckets) {
            Ok(e) => e,
            Err(e) => {
                tracing::error!(error = %e, "discovery entries failed");
                return ApiError::internal().into_response();
            }
        };
        let entries = entries
            .into_iter()
            .filter(|e| e.user_id != p.user_id)
            .map(|e| Match { b: e.bucket, t: aether_core::b64::encode(&e.tag), u: e.user_id })
            .collect();
        json(StatusCode::OK, &Out { evaluated, entries })
    }
}

fn username_error(e: StoreError) -> Response {
    match e {
        StoreError::Conflict => {
            ApiError::new(StatusCode::CONFLICT, "username_taken", "username already taken").into_response()
        }
        StoreError::NotFound => ApiError::not_found().into_response(),
        StoreError::Full => ApiError::storage_full().into_response(),
        e => {
            tracing::error!(error = %e, "username update failed");
            ApiError::internal().into_response()
        }
    }
}

/// Registers the directory routes.
pub fn routes(svc: &Arc<DirectoryService>, r: &mut Router) {
    macro_rules! route {
        ($pattern:literal, $method:ident) => {{
            let s = svc.clone();
            r.route($pattern, move |req, params| s.clone().$method(req, params));
        }};
    }
    route!("PUT /v1/account/username", claim);
    route!("DELETE /v1/account/username", release);
    route!("GET /v1/usernames/{username}", lookup);
    route!("POST /v1/discovery", discover);
}
