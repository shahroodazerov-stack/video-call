//! HTTP plumbing shared by every service: boxed body types, the JSON error envelope (`{"code","message"}`),
//! bounded body readers and response builders that match the Go gateway's headers.

use bytes::{Bytes, BytesMut};
use http::header::{CACHE_CONTROL, CONTENT_LENGTH, CONTENT_TYPE, HeaderValue};
use http::{HeaderMap, StatusCode};
use http_body_util::combinators::UnsyncBoxBody;
use http_body_util::{BodyExt, Empty, Full};
use serde::Serialize;
use serde::de::DeserializeOwned;
use std::borrow::Cow;

/// Boxed error used by streaming bodies.
pub type BoxError = Box<dyn std::error::Error + Send + Sync>;
/// Request and response body type used throughout the gateway.
pub type Body = UnsyncBoxBody<Bytes, BoxError>;
/// An HTTP request with a boxed body.
pub type Request = http::Request<Body>;
/// An HTTP response with a boxed body.
pub type Response = http::Response<Body>;

/// Bound on JSON request bodies (Go `httpx.MaxJSONBody`).
pub const MAX_JSON_BODY: usize = 64 << 10;
/// Content type of protobuf bodies.
pub const PROTOBUF_CONTENT_TYPE: &str = "application/x-protobuf";
const JSON_CONTENT_TYPE: &str = "application/json";
const NO_STORE: &str = "no-store";

/// A body holding `bytes`.
pub fn full(bytes: impl Into<Bytes>) -> Body {
    Full::new(bytes.into()).map_err(|never| match never {}).boxed_unsync()
}

/// An empty body.
pub fn empty() -> Body {
    Empty::new().map_err(|never| match never {}).boxed_unsync()
}

/// Boxes any compatible body.
pub fn boxed<B>(body: B) -> Body
where
    B: http_body::Body<Data = Bytes> + Send + 'static,
    B::Error: Into<BoxError>,
{
    body.map_err(Into::into).boxed_unsync()
}

/// A response with `status` and an empty body.
pub fn status(status: StatusCode) -> Response {
    let mut r = Response::new(empty());
    *r.status_mut() = status;
    r
}

/// A JSON response like Go's `httpx.WriteJSON`: `application/json`, `Cache-Control: no-store`, body followed by
/// a newline (json.Encoder).
pub fn json<T: Serialize + ?Sized>(status: StatusCode, v: &T) -> Response {
    match serde_json::to_vec(v) {
        Ok(b) => {
            let b = go_escape(b);
            let mut r = Response::new(full(b));
            *r.status_mut() = status;
            let h = r.headers_mut();
            h.insert(CONTENT_TYPE, HeaderValue::from_static(JSON_CONTENT_TYPE));
            h.insert(CACHE_CONTROL, HeaderValue::from_static(NO_STORE));
            r
        }
        Err(_) => ApiError::internal().into_response(),
    }
}

/// Applies `encoding/json`'s HTML escaping (`<` `>` `&` U+2028 U+2029 as `\u` escapes) and the encoder's newline.
/// Those bytes can only occur inside JSON strings, so a byte-level pass is exact. The common case (none present)
/// reuses the buffer.
fn go_escape(mut b: Vec<u8>) -> Vec<u8> {
    let needs = b.iter().enumerate().any(|(i, &c)| {
        matches!(c, b'<' | b'>' | b'&')
            || (c == 0xE2 && b.get(i + 1) == Some(&0x80) && matches!(b.get(i + 2), Some(0xA8 | 0xA9)))
    });
    if !needs {
        b.push(b'\n');
        return b;
    }
    let mut out = Vec::with_capacity(b.len() + 16);
    let mut i = 0;
    while i < b.len() {
        match b[i] {
            b'<' => out.extend_from_slice(b"\\u003c"),
            b'>' => out.extend_from_slice(b"\\u003e"),
            b'&' => out.extend_from_slice(b"\\u0026"),
            0xE2 if b.get(i + 1) == Some(&0x80) && matches!(b.get(i + 2), Some(0xA8 | 0xA9)) => {
                out.extend_from_slice(if b[i + 2] == 0xA8 { b"\\u2028" } else { b"\\u2029" });
                i += 2;
            }
            c => out.push(c),
        }
        i += 1;
    }
    out.push(b'\n');
    out
}

