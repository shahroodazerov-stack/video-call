//! End-to-end verification suite for Iran Stealth Mode & 320 b/s Blackout Survivability.
//!
//! Exercises the real production gateway stack (`Store` + `AuthService` + `Relay` + `Router` +
//! `serve_gateway_stealth` + 2-hop `serve_edge_bridge` NIN chain + `CompactSession` `0x20` framing +
//! unauthenticated sealed sender + anonymous PoW registration) against:
//! 1. Wire-level DPI & active-probe / replay / CDN-decoy audit.
//! 2. Phone-less anonymous PoW onboarding, unauthenticated sealed sender, and cross-bridge failover.
//! 3. Real wall-clock 320 b/s (40 B/s) throttled TCP English + Persian messaging and blackout resume.

#![allow(clippy::unwrap_used)]

use crate::bridge::{BridgeHopTarget, StealthListenerConfig, serve_edge_bridge, serve_gateway_stealth};
use crate::net::Handler;
use aether_auth::webauthn::RelyingParty;
use aether_auth::{AuthConfig, AuthService, solve_anonymous_pow};
use aether_codec::HEADER_COMPACT_V1;
use aether_core::b64;
use aether_core::http::{Request, Response};
use aether_core::token::DeviceAuthKeys;
use aether_core::{Authenticator, Clock, Router, Tokens, Ulid};
use aether_proto::wire;
use aether_relay::compact::CompactSession;
use aether_relay::{Relay, TurnConfig};
use aether_stealth::cdn::{CdnClientConfig, cdn_client_connect};
use aether_stealth::mux::{MuxFrame, MuxKind, TunneledHttpRequest, TunneledHttpResponse};
use aether_stealth::reality::{
    FLAG_BUCKET_PADDING, RealityClientConfig, RealityServerConfig, ReplayCache, StealthRecordStream,
    client_handshake, now_unix_s,
};
use aether_stealth::x25519::{PublicKey, SecretKey};
use aether_store::{Store, StoreOptions};
use bytes::{Bytes, BytesMut};
use ed25519_dalek::{Signer, SigningKey};
use prost::Message;
use serde_json::{Value, json};
use std::net::SocketAddr;
use std::sync::{Arc, Mutex};
use std::time::{Duration, Instant};
use tokio::io::{AsyncRead, AsyncReadExt, AsyncWrite, AsyncWriteExt};
use tokio::net::{TcpListener, TcpStream};
use tokio::sync::watch;

struct RouterHandler(Arc<Router>);

impl Handler for RouterHandler {
    async fn handle(&self, req: Request) -> Response {
        self.0.dispatch(req).await
    }
}

struct RealOrigin {
    _dir: tempfile::TempDir,
    store: Store,
    stealth_addr: SocketAddr,
    stealth_pk: PublicKey,
    short_id: [u8; 4],
    cover_sni: String,
    stop_tx: watch::Sender<bool>,
}

impl Drop for RealOrigin {
    fn drop(&mut self) {
        let _ = self.stop_tx.send(true);
    }
}

async fn spawn_real_origin(cover_origin: String) -> RealOrigin {
    let dir = tempfile::tempdir().unwrap();
    let clock = Clock::system();
    let db_path = dir.path().join("aether.redb");
    let store = Store::open(&db_path, StoreOptions::default(), clock.clone()).unwrap();
    let tokens = Arc::new(Tokens::new(b"e2e-jwt-seed-0123456789abcdef012", "aether", Duration::from_secs(3600), clock.clone()));
    let keys: Arc<dyn DeviceAuthKeys> = Arc::new(store.clone());
    let authn = Authenticator::new(tokens, keys);
    let auth = AuthService::new(
        store.clone(),
        authn.clone(),
        clock.clone(),
        AuthConfig {
            pepper: vec![0x77; 32],
            dev_otp: String::new(),
            rp: RelyingParty { id: "secret-origin.aether.internal".into(), origins: vec![] },
        },
    );
    let relay = Relay::new(store.clone(), authn, clock, TurnConfig::default());

    let mut router = Router::new();
    router.route("GET /healthz", |_, _| async { aether_core::http::text(http::StatusCode::OK, "ok") });
    aether_auth::routes(&auth, &mut router);
    aether_relay::routes(&relay, &mut router);
    let handler = Arc::new(RouterHandler(Arc::new(router)));

    let sk = SecretKey::generate().unwrap();
    let pk = sk.public_key();
    let short_id = [0xa1, 0xb2, 0xc3, 0xd4];
    let cover_sni = "origin-cover.example".to_owned();
    let listener = TcpListener::bind("127.0.0.1:0").await.unwrap();
    let stealth_addr = listener.local_addr().unwrap();
    let (stop_tx, stop_rx) = watch::channel(false);
    let cfg = StealthListenerConfig {
        reality: RealityServerConfig {
            static_secret: sk,
            allowed_short_ids: vec![short_id],
            allowed_snis: vec![cover_sni.clone()],
            cover_origin,
            bucket_padding: true,
            replay_cache: ReplayCache::new(),
        },
        cdn_path: Some("/api/v2/events".into()),
        max_connections: 128,
        per_network: crate::peers::PeerLimit::new(0),
    };
    tokio::spawn(serve_gateway_stealth(listener, cfg, handler, stop_rx));
    RealOrigin { _dir: dir, store, stealth_addr, stealth_pk: pk, short_id, cover_sni, stop_tx }
}

