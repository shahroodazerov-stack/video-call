//! Firebase Cloud Messaging, HTTP v1 API.
//!
//! * Credentials: a Google service-account JSON file (`client_email`, `private_key` as PKCS#8 RSA PEM, `token_uri`,
//!   `project_id`). An OAuth 2.0 access token is obtained with the JWT-bearer grant (RFC 7523): an RS256 assertion
//!   for the `firebase.messaging` scope, signed with the pure-Rust `rsa` crate.
//! * The access token is cached until `refresh_margin` (5 min) before it expires. Refreshes are single-flight: one
//!   request refreshes while the others wait for it, or keep using the still-valid old token. A refused refresh is
//!   not repeated for `refresh_backoff`, so a misconfigured key cannot hammer the token endpoint.
//! * Messages are data-only (`{"aether":"wake"}`), `android.priority = high` (the client's push handler relies on
//!   the ~20 s execution window FCM grants high-priority messages), a short TTL and one collapse key, so a device
//!   that is offline holds at most one pending wake-up. The client (`AetherFirebaseMessagingService`) ignores the
//!   payload: any delivered message means "connect and fetch".
//! * One pooled HTTP/2 connection per host (FCM API, token endpoint), closed after 90 s idle.

use crate::endpoint::{MAX_PUSH_ADDRESS, PushEndpoint, PushKind};
use crate::error::PushError;
use crate::net::{HttpsConnector, client_config};
use crate::transport::{BoxFuture, Outcome, PushTransport, retry_after};
use aether_core::Clock;
use aether_core::b64;
use bytes::Bytes;
use http::header::{ACCEPT, AUTHORIZATION, CONTENT_TYPE};
use http::{HeaderMap, HeaderValue, Request, StatusCode, Uri};
use http_body_util::{BodyExt, Full, Limited};
use hyper_util::client::legacy::Client;
use hyper_util::rt::{TokioExecutor, TokioTimer};
use rsa::PrivateKey as RsaPrivateKey;
use rsa::pkcs1::DecodeRsaPrivateKey;
use rsa::pkcs1v15::SigningKey;
use rsa::pkcs8::DecodePrivateKey;
use rsa::sha2::Sha256;
use rsa::signature::{SignatureEncoding, Signer};
use rsa::traits::PublicKeyParts;
use rustls::RootCertStore;
use serde::{Deserialize, Serialize};
use std::fmt;
use std::path::Path;
use std::sync::{Arc, Mutex, MutexGuard};
use std::time::Duration;
use tracing::{debug, warn};
use zeroize::Zeroize;

/// OAuth scope for sending FCM messages.
pub const FCM_SCOPE: &str = "https://www.googleapis.com/auth/firebase.messaging";
/// Google's token endpoint, used when the service account names none.
pub const DEFAULT_TOKEN_URI: &str = "https://oauth2.googleapis.com/token";
/// The FCM API origin.
pub const DEFAULT_FCM_API: &str = "https://fcm.googleapis.com";

/// Lifetime requested for the signed assertion (Google's maximum).
const ASSERTION_LIFETIME_SECS: i64 = 3600;
/// A cached token is not used during its last 30 s even when a refresh fails.
const EXPIRY_SLACK_MS: i64 = 30_000;
/// Bound on any response body read from Google.
const MAX_RESPONSE: usize = 16 << 10;
const GRANT_PREFIX: &[u8] = b"grant_type=urn%3Aietf%3Aparams%3Aoauth%3Agrant-type%3Ajwt-bearer&assertion=";

/// A parsed Google service account.
pub struct ServiceAccount {
    project_id: String,
    client_email: String,
    token_uri: String,
    private_key_id: Option<String>,
    key: RsaPrivateKey,
}

#[derive(Deserialize)]
struct RawAccount {
    #[serde(rename = "type", default)]
    kind: Option<String>,
    #[serde(default)]
    project_id: String,
    #[serde(default)]
    private_key_id: Option<String>,
    #[serde(default)]
    private_key: String,
    #[serde(default)]
    client_email: String,
    #[serde(default)]
    token_uri: Option<String>,
}

impl Drop for RawAccount {
    fn drop(&mut self) {
        self.private_key.zeroize();
    }
}