/// A protobuf response like Go's `httpx.WriteProto`.
pub fn protobuf(status: StatusCode, bytes: Vec<u8>) -> Response {
    let mut r = Response::new(full(bytes));
    *r.status_mut() = status;
    let h = r.headers_mut();
    h.insert(CONTENT_TYPE, HeaderValue::from_static(PROTOBUF_CONTENT_TYPE));
    h.insert(CACHE_CONTROL, HeaderValue::from_static(NO_STORE));
    r
}

/// A `text/plain; charset=utf-8` response (Go `http.Error`).
pub fn text(status: StatusCode, msg: &str) -> Response {
    let mut body = String::with_capacity(msg.len() + 1);
    body.push_str(msg);
    body.push('\n');
    let mut r = Response::new(full(body));
    *r.status_mut() = status;
    let h = r.headers_mut();
    h.insert(CONTENT_TYPE, HeaderValue::from_static("text/plain; charset=utf-8"));
    h.insert("x-content-type-options", HeaderValue::from_static("nosniff"));
    r
}

/// The JSON error body every API failure carries.
#[derive(Debug, Clone, PartialEq, Eq, Serialize, serde::Deserialize)]
pub struct ErrorBody {
    pub code: Cow<'static, str>,
    pub message: Cow<'static, str>,
}

/// An API failure: an HTTP status plus the `{"code","message"}` body.
#[derive(Debug, Clone, PartialEq, Eq)]
pub struct ApiError {
    pub status: StatusCode,
    pub code: Cow<'static, str>,
    pub message: Cow<'static, str>,
    /// Extra response headers (e.g. `WWW-Authenticate`, `Retry-After`).
    pub headers: Vec<(&'static str, HeaderValue)>,
}

impl ApiError {
    /// An error with a static code and message.
    pub fn new(status: StatusCode, code: &'static str, message: impl Into<Cow<'static, str>>) -> ApiError {
        ApiError { status, code: Cow::Borrowed(code), message: message.into(), headers: Vec::new() }
    }

    /// Adds a response header.
    #[must_use]
    pub fn with_header(mut self, name: &'static str, value: HeaderValue) -> ApiError {
        self.headers.push((name, value));
        self
    }

    /// 400 with code `invalid`.
    pub fn invalid(message: impl Into<Cow<'static, str>>) -> ApiError {
        ApiError::new(StatusCode::BAD_REQUEST, "invalid", message)
    }

    /// 404 `not_found`.
    pub fn not_found() -> ApiError {
        ApiError::new(StatusCode::NOT_FOUND, "not_found", "not found")
    }

    /// 401 for a missing or bad bearer token, with the `WWW-Authenticate` challenge.
    pub fn unauthorized_token() -> ApiError {
        ApiError::new(StatusCode::UNAUTHORIZED, "unauthorized", "missing or invalid access token")
            .with_header("www-authenticate", HeaderValue::from_static("Bearer realm=\"aether\""))
    }

    /// 503 `storage_full` with `Retry-After: 60`: the server is short of disk space; the request may succeed later.
    pub fn storage_full() -> ApiError {
        ApiError::new(StatusCode::SERVICE_UNAVAILABLE, "storage_full", "server storage is full, retry later")
            .with_header("retry-after", HeaderValue::from_static("60"))
    }

    /// 500 `internal`.
    pub fn internal() -> ApiError {
        ApiError::new(StatusCode::INTERNAL_SERVER_ERROR, "internal", "internal error")
    }

