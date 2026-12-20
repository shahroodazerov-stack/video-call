//! UnifiedPush transport: an RFC 8030-style `POST` to the endpoint URL the device's distributor handed out.
//!
//! The URL is client-supplied, so every request is SSRF-guarded: the host is resolved with
//! [`aether_core::netguard::resolve_public`] each time (no connection reuse, so DNS rebinding cannot swap in an
//! internal address between checks), the TCP connection goes only to the vetted addresses, the certificate is
//! verified for the URL's host, redirects are never followed, and DNS + TCP and TLS + request each have a 5 s bound.
//!
//! The body is the plaintext `{"aether":"wake"}`. The Android client registers without Web Push keys and ignores the
//! payload; the UnifiedPush connector (3.0.x) first tries RFC 8291 decryption, which rejects anything shorter than
//! the 103-byte Web Push overhead, and then delivers the bytes as `PushMessage(decrypted = false)` to
//! `AetherUnifiedPushService.onMessage`, which wakes the sync. The body must not be empty: the connector's
//! `PushMessage` parcel drops empty content and ntfy rewrites an empty body to `triggered`.

use crate::endpoint::{PushEndpoint, PushKind};
use crate::error::PushError;
use crate::net::{client_config, https_host_port, tcp_connect, tls_handshake};
use crate::transport::{BoxFuture, Outcome, PushTransport, retry_after};
use aether_core::Clock;
use aether_core::netguard::{GuardError, resolve_public};
use bytes::Bytes;
use http::header::{CONTENT_LENGTH, HOST, USER_AGENT};
use http::{HeaderMap, HeaderName, HeaderValue, Request, StatusCode, Uri};
use http_body_util::Full;
use hyper_util::rt::TokioIo;
use rustls::RootCertStore;
use std::fmt;
use std::net::{IpAddr, SocketAddr};
use std::sync::Arc;
use std::time::Duration;
use tokio::net::TcpStream;
use tokio_rustls::TlsConnector;
use tracing::{debug, warn};

/// The wake-up body (see the module docs for why it is plaintext and non-empty).
pub const WAKE_BODY: &[u8] = br#"{"aether":"wake"}"#;

static TTL: HeaderName = HeaderName::from_static("ttl");
static URGENCY: HeaderName = HeaderName::from_static("urgency");
static TOPIC: HeaderName = HeaderName::from_static("topic");

/// UnifiedPush transport settings.
#[derive(Debug, Clone)]
pub struct UnifiedPushConfig {
    /// `TTL` header: how long the push server keeps the message for an unreachable device (default 10 min).
    pub ttl: Duration,
    /// RFC 8030 `Topic` header (default `aether-wake`): push servers that support it keep only the newest pending
    /// wake-up. At most 32 characters of the URL-safe base64 alphabet. `None` omits the header.
    pub topic: Option<String>,
    /// Bound on DNS resolution + TCP connect (default 5 s).
    pub connect_timeout: Duration,
    /// Bound on the TLS handshake + request + response head (default 5 s).
    pub request_timeout: Duration,
    /// Trust anchors; `None` = webpki-roots (tests inject their CA).
    pub roots: Option<Arc<RootCertStore>>,
}

impl Default for UnifiedPushConfig {
    fn default() -> Self {
        UnifiedPushConfig {
            ttl: Duration::from_secs(600),
            topic: Some("aether-wake".to_owned()),
            connect_timeout: Duration::from_secs(5),
            request_timeout: Duration::from_secs(5),
            roots: None,
        }
    }
}

/// The UnifiedPush transport.
pub struct UnifiedPushTransport {
    tls: TlsConnector,
    ttl: HeaderValue,
    topic: Option<HeaderValue>,
    connect_timeout: Duration,
    request_timeout: Duration,
    clock: Clock,
    /// Extra destinations allowed besides public addresses. Only settable with the `test-hooks` feature.
    allow: Option<fn(IpAddr) -> bool>,
}

impl fmt::Debug for UnifiedPushTransport {
    fn fmt(&self, f: &mut fmt::Formatter<'_>) -> fmt::Result {
        f.debug_struct("UnifiedPushTransport")
            .field("ttl", &self.ttl)
            .field("guarded", &self.allow.is_none())
            .finish_non_exhaustive()
    }
}

/// A parsed endpoint URL.
struct Target {
    host: String,
    port: u16,
    host_header: HeaderValue,
    path: Uri,
}

fn parse_target(url: &str) -> Option<Target> {
    let uri: Uri = url.parse().ok()?;
    let (host, port) = https_host_port(&uri).ok()?;
    let host_header = HeaderValue::from_str(uri.authority()?.as_str()).ok()?;
    let path: Uri = uri.path_and_query().map_or("/", |p| p.as_str()).parse().ok()?;
    Some(Target { host: host.to_owned(), port, host_header, path })
}

fn valid_topic(t: &str) -> bool {
    !t.is_empty() && t.len() <= 32 && t.bytes().all(|b| b.is_ascii_alphanumeric() || b == b'-' || b == b'_')
}