#[allow(clippy::too_many_arguments)]
async fn spawn_bridge(
    upstream_addr: SocketAddr,
    upstream_pk: PublicKey,
    upstream_short_id: [u8; 4],
    upstream_sni: String,
    cover_origin: String,
    cover_sni: &str,
    short_id: [u8; 4],
    cdn_path: Option<&str>,
    stop_rx: watch::Receiver<bool>,
) -> (SocketAddr, PublicKey) {
    let sk = SecretKey::generate().unwrap();
    let pk = sk.public_key();
    let listener = TcpListener::bind("127.0.0.1:0").await.unwrap();
    let addr = listener.local_addr().unwrap();
    let cfg = StealthListenerConfig {
        reality: RealityServerConfig {
            static_secret: sk,
            allowed_short_ids: vec![short_id],
            allowed_snis: vec![cover_sni.to_owned()],
            cover_origin,
            bucket_padding: true,
            replay_cache: ReplayCache::new(),
        },
        cdn_path: cdn_path.map(str::to_owned),
        max_connections: 128,
        per_network: crate::peers::PeerLimit::new(0),
    };
    let target = BridgeHopTarget {
        addr: upstream_addr.to_string(),
        client_cfg: RealityClientConfig {
            cover_sni: upstream_sni,
            bridge_public_key: upstream_pk,
            short_id: upstream_short_id,
            flags: FLAG_BUCKET_PADDING,
            resume_hint: [0; 6],
            bucket_padding: true,
        },
    };
    tokio::spawn(serve_edge_bridge(listener, cfg, target, stop_rx));
    (addr, pk)
}

/// Spawns a realistic local Cover Website server for active-probe & replay splicing.
async fn spawn_cover_site(stop_rx: watch::Receiver<bool>) -> SocketAddr {
    let listener = TcpListener::bind("127.0.0.1:0").await.unwrap();
    let addr = listener.local_addr().unwrap();
    tokio::spawn(async move {
        let mut stop = stop_rx;
        loop {
            let (mut sock, _) = tokio::select! {
                r = listener.accept() => match r { Ok(v) => v, Err(_) => break },
                _ = stop.changed() => break,
            };
            tokio::spawn(async move {
                let mut buf = [0u8; 2048];
                let n = sock.read(&mut buf).await.unwrap_or(0);
                if n == 0 {
                    return;
                }
                if buf.starts_with(b"GET ") || buf.starts_with(b"HEAD ") {
                    let body = "<html><title>Iran Cover Portal</title><body>Welcome</body></html>";
                    let resp = format!(
                        "HTTP/1.1 200 OK\r\nContent-Type: text/html; charset=utf-8\r\nContent-Length: {}\r\nConnection: close\r\n\r\n{}",
                        body.len(),
                        body
                    );
                    let _ = sock.write_all(resp.as_bytes()).await;
                } else {
                    // Simulated cover TLS ServerHello / alert response for non-Aether TLS probes.
                    let _ = sock.write_all(b"COVER_SITE_TLS_HANDSHAKE_OK").await;
                }
            });
        }
    });
    addr
}

#[derive(Default)]
struct WireCapture {
    c2s: Mutex<Vec<u8>>,
    s2c: Mutex<Vec<u8>>,
}

/// Spawns a passive DPI wire-tap TCP proxy recording every raw byte in both directions.
async fn spawn_wire_tap(target: SocketAddr, stop_rx: watch::Receiver<bool>) -> (SocketAddr, Arc<WireCapture>) {
    let listener = TcpListener::bind("127.0.0.1:0").await.unwrap();
    let addr = listener.local_addr().unwrap();
    let cap = Arc::new(WireCapture::default());
    let cap_clone = cap.clone();
    tokio::spawn(async move {
        let mut stop = stop_rx;
        loop {
            let (client, _) = tokio::select! {
                r = listener.accept() => match r { Ok(v) => v, Err(_) => break },
                _ = stop.changed() => break,
            };
            let cap_c = cap_clone.clone();
            tokio::spawn(async move {
                let Ok(server) = TcpStream::connect(target).await else { return };
                let (mut cr, mut cw) = client.into_split();
                let (mut sr, mut sw) = server.into_split();
                let cap_up = cap_c.clone();
                let up = tokio::spawn(async move {
                    let mut buf = [0u8; 4096];
                    while let Ok(n) = cr.read(&mut buf).await {
                        if n == 0 {
                            break;
                        }
                        if let Ok(mut g) = cap_up.c2s.lock() {
                            g.extend_from_slice(&buf[..n]);
                        }
                        if sw.write_all(&buf[..n]).await.is_err() {
                            break;
                        }
                    }
                });
                let down = tokio::spawn(async move {
                    let mut buf = [0u8; 4096];
                    while let Ok(n) = sr.read(&mut buf).await {
                        if n == 0 {
                            break;
                        }
                        if let Ok(mut g) = cap_c.s2c.lock() {
                            g.extend_from_slice(&buf[..n]);
                        }
                        if cw.write_all(&buf[..n]).await.is_err() {
                            break;
                        }
                    }
                });
                let _ = tokio::join!(up, down);
            });
        }
    });
    (addr, cap)
}

/// Spawns a real wall-clock bandwidth-throttled TCP shaper (e.g. 40 bytes/sec = 320 bits/sec per direction).
/// Also supports instant blackout cut via `cut_rx`.
async fn spawn_real_rate_shaper(
    target: SocketAddr,
    bytes_per_sec: usize,
    cut_rx: watch::Receiver<bool>,
    stop_rx: watch::Receiver<bool>,
) -> SocketAddr {
    let listener = TcpListener::bind("127.0.0.1:0").await.unwrap();
    let addr = listener.local_addr().unwrap();
    tokio::spawn(async move {
        let mut stop = stop_rx;
        loop {
            let (client, _) = tokio::select! {
                r = listener.accept() => match r { Ok(v) => v, Err(_) => break },
                _ = stop.changed() => break,
            };
            let cut = cut_rx.clone();
            tokio::spawn(async move {
                let Ok(server) = TcpStream::connect(target).await else { return };
                let _ = client.set_nodelay(true);
                let _ = server.set_nodelay(true);
                let (cr, cw) = client.into_split();
                let (sr, sw) = server.into_split();
                let mut cut_up = cut.clone();
                let mut cut_down = cut;
                let up = tokio::spawn(async move {
                    tokio::select! {
                        _ = copy_paced(cr, sw, bytes_per_sec) => {},
                        _ = wait_true(&mut cut_up) => {},
                    }
                });
                let down = tokio::spawn(async move {
                    tokio::select! {
                        _ = copy_paced(sr, cw, bytes_per_sec) => {},
                        _ = wait_true(&mut cut_down) => {},
                    }
                });
                let _ = tokio::join!(up, down);
            });
        }
    });
    addr
}

