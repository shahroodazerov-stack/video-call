//! The transport abstraction the [`crate::Pusher`] drives, and helpers shared by the HTTP transports.

use crate::endpoint::PushEndpoint;
use http::HeaderMap;
use http::header::RETRY_AFTER;
use std::future::Future;
use std::pin::Pin;
use std::time::{Duration, UNIX_EPOCH};

/// A boxed, sendable future (transports are used as trait objects).
pub type BoxFuture<'a, T> = Pin<Box<dyn Future<Output = T> + Send + 'a>>;

/// Longest `Retry-After` a transport reports; anything larger is clamped (the [`crate::Pusher`] clamps further).
const RETRY_AFTER_CEILING: Duration = Duration::from_secs(24 * 3600);

/// What happened to one wake-up.
#[derive(Debug, Clone, Copy, PartialEq, Eq)]
pub enum Outcome {
    /// The push service accepted the message.
    Delivered,
    /// The address will never work again (FCM `UNREGISTERED`/invalid token, UnifiedPush 404/410): the stored endpoint
    /// should be cleared.
    EndpointGone,
    /// A transient failure (network, timeout, 429, 5xx). `after` is the server's `Retry-After`, when it sent one.
    Retry {
        /// Server-requested delay before the next attempt.
        after: Option<Duration>,
    },
    /// A permanent failure of this attempt that says nothing about the endpoint (misconfiguration, refused
    /// destination, malformed request). Not retried.
    Failed,
}

/// Sends one content-free wake-up to one endpoint.
///
/// Implementations must bound their own time (connect, TLS, response), never log the address, and map every error
/// to an [`Outcome`]; they must not panic.
pub trait PushTransport: Send + Sync + 'static {
    /// Delivers one wake-up to `endpoint`.
    fn send<'a>(&'a self, endpoint: &'a PushEndpoint) -> BoxFuture<'a, Outcome>;
}

/// Parses `Retry-After` (delta-seconds or an HTTP-date, RFC 9110 §10.2.3) relative to `now_ms`.
pub(crate) fn retry_after(headers: &HeaderMap, now_ms: i64) -> Option<Duration> {
    let v = headers.get(RETRY_AFTER)?.to_str().ok()?.trim();
    if let Ok(secs) = v.parse::<u64>() {
        return Some(Duration::from_secs(secs).min(RETRY_AFTER_CEILING));
    }
    let at = httpdate::parse_http_date(v).ok()?;
    let at_ms = i64::try_from(at.duration_since(UNIX_EPOCH).ok()?.as_millis()).ok()?;
    let delta = u64::try_from(at_ms.saturating_sub(now_ms).max(0)).unwrap_or(0);
    Some(Duration::from_millis(delta).min(RETRY_AFTER_CEILING))
}

#[cfg(test)]
mod tests {
    use super::*;
    use http::HeaderValue;

    fn h(v: &str) -> HeaderMap {
        let mut m = HeaderMap::new();
        if let Ok(v) = HeaderValue::from_str(v) {
            m.insert(RETRY_AFTER, v);
        }
        m
    }

    #[test]
    fn retry_after_seconds_and_dates() {
        let now = 1_766_000_000_000;
        assert_eq!(retry_after(&h("7"), now), Some(Duration::from_secs(7)));
        assert_eq!(retry_after(&h(" 0 "), now), Some(Duration::ZERO));
        assert_eq!(retry_after(&h("99999999"), now), Some(RETRY_AFTER_CEILING));
        let date = httpdate::fmt_http_date(UNIX_EPOCH + Duration::from_millis(now as u64 + 30_000));
        assert_eq!(retry_after(&h(&date), now), Some(Duration::from_secs(30)));
        let past = httpdate::fmt_http_date(UNIX_EPOCH + Duration::from_millis(now as u64 - 30_000));
        assert_eq!(retry_after(&h(&past), now), Some(Duration::ZERO));
        assert_eq!(retry_after(&h("soon"), now), None);
        assert_eq!(retry_after(&h("-5"), now), None);
        assert_eq!(retry_after(&HeaderMap::new(), now), None);
    }
}