/// Maps a push server's answer (RFC 8030 §5, UnifiedPush server spec).
fn classify(status: StatusCode, headers: &HeaderMap, now_ms: i64) -> Outcome {
    match status {
        s if s.is_success() => Outcome::Delivered,
        StatusCode::NOT_FOUND | StatusCode::GONE => Outcome::EndpointGone,
        StatusCode::TOO_MANY_REQUESTS => Outcome::Retry { after: retry_after(headers, now_ms) },
        s if s.is_server_error() => Outcome::Retry { after: retry_after(headers, now_ms) },
        StatusCode::REQUEST_TIMEOUT => Outcome::Retry { after: None },
        s if s.is_redirection() => {
            warn!(status = s.as_u16(), "UnifiedPush endpoint redirected; redirects are never followed");
            Outcome::Failed
        }
        s => {
            debug!(status = s.as_u16(), "UnifiedPush endpoint refused the wake-up");
            Outcome::Failed
        }
    }
}

enum DialError {
    Guard(GuardError),
    Io,
}

impl UnifiedPushTransport {
    /// Builds the transport. Needs a process-default rustls `CryptoProvider`; does no I/O.
    pub fn new(cfg: UnifiedPushConfig, clock: Clock) -> Result<UnifiedPushTransport, PushError> {
        let topic = match cfg.topic.as_deref() {
            None => None,
            Some(t) if valid_topic(t) => Some(HeaderValue::from_str(t).map_err(|_| PushError::Config("topic"))?),
            Some(_) => return Err(PushError::Config("UnifiedPush topic must be 1-32 URL-safe base64 characters")),
        };
        // HTTP/1.1 only: every request is a fresh, single-use connection.
        let tls = TlsConnector::from(client_config(cfg.roots, &[b"http/1.1"])?);
        Ok(UnifiedPushTransport {
            tls,
            ttl: HeaderValue::from(cfg.ttl.as_secs()),
            topic,
            connect_timeout: cfg.connect_timeout,
            request_timeout: cfg.request_timeout,
            clock,
            allow: None,
        })
    }

    /// Additionally permits destinations for which `allow` returns true (tests dial a loopback server). The SSRF
    /// guard stays in force for every other address.
    #[cfg(feature = "test-hooks")]
    pub fn allow_addresses(mut self, allow: fn(IpAddr) -> bool) -> UnifiedPushTransport {
        self.allow = Some(allow);
        self
    }

    /// Resolves `host` and returns the addresses only if every one of them may be dialled.
    async fn vet(&self, host: &str, port: u16) -> Result<Vec<SocketAddr>, GuardError> {
        let Some(allow) = self.allow else { return resolve_public(host, port).await };
        let addrs: Vec<SocketAddr> = match host.parse::<IpAddr>() {
            Ok(ip) => vec![SocketAddr::new(ip, port)],
            Err(_) => tokio::net::lookup_host((host, port))
                .await
                .map_err(|_| GuardError::Unresolvable(host.to_owned()))?
                .collect(),
        };
        if addrs.is_empty() {
            return Err(GuardError::Unresolvable(host.to_owned()));
        }
        if addrs.iter().any(|a| !(aether_core::netguard::is_public(a.ip()) || allow(a.ip()))) {
            return Err(GuardError::Blocked);
        }
        Ok(addrs)
    }

    async fn dial(&self, target: &Target) -> Result<TcpStream, DialError> {
        let addrs = self.vet(&target.host, target.port).await.map_err(DialError::Guard)?;
        tcp_connect(&addrs).await.map_err(|_| DialError::Io)
    }

    /// TLS, one `POST`, and the response head. The connection is dropped afterwards.
    async fn exchange(&self, target: &Target, tcp: TcpStream) -> Result<(StatusCode, HeaderMap), ()> {
        let tls = tls_handshake(&self.tls, &target.host, tcp)
            .await
            .map_err(|e| debug!(error = %e, "UnifiedPush TLS handshake failed"))?;
        let (mut sender, conn) = hyper::client::conn::http1::Builder::new()
            .max_buf_size(16 << 10)
            .handshake::<_, Full<Bytes>>(TokioIo::new(tls))
            .await
            .map_err(|e| debug!(error = %e, "UnifiedPush HTTP handshake failed"))?;
        let mut req = Request::post(target.path.clone())
            .header(HOST, target.host_header.clone())
            .header(TTL.clone(), self.ttl.clone())
            .header(URGENCY.clone(), HeaderValue::from_static("high"))
            .header(CONTENT_LENGTH, HeaderValue::from(WAKE_BODY.len()))
            .header(USER_AGENT, HeaderValue::from_static("aether-push"))
            .body(Full::new(Bytes::from_static(WAKE_BODY)))
            .map_err(|_| ())?;
        if let Some(topic) = &self.topic {
            req.headers_mut().insert(TOPIC.clone(), topic.clone());
        }
        let mut conn = std::pin::pin!(conn);
        let resp = tokio::select! {
            r = sender.send_request(req) => r.map_err(|e| debug!(error = %e, "UnifiedPush request failed"))?,
            _ = &mut conn => {
                debug!("UnifiedPush server closed the connection before answering");
                return Err(());
            }
        };
        let (parts, _body) = resp.into_parts();
        Ok((parts.status, parts.headers))
    }