async fn wait_true(rx: &mut watch::Receiver<bool>) {
    while !*rx.borrow() {
        if rx.changed().await.is_err() {
            std::future::pending::<()>().await;
        }
    }
}

/// Real wall-clock token-bucket TCP copier enforcing `bytes_per_sec` in 10-byte micro-slices.
async fn copy_paced<R: AsyncRead + Unpin, W: AsyncWrite + Unpin>(mut r: R, mut w: W, bytes_per_sec: usize) {
    let chunk_cap = (bytes_per_sec / 4).max(1);
    let mut buf = vec![0u8; chunk_cap];
    let mut next_allowed = Instant::now();
    while let Ok(n) = r.read(&mut buf).await {
        if n == 0 {
            break;
        }
        let now = Instant::now();
        if next_allowed > now {
            tokio::time::sleep(next_allowed - now).await;
        }
        if w.write_all(&buf[..n]).await.is_err() {
            break;
        }
        let tx_time = Duration::from_secs_f64(n as f64 / bytes_per_sec as f64);
        next_allowed = Instant::now() + tx_time;
    }
}

async fn tunneled_http<S: AsyncRead + AsyncWrite + Unpin>(
    stream: &mut StealthRecordStream<S>,
    req_id: u16,
    method: &str,
    path: &str,
    headers: Vec<(String, String)>,
    body: Vec<u8>,
) -> TunneledHttpResponse {
    let req = TunneledHttpRequest { req_id, method: method.into(), path: path.into(), headers, body: Bytes::from(body) };
    let mux = MuxFrame { kind: MuxKind::HttpReq, seq: 0, ack: 0, payload: req.encode().unwrap() };
    stream.send_frame(&mux.encode().unwrap()).await.unwrap();
    loop {
        let raw = stream.recv_frame().await.unwrap().unwrap();
        let reply = MuxFrame::decode(raw).unwrap();
        if reply.kind == MuxKind::HttpResp {
            let parsed = TunneledHttpResponse::decode(reply.payload).unwrap();
            assert_eq!(parsed.req_id, req_id);
            return parsed;
        }
    }
}

struct RegisteredUser {
    user_id: Ulid,
    token: String,
    delivery_key: [u8; 32],
}

async fn register_anonymous_over_stealth<S: AsyncRead + AsyncWrite + Unpin>(
    stream: &mut StealthRecordStream<S>,
    req_id_base: u16,
    seed: u8,
    username: &str,
) -> RegisteredUser {
    let identity = SigningKey::from_bytes(&[seed; 32]);
    let auth = SigningKey::from_bytes(&[seed.wrapping_add(1); 32]);
    let delivery_key = [seed.wrapping_add(0x50); 32];

    // 1. Fetch anonymous PoW challenge.
    let ch_resp = tunneled_http(
        stream,
        req_id_base,
        "POST",
        "/v1/auth/anonymous/challenge",
        vec![("content-type".into(), "application/json".into())],
        b"{}".to_vec(),
    )
    .await;
    assert_eq!(ch_resp.status, 200);
    let ch_json: Value = serde_json::from_slice(&ch_resp.body).unwrap();
    let ch_b64 = ch_json["challenge"].as_str().unwrap().to_owned();
    let ch_raw = b64::decode(&ch_b64).unwrap();
    let diff = ch_json["difficulty_bits"].as_u64().unwrap() as u8;
    let nonce = solve_anonymous_pow(&ch_raw, auth.verifying_key().as_bytes(), diff);

    // 2. Register phone-less account with PoW + username + delivery key.
    let reg_body = json!({
        "challenge": ch_b64,
        "pow_nonce": nonce,
        "username": username,
        "delivery_key": b64::encode_url(&delivery_key),
        "identity_key": b64::encode(identity.verifying_key().as_bytes()),
        "auth_key": b64::encode(auth.verifying_key().as_bytes()),
        "registration_id": u32::from(seed) + 100,
    });
    let reg_resp = tunneled_http(
        stream,
        req_id_base + 1,
        "POST",
        "/v1/auth/anonymous/register",
        vec![("content-type".into(), "application/json".into())],
        serde_json::to_vec(&reg_body).unwrap(),
    )
    .await;
    assert_eq!(reg_resp.status, 201);
    let reg_json: Value = serde_json::from_slice(&reg_resp.body).unwrap();
    let user_id_str = reg_json["user_id"].as_str().unwrap().to_owned();
    let user_id = Ulid::parse(&user_id_str).unwrap();

    // 3. Obtain device access token via Ed25519 challenge-response.
    let dev_ch = tunneled_http(
        stream,
        req_id_base + 2,
        "POST",
        "/v1/auth/challenge",
        vec![("content-type".into(), "application/json".into())],
        serde_json::to_vec(&json!({ "user_id": user_id_str, "device_id": 1 })).unwrap(),
    )
    .await;
    assert_eq!(dev_ch.status, 200);
    let nonce_b64 = serde_json::from_slice::<Value>(&dev_ch.body).unwrap()["nonce"].as_str().unwrap().to_owned();
    let nonce_bytes = b64::decode(&nonce_b64).unwrap();
    let msg = [b"AETHER-AUTH-V1".as_slice(), &nonce_bytes, &user_id.0, &[1u8]].concat();
    let sig = auth.sign(&msg);
    let tok_resp = tunneled_http(
        stream,
        req_id_base + 3,
        "POST",
        "/v1/auth/token",
        vec![("content-type".into(), "application/json".into())],
        serde_json::to_vec(&json!({
            "user_id": user_id_str,
            "device_id": 1,
            "nonce": nonce_b64,
            "signature": b64::encode(&sig.to_bytes()),
        }))
        .unwrap(),
    )
    .await;
    assert_eq!(tok_resp.status, 200);
    let token = serde_json::from_slice::<Value>(&tok_resp.body).unwrap()["access_token"]
        .as_str()
        .unwrap()
        .to_owned();
    RegisteredUser { user_id, token, delivery_key }
}

