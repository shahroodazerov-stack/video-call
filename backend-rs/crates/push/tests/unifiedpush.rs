//! UnifiedPush against a local TLS push server, and the SSRF guard.

mod common;

use aether_core::{Clock, Ulid};
use aether_push::{
    Outcome, PushEndpoint, PushTransport, Pusher, PusherConfig, Transports, UnifiedPushConfig, UnifiedPushTransport,
    WAKE_BODY,
};
use common::{MockServer, Pki, eventually, fixed, pki};
use http::Version;
use std::net::IpAddr;
use std::sync::{Arc, Mutex};
use std::time::{Duration, Instant};

fn loopback(ip: IpAddr) -> bool {
    ip.is_loopback()
}

fn config(pki: &Pki) -> UnifiedPushConfig {
    UnifiedPushConfig { roots: Some(pki.roots.clone()), ..UnifiedPushConfig::default() }
}

/// A transport that may also dial loopback (the test server).
fn test_transport(pki: &Pki) -> UnifiedPushTransport {
    UnifiedPushTransport::new(config(pki), Clock::system())
        .unwrap_or_else(|e| panic!("transport: {e}"))
        .allow_addresses(loopback)
}

/// A transport with the production guard only.
fn guarded_transport(pki: &Pki) -> UnifiedPushTransport {
    UnifiedPushTransport::new(config(pki), Clock::system()).unwrap_or_else(|e| panic!("transport: {e}"))
}

fn up(url: String) -> PushEndpoint {
    PushEndpoint::unifiedpush(url)
}

