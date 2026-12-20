//! FCM HTTP v1 against a local mock of Google's token endpoint and `messages:send` (TLS, HTTP/2, test CA).

mod common;

use aether_core::{Clock, Ulid, b64};
use aether_push::{
    FCM_SCOPE, FcmConfig, FcmTransport, Outcome, PushEndpoint, PushTransport, Pusher, PusherConfig, ServiceAccount,
    Transports,
};
use bytes::Bytes;
use common::{Handler, MockServer, Pki, Recorded, Reply, eventually, pki, reply};
use http::Version;
use rsa::pkcs1v15::{Signature, VerifyingKey};
use rsa::pkcs8::{EncodePrivateKey, LineEnding};
use rsa::sha2::Sha256;
use rsa::signature::Verifier;
use rsa::{Generate, PrivateKey};
use serde_json::Value;
use std::collections::VecDeque;
use std::sync::atomic::{AtomicUsize, Ordering};
use std::sync::{Arc, Mutex, OnceLock};
use std::time::Duration;

const PROJECT: &str = "test-project";
const EMAIL: &str = "pusher@test-project.iam.gserviceaccount.com";
const SEND_PATH: &str = "/v1/projects/test-project/messages:send";
const START_MS: i64 = 1_766_000_000_000;

fn key() -> &'static PrivateKey {
    static KEY: OnceLock<PrivateKey> = OnceLock::new();
    KEY.get_or_init(|| PrivateKey::try_generate().unwrap_or_else(|e| panic!("rsa keygen: {e}")))
}

/// A scripted FCM send reply: status, headers, body.
type ScriptedSend = (u16, Vec<(&'static str, &'static str)>, String);

/// Scripted behaviour of the mock Google endpoints.
#[derive(Default)]
struct Google {
    token_requests: AtomicUsize,
    bad_assertions: AtomicUsize,
    token_delay_ms: AtomicUsize,
    /// Scripted token responses (status, body); default: a fresh token valid for an hour.
    token_script: Mutex<VecDeque<(u16, String)>>,
    /// Scripted send responses (status, headers, body); default: 200.
    send_script: Mutex<VecDeque<ScriptedSend>>,
    send_delay_ms: AtomicUsize,
    issued: AtomicUsize,
    /// The clock the assertion's `iat` is checked against.
    clock: OnceLock<Clock>,
}

impl Google {
    fn verify_assertion(&self, form: &[u8]) -> bool {
        let form = String::from_utf8_lossy(form);
        let Some(jwt) =
            form.strip_prefix("grant_type=urn%3Aietf%3Aparams%3Aoauth%3Agrant-type%3Ajwt-bearer&assertion=")
        else {
            return false;
        };
        let parts: Vec<&str> = jwt.split('.').collect();
        if parts.len() != 3 {
            return false;
        }
        let signing_input = format!("{}.{}", parts[0], parts[1]);
        let (Ok(header), Ok(claims), Ok(sig)) =
            (b64::decode_url(parts[0]), b64::decode_url(parts[1]), b64::decode_url(parts[2]))
        else {
            return false;
        };
        let Ok(sig) = Signature::try_from(sig.as_slice()) else { return false };
        let vk = VerifyingKey::<Sha256>::new(key().to_public_key());
        if vk.verify(signing_input.as_bytes(), &sig).is_err() {
            return false;
        }
        let (Ok(header), Ok(claims)) =
            (serde_json::from_slice::<Value>(&header), serde_json::from_slice::<Value>(&claims))
        else {
            return false;
        };
        let iat = claims["iat"].as_i64().unwrap_or(0);
        let now = self.clock.get().map_or(0, Clock::now_secs);
        header["alg"] == "RS256"
            && header["typ"] == "JWT"
            && header["kid"] == "kid-1"
            && claims["iss"] == EMAIL
            && claims["scope"] == FCM_SCOPE
            && claims["aud"].as_str().is_some_and(|a| a.ends_with("/token"))
            && claims["exp"].as_i64() == Some(iat + 3600)
            && (iat - now).abs() <= 1
    }