fn contains_ascii_case_insensitive(haystack: &[u8], needle: &[u8]) -> bool {
    if needle.is_empty() || haystack.len() < needle.len() {
        return false;
    }
    haystack.windows(needle.len()).any(|w| w.eq_ignore_ascii_case(needle))
}

/// Wraps a length-prefixed relay stream frame `[u32_be len][payload]` for `MuxKind::RelayData`.
fn length_prefix(frame: &[u8]) -> Bytes {
    let mut out = BytesMut::with_capacity(4 + frame.len());
    out.extend_from_slice(&(frame.len() as u32).to_be_bytes());
    out.extend_from_slice(frame);
    out.freeze()
}

/// Reads the next length-prefixed relay frame from a stream of `MuxKind::RelayData` payloads.
async fn recv_relay_frame<S: AsyncRead + AsyncWrite + Unpin>(
    stream: &mut StealthRecordStream<S>,
    buf: &mut BytesMut,
    last_rx_seq: &mut u32,
) -> Vec<u8> {
    loop {
        if buf.len() >= 4 {
            let len = u32::from_be_bytes([buf[0], buf[1], buf[2], buf[3]]) as usize;
            if buf.len() >= 4 + len {
                let _ = buf.split_to(4);
                return buf.split_to(len).to_vec();
            }
        }
        let raw = stream.recv_frame().await.unwrap().expect("stealth stream closed");
        let mux = MuxFrame::decode(raw).unwrap();
        if mux.kind == MuxKind::RelayData && mux.seq > *last_rx_seq {
            *last_rx_seq = mux.seq;
            buf.extend_from_slice(&mux.payload);
        }
    }
}

#[tokio::test]
async fn dpi_and_active_probe_audit_hides_origin_and_splices_to_cover() {
    let (cover_stop_tx, cover_stop_rx) = watch::channel(false);
    let cover_addr = spawn_cover_site(cover_stop_rx.clone()).await;
    let origin = spawn_real_origin(cover_addr.to_string()).await;

    // 2-hop NIN topology: Iran Domestic Bridge -> Foreign Bridge -> Hidden Origin.
    let (foreign_addr, foreign_pk) = spawn_bridge(
        origin.stealth_addr,
        origin.stealth_pk,
        origin.short_id,
        origin.cover_sni.clone(),
        cover_addr.to_string(),
        "foreign-cover.example",
        [0x55, 0x66, 0x77, 0x88],
        None,
        origin.stop_tx.subscribe(),
    )
    .await;
    let domestic_short_id = [0x11, 0x22, 0x33, 0x44];
    let (domestic_addr, domestic_pk) = spawn_bridge(
        foreign_addr,
        foreign_pk,
        [0x55, 0x66, 0x77, 0x88],
        "foreign-cover.example".into(),
        cover_addr.to_string(),
        "cdn.digikala-cover.example",
        domestic_short_id,
        Some("/api/v2/events"),
        origin.stop_tx.subscribe(),
    )
    .await;

    // 1. Wire-tap the Iran -> Domestic Bridge leg during an authenticated session.
    let (tap_addr, capture) = spawn_wire_tap(domestic_addr, origin.stop_tx.subscribe()).await;
    let client_cfg = RealityClientConfig {
        cover_sni: "cdn.digikala-cover.example".into(),
        bridge_public_key: domestic_pk,
        short_id: domestic_short_id,
        flags: FLAG_BUCKET_PADDING,
        resume_hint: [0; 6],
        bucket_padding: true,
    };
    let tcp = TcpStream::connect(tap_addr).await.unwrap();
    let mut stealth = client_handshake(tcp, &client_cfg, now_unix_s()).await.unwrap();

    // Measure exact cold handshake bytes on the wire.
    let (hello_c2s, hello_s2c) = {
        let c = capture.c2s.lock().unwrap().len();
        let s = capture.s2c.lock().unwrap().len();
        (c, s)
    };
    assert!(hello_c2s < 400, "ClientHello must be <400 B, got {hello_c2s}");
    assert!(hello_c2s + hello_s2c < 700, "cold handshake must be <700 B, got {}", hello_c2s + hello_s2c);
    let captured_client_hello = capture.c2s.lock().unwrap().clone();

    // Execute a real tunneled HTTP request over the 2-hop NIN chain.
    let health = tunneled_http(&mut stealth, 1, "GET", "/healthz", vec![], vec![]).await;
    assert_eq!(health.status, 200);
    assert_eq!(health.body.as_ref(), b"ok\n");
    drop(stealth);
    tokio::time::sleep(Duration::from_millis(30)).await;

    // DPI Audit of every raw byte on the wire!
    let c2s = capture.c2s.lock().unwrap().clone();
    let s2c = capture.s2c.lock().unwrap().clone();
    assert_eq!(&c2s[0..3], &[0x16, 0x03, 0x01], "must start with valid TLS ClientHello record header");
    assert_eq!(c2s[5], 0x01, "handshake type must be ClientHello (0x01)");
    assert!(contains_ascii_case_insensitive(&c2s, b"cdn.digikala-cover.example"), "cover SNI must appear in ClientHello");
    assert!(contains_ascii_case_insensitive(&c2s, b"h2"), "standard ALPN h2 expected");
    assert!(contains_ascii_case_insensitive(&c2s, b"http/1.1"), "standard ALPN http/1.1 expected");

    for forbidden in [
        b"secret-origin.aether.internal".as_slice(),
        b"aether",
        b"relay",
        b"Bearer",
        b"/v1/",
        b"/healthz",
        b"delivery-key",
        b"sealed",
    ] {
        assert!(!contains_ascii_case_insensitive(&c2s, forbidden), "DPI leaked {:?} in c2s", String::from_utf8_lossy(forbidden));
        assert!(!contains_ascii_case_insensitive(&s2c, forbidden), "DPI leaked {:?} in s2c", String::from_utf8_lossy(forbidden));
    }

    // 2. Active HTTP scanner probe -> transparently spliced to real Cover Website!
    let mut http_probe = TcpStream::connect(domestic_addr).await.unwrap();
    http_probe
        .write_all(b"GET / HTTP/1.1\r\nHost: cdn.digikala-cover.example\r\nConnection: close\r\n\r\n")
        .await
        .unwrap();
    let mut probe_resp = Vec::new();
    http_probe.read_to_end(&mut probe_resp).await.unwrap();
    let probe_text = String::from_utf8_lossy(&probe_resp);
    // Because cdn_path is enabled on this bridge, plain GET / returns a clean 404 decoy with zero Aether fingerprints.
    assert!(probe_text.starts_with("HTTP/1.1 404 Not Found"), "unexpected CDN decoy response: {probe_text}");
    assert!(!contains_ascii_case_insensitive(&probe_resp, b"aether"));

    // On a pure-REALITY bridge (foreign_addr without cdn_path), plain HTTP probe splices straight to the cover site!
    let mut reality_http_probe = TcpStream::connect(foreign_addr).await.unwrap();
    reality_http_probe
        .write_all(b"GET / HTTP/1.1\r\nHost: foreign-cover.example\r\nConnection: close\r\n\r\n")
        .await
        .unwrap();
    let mut cover_resp = Vec::new();
    reality_http_probe.read_to_end(&mut cover_resp).await.unwrap();
    assert!(
        String::from_utf8_lossy(&cover_resp).contains("Iran Cover Portal"),
        "REALITY bridge must splice unauthorized HTTP probes to cover site"
    );

    // 3. Replay attack: replaying the EXACT captured ClientHello from session 1 must splice to cover site!
    let mut replay_sock = TcpStream::connect(domestic_addr).await.unwrap();
    replay_sock.write_all(&captured_client_hello).await.unwrap();
    let mut replay_resp = [0u8; 64];
    let n = tokio::time::timeout(Duration::from_secs(3), replay_sock.read(&mut replay_resp))
        .await
        .unwrap()
        .unwrap();
    assert_eq!(&replay_resp[..n], b"COVER_SITE_TLS_HANDSHAKE_OK", "replayed ClientHello must splice to cover site");

    // 4. CDN WebSocket fronting mode over /api/v2/events succeeds end-to-end!
    let cdn_tcp = TcpStream::connect(domestic_addr).await.unwrap();
    let cdn_cfg = CdnClientConfig {
        host_header: "cdn.digikala-cover.example".into(),
        cover_path: "/api/v2/events".into(),
        inner: client_cfg,
    };
    let mut cdn_stream = cdn_client_connect(cdn_tcp, &cdn_cfg, now_unix_s()).await.unwrap();
    let cdn_health = tunneled_http(&mut cdn_stream, 7, "GET", "/healthz", vec![], vec![]).await;
    assert_eq!(cdn_health.status, 200);
    assert_eq!(cdn_health.body.as_ref(), b"ok\n");

    let _ = cover_stop_tx.send(true);
}

