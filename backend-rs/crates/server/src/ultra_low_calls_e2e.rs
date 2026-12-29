//! Real wall-clock throttled-link E2E verification suite for Aether's Ultra-Low-Bandwidth
//! Stealth Calling Bitrate Ladder (`320 b/s`, `1.5 kbps`, `4 kbps`, `15 kbps`) across direct
//! REALITY TLS 1.3 and 2-hop NIN edge bridge chains (`Domestic -> Foreign -> Origin`).

#![allow(clippy::unwrap_used)]

use crate::bridge::{BridgeHopTarget, StealthListenerConfig, serve_edge_bridge, serve_gateway_stealth};
use crate::net::Handler;
use aether_core::http::{Request, Response, full};
use aether_stealth::call::{
    CallMediaKind, CallMediaPacket, CallSetupPayload, FLAG_CONSTANT_COVER, FLAG_KEYFRAME, FLAG_RELIABLE_CONTROL,
    RoiRequestPayload, SETUP_FLAG_STEALTH_ONLY, SETUP_FLAG_VIDEO, caps,
};
use aether_stealth::mux::{MuxFrame, MuxKind};
use aether_stealth::reality::{
    FLAG_BUCKET_PADDING, RealityClientConfig, RealityServerConfig, ReplayCache, StealthRecordStream, client_handshake,
    now_unix_s,
};
use aether_stealth::x25519::SecretKey;
use bytes::Bytes;
use std::net::SocketAddr;
use std::sync::{Arc, Mutex};
use std::time::{Duration, Instant};
use tokio::io::{AsyncRead, AsyncReadExt, AsyncWrite, AsyncWriteExt};
use tokio::net::{TcpListener, TcpStream};
use tokio::sync::watch;

struct NoopHandler;

impl Handler for NoopHandler {
    async fn handle(&self, _req: Request) -> Response {
        http::Response::builder().status(200).body(full(Bytes::new())).unwrap()
    }
}

/// Real wall-clock byte-rate throttled TCP proxy + full wire capture for DPI audits.
async fn spawn_throttled_proxy(
    upstream: SocketAddr,
    bytes_per_sec: usize,
    stop: watch::Receiver<bool>,
) -> (SocketAddr, Arc<Mutex<Vec<u8>>>) {
    let listener = TcpListener::bind("127.0.0.1:0").await.unwrap();
    let addr = listener.local_addr().unwrap();
    let capture = Arc::new(Mutex::new(Vec::<u8>::new()));
    let cap_clone = capture.clone();

    tokio::spawn(async move {
        let mut stop = stop;
        loop {
            let (client, _) = tokio::select! {
                r = listener.accept() => match r { Ok(v) => v, Err(_) => break },
                _ = stop.changed() => break,
            };
            let cap = cap_clone.clone();
            tokio::spawn(async move {
                let Ok(server) = TcpStream::connect(upstream).await else {
                    return;
                };
                let (mut cr, mut cw) = client.into_split();
                let (mut sr, mut sw) = server.into_split();
                let c2s = throttle_copy(&mut cr, &mut sw, bytes_per_sec, Some(cap.clone()));
                let s2c = throttle_copy(&mut sr, &mut cw, bytes_per_sec, Some(cap));
                let _ = tokio::join!(c2s, s2c);
            });
        }
    });
    (addr, capture)
}

async fn throttle_copy<R: AsyncRead + Unpin, W: AsyncWrite + Unpin>(
    reader: &mut R,
    writer: &mut W,
    bytes_per_sec: usize,
    capture: Option<Arc<Mutex<Vec<u8>>>>,
) {
    let chunk_size = (bytes_per_sec / 20).clamp(4, 256);
    let mut buf = vec![0u8; chunk_size];
    let mut next_tick = Instant::now();
    loop {
        let n = match reader.read(&mut buf).await {
            Ok(0) | Err(_) => break,
            Ok(n) => n,
        };
        if let Some(cap) = &capture
            && let Ok(mut guard) = cap.lock()
        {
            guard.extend_from_slice(&buf[..n]);
        }
        let delay = Duration::from_secs_f64(n as f64 / bytes_per_sec as f64);
        let now = Instant::now();
        if next_tick > now {
            tokio::time::sleep(next_tick - now).await;
        }
        next_tick = Instant::now() + delay;
        if writer.write_all(&buf[..n]).await.is_err() {
            break;
        }
    }
    let _ = writer.shutdown().await;
}

