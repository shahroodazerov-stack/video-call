//! A private gateway answers only requests that carry the key from its connection code (`Cookie: sid=<key>`, inside
//! TLS). Everyone else, a scanner or a censor probing the address included, gets a plain web server's pages: no
//! sign-up, no API, nothing that says what runs here.

use aether_core::http::{Request, Response, full};
use base64::Engine as _;
use base64::engine::general_purpose::URL_SAFE_NO_PAD;
use std::path::Path;
use subtle::ConstantTimeEq as _;

const KEY_BYTES: usize = 16;

const HOME: &str = "<!DOCTYPE html>\n<html>\n<head>\n<title>Welcome to nginx!</title>\n</head>\n<body>\n<h1>Welcome to nginx!</h1>\n<p>If you see this page, the web server is successfully installed and working. Further configuration is required.</p>\n</body>\n</html>\n";
const NOT_FOUND: &str = "<html>\r\n<head><title>404 Not Found</title></head>\r\n<body>\r\n<center><h1>404 Not Found</h1></center>\r\n<hr><center>nginx</center>\r\n</body>\r\n</html>\r\n";

/// The key, created once under `dir` and reused: it is part of every code already handed out.
pub fn load_or_create_key(dir: &Path) -> std::io::Result<String> {
    let path = dir.join("access.key");
    match std::fs::read_to_string(&path) {
        Ok(key) if !key.trim().is_empty() => return Ok(key.trim().to_owned()),
        Err(e) if e.kind() != std::io::ErrorKind::NotFound => return Err(e),
        _ => {}
    }
    let mut bytes = [0u8; KEY_BYTES];
    graviola::random::fill(&mut bytes).map_err(|e| std::io::Error::other(format!("{e:?}")))?;
    let key = URL_SAFE_NO_PAD.encode(bytes);
    std::fs::create_dir_all(dir)?;
    std::fs::write(&path, &key)?;
    Ok(key)
}

/// Whether a request carries the key.
pub fn admits(req: &Request, key: &str) -> bool {
    req.headers()
        .get_all(http::header::COOKIE)
        .iter()
        .filter_map(|v| v.to_str().ok())
        .flat_map(|v| v.split(';'))
        .filter_map(|pair| pair.trim().strip_prefix("sid="))
        .any(|got| got.as_bytes().ct_eq(key.as_bytes()).into())
}

/// What everyone without the key sees.
pub fn decoy(req: &Request) -> Response {
    let home = req.uri().path() == "/" && req.method() == http::Method::GET;
    let mut r = Response::new(full(if home { HOME } else { NOT_FOUND }));
    if !home {
        *r.status_mut() = http::StatusCode::NOT_FOUND;
    }
    r.headers_mut().insert(http::header::CONTENT_TYPE, http::HeaderValue::from_static("text/html"));
    r.headers_mut().insert(http::header::SERVER, http::HeaderValue::from_static("nginx"));
    r
}

#[cfg(test)]
mod tests {
    #![allow(clippy::unwrap_used)]

    use super::*;

    fn request(path: &str, cookie: Option<&str>) -> Request {
        let mut b = http::Request::get(path);
        if let Some(c) = cookie {
            b = b.header("cookie", c);
        }
        b.body(aether_core::http::Body::default()).unwrap()
    }

    #[test]
    fn only_the_key_is_admitted_and_others_see_a_web_server() {
        let dir = tempfile::tempdir().unwrap();
        let key = load_or_create_key(dir.path()).unwrap();
        assert_eq!(load_or_create_key(dir.path()).unwrap(), key);
        assert!(admits(&request("/v1/x", Some(&format!("a=b; sid={key}"))), &key));
        assert!(!admits(&request("/v1/x", Some("sid=wrong")), &key));
        assert!(!admits(&request("/v1/x", None), &key));
        assert_eq!(decoy(&request("/", None)).status(), http::StatusCode::OK);
        assert_eq!(decoy(&request("/healthz", None)).status(), http::StatusCode::NOT_FOUND);
    }
}
