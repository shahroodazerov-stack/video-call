//! Resource efficiency & RAM/CPU regression suite for `backend-rs`.
//!
//! Enforces hard ceilings on:
//! 1. Fixed 128 KiB rotating Bloom `ReplayCache` (vs. unbounded/4 MiB HashMap).
//! 2. `StealthRecordStream` scratch buffer shrink-to-zero after bursts and on idle.
//! 3. Two-tier hot-to-hibernated `ResumableStore` across 1,000+ parked stealth sessions,
//!    verifying immediate channel/task drop and seamless hibernated blackout resume.
//! 4. `AETHER_PROFILE=micro` and `AETHER_ROLE=bridge` single-thread & buffer ceiling presets.

#![allow(clippy::unwrap_used)]

use crate::bridge::{
    ResumableLimits, ResumableStore, StealthListenerConfig, StealthRuntimeLimits, serve_gateway_stealth_with_limits,
};
use crate::config::{self, Profile, Role};
use crate::net::Handler;
use aether_stealth::mux::{MuxFrame, MuxKind, ResumeBuffer};
use aether_stealth::reality::{
    AcceptOutcome, FLAG_BUCKET_PADDING, IDLE_SCRATCH_CAP, RealityClientConfig, RealityServerConfig, ReplayCache,
    client_handshake, now_unix_s, server_accept,
};
use aether_stealth::x25519::SecretKey;
use bytes::Bytes;
use std::collections::HashMap;
use std::sync::Arc;
use std::time::{Duration, Instant};
use tokio::net::{TcpListener, TcpStream};
use tokio::sync::watch;

#[test]
fn replay_cache_fixed_128kib_footprint_and_epoch_rotation() {
    let cache = ReplayCache::new();
    let footprint = cache.approx_memory_bytes();
    assert!(footprint <= 140 * 1024, "ReplayCache must stay fixed under 140 KiB (~128 KiB Bloom), got {footprint} B");

    let t0 = 1_750_000_000u64;
    let mut keys = Vec::with_capacity(2_000);
    let mut accepted = 0usize;
    for i in 0..2_000u32 {
        let mut key = [0u8; 32];
        key[0..4].copy_from_slice(&i.to_le_bytes());
        key[12..16].copy_from_slice(&(i.wrapping_mul(0x9E37_79B9)).to_le_bytes());
        key[24..28].copy_from_slice(&(i ^ 0xA5A5_5A5A).to_le_bytes());
        if cache.check_and_insert(key, t0) {
            accepted += 1;
            keys.push(key);
        }
    }
    assert!(accepted >= 1_995, "fresh key false-positive rate must stay negligible ({accepted}/2000)");

    // Every recorded key is strictly rejected within the active window and across one epoch rollover (240 s).
    for key in &keys {
        assert!(!cache.check_and_insert(*key, t0 + 10));
        assert!(!cache.check_and_insert(*key, t0 + 240));
    }

    // Two full epochs later (480 s), old keys age out cleanly with zero heap growth.
    assert!(cache.check_and_insert(keys[0], t0 + 480));
    assert_eq!(cache.approx_memory_bytes(), footprint, "ReplayCache memory must remain strictly constant");
}