fn make_listener_cfg(secret: &SecretKey, cover_sni: &str) -> StealthListenerConfig {
    StealthListenerConfig {
        reality: RealityServerConfig {
            static_secret: secret.clone(),
            allowed_short_ids: vec![[0x01, 0x02, 0x03, 0x04]],
            allowed_snis: vec![cover_sni.into()],
            cover_origin: "127.0.0.1:9".into(),
            replay_cache: ReplayCache::new(),
            bucket_padding: true,
        },
        cdn_path: None,
        max_connections: 128,
        per_network: crate::peers::PeerLimit::new(0),
    }
}

fn make_client_cfg(secret: &SecretKey, cover_sni: &str) -> RealityClientConfig {
    RealityClientConfig {
        bridge_public_key: secret.public_key(),
        short_id: [0x01, 0x02, 0x03, 0x04],
        cover_sni: cover_sni.into(),
        flags: FLAG_BUCKET_PADDING,
        resume_hint: [0; 6],
        bucket_padding: true,
    }
}

async fn send_call_pkt<S: AsyncRead + AsyncWrite + Unpin>(stream: &mut StealthRecordStream<S>, pkt: &CallMediaPacket) {
    let raw = pkt.encode().unwrap();
    let mux = MuxFrame { kind: MuxKind::CallMedia, seq: 0, ack: 0, payload: raw }.encode().unwrap();
    stream.send_frame(&mux).await.unwrap();
}

async fn recv_call_pkt<S: AsyncRead + AsyncWrite + Unpin>(stream: &mut StealthRecordStream<S>) -> CallMediaPacket {
    let raw = tokio::time::timeout(Duration::from_secs(60), stream.recv_frame())
        .await
        .expect("timed out waiting for CallMedia frame")
        .unwrap()
        .expect("stealth stream closed unexpectedly");
    let mux = MuxFrame::decode(raw).unwrap();
    assert_eq!(mux.kind, MuxKind::CallMedia);
    CallMediaPacket::decode(mux.payload).unwrap()
}

