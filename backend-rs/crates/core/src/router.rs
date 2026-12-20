//! A method + path router with the matching rules of Go 1.22's `http.ServeMux`, which the Go gateway uses:
//!
//! * patterns are `"METHOD /literal/{param}/{rest...}"`; a `GET` pattern also answers `HEAD`;
//! * when several patterns match, the most specific wins (a literal segment beats a wildcard at the first
//!   position where they differ);
//! * a path matched only under other methods answers `405 Method Not Allowed` with an `Allow` header;
//! * anything else answers `404 page not found`;
//! * paths with `.` or `..` segments are refused with 400 `invalid_path` (Go `httpx.RejectDotSegments`).
//!
//! Matching walks a flat table of pre-split patterns; with the gateway's ~60 routes this is faster than a tree
//! and allocates nothing but the captured parameters.

use crate::http::{ApiError, Request, Response, text};
use http::header::{ALLOW, HeaderValue};
use http::{Method, StatusCode};
use std::future::Future;
use std::pin::Pin;
use std::sync::Arc;

/// A boxed, sendable response future.
pub type BoxFuture = Pin<Box<dyn Future<Output = Response> + Send + 'static>>;

/// A route handler.
pub type Handler = Arc<dyn Fn(Request, Params) -> BoxFuture + Send + Sync>;