#[tokio::test]
async fn stealth_record_stream_shrinks_after_bursts_and_on_idle() {
    let sk = SecretKey::generate().unwrap();
    let pk = sk.public_key();
    let server_cfg = RealityServerConfig {
        static_secret: sk,
        allowed_short_ids: vec![[1, 2, 3, 4]],
        allowed_snis: vec!["cover.example".into()],
        cover_origin: "127.0.0.1:1".into(),
        bucket_padding: true,
        replay_cache: ReplayCache::new(),
    };
    let client_cfg = RealityClientConfig {
        cover_sni: "cover.example".into(),
        bridge_public_key: pk,
        short_id: [1, 2, 3, 4],
        flags: FLAG_BUCKET_PADDING,
        resume_hint: [0; 6],
        bucket_padding: true,
    };

    let (c_io, s_io) = tokio::io::duplex(64 * 1024);
    let now = now_unix_s();
    let (c_res, s_res) =
        tokio::join!(client_handshake(c_io, &client_cfg, now), server_accept(s_io, &server_cfg, now, None));
    let mut client = c_res.unwrap();
    let mut server = match s_res.unwrap() {
        AcceptOutcome::Authenticated { stream, .. } => *stream,
        AcceptOutcome::Probe { .. } => panic!("expected authenticated stream"),
    };

    // Large 12 KiB burst (> IDLE_SCRATCH_CAP) must NOT stay pinned in either stream's scratch buffer.
    let big = vec![0x5Au8; 12_000];
    let (send_r, recv_r) = tokio::join!(client.send_frame(&big), server.recv_frame());
    send_r.unwrap();
    assert_eq!(recv_r.unwrap().unwrap().as_ref(), big.as_slice());
    assert_eq!(client.scratch_capacity_bytes(), 0, "sender must release scratch buffer immediately after >2 KiB burst");
    assert_eq!(
        server.scratch_capacity_bytes(),
        0,
        "receiver must release scratch buffer immediately after >2 KiB burst"
    );

    // Small steady-state frames stay bounded <= 2 * IDLE_SCRATCH_CAP and shrink to 0 on idle.
    let small = b"compact-frame-120b";
    let (s2, r2) = tokio::join!(client.send_frame(small), server.recv_frame());
    s2.unwrap();
    assert_eq!(r2.unwrap().unwrap().as_ref(), small);
    assert!(client.scratch_capacity_bytes() <= IDLE_SCRATCH_CAP * 2);
    assert!(server.scratch_capacity_bytes() <= IDLE_SCRATCH_CAP * 2);

    client.shrink_idle();
    server.shrink_idle();
    assert_eq!(client.scratch_capacity_bytes(), 0);
    assert_eq!(server.scratch_capacity_bytes(), 0);
}

#[test]
fn resumable_store_hibernates_1000_sessions_under_strict_replay_ceiling() {
    let cap_bytes = 64 * 1024;
    let limits = ResumableLimits::micro(cap_bytes);
    let store = ResumableStore::with_limits(limits);
    let base = Instant::now();
    let mut channel_guards = Vec::with_capacity(1_000);

    for i in 0..1_000u32 {
        let mut sid = [0u8; 16];
        sid[0..4].copy_from_slice(&i.to_be_bytes());
        let mut resume = ResumeBuffer::new();
        resume.record_outbound(Bytes::from(vec![0xABu8; 4096]));
        // Older entries parked slightly earlier so deterministic eviction hibernates oldest first.
        let parked_at = base.checked_sub(Duration::from_millis(u64::from(1_000 - i))).unwrap_or(base);
        channel_guards.push(store.park_test_session(sid, resume, parked_at));
    }

    let stats = store.stats();
    assert_eq!(stats.hot_count, limits.max_hot_sessions, "hot tier must stay capped at micro ceiling");
    assert_eq!(stats.hibernated_count, 1_000 - limits.max_hot_sessions);
    assert!(
        stats.total_replay_bytes <= cap_bytes,
        "global replay pool must never exceed {cap_bytes} B across 1,000 parked sessions, got {}",
        stats.total_replay_bytes
    );

    // Every hibernated session must have dropped its live gateway channels immediately (zero zombie tasks).
    let closed_channels = channel_guards.iter().filter(|(_, gw_tx)| gw_tx.is_closed()).count();
    assert_eq!(
        closed_channels,
        1_000 - limits.max_hot_sessions,
        "hibernated sessions must drop live relay channels immediately"
    );
}

struct EchoRelayGateway;