    /// Renders the error as a JSON response.
    pub fn into_response(self) -> Response {
        let mut r = json(self.status, &ErrorBody { code: self.code, message: self.message });
        for (name, value) in self.headers {
            r.headers_mut().insert(name, value);
        }
        r
    }
}

impl std::fmt::Display for ApiError {
    fn fmt(&self, f: &mut std::fmt::Formatter<'_>) -> std::fmt::Result {
        write!(f, "{} {}: {}", self.status.as_u16(), self.code, self.message)
    }
}

impl std::error::Error for ApiError {}

impl From<ApiError> for Response {
    fn from(e: ApiError) -> Response {
        e.into_response()
    }
}

/// Failure to read a bounded request body.
#[derive(Debug, thiserror::Error)]
pub enum BodyError {
    /// The body exceeded the limit (Go `http.MaxBytesError`).
    #[error("http: request body too large")]
    TooLarge,
    /// The client aborted or the connection failed.
    #[error("read body: {0}")]
    Io(BoxError),
}

/// How long a request body may go without delivering anything; longer than a phone's worst radio blackout.
pub const BODY_IDLE: std::time::Duration = std::time::Duration::from_secs(60);

/// The next frame of a request body. A body silent for [`BODY_IDLE`] is an error, so a stalled upload cannot keep
/// its task, buffers and temporary file for ever; a slow one that keeps moving is never cut off.
pub async fn next_frame(body: &mut Body) -> Option<Result<http_body::Frame<Bytes>, BoxError>> {
    tokio::time::timeout(BODY_IDLE, body.frame()).await.unwrap_or_else(|_| Some(Err("request body stalled".into())))
}

/// Reads at most `limit` bytes of `body`; [`BodyError::TooLarge`] when it is longer. A declared `Content-Length`
/// above the limit is refused before reading.
pub async fn read_body(headers: &HeaderMap, body: Body, limit: usize) -> Result<Bytes, BodyError> {
    let declared = headers.get(CONTENT_LENGTH).and_then(|v| v.to_str().ok()).and_then(|v| v.parse::<u64>().ok());
    if declared.is_some_and(|n| n > limit as u64) {
        return Err(BodyError::TooLarge);
    }
    let mut buf = BytesMut::with_capacity(declared.map_or(0, |n| n as usize).min(limit));
    let mut body = body;
    while let Some(frame) = next_frame(&mut body).await {
        let frame = frame.map_err(BodyError::Io)?;
        if let Ok(data) = frame.into_data() {
            if buf.len() + data.len() > limit {
                return Err(BodyError::TooLarge);
            }
            buf.extend_from_slice(&data);
        }
    }
    Ok(buf.freeze())
}

/// Strictly decodes a bounded JSON request body like Go's `httpx.DecodeJSON` (unknown fields are rejected by
/// `#[serde(deny_unknown_fields)]` on the target type; trailing data is rejected by serde_json).
pub async fn read_json<T: DeserializeOwned>(req: Request) -> Result<T, ApiError> {
    let (parts, body) = req.into_parts();
    let bytes = read_body(&parts.headers, body, MAX_JSON_BODY).await.map_err(|e| ApiError::invalid(e.to_string()))?;
    parse_json(&bytes)
}

/// Decodes JSON bytes, mapping failures to a 400 `invalid` error.
pub fn parse_json<T: DeserializeOwned>(bytes: &[u8]) -> Result<T, ApiError> {
    serde_json::from_slice(bytes).map_err(|e| ApiError::invalid(format!("invalid JSON body: {e}")))
}

/// The request's access token exactly as Go's `httpx.BearerToken` finds it: an `Authorization` value longer than
/// seven bytes whose first seven are `bearer ` (any case) yields the whitespace-trimmed rest (possibly empty, and
/// then the query is *not* consulted); otherwise the first `access_token` query parameter, percent-decoded
/// (WebSocket clients cannot set headers).
pub fn bearer_token<'a>(headers: &'a HeaderMap, uri: &'a http::Uri) -> Cow<'a, str> {
    if let Some(v) = headers.get(http::header::AUTHORIZATION).map(HeaderValue::as_bytes)
        && v.len() > 7
        && v[..7].eq_ignore_ascii_case(b"bearer ")
    {
        let rest = String::from_utf8_lossy(&v[7..]);
        return match rest {
            Cow::Borrowed(s) => Cow::Borrowed(s.trim()),
            Cow::Owned(s) => Cow::Owned(s.trim().to_owned()),
        };
    }
    query_param(uri, "access_token").unwrap_or(Cow::Borrowed(""))
}

/// The first value of query parameter `name`, percent- and `+`-decoded (Go `url.Values.Get`).
pub fn query_param<'a>(uri: &'a http::Uri, name: &str) -> Option<Cow<'a, str>> {
    let q = uri.query()?;
    for pair in q.split('&') {
        let (k, v) = pair.split_once('=').unwrap_or((pair, ""));
        if form_decode(k).as_deref() == Some(name) {
            return form_decode(v);
        }
    }
    None
}