/// Path parameters captured by `{name}` and `{name...}` wildcards (percent-decoded).
#[derive(Debug, Default, Clone, PartialEq, Eq)]
pub struct Params(Vec<(&'static str, String)>);

impl Params {
    /// The value of wildcard `name`, or "" when the pattern has no such wildcard.
    pub fn get(&self, name: &str) -> &str {
        self.0.iter().find(|(k, _)| *k == name).map_or("", |(_, v)| v.as_str())
    }
}

#[derive(Debug, Clone, PartialEq, Eq)]
enum Seg {
    Lit(&'static str),
    Param(&'static str),
    Rest(&'static str),
}

struct Route {
    method: Method,
    segs: Vec<Seg>,
    handler: Handler,
}

/// The routing table.
#[derive(Default)]
pub struct Router {
    routes: Vec<Route>,
}

impl Router {
    /// An empty router.
    pub fn new() -> Router {
        Router::default()
    }

    /// Registers `pattern` (`"METHOD /path"`). Panics on a malformed or duplicate pattern: routes are static, so
    /// this is a programming error caught by the first test that builds the router.
    pub fn route<F, Fut>(&mut self, pattern: &'static str, f: F) -> &mut Router
    where
        F: Fn(Request, Params) -> Fut + Send + Sync + 'static,
        Fut: Future<Output = Response> + Send + 'static,
    {
        let handler: Handler = Arc::new(move |req, params| Box::pin(f(req, params)));
        self.route_handler(pattern, handler)
    }

    /// Registers an already boxed handler.
    pub fn route_handler(&mut self, pattern: &'static str, handler: Handler) -> &mut Router {
        let (method, path) = pattern.split_once(' ').unwrap_or_else(|| panic!("pattern {pattern:?} lacks a method"));
        let method = Method::from_bytes(method.as_bytes()).unwrap_or_else(|_| panic!("bad method in {pattern:?}"));
        assert!(path.starts_with('/'), "pattern {pattern:?} must start with /");
        let raw: Vec<&'static str> = path[1..].split('/').collect();
        let mut segs = Vec::with_capacity(raw.len());
        for (i, s) in raw.iter().enumerate() {
            if let Some(name) = s.strip_prefix('{').and_then(|s| s.strip_suffix('}')) {
                if let Some(rest) = name.strip_suffix("...") {
                    assert!(i == raw.len() - 1, "{{{rest}...}} must be last in {pattern:?}");
                    segs.push(Seg::Rest(rest));
                } else {
                    segs.push(Seg::Param(name));
                }
            } else {
                segs.push(Seg::Lit(s));
            }
        }
        assert!(!self.routes.iter().any(|r| r.method == method && r.segs == segs), "duplicate route {pattern:?}");
        self.routes.push(Route { method, segs, handler });
        self
    }

    /// Dispatches a request.
    pub async fn dispatch(&self, req: Request) -> Response {
        let path = req.uri().path().to_owned();
        // Go checks the decoded path, so `%2E%2E` and `%2F..%2F` are dot segments too.
        let decoded = percent_decode(&path);
        let decoded = decoded.as_deref().unwrap_or(&path);
        if decoded.split('/').any(|s| s == "." || s == "..") {
            return ApiError::new(StatusCode::BAD_REQUEST, "invalid_path", "path must not contain dot segments")
                .into_response();
        }
        let segments: Vec<&str> = path.strip_prefix('/').unwrap_or(&path).split('/').collect();
        let method = req.method().clone();
        let mut best: Option<(&Route, Params)> = None;
        let mut allowed: Vec<&Method> = Vec::new();
        for route in &self.routes {
            let Some(params) = match_segments(&route.segs, &segments) else { continue };
            let answers = route.method == method || (method == Method::HEAD && route.method == Method::GET);
            if !answers {
                allowed.push(&route.method);
                continue;
            }
            best = match best {
                Some((b, bp)) if !more_specific(&route.segs, &b.segs) => Some((b, bp)),
                _ => Some((route, params)),
            };
        }
        if let Some((route, params)) = best {
            return (route.handler)(req, params).await;
        }
        if allowed.is_empty() {
            return text(StatusCode::NOT_FOUND, "404 page not found");
        }
        let mut names: Vec<&str> = allowed.iter().map(|m| m.as_str()).collect();
        if names.contains(&"GET") {
            names.push("HEAD");
        }
        names.sort_unstable();
        names.dedup();
        let mut r = text(StatusCode::METHOD_NOT_ALLOWED, "Method Not Allowed");
        if let Ok(v) = HeaderValue::from_str(&names.join(", ")) {
            r.headers_mut().insert(ALLOW, v);
        }
        r
    }
}

fn match_segments(segs: &[Seg], path: &[&str]) -> Option<Params> {
    let mut params = Params::default();
    for (i, seg) in segs.iter().enumerate() {
        match seg {
            Seg::Rest(name) => {
                // `{name...}` matches the remainder, which must be non-empty for our routes.
                let rest = path.get(i..)?.join("/");
                if rest.is_empty() {
                    return None;
                }
                params.0.push((name, percent_decode(&rest)?));
                return Some(params);
            }
            Seg::Lit(lit) => {
                if path.get(i)? != lit {
                    return None;
                }
            }
            Seg::Param(name) => {
                let v = path.get(i)?;
                if v.is_empty() {
                    return None;
                }
                params.0.push((name, percent_decode(v)?));
            }
        }
    }
    (path.len() == segs.len()).then_some(params)
}

/// Whether `a` is strictly more specific than `b` (literal beats wildcard at the first difference).
fn more_specific(a: &[Seg], b: &[Seg]) -> bool {
    for (x, y) in a.iter().zip(b) {
        match (x, y) {
            (Seg::Lit(_), Seg::Param(_) | Seg::Rest(_)) => return true,
            (Seg::Param(_) | Seg::Rest(_), Seg::Lit(_)) => return false,
            (Seg::Param(_), Seg::Rest(_)) => return true,
            (Seg::Rest(_), Seg::Param(_)) => return false,
            _ => {}
        }
    }
    a.len() > b.len()
}

fn percent_decode(s: &str) -> Option<String> {
    if !s.contains('%') {
        return Some(s.to_owned());
    }
    let b = s.as_bytes();
    let mut out = Vec::with_capacity(b.len());
    let mut i = 0;
    while i < b.len() {
        if b[i] == b'%' {
            let hex = std::str::from_utf8(b.get(i + 1..i + 3)?).ok()?;
            out.push(u8::from_str_radix(hex, 16).ok()?);
            i += 3;
        } else {
            out.push(b[i]);
            i += 1;
        }
    }
    String::from_utf8(out).ok()
}

#[cfg(test)]
mod tests {
    use super::*;
    use crate::http::{empty, full};

    fn router() -> Router {
        let mut r = Router::new();
        r.route("POST /v1/devices/link", |_, _| async { text(StatusCode::OK, "link") });
        r.route("DELETE /v1/devices/{device}", |_, p| async move { text(StatusCode::OK, p.get("device")) });
        r.route("GET /v1/backup/objects/{name...}", |_, p| async move { text(StatusCode::OK, p.get("name")) });
        r.route("GET /v1/media/{id}", |_, p| async move { text(StatusCode::OK, p.get("id")) });
        r.route("GET /v1/media/special", |_, _| async { text(StatusCode::OK, "special") });
        r
    }

    async fn call(r: &Router, method: Method, path: &str) -> (StatusCode, String, Option<String>) {
        let mut req = Request::new(empty());
        *req.method_mut() = method;
        *req.uri_mut() = path.parse().unwrap_or_default();
        let resp = r.dispatch(req).await;
        let status = resp.status();
        let allow = resp.headers().get(ALLOW).and_then(|v| v.to_str().ok()).map(str::to_owned);
        let body = crate::http::read_body(&http::HeaderMap::new(), resp.into_body(), 1 << 20).await;
        let body = String::from_utf8(body.map(|b| b.to_vec()).unwrap_or_default()).unwrap_or_default();
        (status, body.trim_end().to_owned(), allow)
    }

    #[tokio::test]
    async fn matching_rules() {
        let r = router();
        assert_eq!(call(&r, Method::POST, "/v1/devices/link").await.1, "link");
        assert_eq!(call(&r, Method::DELETE, "/v1/devices/3").await.1, "3");
        assert_eq!(call(&r, Method::GET, "/v1/backup/objects/a/b%20c").await.1, "a/b c");
        assert_eq!(call(&r, Method::GET, "/v1/media/special").await.1, "special");
        assert_eq!(call(&r, Method::GET, "/v1/media/xyz").await.1, "xyz");
        assert_eq!(call(&r, Method::HEAD, "/v1/media/xyz").await.0, StatusCode::OK);
        let (status, _, allow) = call(&r, Method::GET, "/v1/devices/link").await;
        assert_eq!(status, StatusCode::METHOD_NOT_ALLOWED);
        assert_eq!(allow.as_deref(), Some("DELETE, POST"));
        assert_eq!(call(&r, Method::GET, "/nope").await.0, StatusCode::NOT_FOUND);
        assert_eq!(call(&r, Method::GET, "/v1/backup/objects/../x").await.0, StatusCode::BAD_REQUEST);
        assert_eq!(call(&r, Method::GET, "/v1/media/").await.0, StatusCode::NOT_FOUND);
        let _ = full("unused");
    }

    #[tokio::test]
    async fn hostile_paths_never_panic_or_smuggle_dot_segments() {
        let r = router();
        let mut rng = crate::fuzz::Rng::new(0x707);
        let alphabet = b"/v1backupobjectsmedia%2E%2F%2e%2f%00%ff%zz..-_~ab";
        let mut paths = vec!["/v1/backup/objects/a%2F..%2Fb".to_owned(), "/v1/media/%C3%A9".to_owned()];
        for _ in 0..3000 {
            let n = rng.below(48);
            let mut p = String::from_utf8_lossy(&rng.text(n, alphabet)).into_owned();
            if rng.below(2) == 0 {
                p.insert_str(0, "/v1/backup/objects/");
            }
            paths.push(p);
        }
        for p in paths {
            let Ok(uri) = p.parse::<http::Uri>() else { continue };
            let (status, body, _) = call(&r, Method::GET, &uri.to_string()).await;
            if status == StatusCode::OK {
                assert!(!body.split('/').any(|s| s == "." || s == ".."), "{p} → {body}");
            }
        }
    }
}