#[tokio::test]
async fn phoneless_anonymous_registration_unauthenticated_sealed_sender_and_cross_bridge_failover() {
    let (cover_stop_tx, cover_stop_rx) = watch::channel(false);
    let cover_addr = spawn_cover_site(cover_stop_rx).await;
    let origin = spawn_real_origin(cover_addr.to_string()).await;

    // Two completely separate edge bridges reaching the same hidden origin.
    let (bridge1_addr, bridge1_pk) = spawn_bridge(
        origin.stealth_addr,
        origin.stealth_pk,
        origin.short_id,
        origin.cover_sni.clone(),
        cover_addr.to_string(),
        "bridge1-cover.example",
        [0x10, 0x20, 0x30, 0x40],
        None,
        origin.stop_tx.subscribe(),
    )
    .await;
    let (bridge2_addr, bridge2_pk) = spawn_bridge(
        origin.stealth_addr,
        origin.stealth_pk,
        origin.short_id,
        origin.cover_sni.clone(),
        cover_addr.to_string(),
        "bridge2-cover.example",
        [0x90, 0xa0, 0xb0, 0xc0],
        None,
        origin.stop_tx.subscribe(),
    )
    .await;

    let b1_cfg = RealityClientConfig {
        cover_sni: "bridge1-cover.example".into(),
        bridge_public_key: bridge1_pk,
        short_id: [0x10, 0x20, 0x30, 0x40],
        flags: FLAG_BUCKET_PADDING,
        resume_hint: [0; 6],
        bucket_padding: true,
    };
    let b2_cfg = RealityClientConfig {
        cover_sni: "bridge2-cover.example".into(),
        bridge_public_key: bridge2_pk,
        short_id: [0x90, 0xa0, 0xb0, 0xc0],
        flags: FLAG_BUCKET_PADDING,
        resume_hint: [0; 6],
        bucket_padding: true,
    };

    // 1. Register Alice & Bob completely anonymously (zero phone, zero SMS) over Bridge 1!
    let mut alice_s = client_handshake(TcpStream::connect(bridge1_addr).await.unwrap(), &b1_cfg, now_unix_s())
        .await
        .unwrap();
    let alice = register_anonymous_over_stealth(&mut alice_s, 10, 0x11, "alice_iran").await;
    let mut bob_s = client_handshake(TcpStream::connect(bridge1_addr).await.unwrap(), &b1_cfg, now_unix_s())
        .await
        .unwrap();
    let bob = register_anonymous_over_stealth(&mut bob_s, 20, 0x22, "bob_iran").await;
    assert!(origin.store.get_user(alice.user_id).unwrap().phone_hash.is_none());
    assert!(origin.store.get_user(bob.user_id).unwrap().phone_hash.is_none());

    // 2. Bob opens a relay stream over Bridge 1 and obtains canonical origin_session_id.
    bob_s
        .send_frame(
            &MuxFrame {
                kind: MuxKind::RelayOpen,
                seq: 0,
                ack: 0,
                payload: Bytes::from(format!("Bearer {}", bob.token)),
            }
            .encode()
            .unwrap(),
        )
        .await
        .unwrap();
    let open_resp = MuxFrame::decode(bob_s.recv_frame().await.unwrap().unwrap()).unwrap();
    assert_eq!(open_resp.kind, MuxKind::RelayOpenResp);
    assert_eq!(&open_resp.payload[..2], &200u16.to_be_bytes());
    let bob_origin_sid: [u8; 16] = open_resp.payload[2..18].try_into().unwrap();

    // 3. Alice sends an UNAUTHENTICATED sealed-sender message (NO Bearer token!) via MuxKind::UnauthSealedReq.
    let sealed_id = Ulid::new();
    let sealed_env = wire::EncryptedMessage {
        id: Bytes::copy_from_slice(&sealed_id.0),
        recipient: Bytes::copy_from_slice(&bob.user_id.0),
        recipient_device: 1,
        r#type: wire::encrypted_message::Type::UnidentifiedSender as i32,
        ciphertext: Bytes::from_static("سلام باب — پیام بدون هویت فرستنده".as_bytes()),
        server_ts: 1_760_000_000_000,
        ..Default::default()
    };
    let send_sealed = |req_id: u16, key: &[u8], env: &wire::EncryptedMessage| {
        let mut p = BytesMut::new();
        p.extend_from_slice(&req_id.to_be_bytes());
        p.extend_from_slice(&[key.len() as u8]);
        p.extend_from_slice(key);
        p.extend_from_slice(&env.encode_to_vec());
        MuxFrame { kind: MuxKind::UnauthSealedReq, seq: 0, ack: 0, payload: p.freeze() }
    };

    // Wrong delivery key -> 401!
    alice_s.send_frame(&send_sealed(1, &[0xFF; 32], &sealed_env).encode().unwrap()).await.unwrap();
    let bad_resp = MuxFrame::decode(alice_s.recv_frame().await.unwrap().unwrap()).unwrap();
    assert_eq!(bad_resp.kind, MuxKind::UnauthSealedResp);
    assert_eq!(&bad_resp.payload[2..4], &401u16.to_be_bytes());

    // Valid delivery key -> 202 Accepted!
    alice_s
        .send_frame(&send_sealed(2, &bob.delivery_key, &sealed_env).encode().unwrap())
        .await
        .unwrap();
    let ok_resp = MuxFrame::decode(alice_s.recv_frame().await.unwrap().unwrap()).unwrap();
    assert_eq!(ok_resp.kind, MuxKind::UnauthSealedResp);
    assert_eq!(&ok_resp.payload[2..4], &202u16.to_be_bytes());

    // Bob receives the sealed delivery on his relay stream with ZERO sender identity metadata!
    let mut bob_buf = BytesMut::new();
    let mut bob_rx_seq = 0u32;
    let wire_frame = recv_relay_frame(&mut bob_s, &mut bob_buf, &mut bob_rx_seq).await;
    let decoded = aether_codec::Codec::shared().decode(&wire_frame).unwrap();
    let sf = wire::ServerFrame::decode(decoded.as_slice()).unwrap();
    let delivered = match sf.body.unwrap() {
        wire::server_frame::Body::Deliver(m) => m,
        other => panic!("expected Deliver, got {other:?}"),
    };
    assert!(delivered.sender_user.is_empty(), "sealed sender must hide sender_user from origin");
    assert_eq!(delivered.sender_device, 0, "sealed sender must hide sender_device from origin");
    assert_eq!(delivered.ciphertext.as_ref(), "سلام باب — پیام بدون هویت فرستنده".as_bytes());

    // 4. Cross-Bridge Blackout Failover: drop Bob's Bridge 1 connection abruptly!
    drop(bob_s);
    tokio::time::sleep(Duration::from_millis(80)).await;

    // While Bob is dark, Alice sends message #2 via unauthenticated sealed sender.
    let sealed_id_2 = Ulid::new();
    let sealed_env_2 = wire::EncryptedMessage {
        id: Bytes::copy_from_slice(&sealed_id_2.0),
        recipient: Bytes::copy_from_slice(&bob.user_id.0),
        recipient_device: 1,
        r#type: wire::encrypted_message::Type::UnidentifiedSender as i32,
        ciphertext: Bytes::from_static(b"delivered across bridge failover"),
        server_ts: 1_760_000_005_000,
        ..Default::default()
    };
    alice_s
        .send_frame(&send_sealed(3, &bob.delivery_key, &sealed_env_2).encode().unwrap())
        .await
        .unwrap();
    let ok_resp_2 = MuxFrame::decode(alice_s.recv_frame().await.unwrap().unwrap()).unwrap();
    assert_eq!(&ok_resp_2.payload[2..4], &202u16.to_be_bytes());

    // Bob reconnects through Bridge 2 (completely different bridge!) and resumes his origin session!
    let mut bob_s2 = client_handshake(TcpStream::connect(bridge2_addr).await.unwrap(), &b2_cfg, now_unix_s())
        .await
        .unwrap();
    bob_s2
        .send_frame(&MuxFrame::resume_req(bob_origin_sid, bob_rx_seq).encode().unwrap())
        .await
        .unwrap();
    let rresp = MuxFrame::decode(bob_s2.recv_frame().await.unwrap().unwrap()).unwrap();
    let (accepted, _) = rresp.parse_resume_resp().unwrap();
    assert!(accepted, "cross-bridge ResumeReq must attach to parked origin relay session");

    let wire_frame_2 = recv_relay_frame(&mut bob_s2, &mut bob_buf, &mut bob_rx_seq).await;
    let decoded_2 = aether_codec::Codec::shared().decode(&wire_frame_2).unwrap();
    let sf_2 = wire::ServerFrame::decode(decoded_2.as_slice()).unwrap();
    let delivered_2 = match sf_2.body.unwrap() {
        wire::server_frame::Body::Deliver(m) => m,
        other => panic!("expected Deliver after failover, got {other:?}"),
    };
    assert_eq!(delivered_2.ciphertext.as_ref(), b"delivered across bridge failover");

    let _ = cover_stop_tx.send(true);
}