#[tokio::test]
async fn posts_the_wake_body_with_ttl_urgency_and_topic() {
    let pki = pki();
    let server = MockServer::start(&pki, fixed(201, &[], Duration::ZERO)).await;
    let t = test_transport(&pki);
    assert_eq!(t.send(&up(server.url("/upAbC123?up=1"))).await, Outcome::Delivered);
    let reqs = server.recorded();
    assert_eq!(reqs.len(), 1);
    let r = &reqs[0];
    assert_eq!(r.method, http::Method::POST);
    assert_eq!(r.path, "/upAbC123?up=1");
    assert_eq!(r.version, Version::HTTP_11);
    let h = |name: &str| r.headers.get(name).and_then(|v| v.to_str().ok()).map(str::to_owned);
    assert_eq!(h("ttl").as_deref(), Some("600"));
    assert_eq!(h("urgency").as_deref(), Some("high"));
    assert_eq!(h("topic").as_deref(), Some("aether-wake"));
    assert_eq!(h("host"), Some(server.addr.to_string()));
    assert_eq!(h("content-length").as_deref(), Some("17"));
    assert_eq!(&r.body[..], WAKE_BODY);
    assert_eq!(&r.body[..], br#"{"aether":"wake"}"#);
}

#[tokio::test]
async fn not_found_and_gone_clear_the_endpoint() {
    let pki = pki();
    for status in [404, 410] {
        let server = MockServer::start(&pki, fixed(status, &[], Duration::ZERO)).await;
        assert_eq!(test_transport(&pki).send(&up(server.url("/x"))).await, Outcome::EndpointGone, "{status}");
    }
}

#[tokio::test]
async fn throttling_and_server_errors_are_retried() {
    let pki = pki();
    let server = MockServer::start(&pki, fixed(429, &[("retry-after", "9")], Duration::ZERO)).await;
    let t = test_transport(&pki);
    assert_eq!(t.send(&up(server.url("/x"))).await, Outcome::Retry { after: Some(Duration::from_secs(9)) });
    let server = MockServer::start(&pki, fixed(502, &[], Duration::ZERO)).await;
    assert_eq!(t.send(&up(server.url("/x"))).await, Outcome::Retry { after: None });
    let server = MockServer::start(&pki, fixed(400, &[], Duration::ZERO)).await;
    assert_eq!(t.send(&up(server.url("/x"))).await, Outcome::Failed);
}

#[tokio::test]
async fn redirects_are_never_followed() {
    let pki = pki();
    let server =
        MockServer::start(&pki, fixed(307, &[("location", "https://127.0.0.1:1/elsewhere")], Duration::ZERO)).await;
    assert_eq!(test_transport(&pki).send(&up(server.url("/x"))).await, Outcome::Failed);
    assert_eq!(server.recorded().len(), 1);
}

#[tokio::test]
async fn private_destinations_are_refused_before_connecting() {
    let pki = pki();
    let server = MockServer::start(&pki, fixed(201, &[], Duration::ZERO)).await;
    let t = guarded_transport(&pki);
    let port = server.addr.port();
    for url in [
        server.url("/x"),
        format!("https://localhost:{port}/x"),
        format!("https://[::1]:{port}/x"),
        format!("https://[::ffff:127.0.0.1]:{port}/x"),
        "https://10.0.0.1/x".to_owned(),
        "https://192.168.1.1/x".to_owned(),
        "https://169.254.169.254/latest/meta-data".to_owned(),
        "https://[fd00::1]/x".to_owned(),
        "https://0.0.0.0/x".to_owned(),
    ] {
        let started = Instant::now();
        assert_eq!(t.send(&up(url.clone())).await, Outcome::Failed, "{url}");
        assert!(started.elapsed() < Duration::from_secs(1), "{url}: refused without dialling");
    }
    assert_eq!(server.connection_count(), 0, "no connection was ever opened");
}

#[tokio::test]
async fn the_test_hook_widens_the_guard_only_for_what_it_allows() {
    let pki = pki();
    let t = test_transport(&pki);
    for url in ["https://10.0.0.1/x", "https://169.254.169.254/x", "https://[fd00::1]/x"] {
        assert_eq!(t.send(&up(url.to_owned())).await, Outcome::Failed, "{url}");
    }
}

#[tokio::test]
async fn every_request_is_vetted_on_a_fresh_connection() {
    let pki = pki();
    let server = MockServer::start(&pki, fixed(201, &[], Duration::ZERO)).await;
    let t = test_transport(&pki);
    for _ in 0..3 {
        assert_eq!(t.send(&up(server.url("/x"))).await, Outcome::Delivered);
    }
    assert_eq!(server.connection_count(), 3, "no pooled connection can outlive its DNS check");
}

#[tokio::test]
async fn unusable_endpoints_fail_without_any_io() {
    let pki = pki();
    let t = test_transport(&pki);
    for url in ["http://127.0.0.1:1/x", "https://user:pw@127.0.0.1:1/x", "ftp://x/y", "https://", "not a url"] {
        assert_eq!(t.send(&up(url.to_owned())).await, Outcome::Failed, "{url}");
    }
    assert_eq!(t.send(&PushEndpoint::fcm("token")).await, Outcome::Failed, "wrong kind");
}

#[tokio::test]
async fn timeouts_and_refused_connections_are_retries() {
    let pki = pki();
    let server = MockServer::start(&pki, fixed(201, &[], Duration::from_secs(3))).await;
    let cfg = UnifiedPushConfig { request_timeout: Duration::from_millis(300), ..config(&pki) };
    let t = UnifiedPushTransport::new(cfg, Clock::system())
        .unwrap_or_else(|e| panic!("transport: {e}"))
        .allow_addresses(loopback);
    let started = Instant::now();
    assert_eq!(t.send(&up(server.url("/slow"))).await, Outcome::Retry { after: None });
    assert!(started.elapsed() < Duration::from_millis(1_500));
    // Nothing listens on the port any more.
    let closed = {
        let l = std::net::TcpListener::bind("127.0.0.1:0").unwrap_or_else(|e| panic!("bind: {e}"));
        l.local_addr().map(|a| a.port()).unwrap_or(1)
    };
    assert_eq!(t.send(&up(format!("https://127.0.0.1:{closed}/x"))).await, Outcome::Retry { after: None });
}

#[tokio::test]
async fn an_untrusted_certificate_is_refused() {
    let pki = pki();
    let server = MockServer::start(&pki, fixed(201, &[], Duration::ZERO)).await;
    let t = UnifiedPushTransport::new(UnifiedPushConfig::default(), Clock::system())
        .unwrap_or_else(|e| panic!("transport: {e}"))
        .allow_addresses(loopback);
    assert_eq!(t.send(&up(server.url("/x"))).await, Outcome::Retry { after: None });
    assert!(server.recorded().is_empty());
}

#[tokio::test]
async fn invalid_topic_is_a_configuration_error() {
    common::provider();
    let cfg = UnifiedPushConfig { topic: Some("not a topic!".into()), ..UnifiedPushConfig::default() };
    assert!(UnifiedPushTransport::new(cfg, Clock::system()).is_err());
    let cfg = UnifiedPushConfig { topic: None, ..UnifiedPushConfig::default() };
    assert!(UnifiedPushTransport::new(cfg, Clock::system()).is_ok());
}

#[tokio::test]
async fn pusher_reports_a_gone_unifiedpush_endpoint() {
    let pki = pki();
    let server = MockServer::start(&pki, fixed(410, &[], Duration::ZERO)).await;
    let transport: Arc<dyn PushTransport> = Arc::new(test_transport(&pki));
    let gone: Arc<Mutex<Vec<(Ulid, u8)>>> = Arc::default();
    let g = gone.clone();
    let pusher = Pusher::new(
        PusherConfig::default(),
        Transports { fcm: None, unifiedpush: Some(transport) },
        Box::new(move |u, d| g.lock().unwrap_or_else(|p| p.into_inner()).push((u, d))),
        Clock::system(),
    )
    .unwrap_or_else(|e| panic!("pusher: {e}"));
    let user = Ulid::new();
    pusher.wake(user, 3, up(server.url("/gone")));
    pusher.wake(user, 3, up(server.url("/gone")));
    assert!(eventually(|| pusher.stats().gone == 1).await, "{:?}", pusher.stats());
    assert_eq!(*gone.lock().unwrap_or_else(|p| p.into_inner()), vec![(user, 3)]);
    assert_eq!(server.recorded().len(), 1, "the duplicate request was coalesced");
    pusher.wake(user, 4, PushEndpoint::fcm("no fcm transport configured"));
    assert_eq!(pusher.stats().unsupported, 1);
}