    async fn handle(self: Arc<Self>, req: Recorded) -> Reply {
        if req.path == "/token" {
            self.token_requests.fetch_add(1, Ordering::SeqCst);
            let delay = self.token_delay_ms.load(Ordering::SeqCst);
            if delay > 0 {
                tokio::time::sleep(Duration::from_millis(delay as u64)).await;
            }
            if !self.verify_assertion(&req.body)
                || req.headers.get("content-type").is_none_or(|v| v != "application/x-www-form-urlencoded")
            {
                self.bad_assertions.fetch_add(1, Ordering::SeqCst);
                return reply(400, &[], r#"{"error":"invalid_grant"}"#);
            }
            if let Some((status, body)) = self.token_script.lock().unwrap_or_else(|p| p.into_inner()).pop_front() {
                return reply(status, &[("content-type", "application/json")], body);
            }
            let n = self.issued.fetch_add(1, Ordering::SeqCst) + 1;
            let body = format!(r#"{{"access_token":"tok-{n}","expires_in":3600,"token_type":"Bearer"}}"#);
            return reply(200, &[("content-type", "application/json")], body);
        }
        if req.path == SEND_PATH {
            let delay = self.send_delay_ms.load(Ordering::SeqCst);
            if delay > 0 {
                tokio::time::sleep(Duration::from_millis(delay as u64)).await;
            }
            let scripted = self.send_script.lock().unwrap_or_else(|p| p.into_inner()).pop_front();
            if let Some((status, headers, body)) = scripted {
                return reply(status, &headers, body);
            }
            return reply(200, &[], format!(r#"{{"name":"projects/{PROJECT}/messages/1"}}"#));
        }
        reply(404, &[], Bytes::new())
    }

    fn script_send(&self, status: u16, headers: Vec<(&'static str, &'static str)>, body: &str) {
        self.send_script.lock().unwrap_or_else(|p| p.into_inner()).push_back((status, headers, body.to_owned()));
    }

    fn tokens(&self) -> usize {
        self.token_requests.load(Ordering::SeqCst)
    }
}

struct Fixture {
    pki: Pki,
    google: Arc<Google>,
    server: MockServer,
    clock: Clock,
}

async fn fixture(clock: Clock) -> Fixture {
    let pki = pki();
    let google = Arc::new(Google::default());
    let _ = google.clock.set(clock.clone());
    let g = google.clone();
    let handler: Handler = Arc::new(move |req| Box::pin(g.clone().handle(req)));
    let server = MockServer::start(&pki, handler).await;
    Fixture { pki, google, server, clock }
}

impl Fixture {
    fn account_json(&self) -> Vec<u8> {
        let pem = key().to_pkcs8_pem(LineEnding::LF).unwrap_or_else(|e| panic!("pem: {e}"));
        serde_json::to_vec(&serde_json::json!({
            "type": "service_account",
            "project_id": PROJECT,
            "private_key_id": "kid-1",
            "private_key": pem.as_str(),
            "client_email": EMAIL,
            "client_id": "1234567890",
            "auth_uri": "https://accounts.google.com/o/oauth2/auth",
            "token_uri": self.server.url("/token"),
        }))
        .unwrap_or_default()
    }

    fn config(&self) -> FcmConfig {
        let account = ServiceAccount::from_json(&self.account_json()).unwrap_or_else(|e| panic!("account: {e}"));
        let mut cfg = FcmConfig::new(account);
        cfg.api_base = self.server.url("");
        cfg.roots = Some(self.pki.roots.clone());
        cfg
    }

    fn transport(&self) -> FcmTransport {
        self.transport_with(|_| {})
    }

    fn transport_with(&self, tweak: impl FnOnce(&mut FcmConfig)) -> FcmTransport {
        let mut cfg = self.config();
        tweak(&mut cfg);
        FcmTransport::new(cfg, self.clock.clone()).unwrap_or_else(|e| panic!("transport: {e}"))
    }

    fn sends(&self) -> Vec<Recorded> {
        self.server.recorded().into_iter().filter(|r| r.path == SEND_PATH).collect()
    }
}

fn token(t: &str) -> PushEndpoint {
    PushEndpoint::fcm(t)
}

#[tokio::test]
async fn sends_a_data_only_high_priority_collapsible_wake_and_caches_the_token() {
    let f = fixture(Clock::manual(START_MS)).await;
    let t = f.transport();
    for _ in 0..3 {
        assert_eq!(t.send(&token("device-token-1")).await, Outcome::Delivered);
    }
    assert_eq!(f.google.tokens(), 1, "one access token for all three sends");
    assert_eq!(f.google.bad_assertions.load(Ordering::SeqCst), 0, "the RS256 assertion verifies");
    let sends = f.sends();
    assert_eq!(sends.len(), 3);
    for s in &sends {
        assert_eq!(s.method, http::Method::POST);
        assert_eq!(s.version, Version::HTTP_2, "FCM is spoken over HTTP/2");
        assert_eq!(s.headers.get("authorization").map(|v| v.as_bytes()), Some(&b"Bearer tok-1"[..]));
        assert_eq!(s.headers.get("content-type").map(|v| v.as_bytes()), Some(&b"application/json"[..]));
        let body: Value = serde_json::from_slice(&s.body).unwrap_or_default();
        let m = &body["message"];
        assert_eq!(m["token"], "device-token-1");
        assert_eq!(m["data"], serde_json::json!({"aether": "wake"}), "content-free data message");
        assert!(m.get("notification").is_none(), "data-only: the client's onMessageReceived must run");
        assert_eq!(m["android"]["priority"], "high");
        assert_eq!(m["android"]["ttl"], "600s");
        assert_eq!(m["android"]["collapse_key"], "aether-wake");
    }
    assert_eq!(f.server.connection_count(), 1, "token and sends share one pooled HTTP/2 connection");
}

#[tokio::test]
async fn refreshes_the_token_five_minutes_before_it_expires() {
    let f = fixture(Clock::manual(START_MS)).await;
    let t = f.transport();
    assert_eq!(t.send(&token("a")).await, Outcome::Delivered);
    f.clock.advance(Duration::from_secs(3600 - 300 - 1));
    assert_eq!(t.send(&token("a")).await, Outcome::Delivered);
    assert_eq!(f.google.tokens(), 1, "still inside the cache window");
    f.clock.advance(Duration::from_secs(2));
    assert_eq!(t.send(&token("a")).await, Outcome::Delivered);
    assert_eq!(f.google.tokens(), 2, "refreshed at expiry minus five minutes");
    let last = f.sends().pop().map(|r| r.headers.get("authorization").cloned());
    assert_eq!(last.flatten().map(|v| v.as_bytes().to_vec()), Some(b"Bearer tok-2".to_vec()));
    assert_eq!(f.google.bad_assertions.load(Ordering::SeqCst), 0);
}

#[tokio::test]
async fn concurrent_sends_share_a_single_refresh() {
    let f = fixture(Clock::manual(START_MS)).await;
    f.google.token_delay_ms.store(150, Ordering::SeqCst);
    let t = Arc::new(f.transport());
    let sends = (0..16).map(|i| {
        let t = t.clone();
        tokio::spawn(async move { t.send(&token(&format!("device-{i}"))).await })
    });
    for s in futures_util::future::join_all(sends).await {
        assert_eq!(s.ok(), Some(Outcome::Delivered));
    }
    assert_eq!(f.google.tokens(), 1, "single-flight refresh");
    assert_eq!(f.sends().len(), 16);
}

#[tokio::test]
async fn a_due_refresh_does_not_stall_sends_while_the_old_token_is_valid() {
    let f = fixture(Clock::manual(START_MS)).await;
    let t = Arc::new(f.transport());
    assert_eq!(t.send(&token("a")).await, Outcome::Delivered);
    f.clock.advance(Duration::from_secs(3600 - 200));
    f.google.token_delay_ms.store(400, Ordering::SeqCst);
    let refresher = {
        let t = t.clone();
        tokio::spawn(async move { t.send(&token("a")).await })
    };
    assert!(eventually(|| f.google.tokens() == 2).await, "refresh started");
    let started = std::time::Instant::now();
    assert_eq!(t.send(&token("b")).await, Outcome::Delivered);
    assert!(started.elapsed() < Duration::from_millis(300), "used the still-valid token instead of waiting");
    assert_eq!(refresher.await.ok(), Some(Outcome::Delivered));
}

#[tokio::test]
async fn unregistered_and_invalid_tokens_are_gone() {
    let f = fixture(Clock::manual(START_MS)).await;
    let t = f.transport();
    f.google.script_send(
        404,
        vec![("content-type", "application/json")],
        r#"{"error":{"code":404,"message":"Requested entity was not found.","status":"NOT_FOUND","details":[{"@type":"type.googleapis.com/google.firebase.fcm.v1.FcmError","errorCode":"UNREGISTERED"}]}}"#,
    );
    assert_eq!(t.send(&token("stale")).await, Outcome::EndpointGone);
    f.google.script_send(
        400,
        vec![],
        r#"{"error":{"code":400,"message":"The registration token is not a valid FCM registration token","status":"INVALID_ARGUMENT","details":[{"@type":"type.googleapis.com/google.firebase.fcm.v1.FcmError","errorCode":"INVALID_ARGUMENT"}]}}"#,
    );
    assert_eq!(t.send(&token("garbage")).await, Outcome::EndpointGone);
    f.google.script_send(
        400,
        vec![],
        r#"{"error":{"code":400,"message":"Invalid value at 'message.android.ttl'","status":"INVALID_ARGUMENT","details":[{"@type":"type.googleapis.com/google.rpc.BadRequest","fieldViolations":[{"field":"message.android.ttl"}]}]}}"#,
    );
    assert_eq!(t.send(&token("fine")).await, Outcome::Failed, "a payload error is not the endpoint's fault");
    assert_eq!(t.send(&token("")).await, Outcome::EndpointGone, "an empty token can never work");
}

#[tokio::test]
async fn rate_limits_and_server_errors_are_retried_with_retry_after() {
    let f = fixture(Clock::manual(START_MS)).await;
    let t = f.transport();
    f.google.script_send(429, vec![("retry-after", "30")], r#"{"error":{"code":429,"status":"RESOURCE_EXHAUSTED"}}"#);
    assert_eq!(t.send(&token("a")).await, Outcome::Retry { after: Some(Duration::from_secs(30)) });
    let date = httpdate::fmt_http_date(std::time::UNIX_EPOCH + Duration::from_millis(START_MS as u64 + 45_000));
    let date: &'static str = Box::leak(date.into_boxed_str());
    f.google.script_send(503, vec![("retry-after", date)], "");
    assert_eq!(t.send(&token("a")).await, Outcome::Retry { after: Some(Duration::from_secs(45)) });
    f.google.script_send(500, vec![], "");
    assert_eq!(t.send(&token("a")).await, Outcome::Retry { after: None });
}

#[tokio::test]
async fn unauthorized_forces_a_new_access_token() {
    let f = fixture(Clock::manual(START_MS)).await;
    let t = f.transport();
    f.google.script_send(401, vec![], r#"{"error":{"code":401,"status":"UNAUTHENTICATED"}}"#);
    assert_eq!(t.send(&token("a")).await, Outcome::Retry { after: None });
    assert_eq!(t.send(&token("a")).await, Outcome::Delivered);
    assert_eq!(f.google.tokens(), 2);
}

#[tokio::test]
async fn a_refused_token_request_is_not_repeated_until_the_backoff_passes() {
    let f = fixture(Clock::manual(START_MS)).await;
    let t = f.transport();
    f.google
        .token_script
        .lock()
        .unwrap_or_else(|p| p.into_inner())
        .push_back((400, r#"{"error":"invalid_grant"}"#.into()));
    assert_eq!(t.send(&token("a")).await, Outcome::Failed);
    assert_eq!(t.send(&token("a")).await, Outcome::Failed);
    assert_eq!(f.google.tokens(), 1, "negative-cached");
    assert!(f.sends().is_empty());
    f.clock.advance(Duration::from_secs(11));
    assert_eq!(t.send(&token("a")).await, Outcome::Delivered);
    assert_eq!(f.google.tokens(), 2);
}

#[tokio::test]
async fn token_endpoint_outages_are_retryable() {
    let f = fixture(Clock::manual(START_MS)).await;
    let t = f.transport();
    f.google.token_script.lock().unwrap_or_else(|p| p.into_inner()).push_back((503, String::new()));
    assert_eq!(t.send(&token("a")).await, Outcome::Retry { after: None });
    let again = t.send(&token("a")).await;
    assert!(
        matches!(again, Outcome::Retry { after: Some(d) } if d <= Duration::from_secs(10) && d > Duration::ZERO),
        "the backoff is reported as the retry delay: {again:?}"
    );
    assert_eq!(f.google.tokens(), 1);
}

#[tokio::test]
async fn slow_responses_time_out_as_retries() {
    let f = fixture(Clock::manual(START_MS)).await;
    let t = f.transport_with(|c| c.request_timeout = Duration::from_millis(300));
    assert_eq!(t.send(&token("a")).await, Outcome::Delivered);
    f.google.send_delay_ms.store(2_000, Ordering::SeqCst);
    let started = std::time::Instant::now();
    assert_eq!(t.send(&token("a")).await, Outcome::Retry { after: None });
    assert!(started.elapsed() < Duration::from_millis(1_500));
}

#[tokio::test]
async fn an_untrusted_certificate_is_refused() {
    let f = fixture(Clock::manual(START_MS)).await;
    let t = f.transport_with(|c| c.roots = None);
    assert_eq!(t.send(&token("a")).await, Outcome::Retry { after: None });
    assert!(f.server.recorded().is_empty(), "nothing was sent over an unverified connection");
}

#[test]
fn service_account_files_load_and_never_debug_print_the_key() {
    common::provider();
    let dir = std::env::temp_dir().join(format!("aether-push-sa-{}", std::process::id()));
    let _ = std::fs::create_dir_all(&dir);
    let path = dir.join("sa.json");
    let pem = key().to_pkcs8_pem(LineEnding::LF).unwrap_or_else(|e| panic!("pem: {e}"));
    let json = serde_json::json!({"type":"service_account","project_id":PROJECT,"private_key":pem.as_str(),"client_email":EMAIL});
    let _ = std::fs::write(&path, serde_json::to_vec(&json).unwrap_or_default());
    let sa = ServiceAccount::from_file(&path).unwrap_or_else(|e| panic!("load: {e}"));
    assert_eq!(sa.project_id(), PROJECT);
    assert_eq!(sa.client_email(), EMAIL);
    assert_eq!(sa.token_uri(), aether_push::DEFAULT_TOKEN_URI);
    let dbg = format!("{sa:?}");
    assert!(dbg.contains("<redacted>") && !dbg.contains("PRIVATE"), "{dbg}");
    let _ = std::fs::remove_dir_all(&dir);
    assert!(matches!(ServiceAccount::from_file(dir.join("missing.json")), Err(aether_push::PushError::Read { .. })));
}

#[tokio::test]
async fn pusher_clears_unregistered_tokens_and_retries_after_rate_limits() {
    let f = fixture(Clock::system()).await;
    let transport: Arc<dyn PushTransport> = Arc::new(f.transport_with(|_| {}));
    let gone: Arc<Mutex<Vec<(Ulid, u8)>>> = Arc::default();
    let g = gone.clone();
    let pusher = Pusher::new(
        PusherConfig::default(),
        Transports { fcm: Some(transport), unifiedpush: None },
        Box::new(move |user, device| g.lock().unwrap_or_else(|p| p.into_inner()).push((user, device))),
        Clock::system(),
    )
    .unwrap_or_else(|e| panic!("pusher: {e}"));

    let alice = Ulid::new();
    f.google.script_send(
        404,
        vec![],
        r#"{"error":{"code":404,"status":"NOT_FOUND","details":[{"errorCode":"UNREGISTERED"}]}}"#,
    );
    pusher.wake(alice, 2, token("stale-token"));
    assert!(eventually(|| pusher.stats().gone == 1).await, "{:?}", pusher.stats());
    assert_eq!(*gone.lock().unwrap_or_else(|p| p.into_inner()), vec![(alice, 2)]);

    let bob = Ulid::new();
    f.google.script_send(429, vec![("retry-after", "1")], "");
    let started = std::time::Instant::now();
    pusher.wake(bob, 1, token("busy-token"));
    assert!(eventually(|| pusher.stats().delivered == 1).await, "{:?}", pusher.stats());
    assert!(started.elapsed() >= Duration::from_millis(950), "Retry-After: 1 was honoured");
    let s = pusher.stats();
    assert_eq!((s.retried, s.attempts, s.failed), (1, 3, 0));
    assert_eq!(f.sends().len(), 3);
}