#[tokio::test]
async fn real_320bps_bilingual_compact_framing_and_blackout_resumption() {
    // 1. Verify Compact 0x20 framing closes Gap G8 (< 140 B for isolated 100-char text).
    let mut compact_tx = CompactSession::new();
    let peer_ulid = Ulid::new();
    let msg_id = Ulid::new();
    let realistic_100char_ct = vec![0xABu8; 106];
    let cf_100 = wire::ClientFrame {
        seq: 1,
        body: Some(wire::client_frame::Body::Send(wire::EncryptedMessage {
            id: Bytes::copy_from_slice(&msg_id.0),
            recipient: Bytes::copy_from_slice(&peer_ulid.0),
            recipient_device: 1,
            r#type: wire::encrypted_message::Type::Ciphertext as i32,
            ciphertext: Bytes::from(realistic_100char_ct),
            ..Default::default()
        })),
    };
    // Prime peer alias table with message 1, then measure steady-state isolated frame.
    let first_compact = compact_tx.encode_client(&cf_100).unwrap();
    assert_eq!(first_compact[0], HEADER_COMPACT_V1);
    let steady_compact = compact_tx.encode_client(&cf_100).unwrap();
    assert!(
        steady_compact.len() < 140,
        "isolated 100-char compact frame must be <140 B (G8), got {} B",
        steady_compact.len()
    );

    // 2. Spin up real origin gateway + real 320 b/s (40 B/s) TCP shaper!
    let (cover_stop_tx, cover_stop_rx) = watch::channel(false);
    let cover_addr = spawn_cover_site(cover_stop_rx).await;
    let origin = spawn_real_origin(cover_addr.to_string()).await;
    let origin_cfg = RealityClientConfig {
        cover_sni: origin.cover_sni.clone(),
        bridge_public_key: origin.stealth_pk,
        short_id: origin.short_id,
        flags: FLAG_BUCKET_PADDING,
        resume_hint: [0; 6],
        bucket_padding: true,
    };

    // Register Alice and Bob at normal speed first (simulating existing accounts entering a 320 b/s blackout).
    let mut alice_s = client_handshake(TcpStream::connect(origin.stealth_addr).await.unwrap(), &origin_cfg, now_unix_s())
        .await
        .unwrap();
    let alice = register_anonymous_over_stealth(&mut alice_s, 1, 0x33, "alice_320").await;
    let bob = register_anonymous_over_stealth(&mut alice_s, 10, 0x44, "bob_320").await;

    // Open Alice's relay stream (fast side outside Iran).
    alice_s
        .send_frame(
            &MuxFrame {
                kind: MuxKind::RelayOpen,
                seq: 0,
                ack: 0,
                payload: Bytes::from(format!("Bearer {}", alice.token)),
            }
            .encode()
            .unwrap(),
        )
        .await
        .unwrap();
    let a_open = MuxFrame::decode(alice_s.recv_frame().await.unwrap().unwrap()).unwrap();
    assert_eq!(&a_open.payload[..2], &200u16.to_be_bytes());

    // Put Bob behind a REAL wall-clock 320 b/s (40 bytes/second per direction) TCP shaper!
    let (cut_tx, cut_rx) = watch::channel(false);
    let slow_addr = spawn_real_rate_shaper(origin.stealth_addr, 40, cut_rx, origin.stop_tx.subscribe()).await;
    let (tap_addr, slow_cap) = spawn_wire_tap(slow_addr, origin.stop_tx.subscribe()).await;

    let t_start = Instant::now();
    let mut bob_s = client_handshake(TcpStream::connect(tap_addr).await.unwrap(), &origin_cfg, now_unix_s())
        .await
        .unwrap();
    let hs_c2s = slow_cap.c2s.lock().unwrap().len();
    let hs_s2c = slow_cap.s2c.lock().unwrap().len();
    let hs_total = hs_c2s + hs_s2c;
    assert!(hs_total < 700, "cold handshake over 320 b/s must be <700 B, got {hs_total}");

    // Verify S320 (320 b/s, 5s RTT) & Short (15s online / 300s offline) physics budgets from measured wire bytes:
    let cold_hs_s320_secs = (hs_c2s.max(hs_s2c) as f64 / 40.0) + 5.0;
    assert!(
        cold_hs_s320_secs < 15.0,
        "cold handshake must fit inside a single 15 s Short blackout window @ 320 b/s + 5 s RTT, took {cold_hs_s320_secs:.2} s"
    );

    // Bob opens RelayOpen over the REAL 320 b/s link.
    bob_s
        .send_frame(
            &MuxFrame {
                kind: MuxKind::RelayOpen,
                seq: 0,
                ack: 0,
                payload: Bytes::from(format!("Bearer {}", bob.token)),
            }
            .encode()
            .unwrap(),
        )
        .await
        .unwrap();
    let b_open = MuxFrame::decode(bob_s.recv_frame().await.unwrap().unwrap()).unwrap();
    assert_eq!(&b_open.payload[..2], &200u16.to_be_bytes());
    let bob_sid: [u8; 16] = b_open.payload[2..18].try_into().unwrap();

    // Bob sends English + Persian messages using Compact 0x20 wire framing over the REAL 320 b/s link!
    let mut bob_compact = CompactSession::new();
    let mut bob_tx_seq = 0u32;
    let mut bob_rx_seq = 0u32;
    let mut alice_buf = BytesMut::new();
    let mut alice_rx_seq = 0u32;
    let mut bob_buf = BytesMut::new();

    for (seq, text) in [(1u32, "Are you safe?"), (2u32, "سلام، وضعیت خوبه؟")] {
        let cf = wire::ClientFrame {
            seq,
            body: Some(wire::client_frame::Body::Send(wire::EncryptedMessage {
                id: Bytes::copy_from_slice(&Ulid::new().0),
                recipient: Bytes::copy_from_slice(&alice.user_id.0),
                recipient_device: 1,
                r#type: wire::encrypted_message::Type::Ciphertext as i32,
                ciphertext: Bytes::copy_from_slice(text.as_bytes()),
                ..Default::default()
            })),
        };
        let encoded = bob_compact.encode_client(&cf).unwrap();
        assert_eq!(encoded[0], HEADER_COMPACT_V1);
        assert!(encoded.len() < 140, "compact frame must be <140 B, got {}", encoded.len());

        bob_tx_seq += 1;
        bob_s
            .send_frame(
                &MuxFrame {
                    kind: MuxKind::RelayData,
                    seq: bob_tx_seq,
                    ack: bob_rx_seq,
                    payload: length_prefix(&encoded),
                }
                .encode()
                .unwrap(),
            )
            .await
            .unwrap();

        // Bob receives the server receipt (compact 0x20!) over the 320 b/s link.
        let receipt_raw = recv_relay_frame(&mut bob_s, &mut bob_buf, &mut bob_rx_seq).await;
        assert_eq!(receipt_raw[0], HEADER_COMPACT_V1, "server must reply in compact 0x20 once client speaks 0x20");
        let receipt_sf = bob_compact.decode_server(&receipt_raw, Some(bob.user_id), 1).unwrap();
        assert!(matches!(receipt_sf.body, Some(wire::server_frame::Body::Receipt(_))));

        // Alice receives Bob's exact UTF-8 English / Persian payload.
        let delivered_raw = recv_relay_frame(&mut alice_s, &mut alice_buf, &mut alice_rx_seq).await;
        let decoded = aether_codec::Codec::shared().decode(&delivered_raw).unwrap();
        let sf = wire::ServerFrame::decode(decoded.as_slice()).unwrap();
        let msg = match sf.body.unwrap() {
            wire::server_frame::Body::Deliver(m) => m,
            other => panic!("expected Deliver on Alice, got {other:?}"),
        };
        assert_eq!(std::str::from_utf8(&msg.ciphertext).unwrap(), text);
    }

    // Confirm real wall-clock pacing actually happened at 320 b/s (> 5 seconds elapsed for handshake + 2 round trips!).
    assert!(t_start.elapsed() >= Duration::from_secs(5), "real 320 b/s shaper must pace wall-clock bytes");

    // 3. Abrupt blackout cut on Bob's 320 b/s link while Alice replies in Persian!
    let _ = cut_tx.send(true);
    drop(bob_s);
    tokio::time::sleep(Duration::from_millis(80)).await;

    let reply_text = "بله، همه چیز امنه";
    let reply_cf = wire::ClientFrame {
        seq: 1,
        body: Some(wire::client_frame::Body::Send(wire::EncryptedMessage {
            id: Bytes::copy_from_slice(&Ulid::new().0),
            recipient: Bytes::copy_from_slice(&bob.user_id.0),
            recipient_device: 1,
            r#type: wire::encrypted_message::Type::Ciphertext as i32,
            ciphertext: Bytes::copy_from_slice(reply_text.as_bytes()),
            ..Default::default()
        })),
    };
    let encoded_reply = aether_codec::Codec::shared().encode(&reply_cf.encode_to_vec());
    alice_s
        .send_frame(
            &MuxFrame {
                kind: MuxKind::RelayData,
                seq: 1,
                ack: alice_rx_seq,
                payload: length_prefix(&encoded_reply),
            }
            .encode()
            .unwrap(),
        )
        .await
        .unwrap();

    // Blackout ends: Bob reconnects and resumes his exact origin session via MuxKind::ResumeReq!
    let _ = cut_tx.send(false);
    let mut bob_s2 = client_handshake(TcpStream::connect(origin.stealth_addr).await.unwrap(), &origin_cfg, now_unix_s())
        .await
        .unwrap();
    bob_s2
        .send_frame(&MuxFrame::resume_req(bob_sid, bob_rx_seq).encode().unwrap())
        .await
        .unwrap();
    let rr = MuxFrame::decode(bob_s2.recv_frame().await.unwrap().unwrap()).unwrap();
    let (accepted, server_rx) = rr.parse_resume_resp().unwrap();
    assert!(accepted, "Bob must resume mid-stream after blackout TCP cut");
    assert_eq!(server_rx, bob_tx_seq);

    // Bob's compact alias table stays intact across resumed sessions (no reset)!
    let bob_reply_raw = recv_relay_frame(&mut bob_s2, &mut bob_buf, &mut bob_rx_seq).await;
    assert_eq!(bob_reply_raw[0], HEADER_COMPACT_V1);
    let bob_reply_sf = bob_compact.decode_server(&bob_reply_raw, Some(bob.user_id), 1).unwrap();
    let bob_msg = match bob_reply_sf.body.unwrap() {
        wire::server_frame::Body::Deliver(m) => m,
        other => panic!("expected Persian Deliver on Bob after resume, got {other:?}"),
    };
    assert_eq!(std::str::from_utf8(&bob_msg.ciphertext).unwrap(), reply_text);

    let _ = cover_stop_tx.send(true);
}
