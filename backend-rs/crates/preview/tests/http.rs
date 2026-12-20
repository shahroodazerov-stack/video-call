//! Ports of Go's `internal/linkpreview` HTTP tests (contract 04 §6.3), against a loopback upstream.

#![allow(clippy::unwrap_used)]

use aether_core::http::{Request, full};
use aether_core::token::{DeviceAuthKeys, key_fingerprint};
use aether_core::{Authenticator, Clock, Principal, Router, Tokens, Ulid};
use aether_preview::{PreviewService, TestHooks};
use bytes::Bytes;
use http_body_util::{BodyExt, Full};
use hyper::body::Incoming;
use hyper::service::service_fn;
use hyper_util::rt::TokioIo;
use serde_json::Value;
use std::collections::HashMap;
use std::convert::Infallible;
use std::io::Write as _;
use std::net::SocketAddr;
use std::sync::{Arc, Mutex};
use std::time::Duration;

const ARTICLE: &str = r#"<!doctype html><html><head>
<title>Fallback title</title>
<meta property="og:title" content="  The   Real Title ">
<meta property="og:description" content="A description.">
<meta property="og:site_name" content="Example News">
<meta property="og:image" content="/img.png">
</head><body><meta property="og:title" content="Body meta must be ignored"></body></html>"#;

/// Requests the upstream saw: path → (hits, headers of the last request).
type Seen = Arc<Mutex<HashMap<String, (usize, http::HeaderMap)>>>;

fn png_gradient() -> Vec<u8> {
    let mut out = Vec::new();
    {
        let mut enc = png::Encoder::new(&mut out, 320, 160);
        enc.set_color(png::ColorType::Rgb);
        enc.set_depth(png::BitDepth::Eight);
        let mut w = enc.write_header().unwrap();
        let mut data = Vec::new();
        for y in 0..160u32 {
            for x in 0..320u32 {
                data.extend_from_slice(&[x as u8, y as u8, 128]);
            }
        }
        w.write_image_data(&data).unwrap();
    }
    out
}

fn upstream_response(path: &str) -> http::Response<Full<Bytes>> {
    let html = |body: String| {
        http::Response::builder()
            .header("content-type", "text/html; charset=utf-8")
            .header("set-cookie", "tracker=1; Path=/")
            .body(Full::new(Bytes::from(body)))
            .unwrap()
    };
    let redirect =
        |to: &str| http::Response::builder().status(302).header("location", to).body(Full::default()).unwrap();
    match path {
        "/moved" => redirect("/article"),
        "/loop" => redirect("/loop"),
        "/to-private" => redirect("http://10.0.0.1/"),
        "/article" => html(ARTICLE.to_owned()),
        "/plain" => html(format!(
            r#"<html><head><title> Only  a title </title><meta name="description" content="{}"></head></html>"#,
            "é".repeat(50_000)
        )),
        "/img.png" => http::Response::builder()
            .header("content-type", "image/png")
            .body(Full::new(Bytes::from(png_gradient())))
            .unwrap(),
        "/file.zip" => http::Response::builder()
            .header("content-type", "application/zip")
            .body(Full::new(Bytes::from_static(b"PK")))
            .unwrap(),
        "/gz" => {
            let mut z = flate2::write::GzEncoder::new(Vec::new(), flate2::Compression::default());
            z.write_all(b"<html><head><title>Compressed</title></head></html>").unwrap();
            http::Response::builder()
                .header("content-type", "text/html")
                .header("content-encoding", "gzip")
                .body(Full::new(Bytes::from(z.finish().unwrap())))
                .unwrap()
        }
        _ => http::Response::builder().status(404).body(Full::default()).unwrap(),
    }
}

async fn upstream() -> (SocketAddr, Seen) {
    let listener = tokio::net::TcpListener::bind("127.0.0.1:0").await.unwrap();
    let addr = listener.local_addr().unwrap();
    let seen: Seen = Arc::default();
    let s = seen.clone();
    tokio::spawn(async move {
        loop {
            let Ok((tcp, _)) = listener.accept().await else { return };
            let s = s.clone();
            tokio::spawn(async move {
                let svc = service_fn(move |req: http::Request<Incoming>| {
                    let s = s.clone();
                    async move {
                        let path = req.uri().path().to_owned();
                        let mut m = s.lock().unwrap();
                        let e = m.entry(path.clone()).or_insert((0, http::HeaderMap::new()));
                        e.0 += 1;
                        e.1 = req.headers().clone();
                        drop(m);
                        Ok::<_, Infallible>(upstream_response(&path))
                    }
                });
                let _ = hyper::server::conn::http1::Builder::new().serve_connection(TokioIo::new(tcp), svc).await;
            });
        }
    });
    (addr, seen)
}