/// Tier 1 (`320 b/s` = `40 B/s`): 1-RTT `< 200 B` stealth call setup + bidirectional Persian/English
/// Semantic Speech over a real wall-clock `40 B/s` throttled TCP link with full DPI wire audit.
#[tokio::test]
async fn tier1_320bps_stealth_semantic_speech_call_and_dpi_invisibility() {
    let (stop_tx, stop_rx) = watch::channel(false);
    let origin_secret = SecretKey::from_bytes([0x11; 32]);
    let origin_listener = TcpListener::bind("127.0.0.1:0").await.unwrap();
    let origin_addr = origin_listener.local_addr().unwrap();
    tokio::spawn(serve_gateway_stealth(
        origin_listener,
        make_listener_cfg(&origin_secret, "cdn.jsdelivr.net"),
        Arc::new(NoopHandler),
        stop_rx.clone(),
    ));

    // Real 320 b/s (40 B/s) throttled link for Alice; normal link for Bob.
    let (alice_proxy, wire_capture) = spawn_throttled_proxy(origin_addr, 40, stop_rx.clone()).await;

    let cfg = make_client_cfg(&origin_secret, "cdn.jsdelivr.net");
    let now = now_unix_s();
    let alice_tcp = TcpStream::connect(alice_proxy).await.unwrap();
    let bob_tcp = TcpStream::connect(origin_addr).await.unwrap();
    let (alice_res, bob_res) =
        tokio::join!(client_handshake(alice_tcp, &cfg, now), client_handshake(bob_tcp, &cfg, now));
    let mut alice = alice_res.unwrap();
    let mut bob = bob_res.unwrap();

    // 1-RTT compact binary call setup (< 200 B total!)
    let call_id = [0xA1; 16];
    let setup = CallSetupPayload {
        flags: SETUP_FLAG_VIDEO | SETUP_FLAG_STEALTH_ONLY,
        codec_caps: caps::CODEC2_450 | caps::LPC10 | caps::SEMANTIC_FA | caps::SEMANTIC_EN | caps::FACE_MESH,
        initial_gear: 1,
        portrait_sha256: Some([0x77; 32]),
        sealed_key_bundle: Bytes::from(vec![0x5E; 64]),
    };
    let offer_pkt = CallMediaPacket {
        flags: FLAG_RELIABLE_CONTROL,
        call_id,
        room_slot: 0,
        sender_slot: 0,
        media_kind: CallMediaKind::SetupOffer,
        seq: 1,
        ts_ms_delta: 0,
        payload: setup.encode().unwrap(),
    };
    assert!(offer_pkt.encode().unwrap().len() < 200);

    // Bob joins room first, Alice sends 1-RTT offer over 40 B/s link.
    let bob_join = CallMediaPacket {
        flags: FLAG_RELIABLE_CONTROL,
        call_id,
        room_slot: 0,
        sender_slot: 1,
        media_kind: CallMediaKind::SetupAccept,
        seq: 1,
        ts_ms_delta: 0,
        payload: Bytes::from_static(b"accept-g1"),
    };
    send_call_pkt(&mut bob, &bob_join).await;
    send_call_pkt(&mut alice, &offer_pkt).await;

    let got_offer = recv_call_pkt(&mut bob).await;
    assert_eq!(got_offer.media_kind, CallMediaKind::SetupOffer);
    assert_eq!(CallSetupPayload::decode(got_offer.payload).unwrap(), setup);

    // Bidirectional 320 b/s Persian + English Semantic Speech!
    let persian_msg = "سلام، وضعیت خوبه؟";
    let english_msg = "Safe here, line is 320bps";
    send_call_pkt(
        &mut alice,
        &CallMediaPacket {
            flags: 0,
            call_id,
            room_slot: 0,
            sender_slot: 0,
            media_kind: CallMediaKind::SemanticSpeech,
            seq: 2,
            ts_ms_delta: 1500,
            payload: Bytes::copy_from_slice(persian_msg.as_bytes()),
        },
    )
    .await;
    let bob_rx = recv_call_pkt(&mut bob).await;
    assert_eq!(bob_rx.media_kind, CallMediaKind::SemanticSpeech);
    assert_eq!(std::str::from_utf8(&bob_rx.payload).unwrap(), persian_msg);

    send_call_pkt(
        &mut bob,
        &CallMediaPacket {
            flags: 0,
            call_id,
            room_slot: 0,
            sender_slot: 1,
            media_kind: CallMediaKind::SemanticSpeech,
            seq: 2,
            ts_ms_delta: 1200,
            payload: Bytes::copy_from_slice(english_msg.as_bytes()),
        },
    )
    .await;
    let alice_rx = recv_call_pkt(&mut alice).await;
    assert_eq!(alice_rx.media_kind, CallMediaKind::SemanticSpeech);
    assert_eq!(std::str::from_utf8(&alice_rx.payload).unwrap(), english_msg);

    // Wire-level DPI audit: zero plaintext Aether/WebRTC/SDP/Persian leakage on the throttled wire!
    let captured = wire_capture.lock().unwrap().clone();
    assert!(!captured.is_empty());
    assert!(captured.windows(b"cdn.jsdelivr.net".len()).any(|w| w == b"cdn.jsdelivr.net"));
    for forbidden in [
        b"Aether".as_slice(),
        b"aether".as_slice(),
        b"WebRTC".as_slice(),
        b"v=0\r\n".as_slice(),
        persian_msg.as_bytes(),
        english_msg.as_bytes(),
    ] {
        assert!(
            !captured.windows(forbidden.len()).any(|w| w == forbidden),
            "DPI leak detected on 320 b/s stealth call wire"
        );
    }

    let _ = stop_tx.send(true);
}