fn valid_project_id(id: &str) -> bool {
    // GCP project ids are `[a-z][a-z0-9-]{4,28}[a-z0-9]`; legacy domain-scoped ids add `.` and `:`. Anything that
    // could alter the request path is refused.
    !id.is_empty()
        && id.len() <= 128
        && id.bytes().all(|b| b.is_ascii_alphanumeric() || matches!(b, b'-' | b'.' | b':' | b'_'))
}

fn https_uri(s: &str, what: &'static str) -> Result<Uri, PushError> {
    let uri: Uri = s.parse().map_err(|_| PushError::Url { what })?;
    if uri.scheme_str() != Some("https") || uri.authority().is_none() {
        return Err(PushError::Url { what });
    }
    Ok(uri)
}

impl ServiceAccount {
    /// Parses service-account JSON. The input buffer is not retained; callers holding it should wipe it.
    pub fn from_json(json: &[u8]) -> Result<ServiceAccount, PushError> {
        let raw: RawAccount =
            serde_json::from_slice(json).map_err(|_| PushError::ServiceAccount("not valid service-account JSON"))?;
        if raw.kind.as_deref().is_some_and(|k| k != "service_account") {
            return Err(PushError::ServiceAccount("type is not service_account"));
        }
        if raw.client_email.is_empty() {
            return Err(PushError::ServiceAccount("client_email is missing"));
        }
        if !valid_project_id(&raw.project_id) {
            return Err(PushError::ServiceAccount("project_id is missing or malformed"));
        }
        let token_uri = match raw.token_uri.as_deref() {
            Some(u) if !u.is_empty() => u.to_owned(),
            _ => DEFAULT_TOKEN_URI.to_owned(),
        };
        https_uri(&token_uri, "token_uri")?;
        let key = RsaPrivateKey::from_pkcs8_pem(&raw.private_key)
            .or_else(|_| RsaPrivateKey::from_pkcs1_pem(&raw.private_key))
            .map_err(|_| PushError::ServiceAccount("private_key is not an RSA private key in PEM form"))?;
        if key.size() < 256 {
            return Err(PushError::ServiceAccount("private_key is shorter than 2048 bits"));
        }
        Ok(ServiceAccount {
            project_id: raw.project_id.clone(),
            client_email: raw.client_email.clone(),
            token_uri,
            private_key_id: raw.private_key_id.clone().filter(|k| !k.is_empty()),
            key,
        })
    }

    /// Reads and parses a service-account file, wiping the file contents from memory afterwards.
    pub fn from_file(path: impl AsRef<Path>) -> Result<ServiceAccount, PushError> {
        let path = path.as_ref();
        let mut bytes =
            std::fs::read(path).map_err(|source| PushError::Read { path: path.display().to_string(), source })?;
        let parsed = ServiceAccount::from_json(&bytes);
        bytes.zeroize();
        parsed
    }

    /// The Firebase project the messages are sent through.
    pub fn project_id(&self) -> &str {
        &self.project_id
    }

    /// The service account's e-mail (the assertion issuer).
    pub fn client_email(&self) -> &str {
        &self.client_email
    }

    /// The OAuth token endpoint.
    pub fn token_uri(&self) -> &str {
        &self.token_uri
    }
}

impl fmt::Debug for ServiceAccount {
    fn fmt(&self, f: &mut fmt::Formatter<'_>) -> fmt::Result {
        f.debug_struct("ServiceAccount")
            .field("project_id", &self.project_id)
            .field("client_email", &self.client_email)
            .field("token_uri", &self.token_uri)
            .field("private_key", &"<redacted>")
            .finish()
    }
}

/// FCM transport settings.
#[derive(Debug)]
pub struct FcmConfig {
    /// Credentials and project.
    pub account: ServiceAccount,
    /// API origin (default [`DEFAULT_FCM_API`]; tests point it at a local server).
    pub api_base: String,
    /// Message lifetime at FCM while the device is unreachable (default 10 min). A wake-up older than that is
    /// superseded by the client's periodic sync.
    pub ttl: Duration,
    /// `android.collapse_key` (default `aether-wake`): FCM keeps at most one pending wake-up per device.
    pub collapse_key: String,
    /// DNS + TCP and TLS handshake bound, each (default 5 s).
    pub connect_timeout: Duration,
    /// Whole request bound, from connect to the last response byte (default 10 s).
    pub request_timeout: Duration,
    /// Refresh the access token this long before it expires (default 5 min).
    pub refresh_margin: Duration,
    /// After a failed token refresh, do not try again for this long (default 10 s).
    pub refresh_backoff: Duration,
    /// Trust anchors; `None` = webpki-roots (tests inject their CA).
    pub roots: Option<Arc<RootCertStore>>,
}