struct Keys(Ulid, Vec<u8>);

impl DeviceAuthKeys for Keys {
    fn device_auth_key(&self, user: &Ulid, device: u8) -> Option<Vec<u8>> {
        (*user == self.0 && device == 1).then(|| self.1.clone())
    }
}

struct Env {
    router: Router,
    token: String,
}

fn env(hooks: Option<TestHooks>) -> Env {
    let clock = Clock::manual(1_800_000_000_000);
    let tokens = Arc::new(Tokens::new(&[3; 32], "t", Duration::from_secs(3600), clock.clone()));
    let user = Ulid::parse("01J9ZQ4V6K3M8N2P5R7T9W1X3Y").unwrap();
    let key = vec![9u8; 32];
    let token = tokens.issue(Principal { user_id: user, device_id: 1 }, &key_fingerprint(&key));
    let authn = Authenticator::new(tokens, Arc::new(Keys(user, key)));
    let svc = match hooks {
        Some(h) => PreviewService::with_hooks(authn, clock, h).unwrap(),
        None => PreviewService::new(authn, clock).unwrap(),
    };
    let mut router = Router::new();
    aether_preview::routes(&svc, &mut router);
    Env { router, token }
}

fn loopback(port: u16) -> TestHooks {
    TestHooks { extra_ports: vec![port], allow_loopback: true, extra_roots: Vec::new() }
}

impl Env {
    async fn preview(&self, target: &str, headers: &[(&str, &str)]) -> (u16, http::HeaderMap, Vec<u8>) {
        let q: String = url_encode(target);
        let mut b = http::Request::get(format!("/v1/preview?url={q}"))
            .header("authorization", format!("Bearer {}", self.token));
        for (k, v) in headers {
            b = b.header(*k, *v);
        }
        let req: Request = b.body(full(Bytes::new())).unwrap();
        let resp = self.router.dispatch(req).await;
        let status = resp.status().as_u16();
        let h = resp.headers().clone();
        (status, h, resp.into_body().collect().await.unwrap().to_bytes().to_vec())
    }

    async fn json(&self, target: &str) -> (u16, Value) {
        let (s, _, b) = self.preview(target, &[]).await;
        (s, serde_json::from_slice(&b).unwrap_or(Value::Null))
    }
}

/// `URLEncoder.encode` as the Android client sends it.
fn url_encode(s: &str) -> String {
    let mut out = String::new();
    for b in s.bytes() {
        match b {
            b'a'..=b'z' | b'A'..=b'Z' | b'0'..=b'9' | b'.' | b'-' | b'*' | b'_' => out.push(b as char),
            b' ' => out.push('+'),
            _ => out.push_str(&format!("%{b:02X}")),
        }
    }
    out
}

#[tokio::test]
async fn preview_extracts_open_graph_and_thumbhash() {
    let (addr, seen) = upstream().await;
    let e = env(Some(loopback(addr.port())));
    let (s, h, body) = e.preview(&format!("http://{addr}/moved#frag"), &[]).await;
    assert_eq!(s, 200, "{}", String::from_utf8_lossy(&body));
    assert_eq!(h["cache-control"], "private, max-age=3600");
    assert_eq!(h["content-type"], "application/json");
    assert!(body.len() < aether_preview::MAX_RESPONSE_BYTES);
    // Contract §3.3 capture, byte for byte (modulo the port).
    assert_eq!(
        String::from_utf8(body).unwrap(),
        format!(
            r#"{{"url":"http://{addr}/article","title":"The Real Title","description":"A description.","site_name":"Example News","thumb_hash":"2jYKLJQEW5eBh3iId3cEcUjgdw==","image_width":320,"image_height":160}}"#
        )
    );
    assert_eq!(seen.lock().unwrap()["/img.png"].0, 1);
}