impl Handler for EchoRelayGateway {
    async fn handle(&self, req: aether_core::http::Request) -> aether_core::http::Response {
        if req.uri().path() == "/v1/relay/stream"
            && req.headers().get(http::header::AUTHORIZATION).and_then(|v| v.to_str().ok())
                == Some("Bearer hibernated-token")
        {
            return http::Response::new(req.into_body());
        }
        aether_core::http::status(http::StatusCode::UNAUTHORIZED)
    }
}

#[tokio::test]
async fn hibernated_stealth_session_reattaches_and_replays_losslessly() {
    let sk = SecretKey::generate().unwrap();
    let pk = sk.public_key();
    let listener = TcpListener::bind("127.0.0.1:0").await.unwrap();
    let addr = listener.local_addr().unwrap();
    let (stop_tx, stop_rx) = watch::channel(false);

    let cfg = StealthListenerConfig {
        reality: RealityServerConfig {
            static_secret: sk,
            allowed_short_ids: vec![[0x10, 0x20, 0x30, 0x40]],
            allowed_snis: vec!["micro-cover.example".into()],
            cover_origin: "127.0.0.1:1".into(),
            bucket_padding: true,
            replay_cache: ReplayCache::new(),
        },
        cdn_path: None,
        max_connections: 32,
        per_network: crate::peers::PeerLimit::new(0),
    };
    // Force immediate hibernation on disconnect (max_hot_sessions = 0): zero live relay tasks while disconnected!
    let runtime_limits = StealthRuntimeLimits {
        socket_buf_bytes: Some(16 * 1024),
        resumable: ResumableLimits { max_hot_sessions: 0, ..ResumableLimits::micro(64 * 1024) },
        ..StealthRuntimeLimits::default()
    };
    let server_task = tokio::spawn(serve_gateway_stealth_with_limits(
        listener,
        cfg,
        Arc::new(EchoRelayGateway),
        runtime_limits,
        stop_rx,
    ));

    let client_cfg = RealityClientConfig {
        cover_sni: "micro-cover.example".into(),
        bridge_public_key: pk,
        short_id: [0x10, 0x20, 0x30, 0x40],
        flags: FLAG_BUCKET_PADDING,
        resume_hint: [0; 6],
        bucket_padding: true,
    };

    // 1. Connect, open relay stream, exchange message 1, then drop TCP (immediately hibernated!).
    let mut s1 = client_handshake(TcpStream::connect(addr).await.unwrap(), &client_cfg, now_unix_s()).await.unwrap();
    let open =
        MuxFrame { kind: MuxKind::RelayOpen, seq: 0, ack: 0, payload: Bytes::from_static(b"Bearer hibernated-token") };
    s1.send_frame(&open.encode().unwrap()).await.unwrap();
    let open_resp = MuxFrame::decode(s1.recv_frame().await.unwrap().unwrap()).unwrap();
    assert_eq!(&open_resp.payload[..2], &200u16.to_be_bytes());
    let sid: [u8; 16] = open_resp.payload[2..18].try_into().unwrap();

    let msg1 = MuxFrame { kind: MuxKind::RelayData, seq: 1, ack: 0, payload: Bytes::from_static(b"before-sleep") };
    s1.send_frame(&msg1.encode().unwrap()).await.unwrap();
    let echo1 = MuxFrame::decode(s1.recv_frame().await.unwrap().unwrap()).unwrap();
    assert_eq!(echo1.seq, 1);
    assert_eq!(echo1.payload.as_ref(), b"before-sleep");
    drop(s1);
    tokio::time::sleep(Duration::from_millis(50)).await;

    // 2. Reconnect after hibernation with client_last_rx = 0 -> must accept, replay seq 1, and accept new seq 2!
    let mut s2 = client_handshake(TcpStream::connect(addr).await.unwrap(), &client_cfg, now_unix_s()).await.unwrap();
    s2.send_frame(&MuxFrame::resume_req(sid, 0).encode().unwrap()).await.unwrap();
    let rr = MuxFrame::decode(s2.recv_frame().await.unwrap().unwrap()).unwrap();
    let (accepted, server_last_rx) = rr.parse_resume_resp().unwrap();
    assert!(accepted, "hibernated stealth session must re-attach transparently on ResumeReq");
    assert_eq!(server_last_rx, 1);

    let replayed = MuxFrame::decode(s2.recv_frame().await.unwrap().unwrap()).unwrap();
    assert_eq!(replayed.kind, MuxKind::RelayData);
    assert_eq!(replayed.seq, 1);
    assert_eq!(replayed.payload.as_ref(), b"before-sleep");

    let msg2 = MuxFrame { kind: MuxKind::RelayData, seq: 2, ack: 1, payload: Bytes::from_static(b"after-wake") };
    s2.send_frame(&msg2.encode().unwrap()).await.unwrap();
    let echo2 = MuxFrame::decode(s2.recv_frame().await.unwrap().unwrap()).unwrap();
    assert_eq!(echo2.kind, MuxKind::RelayData);
    assert_eq!(echo2.payload.as_ref(), b"after-wake");

    drop(s2);
    let _ = stop_tx.send(true);
    let _ = tokio::time::timeout(Duration::from_secs(2), server_task).await;
}