impl FcmConfig {
    /// Defaults for `account`.
    pub fn new(account: ServiceAccount) -> FcmConfig {
        FcmConfig {
            account,
            api_base: DEFAULT_FCM_API.to_owned(),
            ttl: Duration::from_secs(600),
            collapse_key: "aether-wake".to_owned(),
            connect_timeout: Duration::from_secs(5),
            request_timeout: Duration::from_secs(10),
            refresh_margin: Duration::from_secs(300),
            refresh_backoff: Duration::from_secs(10),
            roots: None,
        }
    }
}

#[derive(Serialize)]
struct JwtHeader<'a> {
    alg: &'static str,
    typ: &'static str,
    #[serde(skip_serializing_if = "Option::is_none")]
    kid: Option<&'a str>,
}

#[derive(Serialize)]
struct JwtClaims<'a> {
    iss: &'a str,
    scope: &'static str,
    aud: &'a str,
    iat: i64,
    exp: i64,
}

/// Mints RS256 JWT-bearer assertions.
struct Assertions {
    header_b64: String,
    issuer: String,
    audience: String,
    key: SigningKey<Sha256>,
}

impl Assertions {
    fn new(account: &ServiceAccount) -> Result<Assertions, PushError> {
        let header = JwtHeader { alg: "RS256", typ: "JWT", kid: account.private_key_id.as_deref() };
        let header = serde_json::to_vec(&header).map_err(|_| PushError::ServiceAccount("unencodable key id"))?;
        Ok(Assertions {
            header_b64: b64::encode_url(&header),
            issuer: account.client_email.clone(),
            audience: account.token_uri.clone(),
            key: SigningKey::<Sha256>::new(account.key.clone()),
        })
    }

    fn mint(&self, now_secs: i64) -> Option<String> {
        let claims = JwtClaims {
            iss: &self.issuer,
            scope: FCM_SCOPE,
            aud: &self.audience,
            iat: now_secs,
            exp: now_secs + ASSERTION_LIFETIME_SECS,
        };
        let claims = serde_json::to_vec(&claims).ok()?;
        let mut jwt = String::with_capacity(self.header_b64.len() + claims.len() * 4 / 3 + 360);
        jwt.push_str(&self.header_b64);
        jwt.push('.');
        jwt.push_str(&b64::encode_url(&claims));
        let sig = self.key.try_sign(jwt.as_bytes()).ok()?;
        jwt.push('.');
        jwt.push_str(&b64::encode_url(&sig.to_bytes()));
        Some(jwt)
    }
}

#[derive(Clone)]
struct CachedToken {
    bearer: HeaderValue,
    refresh_at_ms: i64,
    expires_at_ms: i64,
}

struct RefreshState {
    /// No refresh is attempted before this instant after a failure.
    retry_at_ms: i64,
    failure: Outcome,
}

#[derive(Deserialize)]
struct TokenResponse {
    #[serde(default)]
    access_token: String,
    #[serde(default)]
    expires_in: Option<i64>,
}

#[derive(Deserialize, Default)]
struct OAuthError {
    #[serde(default)]
    error: String,
}

#[derive(Serialize)]
struct SendRequest<'a> {
    message: FcmMessage<'a>,
}

#[derive(Serialize)]
struct FcmMessage<'a> {
    token: &'a str,
    data: WakeData,
    android: AndroidConfig<'a>,
}

#[derive(Serialize)]
struct WakeData {
    aether: &'static str,
}

#[derive(Serialize)]
struct AndroidConfig<'a> {
    priority: &'static str,
    ttl: &'a str,
    collapse_key: &'a str,
}

#[derive(Deserialize, Default)]
struct ErrorEnvelope {
    #[serde(default)]
    error: ErrorBody,
}

#[derive(Deserialize, Default)]
struct ErrorBody {
    #[serde(default)]
    status: String,
    #[serde(default)]
    message: String,
    #[serde(default)]
    details: Vec<ErrorDetail>,
}