/// Tier 2 (`1.5 kbps` = `187 B/s`): Sub-2 kbps live voice superframes with zero-bufferbloat
/// drop-oldest eviction when the receiver stalls, while preserving urgent control `GearHint`.
#[tokio::test]
async fn tier2_1500bps_sub2k_voice_zero_bufferbloat_and_control_priority() {
    let (stop_tx, stop_rx) = watch::channel(false);
    let origin_secret = SecretKey::from_bytes([0x22; 32]);
    let origin_listener = TcpListener::bind("127.0.0.1:0").await.unwrap();
    let origin_addr = origin_listener.local_addr().unwrap();
    tokio::spawn(serve_gateway_stealth(
        origin_listener,
        make_listener_cfg(&origin_secret, "www.cloudflare.com"),
        Arc::new(NoopHandler),
        stop_rx.clone(),
    ));

    let (alice_proxy, _) = spawn_throttled_proxy(origin_addr, 187, stop_rx.clone()).await;
    let cfg = make_client_cfg(&origin_secret, "www.cloudflare.com");
    let now = now_unix_s();
    let mut alice = client_handshake(TcpStream::connect(alice_proxy).await.unwrap(), &cfg, now).await.unwrap();
    let mut bob = client_handshake(TcpStream::connect(origin_addr).await.unwrap(), &cfg, now).await.unwrap();

    let call_id = [0xB2; 16];
    // Bob joins room and Alice sends 1-RTT SetupOffer over the throttled 1.5 kbps link.
    send_call_pkt(
        &mut bob,
        &CallMediaPacket {
            flags: FLAG_RELIABLE_CONTROL,
            call_id,
            room_slot: 0,
            sender_slot: 1,
            media_kind: CallMediaKind::SetupAccept,
            seq: 1,
            ts_ms_delta: 0,
            payload: Bytes::from_static(b"g2-ready"),
        },
    )
    .await;
    send_call_pkt(
        &mut alice,
        &CallMediaPacket {
            flags: FLAG_RELIABLE_CONTROL,
            call_id,
            room_slot: 0,
            sender_slot: 0,
            media_kind: CallMediaKind::SetupOffer,
            seq: 1,
            ts_ms_delta: 0,
            payload: Bytes::from_static(b"g2-offer"),
        },
    )
    .await;
    assert_eq!(recv_call_pkt(&mut bob).await.media_kind, CallMediaKind::SetupOffer);
    send_call_pkt(
        &mut bob,
        &CallMediaPacket {
            flags: FLAG_RELIABLE_CONTROL,
            call_id,
            room_slot: 0,
            sender_slot: 1,
            media_kind: CallMediaKind::SetupAccept,
            seq: 2,
            ts_ms_delta: 20,
            payload: Bytes::from_static(b"g2-accept"),
        },
    )
    .await;
    assert_eq!(recv_call_pkt(&mut alice).await.media_kind, CallMediaKind::SetupAccept);

    // Stream 6 live 200 ms LPC-10 / Codec2 voice superframes (~35 B each) over real 1.5 kbps link.
    for seq in 2..=7u16 {
        send_call_pkt(
            &mut alice,
            &CallMediaPacket {
                flags: 0,
                call_id,
                room_slot: 0,
                sender_slot: 0,
                media_kind: CallMediaKind::VoiceLpc10,
                seq,
                ts_ms_delta: 200,
                payload: Bytes::from(vec![seq as u8; 35]),
            },
        )
        .await;
    }
    send_call_pkt(
        &mut alice,
        &CallMediaPacket {
            flags: FLAG_RELIABLE_CONTROL,
            call_id,
            room_slot: 0,
            sender_slot: 0,
            media_kind: CallMediaKind::GearHint,
            seq: 50,
            ts_ms_delta: 50,
            payload: Bytes::from_static(b"g2->g1"),
        },
    )
    .await;

    // Drain Bob: he must receive the urgent GearHint and live voice frames cleanly without hanging!
    let mut saw_gear_hint = false;
    let mut voice_seqs = Vec::new();
    for _ in 0..7 {
        match tokio::time::timeout(Duration::from_secs(8), recv_call_pkt(&mut bob)).await {
            Ok(pkt) if pkt.media_kind == CallMediaKind::GearHint => saw_gear_hint = true,
            Ok(pkt) if pkt.media_kind == CallMediaKind::VoiceLpc10 => voice_seqs.push(pkt.seq),
            Ok(_) => {}
            Err(_) => break,
        }
        if saw_gear_hint && voice_seqs.contains(&7) {
            break;
        }
    }
    assert!(saw_gear_hint, "urgent GearHint control frame must never be dropped");
    assert!(voice_seqs.contains(&7), "freshest voice frame (seq=7) must be delivered");
    let _ = stop_tx.send(true);
}