#[tokio::test]
async fn upstream_sees_no_client_identity_and_cookies_are_not_relayed() {
    let (addr, seen) = upstream().await;
    let e = env(Some(loopback(addr.port())));
    let identity = [
        ("cookie", "session=secret"),
        ("x-forwarded-for", "203.0.113.9"),
        ("x-real-ip", "203.0.113.9"),
        ("forwarded", "for=203.0.113.9"),
        ("accept-language", "fa-IR"),
    ];
    let (s, h, _) = e.preview(&format!("http://{addr}/article"), &identity).await;
    assert_eq!(s, 200);
    assert!(h.get("set-cookie").is_none(), "upstream Set-Cookie leaked");
    let seen = seen.lock().unwrap();
    let up = &seen["/article"].1;
    let mut names: Vec<&str> = up.keys().map(http::HeaderName::as_str).collect();
    names.sort_unstable();
    assert_eq!(names, ["accept", "accept-encoding", "host", "user-agent"]);
    assert_eq!(up["user-agent"], "AetherLinkPreview/1.0 (+privacy proxy; no cookies)");
    assert_eq!(up["accept"], "text/html,application/xhtml+xml");
    assert_eq!(seen["/img.png"].1["accept"], "image/*");
}

#[tokio::test]
async fn fallbacks_cache_and_budget() {
    let (addr, seen) = upstream().await;
    let e = env(Some(loopback(addr.port())));
    let target = format!("http://{addr}/plain");
    let (s, h, body) = e.preview(&target, &[]).await;
    assert_eq!(s, 200);
    assert!(body.len() < aether_preview::MAX_RESPONSE_BYTES, "{} bytes", body.len());
    let v: Value = serde_json::from_slice(&body).unwrap();
    assert_eq!(v["title"], "Only a title");
    assert_eq!(v["site_name"], "127.0.0.1");
    assert!(v.get("thumb_hash").is_none());
    // A cache hit serves the same bytes without touching the upstream.
    let (s2, h2, body2) = e.preview(&target, &[]).await;
    assert_eq!((s2, body2), (200, body));
    assert_eq!(h["cache-control"], h2["cache-control"]);
    assert_eq!(seen.lock().unwrap()["/plain"].0, 1);

    let (s, v) = e.json(&format!("http://{addr}/gz")).await;
    assert_eq!((s, v["title"].as_str()), (200, Some("Compressed")));
}

#[tokio::test]
async fn rejects_bad_and_non_public_destinations() {
    let (addr, _) = upstream().await;
    let e = env(Some(loopback(addr.port())));
    for bad in
        ["", "ftp://example.com/", "javascript:alert(1)", "https://user:pw@example.com/", "http://example.com:8080/"]
    {
        let (s, v) = e.json(bad).await;
        assert_eq!((s, v["code"].as_str()), (400, Some("BAD_URL")), "{bad}");
    }
    let (s, v) = e.json(&format!("http://{addr}/file.zip")).await;
    assert_eq!((s, v["code"].as_str()), (422, Some("NOT_HTML")));
    let (s, v) = e.json(&format!("http://{addr}/loop")).await;
    assert_eq!((s, v["code"].as_str()), (502, Some("UPSTREAM")), "a third redirect fails");

    // The production policy: loopback, private and redirect-to-private destinations are refused.
    let prod = env(None);
    for blocked in ["http://127.0.0.1/", "http://localhost/", "http://10.0.0.1/", "http://[::1]/"] {
        let (s, v) = prod.json(blocked).await;
        assert_eq!((s, v["code"].as_str()), (422, Some("BLOCKED_DESTINATION")), "{blocked}");
    }
    let (s, _) = prod.json(&format!("http://localhost:{}/", addr.port())).await;
    assert_eq!(s, 400);

    let unauth = e.router.dispatch(http::Request::get("/v1/preview?url=x").body(full(Bytes::new())).unwrap()).await;
    assert_eq!(unauth.status(), 401);
}

#[tokio::test]
async fn redirect_into_a_private_network_is_blocked() {
    let (addr, seen) = upstream().await;
    let e = env(Some(loopback(addr.port())));
    let (s, v) = e.json(&format!("http://{addr}/to-private")).await;
    assert_eq!((s, v["code"].as_str()), (422, Some("BLOCKED_DESTINATION")));
    assert_eq!(seen.lock().unwrap()["/to-private"].0, 1);
}