#[derive(Deserialize, Default)]
struct ErrorDetail {
    #[serde(rename = "errorCode", default)]
    error_code: Option<String>,
    #[serde(rename = "fieldViolations", default)]
    field_violations: Vec<FieldViolation>,
}

#[derive(Deserialize, Default)]
struct FieldViolation {
    #[serde(default)]
    field: String,
}

impl ErrorBody {
    fn has_code(&self, code: &str) -> bool {
        self.details.iter().any(|d| d.error_code.as_deref() == Some(code))
    }

    fn token_rejected(&self) -> bool {
        let field = self.details.iter().flat_map(|d| &d.field_violations).any(|v| v.field == "message.token");
        field || self.message.to_ascii_lowercase().contains("registration token")
    }

    /// The first FCM error code, for logs (an upper-case enum name, never user data).
    fn code(&self) -> &str {
        let code = self.details.iter().find_map(|d| d.error_code.as_deref()).unwrap_or(&self.status);
        if code.len() <= 48 && code.bytes().all(|b| b.is_ascii_uppercase() || b == b'_') { code } else { "" }
    }
}

/// Classifies an FCM v1 `messages:send` error response.
fn is_gone(status: StatusCode, err: &ErrorBody) -> bool {
    match status {
        // Stale token: the app was uninstalled, its data cleared, or the token rotated.
        StatusCode::NOT_FOUND => err.has_code("UNREGISTERED"),
        // A token FCM cannot parse is as dead as an unregistered one; other INVALID_ARGUMENTs are our own bug.
        StatusCode::BAD_REQUEST => {
            err.has_code("UNREGISTERED")
                || ((err.has_code("INVALID_ARGUMENT") || err.status == "INVALID_ARGUMENT") && err.token_rejected())
        }
        // The token belongs to another Firebase project: it can never work with these credentials.
        StatusCode::FORBIDDEN => err.has_code("SENDER_ID_MISMATCH"),
        _ => false,
    }
}

/// The FCM HTTP v1 transport.
pub struct FcmTransport {
    client: Client<HttpsConnector, Full<Bytes>>,
    send_uri: Uri,
    token_uri: Uri,
    assertions: Assertions,
    ttl: String,
    collapse_key: String,
    request_timeout: Duration,
    refresh_margin_ms: i64,
    refresh_backoff_ms: i64,
    clock: Clock,
    cache: Mutex<Option<CachedToken>>,
    refresh: tokio::sync::Mutex<RefreshState>,
}

impl fmt::Debug for FcmTransport {
    fn fmt(&self, f: &mut fmt::Formatter<'_>) -> fmt::Result {
        f.debug_struct("FcmTransport").field("send_uri", &self.send_uri).finish_non_exhaustive()
    }
}

fn millis(d: Duration) -> i64 {
    i64::try_from(d.as_millis()).unwrap_or(i64::MAX)
}

impl FcmTransport {
    /// Builds the transport. Needs a process-default rustls `CryptoProvider`; does no I/O.
    pub fn new(cfg: FcmConfig, clock: Clock) -> Result<FcmTransport, PushError> {
        let base = cfg.api_base.trim_end_matches('/');
        https_uri(base, "FCM api_base")?;
        let send_uri =
            https_uri(&format!("{base}/v1/projects/{}/messages:send", cfg.account.project_id), "FCM api_base")?;
        let token_uri = https_uri(&cfg.account.token_uri, "token_uri")?;
        let tls = client_config(cfg.roots.clone(), &[b"h2", b"http/1.1"])?;
        let connector = HttpsConnector::new(tls, cfg.connect_timeout);
        let client = Client::builder(TokioExecutor::new())
            .timer(TokioTimer::new())
            .pool_timer(TokioTimer::new())
            .pool_idle_timeout(Duration::from_secs(90))
            .pool_max_idle_per_host(1)
            .http1_max_buf_size(16 << 10)
            .http2_initial_stream_window_size(64 << 10)
            .http2_initial_connection_window_size(128 << 10)
            .http2_max_frame_size(16 << 10)
            .http2_max_send_buf_size(16 << 10)
            .build(connector);
        Ok(FcmTransport {
            client,
            send_uri,
            token_uri,
            assertions: Assertions::new(&cfg.account)?,
            ttl: format!("{}s", cfg.ttl.as_secs()),
            collapse_key: cfg.collapse_key,
            request_timeout: cfg.request_timeout,
            refresh_margin_ms: millis(cfg.refresh_margin),
            refresh_backoff_ms: millis(cfg.refresh_backoff),
            clock,
            cache: Mutex::new(None),
            refresh: tokio::sync::Mutex::new(RefreshState { retry_at_ms: i64::MIN, failure: Outcome::Failed }),
        })
    }