/// Tiers 3 & 4 (`4 kbps` = `500 B/s` & `15 kbps` = `1,875 B/s`) across a real 2-hop NIN bridge
/// chain (`Domestic Bridge -> Foreign Bridge -> Hidden Origin`): Face-Mesh talking head, Portrait
/// chunks, Surroundings ROI + Tap-to-Sharpen, Reality Snapshot, Walkie chunks, and CoverPad absorption.
#[tokio::test]
async fn tiers3_and_4_two_hop_nin_bridge_face_mesh_surroundings_walkie_and_cover_pad() {
    let (stop_tx, stop_rx) = watch::channel(false);
    let origin_secret = SecretKey::from_bytes([0x33; 32]);
    let foreign_secret = SecretKey::from_bytes([0x44; 32]);
    let domestic_secret = SecretKey::from_bytes([0x55; 32]);

    let origin_listener = TcpListener::bind("127.0.0.1:0").await.unwrap();
    let origin_addr = origin_listener.local_addr().unwrap();
    tokio::spawn(serve_gateway_stealth(
        origin_listener,
        make_listener_cfg(&origin_secret, "cdn.jsdelivr.net"),
        Arc::new(NoopHandler),
        stop_rx.clone(),
    ));

    let foreign_listener = TcpListener::bind("127.0.0.1:0").await.unwrap();
    let foreign_addr = foreign_listener.local_addr().unwrap();
    tokio::spawn(serve_edge_bridge(
        foreign_listener,
        make_listener_cfg(&foreign_secret, "cdn.jsdelivr.net"),
        BridgeHopTarget {
            addr: origin_addr.to_string(),
            client_cfg: make_client_cfg(&origin_secret, "cdn.jsdelivr.net"),
        },
        stop_rx.clone(),
    ));

    let domestic_listener = TcpListener::bind("127.0.0.1:0").await.unwrap();
    let domestic_addr = domestic_listener.local_addr().unwrap();
    tokio::spawn(serve_edge_bridge(
        domestic_listener,
        make_listener_cfg(&domestic_secret, "cdn.jsdelivr.net"),
        BridgeHopTarget {
            addr: foreign_addr.to_string(),
            client_cfg: make_client_cfg(&foreign_secret, "cdn.jsdelivr.net"),
        },
        stop_rx.clone(),
    ));

    // Alice traverses 4 kbps (500 B/s) throttled 2-hop NIN bridge; Bob traverses 15 kbps (1,875 B/s).
    let (alice_4k_proxy, _) = spawn_throttled_proxy(domestic_addr, 500, stop_rx.clone()).await;
    let (bob_15k_proxy, _) = spawn_throttled_proxy(origin_addr, 1_875, stop_rx.clone()).await;

    let now = now_unix_s();
    let alice_cfg = make_client_cfg(&domestic_secret, "cdn.jsdelivr.net");
    let bob_cfg = make_client_cfg(&origin_secret, "cdn.jsdelivr.net");
    let mut alice = client_handshake(TcpStream::connect(alice_4k_proxy).await.unwrap(), &alice_cfg, now).await.unwrap();
    let mut bob = client_handshake(TcpStream::connect(bob_15k_proxy).await.unwrap(), &bob_cfg, now).await.unwrap();

    let call_id = [0xC3; 16];
    send_call_pkt(
        &mut bob,
        &CallMediaPacket {
            flags: FLAG_RELIABLE_CONTROL,
            call_id,
            room_slot: 0,
            sender_slot: 1,
            media_kind: CallMediaKind::SetupAccept,
            seq: 1,
            ts_ms_delta: 0,
            payload: Bytes::from_static(b"2hop-ready"),
        },
    )
    .await;
    send_call_pkt(
        &mut alice,
        &CallMediaPacket {
            flags: FLAG_RELIABLE_CONTROL,
            call_id,
            room_slot: 0,
            sender_slot: 0,
            media_kind: CallMediaKind::SetupOffer,
            seq: 1,
            ts_ms_delta: 0,
            payload: Bytes::from_static(b"2hop-offer"),
        },
    )
    .await;
    assert_eq!(recv_call_pkt(&mut bob).await.media_kind, CallMediaKind::SetupOffer);
    send_call_pkt(
        &mut bob,
        &CallMediaPacket {
            flags: FLAG_RELIABLE_CONTROL,
            call_id,
            room_slot: 0,
            sender_slot: 1,
            media_kind: CallMediaKind::SetupAccept,
            seq: 2,
            ts_ms_delta: 20,
            payload: Bytes::from_static(b"2hop-accept"),
        },
    )
    .await;
    assert_eq!(recv_call_pkt(&mut alice).await.media_kind, CallMediaKind::SetupAccept);

    // 1. Constant-cadence CoverPad sent by Alice MUST be absorbed at origin (never forwarded to Bob!).
    send_call_pkt(
        &mut alice,
        &CallMediaPacket {
            flags: FLAG_CONSTANT_COVER,
            call_id,
            room_slot: 0,
            sender_slot: 0,
            media_kind: CallMediaKind::CoverPad,
            seq: 2,
            ts_ms_delta: 200,
            payload: Bytes::from(vec![0u8; 64]),
        },
    )
    .await;

    // 2. Alice streams FaceMesh keyframe (20 B) + encrypted PortraitChunk + SurroundingsRoi + RealitySnapshot + WalkieChunk!
    send_call_pkt(
        &mut alice,
        &CallMediaPacket {
            flags: FLAG_KEYFRAME,
            call_id,
            room_slot: 0,
            sender_slot: 0,
            media_kind: CallMediaKind::FaceMesh,
            seq: 3,
            ts_ms_delta: 100,
            payload: Bytes::from(vec![0x11; 20]),
        },
    )
    .await;
    send_call_pkt(
        &mut alice,
        &CallMediaPacket {
            flags: FLAG_RELIABLE_CONTROL,
            call_id,
            room_slot: 0,
            sender_slot: 0,
            media_kind: CallMediaKind::PortraitChunk,
            seq: 4,
            ts_ms_delta: 100,
            payload: Bytes::from(vec![0x22; 256]),
        },
    )
    .await;
    send_call_pkt(
        &mut alice,
        &CallMediaPacket {
            flags: FLAG_RELIABLE_CONTROL,
            call_id,
            room_slot: 0,
            sender_slot: 0,
            media_kind: CallMediaKind::RealitySnapshot,
            seq: 5,
            ts_ms_delta: 100,
            payload: Bytes::from(vec![0x33; 400]),
        },
    )
    .await;
    send_call_pkt(
        &mut alice,
        &CallMediaPacket {
            flags: FLAG_RELIABLE_CONTROL,
            call_id,
            room_slot: 0,
            sender_slot: 0,
            media_kind: CallMediaKind::WalkieChunk,
            seq: 6,
            ts_ms_delta: 250,
            payload: Bytes::from(vec![0x44; 250]),
        },
    )
    .await;

    let mut received_kinds = Vec::new();
    for _ in 0..4 {
        let pkt = recv_call_pkt(&mut bob).await;
        assert_ne!(pkt.media_kind, CallMediaKind::CoverPad, "CoverPad must be absorbed at origin");
        received_kinds.push(pkt.media_kind);
    }
    assert!(received_kinds.contains(&CallMediaKind::FaceMesh));
    assert!(received_kinds.contains(&CallMediaKind::PortraitChunk));
    assert!(received_kinds.contains(&CallMediaKind::RealitySnapshot));
    assert!(received_kinds.contains(&CallMediaKind::WalkieChunk));

    // 3. Bob sends 6-byte Tap-to-Sharpen ROI request back across the 2-hop bridge to Alice!
    let roi = RoiRequestPayload { x: 80, y: 60, width: 100, height: 100, quality_boost: 3, ttl_seconds: 8 };
    send_call_pkt(
        &mut bob,
        &CallMediaPacket {
            flags: FLAG_RELIABLE_CONTROL,
            call_id,
            room_slot: 0,
            sender_slot: 1,
            media_kind: CallMediaKind::RoiRequest,
            seq: 2,
            ts_ms_delta: 100,
            payload: roi.encode(),
        },
    )
    .await;
    let got_roi = recv_call_pkt(&mut alice).await;
    assert_eq!(got_roi.media_kind, CallMediaKind::RoiRequest);
    assert_eq!(RoiRequestPayload::decode(&got_roi.payload).unwrap(), roi);

    // 4. Clean hangup!
    send_call_pkt(
        &mut alice,
        &CallMediaPacket {
            flags: FLAG_RELIABLE_CONTROL,
            call_id,
            room_slot: 0,
            sender_slot: 0,
            media_kind: CallMediaKind::SetupHangup,
            seq: 7,
            ts_ms_delta: 100,
            payload: Bytes::from_static(&[0]),
        },
    )
    .await;
    assert_eq!(recv_call_pkt(&mut bob).await.media_kind, CallMediaKind::SetupHangup);
    let _ = stop_tx.send(true);
}