fn form_decode(s: &str) -> Option<Cow<'_, str>> {
    if !s.bytes().any(|b| b == b'%' || b == b'+') {
        return Some(Cow::Borrowed(s));
    }
    let b = s.as_bytes();
    let mut out = Vec::with_capacity(b.len());
    let mut i = 0;
    while i < b.len() {
        match b[i] {
            b'+' => out.push(b' '),
            b'%' => {
                let hex = |c: u8| (c as char).to_digit(16);
                let hi = b.get(i + 1).copied().and_then(hex)?;
                let lo = b.get(i + 2).copied().and_then(hex)?;
                out.push((hi * 16 + lo) as u8);
                i += 2;
            }
            c => out.push(c),
        }
        i += 1;
    }
    String::from_utf8(out).ok().map(Cow::Owned)
}

/// The client address recorded by the server on every request (for rate limiting and logs).
#[derive(Debug, Clone, Copy, PartialEq, Eq)]
pub struct RemoteAddr(pub std::net::SocketAddr);

/// Set only by the opt-in TCP listener after a measured slow TLS negotiation.
/// A client header cannot request this additional idle budget.
#[derive(Clone, Copy)]
pub struct DelayedRelayHandshake;

/// Local transport handle for a connection explicitly dedicated to a replaceable relay.
/// The id is assigned by the transport and is never taken from a header.
#[derive(Clone)]
pub struct DedicatedRelay {
    pub contact_probes: bool,
    pub id: usize,
    pub retire: std::sync::Arc<dyn Fn() + Send + Sync>,
}

/// The unit per-network limits count: the IPv4 address (also when IPv4-mapped) or the IPv6 /64 (one subscriber's
/// prefix). `None` for loopback, which a co-located proxy or load test shares and limits therefore exempt.
pub fn network_key(ip: std::net::IpAddr) -> Option<[u8; 9]> {
    let ip = match ip {
        std::net::IpAddr::V6(v6) => v6.to_ipv4_mapped().map_or(std::net::IpAddr::V6(v6), std::net::IpAddr::V4),
        v4 => v4,
    };
    if ip.is_loopback() {
        return None;
    }
    let mut k = [0u8; 9];
    match ip {
        std::net::IpAddr::V4(v4) => {
            k[0] = 4;
            k[1..5].copy_from_slice(&v4.octets());
        }
        std::net::IpAddr::V6(v6) => {
            k[0] = 6;
            k[1..].copy_from_slice(&v6.octets()[..8]);
        }
    }
    Some(k)
}

#[cfg(test)]
mod tests {
    use super::*;

    #[tokio::test]
    async fn read_body_enforces_limit() {
        let headers = HeaderMap::new();
        assert!(matches!(read_body(&headers, full(vec![0u8; 10]), 9).await, Err(BodyError::TooLarge)));
        assert_eq!(read_body(&headers, full(vec![1u8; 9]), 9).await.map(|b| b.len()).unwrap_or(0), 9);
        let mut declared = HeaderMap::new();
        declared.insert(CONTENT_LENGTH, HeaderValue::from_static("100"));
        assert!(matches!(read_body(&declared, empty(), 9).await, Err(BodyError::TooLarge)));
    }