    fn cache(&self) -> MutexGuard<'_, Option<CachedToken>> {
        self.cache.lock().unwrap_or_else(|poisoned| poisoned.into_inner())
    }

    fn fresh(&self, now_ms: i64) -> Option<HeaderValue> {
        self.cache().as_ref().filter(|t| now_ms < t.refresh_at_ms).map(|t| t.bearer.clone())
    }

    /// A valid `Authorization` value, refreshing the access token when it is due.
    async fn bearer(&self) -> Result<HeaderValue, Outcome> {
        let now = self.clock.now_ms();
        if let Some(b) = self.fresh(now) {
            return Ok(b);
        }
        // Still valid but due for refresh: whoever gets the refresh lock refreshes, the others keep using it.
        let usable =
            self.cache().as_ref().filter(|t| now < t.expires_at_ms - EXPIRY_SLACK_MS).map(|t| t.bearer.clone());
        let mut state = match &usable {
            Some(old) => match self.refresh.try_lock() {
                Ok(guard) => guard,
                Err(_) => return Ok(old.clone()),
            },
            None => self.refresh.lock().await,
        };
        let now = self.clock.now_ms();
        if let Some(b) = self.fresh(now) {
            return Ok(b);
        }
        if now < state.retry_at_ms {
            return usable.ok_or(match state.failure {
                Outcome::Retry { after } => {
                    let wait = Duration::from_millis(u64::try_from(state.retry_at_ms - now).unwrap_or(0));
                    Outcome::Retry { after: Some(after.map_or(wait, |a| a.max(wait))) }
                }
                other => other,
            });
        }
        match self.fetch_token(now).await {
            Ok(token) => {
                let bearer = token.bearer.clone();
                *self.cache() = Some(token);
                state.retry_at_ms = i64::MIN;
                Ok(bearer)
            }
            Err(outcome) => {
                state.retry_at_ms = now.saturating_add(self.refresh_backoff_ms);
                state.failure = outcome;
                usable.ok_or(outcome)
            }
        }
    }

    fn invalidate(&self) {
        *self.cache() = None;
    }

    /// One request/response exchange under the request timeout; transport errors and timeouts are retryable.
    async fn exchange(&self, req: Request<Full<Bytes>>) -> Result<(StatusCode, HeaderMap, Bytes), Outcome> {
        let round_trip = async {
            let resp = self.client.request(req).await.map_err(|e| debug!(error = %e, "FCM request failed"))?;
            let (parts, body) = resp.into_parts();
            let body = Limited::new(body, MAX_RESPONSE)
                .collect()
                .await
                .map_err(|_| debug!("FCM response body unreadable or too large"))?
                .to_bytes();
            Ok::<_, ()>((parts.status, parts.headers, body))
        };
        match tokio::time::timeout(self.request_timeout, round_trip).await {
            Ok(Ok(v)) => Ok(v),
            Ok(Err(())) => Err(Outcome::Retry { after: None }),
            Err(_) => {
                debug!("FCM request timed out");
                Err(Outcome::Retry { after: None })
            }
        }
    }

    async fn fetch_token(&self, now_ms: i64) -> Result<CachedToken, Outcome> {
        let Some(mut assertion) = self.assertions.mint(now_ms.div_euclid(1000)) else {
            warn!("signing the FCM token assertion failed");
            return Err(Outcome::Failed);
        };
        let mut form = Vec::with_capacity(GRANT_PREFIX.len() + assertion.len());
        form.extend_from_slice(GRANT_PREFIX);
        form.extend_from_slice(assertion.as_bytes());
        assertion.zeroize();
        let req = Request::post(self.token_uri.clone())
            .header(CONTENT_TYPE, "application/x-www-form-urlencoded")
            .header(ACCEPT, "application/json")
            .body(Full::new(Bytes::from(form)))
            .map_err(|_| Outcome::Failed)?;
        let (status, headers, body) = self.exchange(req).await?;
        if status == StatusCode::TOO_MANY_REQUESTS || status.is_server_error() {
            debug!(status = status.as_u16(), "FCM token endpoint unavailable");
            return Err(Outcome::Retry { after: retry_after(&headers, self.clock.now_ms()) });
        }
        if !status.is_success() {
            // invalid_grant: revoked key, deleted account or a skewed clock; invalid_client: wrong credentials.
            let err: OAuthError = serde_json::from_slice(&body).unwrap_or_default();
            let code = if err.error.len() <= 32 && err.error.bytes().all(|b| b.is_ascii_lowercase() || b == b'_') {
                err.error.as_str()
            } else {
                ""
            };
            warn!(status = status.as_u16(), error = code, "FCM access-token request refused");
            return Err(Outcome::Failed);
        }
        let mut parsed: TokenResponse = serde_json::from_slice(&body).map_err(|_| {
            warn!("FCM token endpoint returned malformed JSON");
            Outcome::Failed
        })?;
        if parsed.access_token.is_empty() {
            warn!("FCM token endpoint returned no access token");
            return Err(Outcome::Failed);
        }
        let mut value = format!("Bearer {}", parsed.access_token);
        parsed.access_token.zeroize();
        let header = HeaderValue::from_str(&value);
        value.zeroize();
        let Ok(mut bearer) = header else {
            warn!("FCM token endpoint returned an unusable access token");
            return Err(Outcome::Failed);
        };
        bearer.set_sensitive(true);
        let lifetime_ms = parsed.expires_in.unwrap_or(3600).clamp(60, 86_400) * 1000;
        // Refresh `refresh_margin` before expiry, but never later than halfway through a short-lived token.
        let refresh_in = (lifetime_ms - self.refresh_margin_ms).max(lifetime_ms / 2);
        let now = self.clock.now_ms();
        debug!(lifetime_s = lifetime_ms / 1000, "FCM access token refreshed");
        Ok(CachedToken { bearer, refresh_at_ms: now + refresh_in, expires_at_ms: now + lifetime_ms })
    }

    async fn send_token(&self, token: &str) -> Outcome {
        if token.is_empty() || token.len() > MAX_PUSH_ADDRESS {
            return Outcome::EndpointGone;
        }
        let bearer = match self.bearer().await {
            Ok(b) => b,
            Err(outcome) => return outcome,
        };
        let message = SendRequest {
            message: FcmMessage {
                token,
                data: WakeData { aether: "wake" },
                android: AndroidConfig { priority: "high", ttl: &self.ttl, collapse_key: &self.collapse_key },
            },
        };
        let Ok(body) = serde_json::to_vec(&message) else { return Outcome::Failed };
        let Ok(req) = Request::post(self.send_uri.clone())
            .header(AUTHORIZATION, bearer)
            .header(CONTENT_TYPE, "application/json")
            .body(Full::new(Bytes::from(body)))
        else {
            return Outcome::Failed;
        };
        let (status, headers, body) = match self.exchange(req).await {
            Ok(v) => v,
            Err(outcome) => return outcome,
        };
        match status {
            s if s.is_success() => Outcome::Delivered,
            StatusCode::UNAUTHORIZED => {
                // The access token was revoked or expired early: mint a new one on the next attempt.
                self.invalidate();
                Outcome::Retry { after: None }
            }
            StatusCode::TOO_MANY_REQUESTS => Outcome::Retry { after: retry_after(&headers, self.clock.now_ms()) },
            s if s.is_server_error() => Outcome::Retry { after: retry_after(&headers, self.clock.now_ms()) },
            s => {
                let err = serde_json::from_slice::<ErrorEnvelope>(&body).unwrap_or_default().error;
                if is_gone(s, &err) {
                    Outcome::EndpointGone
                } else {
                    warn!(status = s.as_u16(), code = err.code(), "FCM refused the message");
                    Outcome::Failed
                }
            }
        }
    }
}