#[test]
fn micro_profile_and_bridge_role_apply_tight_resource_defaults() {
    let micro_env: HashMap<&str, &str> = HashMap::from([("AETHER_PROFILE", "micro")]);
    let cfg = config::load_from(|k| micro_env.get(k).copied().unwrap_or_default().to_owned()).unwrap();
    assert_eq!(cfg.profile, Profile::Micro);
    assert!(cfg.single_thread);
    assert_eq!(cfg.workers, 1);
    assert_eq!(cfg.blocking_threads, 2);
    assert_eq!(cfg.db_cache_bytes, 2 << 20);
    assert!(!cfg.http3);
    assert_eq!(cfg.tls_buffer_limit, Some(8 << 10));
    assert_eq!(cfg.socket_buf_bytes, Some(16 << 10));
    assert_eq!(cfg.stealth_replay_pool_bytes, 256 << 10);
    assert_eq!(cfg.heap_trim_interval, crate::heap::MICRO_TRIM_INTERVAL);

    // Standard profile leaves rustls default TLS buffers untouched unless explicitly capped.
    let std_cfg = config::load_from(|_| String::new()).unwrap();
    assert_eq!(std_cfg.profile, Profile::Standard);
    assert_eq!(std_cfg.tls_buffer_limit, None);

    // Explicit overrides win over micro defaults.
    let override_env: HashMap<&str, &str> = HashMap::from([
        ("AETHER_PROFILE", "micro"),
        ("AETHER_HTTP3", "true"),
        ("AETHER_WORKERS", "2"),
        ("AETHER_SINGLE_THREAD", "false"),
        ("AETHER_TLS_BUFFER_LIMIT_KB", "32"),
    ]);
    let ov = config::load_from(|k| override_env.get(k).copied().unwrap_or_default().to_owned()).unwrap();
    assert!(ov.http3);
    assert_eq!(ov.workers, 2);
    assert!(!ov.single_thread);
    assert_eq!(ov.tls_buffer_limit, Some(32 << 10));

    // Bridge role defaults to single-thread reactor even without AETHER_PROFILE=micro.
    let bridge_env: HashMap<&str, &str> = HashMap::from([
        ("AETHER_ROLE", "bridge"),
        ("AETHER_BRIDGE_UPSTREAM_ADDR", "127.0.0.1:443"),
        ("AETHER_BRIDGE_UPSTREAM_PUBKEY", "AAAAAAAAAAAAAAAAAAAAAAAAAAAAAAAAAAAAAAAAAAA="),
    ]);
    let br = config::load_from(|k| bridge_env.get(k).copied().unwrap_or_default().to_owned()).unwrap();
    assert_eq!(br.role, Role::Bridge);
    assert!(br.single_thread);
    assert_eq!(br.workers, 1);
}