    #[tokio::test(start_paused = true)]
    async fn progress_resets_the_body_idle_timer() {
        struct Slow {
            wait: std::pin::Pin<Box<tokio::time::Sleep>>,
            remaining: usize,
        }
        impl http_body::Body for Slow {
            type Data = Bytes;
            type Error = BoxError;
            fn poll_frame(
                mut self: std::pin::Pin<&mut Self>,
                cx: &mut std::task::Context<'_>,
            ) -> std::task::Poll<Option<Result<http_body::Frame<Bytes>, BoxError>>> {
                if self.remaining == 0 {
                    return std::task::Poll::Ready(None);
                }
                std::task::ready!(self.wait.as_mut().poll(cx));
                self.remaining -= 1;
                self.wait.as_mut().reset(tokio::time::Instant::now() + BODY_IDLE / 2);
                std::task::Poll::Ready(Some(Ok(http_body::Frame::data(Bytes::from_static(b"x")))))
            }
        }
        let body = Slow { wait: Box::pin(tokio::time::sleep(BODY_IDLE / 2)), remaining: 4 };
        let result = read_body(&HeaderMap::new(), boxed(body), 4).await;
        assert!(matches!(result, Ok(bytes) if bytes.as_ref() == b"xxxx"));
    }

    #[tokio::test(start_paused = true)]
    async fn a_stalled_body_is_an_error() {
        struct Never;
        impl http_body::Body for Never {
            type Data = Bytes;
            type Error = BoxError;
            fn poll_frame(
                self: std::pin::Pin<&mut Self>,
                _: &mut std::task::Context<'_>,
            ) -> std::task::Poll<Option<Result<http_body::Frame<Bytes>, BoxError>>> {
                std::task::Poll::Pending
            }
        }
        assert!(matches!(read_body(&HeaderMap::new(), boxed(Never), 9).await, Err(BodyError::Io(_))));
    }

    #[test]
    fn bearer_parsing() {
        let plain: http::Uri = "/v1/devices".parse().unwrap();
        let query: http::Uri = "/v1/relay/ws?x=1&access_token=a%2Bb+c".parse().unwrap();
        let mut h = HeaderMap::new();
        assert_eq!(bearer_token(&h, &plain), "");
        assert_eq!(bearer_token(&h, &query), "a+b c");
        h.insert(http::header::AUTHORIZATION, HeaderValue::from_static("bearer   abc  "));
        assert_eq!(bearer_token(&h, &query), "abc");
        // "Bearer " plus spaces is an empty token and does not fall back to the query (Go).
        h.insert(http::header::AUTHORIZATION, HeaderValue::from_static("Bearer    "));
        assert_eq!(bearer_token(&h, &query), "");
        h.insert(http::header::AUTHORIZATION, HeaderValue::from_static("Bearer "));
        assert_eq!(bearer_token(&h, &query), "a+b c");
        h.insert(http::header::AUTHORIZATION, HeaderValue::from_static("Basic abc"));
        assert_eq!(bearer_token(&h, &plain), "");
    }

    #[test]
    fn json_escapes_like_go() {
        assert_eq!(
            go_escape(br#"{"m":"<&>\u2028"}"#.to_vec()),
            br#"{"m":"\u003c\u0026\u003e\u2028"}"#.iter().copied().chain(*b"\n").collect::<Vec<u8>>()
        );
        let s = serde_json::to_vec(&serde_json::json!({"m": "a\u{2029}b"})).unwrap();
        assert_eq!(go_escape(s), b"{\"m\":\"a\\u2029b\"}\n".to_vec());
    }

    #[test]
    fn error_envelope() {
        let r = ApiError::unauthorized_token().into_response();
        assert_eq!(r.status(), StatusCode::UNAUTHORIZED);
        assert_eq!(r.headers()["www-authenticate"], "Bearer realm=\"aether\"");
        assert_eq!(r.headers()[CACHE_CONTROL], "no-store");
    }
}