impl PushTransport for FcmTransport {
    fn send<'a>(&'a self, endpoint: &'a PushEndpoint) -> BoxFuture<'a, Outcome> {
        Box::pin(async move {
            if endpoint.kind != PushKind::Fcm {
                return Outcome::Failed;
            }
            self.send_token(&endpoint.address).await
        })
    }
}

#[cfg(test)]
mod tests {
    use super::*;

    fn body(json: &str) -> ErrorBody {
        serde_json::from_str::<ErrorEnvelope>(json).unwrap_or_default().error
    }

    #[test]
    fn error_classification() {
        let unregistered = body(
            r#"{"error":{"code":404,"message":"Requested entity was not found.","status":"NOT_FOUND",
            "details":[{"@type":"type.googleapis.com/google.firebase.fcm.v1.FcmError","errorCode":"UNREGISTERED"}]}}"#,
        );
        assert!(is_gone(StatusCode::NOT_FOUND, &unregistered));
        assert_eq!(unregistered.code(), "UNREGISTERED");

        let bad_token = body(
            r#"{"error":{"code":400,"message":"The registration token is not a valid FCM registration token",
            "status":"INVALID_ARGUMENT","details":[{"@type":"type.googleapis.com/google.firebase.fcm.v1.FcmError",
            "errorCode":"INVALID_ARGUMENT"}]}}"#,
        );
        assert!(is_gone(StatusCode::BAD_REQUEST, &bad_token));

        let field = body(
            r#"{"error":{"code":400,"message":"Request contains an invalid argument.","status":"INVALID_ARGUMENT",
            "details":[{"@type":"type.googleapis.com/google.rpc.BadRequest",
            "fieldViolations":[{"field":"message.token","description":"Invalid registration token"}]}]}}"#,
        );
        assert!(is_gone(StatusCode::BAD_REQUEST, &field));

        let bad_ttl = body(
            r#"{"error":{"code":400,"message":"Invalid value at 'message.android.ttl'","status":"INVALID_ARGUMENT",
            "details":[{"@type":"type.googleapis.com/google.rpc.BadRequest",
            "fieldViolations":[{"field":"message.android.ttl"}]}]}}"#,
        );
        assert!(!is_gone(StatusCode::BAD_REQUEST, &bad_ttl), "a payload error is ours, not the endpoint's");

        let wrong_project = body(r#"{"error":{"code":404,"message":"Not found","status":"NOT_FOUND"}}"#);
        assert!(!is_gone(StatusCode::NOT_FOUND, &wrong_project));

        let mismatch = body(
            r#"{"error":{"code":403,"status":"PERMISSION_DENIED","details":[{"errorCode":"SENDER_ID_MISMATCH"}]}}"#,
        );
        assert!(is_gone(StatusCode::FORBIDDEN, &mismatch));
        let denied = body(r#"{"error":{"code":403,"status":"PERMISSION_DENIED"}}"#);
        assert!(!is_gone(StatusCode::FORBIDDEN, &denied));
        assert_eq!(denied.code(), "PERMISSION_DENIED");

        assert!(!is_gone(StatusCode::BAD_REQUEST, &body("not json")));
        assert_eq!(body(r#"{"error":{"status":"<script>"}}"#).code(), "");
    }

    #[test]
    fn project_ids() {
        assert!(valid_project_id("aether-prod-123"));
        assert!(valid_project_id("example.com:legacy-project"));
        assert!(!valid_project_id(""));
        assert!(!valid_project_id("a/b"));
        assert!(!valid_project_id("a?b"));
        assert!(!valid_project_id("a b"));
    }

    #[test]
    fn malformed_accounts_are_refused_without_echoing_the_key() {
        let cases: [(&str, &str); 5] = [
            ("{", "not valid service-account JSON"),
            (r#"{"type":"authorized_user","project_id":"p","client_email":"e@x"}"#, "type is not service_account"),
            (r#"{"type":"service_account","project_id":"p"}"#, "client_email is missing"),
            (r#"{"project_id":"a/b","client_email":"e@x"}"#, "project_id is missing or malformed"),
            (r#"{"project_id":"p","client_email":"e@x","private_key":"SECRET-MATERIAL"}"#, "private_key is not"),
        ];
        for (json, want) in cases {
            match ServiceAccount::from_json(json.as_bytes()) {
                Err(e) => {
                    let msg = e.to_string();
                    assert!(msg.contains(want), "{msg}");
                    assert!(!msg.contains("SECRET"), "{msg}");
                }
                Ok(_) => panic!("accepted {json}"),
            }
        }
        let http = r#"{"project_id":"p","client_email":"e@x","token_uri":"http://insecure/token"}"#;
        assert!(matches!(ServiceAccount::from_json(http.as_bytes()), Err(PushError::Url { what: "token_uri" })));
    }
}