    async fn post(&self, url: &str) -> Outcome {
        let Some(target) = parse_target(url) else {
            debug!("UnifiedPush endpoint is not a usable https URL");
            return Outcome::Failed;
        };
        let tcp = match tokio::time::timeout(self.connect_timeout, self.dial(&target)).await {
            Ok(Ok(tcp)) => tcp,
            Ok(Err(DialError::Guard(GuardError::Blocked))) => {
                warn!("UnifiedPush endpoint refused: it does not resolve to public addresses only");
                return Outcome::Failed;
            }
            Ok(Err(DialError::Guard(GuardError::Unresolvable(_)))) => {
                debug!("UnifiedPush endpoint host did not resolve");
                return Outcome::Retry { after: None };
            }
            Ok(Err(DialError::Io)) => {
                debug!("UnifiedPush endpoint unreachable");
                return Outcome::Retry { after: None };
            }
            Err(_) => {
                debug!("UnifiedPush connect timed out");
                return Outcome::Retry { after: None };
            }
        };
        match tokio::time::timeout(self.request_timeout, self.exchange(&target, tcp)).await {
            Ok(Ok((status, headers))) => classify(status, &headers, self.clock.now_ms()),
            Ok(Err(())) => Outcome::Retry { after: None },
            Err(_) => {
                debug!("UnifiedPush request timed out");
                Outcome::Retry { after: None }
            }
        }
    }
}

impl PushTransport for UnifiedPushTransport {
    fn send<'a>(&'a self, endpoint: &'a PushEndpoint) -> BoxFuture<'a, Outcome> {
        Box::pin(async move {
            if endpoint.kind != PushKind::UnifiedPush {
                return Outcome::Failed;
            }
            self.post(&endpoint.address).await
        })
    }
}

#[cfg(test)]
mod tests {
    use super::*;

    #[test]
    fn targets() {
        let t = parse_target("https://ntfy.example/upAbC?up=1");
        assert!(t.is_some());
        if let Some(t) = t {
            assert_eq!(t.host, "ntfy.example");
            assert_eq!(t.port, 443);
            assert_eq!(t.host_header, "ntfy.example");
            assert_eq!(t.path, "/upAbC?up=1");
        }
        let v6 = parse_target("https://[2001:db8::1]:8443/x");
        assert_eq!(v6.as_ref().map(|t| (t.host.as_str(), t.port)), Some(("2001:db8::1", 8443)));
        assert_eq!(v6.map(|t| t.host_header), Some(HeaderValue::from_static("[2001:db8::1]:8443")));
        assert_eq!(parse_target("https://up.example").map(|t| t.path), Some(Uri::from_static("/")));
        for bad in ["http://up.example/x", "https://user@up.example/x", "up.example/x", "https:///x", "not a url"] {
            assert!(parse_target(bad).is_none(), "{bad}");
        }
    }

    #[test]
    fn status_mapping() {
        let none = HeaderMap::new();
        assert_eq!(classify(StatusCode::CREATED, &none, 0), Outcome::Delivered);
        assert_eq!(classify(StatusCode::OK, &none, 0), Outcome::Delivered);
        assert_eq!(classify(StatusCode::ACCEPTED, &none, 0), Outcome::Delivered);
        assert_eq!(classify(StatusCode::NOT_FOUND, &none, 0), Outcome::EndpointGone);
        assert_eq!(classify(StatusCode::GONE, &none, 0), Outcome::EndpointGone);
        let mut ra = HeaderMap::new();
        ra.insert(http::header::RETRY_AFTER, HeaderValue::from_static("12"));
        assert_eq!(
            classify(StatusCode::TOO_MANY_REQUESTS, &ra, 0),
            Outcome::Retry { after: Some(Duration::from_secs(12)) }
        );
        assert_eq!(classify(StatusCode::SERVICE_UNAVAILABLE, &none, 0), Outcome::Retry { after: None });
        assert_eq!(classify(StatusCode::FOUND, &none, 0), Outcome::Failed);
        assert_eq!(classify(StatusCode::PAYLOAD_TOO_LARGE, &none, 0), Outcome::Failed);
        assert_eq!(classify(StatusCode::UNAUTHORIZED, &none, 0), Outcome::Failed);
    }

    #[test]
    fn topics_and_body() {
        assert!(valid_topic("aether-wake"));
        assert!(!valid_topic(""));
        assert!(!valid_topic(&"a".repeat(33)));
        assert!(!valid_topic("has space"));
        // Shorter than the Web Push (RFC 8291) overhead the connector checks before trying to decrypt.
        assert!(!WAKE_BODY.is_empty() && WAKE_BODY.len() < 103);
    }
}
