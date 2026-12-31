//! Session-level tests ported from Go's `relay_test.go` and `calls/signal_test.go`, driven over the stream
//! transport in process.

use crate::conn::{ChannelBody, Conn};
use crate::{Relay, TurnConfig};
use aether_codec::Codec;
use aether_core::{Authenticator, Clock, Principal, Tokens, Ulid};
use aether_proto::Message;
use aether_proto::wire::{self, call_signal, client_frame, server_error::Code, server_frame};
use aether_store::{Device, Registration, Store, StoreOptions, User};
use bytes::{Buf, Bytes, BytesMut};
use http_body_util::BodyExt;
use std::sync::Arc;
use std::time::Duration;
use tokio::sync::mpsc;

struct Env {
    relay: Arc<Relay>,
    store: Store,
}

fn env_with(clock: Clock, turn: TurnConfig) -> Env {
    env_opts(clock, turn, StoreOptions { durability: aether_store::Durability::Eventual, ..StoreOptions::default() })
}

fn env_opts(clock: Clock, turn: TurnConfig, opts: StoreOptions) -> Env {
    let store = Store::open_temporary_with(opts, clock.clone()).expect("store");
    let tokens = Arc::new(Tokens::new(&[3; 32], "t", Duration::from_secs(60), clock.clone()));
    let authn = Authenticator::new(tokens, Arc::new(store.clone()));
    Env { relay: Relay::new(store.clone(), authn, clock, turn), store }
}

fn env() -> Env {
    env_with(Clock::system(), TurnConfig::default())
}

/// Registers a user with `devices` devices (ids 1..=n).
async fn user(e: &Env, phone: u8, devices: u8) -> Ulid {
    let id = Ulid::new();
    let dev =
        |d: u8| Device { user_id: id, device_id: d, auth_key: vec![d; 32], registration_id: 7, ..Device::default() };
    e.store
        .register(Registration {
            user: User { id, phone_hash: Some(vec![phone; 32]), ..User::default() },
            identity_key: vec![5; 32],
            identity_agreement: None,
            primary: dev(1),
        })
        .await
        .expect("register");
    for d in 2..=devices {
        e.store.add_device(dev(d)).await.expect("device");
    }
    id
}

/// A `pending` time after every test message is deliverable and before the 30-day default expiry.
fn soon() -> i64 {
    Clock::system().now_ms().max(1_800_000_000_000) + 1000
}

fn p(user: Ulid, device: u8) -> Principal {
    Principal { user_id: user, device_id: device }
}

struct Client {
    tx: mpsc::Sender<Bytes>,
    body: ChannelBody,
    buf: BytesMut,
    next_seq: u32,
}

impl Client {
    async fn send(&mut self, mut cf: wire::ClientFrame) -> u32 {
        if cf.seq == 0 {
            self.next_seq += 1;
            cf.seq = self.next_seq;
        }
        self.send_raw(&Codec::shared().encode(&cf.encode_to_vec())).await;
        cf.seq
    }

    async fn send_raw(&mut self, codec_frame: &[u8]) {
        let mut b = (codec_frame.len() as u32).to_be_bytes().to_vec();
        b.extend_from_slice(codec_frame);
        self.tx.send(Bytes::from(b)).await.expect("send");
    }

    /// The next server frame, or None after 300 ms of silence / when the session ended.
    async fn recv(&mut self) -> Option<wire::ServerFrame> {
        self.recv_within(Duration::from_millis(300)).await
    }

    async fn recv_within(&mut self, wait: Duration) -> Option<wire::ServerFrame> {
        loop {
            if self.buf.len() >= 4 {
                let n = u32::from_be_bytes(self.buf[..4].try_into().unwrap()) as usize;
                if self.buf.len() >= 4 + n {
                    self.buf.advance(4);
                    let f = self.buf.split_to(n);
                    let payload = Codec::shared().decode(&f).expect("codec");
                    return Some(wire::ServerFrame::decode(&payload[..]).expect("server frame"));
                }
            }
            match tokio::time::timeout(wait, self.body.frame()).await {
                Ok(Some(Ok(f))) => self.buf.extend_from_slice(&f.into_data().unwrap()),
                _ => return None,
            }
        }
    }

    /// Sends `body` and returns (frames before the ack, the acking frame).
    async fn request(&mut self, body: client_frame::Body) -> (Vec<wire::ServerFrame>, wire::ServerFrame) {
        let seq = self.send(wire::ClientFrame { seq: 0, body: Some(body) }).await;
        let mut early = Vec::new();
        loop {
            let f = self.recv_within(Duration::from_secs(2)).await.expect("reply");
            if f.ack_seq.contains(&seq) {
                return (early, f);
            }
            early.push(f);
        }
    }

    /// Drains frames until 300 ms of silence.
    async fn all(&mut self) -> Vec<wire::ServerFrame> {
        let mut v = Vec::new();
        while let Some(f) = self.recv().await {
            v.push(f);
        }
        v
    }
}

/// Opens a session and completes the ping handshake; returns the client and frames that arrived before the pong.
async fn connect(e: &Env, who: Principal) -> (Client, Vec<wire::ServerFrame>) {
    let (tx, rx) = mpsc::channel(64);
    let req = http::Request::new(aether_core::http::boxed(ChannelBody { rx }));
    let (conn, body) = Conn::stream(req);
    let live = e.relay.bus().subscribe(who.user_id, who.device_id);
    tokio::spawn(e.relay.clone().run(who, live, conn, None, "stream"));
    let mut c = Client { tx, body, buf: BytesMut::new(), next_seq: 0 };
    let (early, pong) = c.request(client_frame::Body::Ping(wire::Ping { client_ts: 1 })).await;
    assert!(matches!(pong.body, Some(server_frame::Body::Pong(wire::Pong { client_ts: 1, .. }))));
    (c, early)
}

fn msg(to: Ulid, device: u32, text: &'static [u8]) -> wire::EncryptedMessage {
    wire::EncryptedMessage {
        id: Bytes::copy_from_slice(&Ulid::new().0),
        sender_user: Bytes::from(vec![0xee; 16]),
        sender_device: 9,
        recipient: Bytes::copy_from_slice(&to.0),
        recipient_device: device,
        r#type: 1,
        ciphertext: Bytes::from_static(text),
        ..Default::default()
    }
}

fn receipt(f: &wire::ServerFrame) -> &wire::ServerReceipt {
    match &f.body {
        Some(server_frame::Body::Receipt(r)) => r,
        other => panic!("expected receipt, got {other:?}"),
    }
}

fn delivered(f: &wire::ServerFrame) -> &wire::EncryptedMessage {
    match &f.body {
        Some(server_frame::Body::Deliver(m)) => m,
        other => panic!("expected delivery, got {other:?}"),
    }
}

fn error(f: &wire::ServerFrame) -> (i32, &str, u32) {
    match &f.body {
        Some(server_frame::Body::Error(e)) => (e.code, e.message.as_str(), e.ref_seq),
        other => panic!("expected error, got {other:?}"),
    }
}

#[tokio::test]
async fn live_fan_out_to_every_recipient_device() {
    let e = env();
    let alice = user(&e, 1, 1).await;
    let bob = user(&e, 2, 3).await;
    let (mut a, _) = connect(&e, p(alice, 1)).await;
    let mut bs = Vec::new();
    for d in 1..=3 {
        bs.push(connect(&e, p(bob, d)).await.0);
    }
    let m = msg(bob, 0, b"hi");
    let (_, r) = a.request(client_frame::Body::Send(m.clone())).await;
    let rc = receipt(&r);
    assert_eq!((rc.message_id.clone(), rc.delivered_devices, rc.queued_devices), (m.id.clone(), 3, 3));
    assert_eq!(rc.recipient_devices, 0, "only sends to one device report it");
    assert_ne!(rc.server_ts, 0);
    for b in &mut bs {
        let f = b.recv().await.expect("delivery");
        let d = delivered(&f);
        assert_eq!(&d.sender_user[..], &alice.0, "forged sender overwritten");
        assert_eq!(d.sender_device, 1);
        assert_eq!(d.server_ts, rc.server_ts);
        assert_eq!(d.ciphertext, m.ciphertext);
    }
    let (_, r) = a.request(client_frame::Body::Send(msg(bob, 2, b"two"))).await;
    assert_eq!((receipt(&r).queued_devices, receipt(&r).recipient_devices), (1, 3));
    assert!(bs[0].recv().await.is_none());
    assert!(bs[1].recv().await.is_some());
    assert!(bs[2].recv().await.is_none());
    assert_eq!(e.relay.online(), 4);
}

#[tokio::test]
async fn self_sync_skips_the_sending_device() {
    let e = env();
    let alice = user(&e, 1, 2).await;
    let (mut a1, _) = connect(&e, p(alice, 1)).await;
    let (mut a2, _) = connect(&e, p(alice, 2)).await;
    let (_, r) = a1.request(client_frame::Body::Send(msg(alice, 0, b"note"))).await;
    assert_eq!(receipt(&r).queued_devices, 1);
    assert!(a2.recv().await.is_some());
    assert!(a1.recv().await.is_none());
    let (_, r) = a1.request(client_frame::Body::Send(msg(alice, 2, b"note"))).await;
    assert_eq!(receipt(&r).recipient_devices, 1, "the sending device is not counted");
}

#[tokio::test]
async fn offline_mailbox_drain_and_ack() {
    let e = env();
    let alice = user(&e, 1, 1).await;
    let bob = user(&e, 2, 1).await;
    let (mut a, _) = connect(&e, p(alice, 1)).await;
    let mut ids = Vec::new();
    for t in [&b"1"[..], b"2", b"3"] {
        let m = wire::EncryptedMessage { ciphertext: Bytes::from_static(t), ..msg(bob, 0, b"x") };
        ids.push(m.id.clone());
        let (_, r) = a.request(client_frame::Body::Send(m)).await;
        assert_eq!((receipt(&r).delivered_devices, receipt(&r).queued_devices), (1, 1));
    }
    let (mut b, mut early) = connect(&e, p(bob, 1)).await;
    early.extend(b.all().await);
    let got: Vec<_> = early.iter().map(|f| delivered(f).id.clone()).collect();
    assert_eq!(got, ids, "drained in mailbox order");
    let mut acked = ids[0].to_vec();
    acked.extend_from_slice(&ids[1]);
    let (_, r) = b
        .request(client_frame::Body::Ack(wire::AckBatch {
            kind: 1,
            message_ids: Bytes::from(acked),
            ..Default::default()
        }))
        .await;
    assert!(r.body.is_none(), "empty acking frame");
    let (mut b2, mut early) = connect(&e, p(bob, 1)).await;
    early.extend(b2.all().await);
    assert_eq!(early.len(), 1);
    assert_eq!(delivered(&early[0]).id, ids[2]);
}

#[tokio::test]
async fn ephemeral_sealed_and_validation() {
    let e = env();
    let alice = user(&e, 1, 1).await;
    let bob = user(&e, 2, 1).await;
    let (mut a, _) = connect(&e, p(alice, 1)).await;
    let (mut b, _) = connect(&e, p(bob, 1)).await;
    let eph = wire::EncryptedMessage { flags: 4, ..msg(bob, 0, b"typing-ish") };
    let (_, r) = a.request(client_frame::Body::Send(eph)).await;
    assert_eq!((receipt(&r).delivered_devices, receipt(&r).queued_devices), (1, 0));
    assert!(b.recv().await.is_some());
    assert!(e.store.pending(bob, 1, 0, soon(), 10).unwrap().is_empty(), "never persisted");

    let sealed = wire::EncryptedMessage { r#type: 5, ..msg(bob, 0, b"sealed") };
    a.request(client_frame::Body::Send(sealed)).await;
    let f = b.recv().await.unwrap();
    let d = delivered(&f);
    assert!(d.sender_user.is_empty() && d.sender_device == 0);

    let cases: Vec<(wire::EncryptedMessage, i32, &str)> = vec![
        (
            wire::EncryptedMessage { id: Bytes::from_static(b"short"), ..msg(bob, 0, b"x") },
            1,
            "message id must be a 16-byte ULID",
        ),
        (msg(Ulid::new(), 0, b"x"), 4, "recipient has no such devices"),
        (
            wire::EncryptedMessage { recipient: Bytes::from_static(b"r"), ..msg(bob, 0, b"x") },
            4,
            "recipient must be a 16-byte user id",
        ),
        (
            wire::EncryptedMessage { ciphertext: Bytes::from(vec![0; 200 << 10]), ..msg(bob, 0, b"") },
            6,
            "ciphertext empty or too large",
        ),
        (msg(bob, 0, b""), 6, "ciphertext empty or too large"),
        (msg(bob, 7, b"x"), 4, "no such device"),
        (wire::EncryptedMessage { expires_at: 1, ..msg(bob, 9, b"x") }, 1, "envelope already expired"),
    ];
    for (m, code, text) in cases {
        let (_, r) = a.request(client_frame::Body::Send(m)).await;
        let (c, t, ref_seq) = error(&r);
        assert_eq!((c, t), (code, text));
        assert_eq!(ref_seq, a.next_seq);
    }
}

#[tokio::test]
async fn control_frames_and_errors() {
    let e = env();
    let alice = user(&e, 1, 2).await;
    let (mut a, _) = connect(&e, p(alice, 1)).await;
    a.send_raw(&[0x7f, 1, 2, 3]).await;
    assert_eq!(error(&a.recv().await.unwrap()), (1, "undecodable frame", 0));
    a.send_raw(&Codec::shared().encode(&[0xff, 0xff, 0xff])).await;
    assert_eq!(error(&a.recv().await.unwrap()), (1, "malformed ClientFrame", 0));
    a.send_raw(&[0x00]).await;
    let f = a.recv().await.unwrap();
    assert_eq!(error(&f), (1, "frame type not accepted by the relay", 0));
    assert!(f.ack_seq.is_empty());
    let (_, r) = a.request(client_frame::Body::Story(wire::StoryFrame::default())).await;
    assert_eq!(error(&r).1, "frame type not accepted by the relay");
    // A seq-0 frame still gets its (empty) reply, without an ack.
    a.send_raw(
        &Codec::shared().encode(
            &wire::ClientFrame { seq: 0, body: Some(client_frame::Body::Presence(wire::PresenceUpdate::default())) }
                .encode_to_vec(),
        ),
    )
    .await;
    let f = a.recv().await.unwrap();
    assert!(f.body.is_none() && f.ack_seq.is_empty() && f.seq > 0);
    let (_, r) = a
        .request(client_frame::Body::PrekeyRequest(wire::PreKeyBundleRequest {
            user_id: Bytes::copy_from_slice(&alice.0),
            device_id: 0,
        }))
        .await;
    assert_eq!(error(&r).0, Code::PrekeysExhausted as i32, "no signed prekeys published");
}

#[tokio::test]
async fn server_sequence_is_monotonic() {
    let e = env();
    let alice = user(&e, 1, 1).await;
    let bob = user(&e, 2, 1).await;
    let (mut a, _) = connect(&e, p(alice, 1)).await;
    let (mut b, _) = connect(&e, p(bob, 1)).await;
    for _ in 0..20 {
        a.send(wire::ClientFrame { seq: 0, body: Some(client_frame::Body::Send(msg(bob, 0, b"m"))) }).await;
    }
    // The sender's session blocks on its replies until they are read (backpressure, as Go's blocking writes).
    assert_eq!(a.all().await.len(), 20);
    let mut last = 0;
    let mut n = 0;
    while let Some(f) = b.recv().await {
        assert!(f.seq > last);
        last = f.seq;
        n += 1;
    }
    assert_eq!(n, 20);
}

#[tokio::test]
async fn receipts_route_to_sender_and_readers_other_devices() {
    let e = env();
    let alice = user(&e, 1, 1).await;
    let bob = user(&e, 2, 2).await;
    let (mut a, _) = connect(&e, p(alice, 1)).await;
    let (mut b1, _) = connect(&e, p(bob, 1)).await;
    let (mut b2, _) = connect(&e, p(bob, 2)).await;
    let ids = Bytes::from(vec![4u8; 32]);
    let (_, r) = b1
        .request(client_frame::Body::Ack(wire::AckBatch {
            kind: 3,
            message_ids: ids.clone(),
            sender_user: Bytes::copy_from_slice(&alice.0),
            ..Default::default()
        }))
        .await;
    assert!(r.body.is_none());
    for c in [&mut a, &mut b2] {
        let f = c.recv().await.expect("receipt");
        let Some(server_frame::Body::Ack(ack)) = f.body else { panic!("not an ack") };
        assert_eq!((ack.kind, ack.message_ids.clone(), &ack.sender_user[..]), (3, ids.clone(), &bob.0[..]));
        assert_eq!(ack.sender_device, 1, "a request to send again is answered to one device");
    }
    assert!(b1.recv().await.is_none());
    let (_, r) = b1
        .request(client_frame::Body::Ack(wire::AckBatch {
            kind: 3,
            message_ids: Bytes::from(vec![1; 17]),
            ..Default::default()
        }))
        .await;
    assert_eq!(error(&r).1, "message_ids must be concatenated 16-byte ids (max 1000)");
}

#[tokio::test]
async fn typing_is_live_only() {
    let e = env();
    let alice = user(&e, 1, 1).await;
    let bob = user(&e, 2, 1).await;
    let (mut a, _) = connect(&e, p(alice, 1)).await;
    let (mut b, _) = connect(&e, p(bob, 1)).await;
    a.request(client_frame::Body::Presence(wire::PresenceUpdate {
        user_id: Bytes::from(vec![0xee; 16]),
        state: 2,
        chat_id: Bytes::copy_from_slice(&bob.0),
        last_seen: 0,
        ..Default::default()
    }))
    .await;
    let f = b.recv().await.unwrap();
    let Some(server_frame::Body::Presence(u)) = f.body else { panic!("not presence") };
    assert_eq!((&u.user_id[..], u.state), (&alice.0[..], 2));
    assert_eq!(u.last_seen, 0, "a hidden last-seen stays hidden");
    assert!(e.store.pending(bob, 1, 0, soon(), 10).unwrap().is_empty());

    // Going offline with last seen shared: the server stamps its own clock, whatever the client claimed.
    a.request(client_frame::Body::Presence(wire::PresenceUpdate {
        user_id: Bytes::new(),
        state: 1,
        chat_id: Bytes::copy_from_slice(&bob.0),
        last_seen: 1,
        ..Default::default()
    }))
    .await;
    let f = b.recv().await.unwrap();
    let Some(server_frame::Body::Presence(u)) = f.body else { panic!("not presence") };
    assert!(u.last_seen > 1);
}

#[tokio::test]
async fn sync_cursor_pages() {
    let e = env();
    let alice = user(&e, 1, 1).await;
    let bob = user(&e, 2, 1).await;
    let (mut a, _) = connect(&e, p(alice, 1)).await;
    for _ in 0..5 {
        a.request(client_frame::Body::Send(msg(bob, 0, b"m"))).await;
    }
    let pend = e.store.pending(bob, 1, 0, soon(), 10).unwrap();
    assert_eq!(pend.len(), 5);
    let (mut b, mut early) = connect(&e, p(bob, 1)).await;
    early.extend(b.all().await);
    assert_eq!(early.len(), 5);
    let sync = |pos: i64, limit| {
        client_frame::Body::Sync(wire::SyncCursor { stream_pos: pos.to_string(), limit, ..Default::default() })
    };
    let (before, ack) = b.request(sync(pend[1].seq, 2)).await;
    assert!(ack.body.is_none());
    assert_eq!(before.len(), 1, "only the cursor: the rows were already sent on this connection");
    let Some(server_frame::Body::Sync(c)) = &before[0].body else { panic!("no cursor") };
    assert!(c.has_more);
    assert_eq!(c.stream_pos, pend[3].seq.to_string());
    let (before, _) = b.request(sync(pend[3].seq, 2)).await;
    let Some(server_frame::Body::Sync(c)) = &before[0].body else { panic!("no cursor") };
    assert!(!c.has_more);
    assert_eq!(c.stream_pos, pend[4].seq.to_string());
    let (before, _) = b
        .request(client_frame::Body::Sync(wire::SyncCursor { stream_pos: "garbage".into(), ..Default::default() }))
        .await;
    let Some(server_frame::Body::Sync(c)) = &before.last().unwrap().body else { panic!("no cursor") };
    assert_eq!(c.stream_pos, pend[4].seq.to_string());
}

#[tokio::test]
async fn sender_key_fan_out() {
    let e = env();
    let alice = user(&e, 1, 2).await;
    let bob = user(&e, 2, 2).await;
    let carol = user(&e, 3, 1).await;
    let (mut a1, _) = connect(&e, p(alice, 1)).await;
    let (mut a2, _) = connect(&e, p(alice, 2)).await;
    let (mut b1, _) = connect(&e, p(bob, 1)).await;
    let group = Ulid::new();
    let mut list = Vec::new();
    for u in [bob, carol, Ulid::new(), alice, bob] {
        list.extend_from_slice(&u.0);
    }
    let m = wire::EncryptedMessage { r#type: 3, fanout_recipients: Bytes::from(list), ..msg(group, 0, b"group") };
    let (_, r) = a1.request(client_frame::Body::Send(m.clone())).await;
    assert_eq!((receipt(&r).delivered_devices, receipt(&r).queued_devices), (4, 4));
    for c in [&mut a2, &mut b1] {
        let f = c.recv().await.expect("copy");
        let d = delivered(&f);
        assert!(d.fanout_recipients.is_empty());
        assert_eq!(&d.recipient[..], &group.0[..]);
        assert_eq!(&d.sender_user[..], &alice.0[..]);
        assert!(c.recv().await.is_none(), "duplicate list entry delivered once");
    }
    assert!(a1.recv().await.is_none());
    assert_eq!(e.store.pending(carol, 1, 0, soon(), 10).unwrap().len(), 1);
    let bad = [
        (wire::EncryptedMessage { r#type: 1, ..m.clone() }, "fan-out requires a SENDER_KEY envelope"),
        (
            wire::EncryptedMessage { fanout_recipients: Bytes::from(vec![1; 17]), ..m.clone() },
            "fanout_recipients must be at most 1024 16-byte ids",
        ),
        (
            wire::EncryptedMessage { fanout_recipients: Bytes::from(vec![1; 16 * 1025]), ..m.clone() },
            "fanout_recipients must be at most 1024 16-byte ids",
        ),
        (
            wire::EncryptedMessage { recipient_device: 1, ..m.clone() },
            "fan-out envelopes address every device and are stored",
        ),
        (
            wire::EncryptedMessage { fanout_recipients: Bytes::from(vec![9; 32]), ..m.clone() },
            "no fan-out recipient has a device",
        ),
    ];
    for (m, want) in bad {
        let (_, r) = a1.request(client_frame::Body::Send(m)).await;
        assert_eq!(error(&r).1, want);
    }
}

#[tokio::test]
async fn hidden_sender_fan_out_is_not_stamped() {
    let e = env();
    let alice = user(&e, 1, 2).await;
    let bob = user(&e, 2, 1).await;
    let (mut a1, _) = connect(&e, p(alice, 1)).await;
    let (mut a2, _) = connect(&e, p(alice, 2)).await;
    let (mut b1, _) = connect(&e, p(bob, 1)).await;
    let group = Ulid::new();
    let list: Vec<u8> = [alice, bob].iter().flat_map(|u| u.0).collect();
    let base = wire::EncryptedMessage { r#type: 3, fanout_recipients: Bytes::from(list), ..msg(group, 0, b"g") };
    let hidden = wire::EncryptedMessage { flags: 16, ..base };
    let (_, r) = a1.request(client_frame::Body::Send(hidden)).await;
    assert_eq!(receipt(&r).delivered_devices, 2);
    for c in [&mut a2, &mut b1] {
        let f = c.recv().await.expect("copy");
        let d = delivered(&f);
        assert!(d.sender_user.is_empty(), "the relay does not name the sender");
        assert_eq!(d.sender_device, 0);
        assert_eq!(d.flags, 16);
        assert!(d.server_ts > 0);
    }
    assert!(a1.recv().await.is_none(), "the sending device is still excluded");
}

#[tokio::test]
async fn scheduled_delivery_waits_for_deliver_at() {
    let e = env();
    let alice = user(&e, 1, 1).await;
    let bob = user(&e, 2, 1).await;
    let (mut a, _) = connect(&e, p(alice, 1)).await;
    let (mut b, _) = connect(&e, p(bob, 1)).await;
    let at = Clock::system().now_ms() + 600;
    let m = wire::EncryptedMessage { deliver_at: at as u64, ..msg(bob, 0, b"later") };
    let (_, r) = a.request(client_frame::Body::Send(m)).await;
    assert_eq!((receipt(&r).delivered_devices, receipt(&r).queued_devices), (0, 1));
    assert!(b.recv().await.is_none());
    assert!(e.store.pending(bob, 1, 0, at - 1, 10).unwrap().is_empty());
    assert!(b.recv_within(Duration::from_secs(2)).await.is_some(), "published live at deliver_at");
}

#[tokio::test]
async fn revoke_ends_only_the_accounts_sessions() {
    let e = env();
    let alice = user(&e, 1, 2).await;
    let bob = user(&e, 2, 1).await;
    let (mut a1, _) = connect(&e, p(alice, 1)).await;
    let (mut a2, _) = connect(&e, p(alice, 2)).await;
    let (mut b, _) = connect(&e, p(bob, 1)).await;
    e.relay.revoke_sessions(alice, &[1, 2]);
    for c in [&mut a1, &mut a2] {
        let f = c.recv().await.expect("error frame");
        assert_eq!(error(&f), (2, "device registration ended", 0));
        assert!(c.recv_within(Duration::from_secs(1)).await.is_none(), "session ended");
    }
    let (_, pong) = b.request(client_frame::Body::Ping(wire::Ping { client_ts: 5 })).await;
    assert!(matches!(pong.body, Some(server_frame::Body::Pong(_))));
    tokio::time::sleep(Duration::from_millis(50)).await;
    assert_eq!(e.relay.online(), 1);
}

#[tokio::test]
async fn shutdown_tells_every_session_to_spread_its_reconnect() {
    let e = env();
    let alice = user(&e, 1, 2).await;
    let (mut a1, _) = connect(&e, p(alice, 1)).await;
    let (mut a2, _) = connect(&e, p(alice, 2)).await;
    e.relay.set_restart_spread_ms(45_000);
    e.relay.shutdown();
    for c in [&mut a1, &mut a2] {
        let f = c.recv().await.expect("restart notice");
        let (code, _, ref_seq) = error(&f);
        assert_eq!((code, ref_seq), (wire::server_error::Code::ServerRestarting as i32, 0));
        assert!(matches!(&f.body, Some(server_frame::Body::Error(x)) if x.retry_after_ms == 45_000));
        assert!(c.recv_within(Duration::from_secs(1)).await.is_none(), "session ended");
    }
}

#[tokio::test]
async fn call_signalling() {
    let e = env_with(
        Clock::manual(1_800_000_000_000),
        TurnConfig {
            secret: b"aether-turn-secret".to_vec(),
            uris: vec!["turn:t.example:3478".into()],
            ttl: Duration::from_secs(86_400),
        },
    );
    let alice = user(&e, 1, 1).await;
    let bob = user(&e, 2, 3).await;
    let (mut a, _) = connect(&e, p(alice, 1)).await;
    let mut bs = Vec::new();
    for d in 1..=3 {
        bs.push(connect(&e, p(bob, d)).await.0);
    }
    let sig = |to_device, payload| wire::CallSignal {
        call_id: Bytes::from_static(b"call-1"),
        from_user: Bytes::from(vec![0xee; 16]),
        from_device: 9,
        to_user: Bytes::copy_from_slice(&bob.0),
        to_device,
        payload: Some(payload),
    };
    let offer =
        call_signal::Payload::Offer(call_signal::SdpOffer { sdp: "v=0".into(), video: true, ..Default::default() });
    let (_, r) = a.request(client_frame::Body::Call(sig(0, offer))).await;
    assert!(r.body.is_none());
    for b in &mut bs {
        let f = b.recv().await.expect("offer");
        let Some(server_frame::Body::Call(c)) = f.body else { panic!("not a call") };
        assert_eq!((&c.from_user[..], c.from_device), (&alice.0[..], 1));
    }
    // Bob answers on device 2: alice gets the answer, bob's devices 1 and 3 get ANSWERED_ELSEWHERE.
    let answer = wire::CallSignal {
        to_user: Bytes::copy_from_slice(&alice.0),
        to_device: 1,
        ..sig(1, call_signal::Payload::Answer(call_signal::SdpAnswer { sdp: "v=0".into(), ..Default::default() }))
    };
    bs[1].request(client_frame::Body::Call(answer)).await;
    assert!(matches!(a.recv().await.unwrap().body, Some(server_frame::Body::Call(_))));
    for i in [0, 2] {
        let Some(server_frame::Body::Call(c)) = bs[i].recv().await.unwrap().body else { panic!("no hangup") };
        assert!(matches!(c.payload, Some(call_signal::Payload::Hangup(h)) if h.reason == 6));
    }
    // End-to-end sealed ICE: no candidates in clear, routed to the target device with the ciphertext intact.
    let sealed = Bytes::from_static(&[0x02, 0xde, 0xad, 0xbe, 0xef]);
    let ice = call_signal::Payload::Ice(call_signal::IceCandidates { candidates: vec![], sealed: sealed.clone() });
    let (_, r) = a.request(client_frame::Body::Call(sig(2, ice))).await;
    assert!(r.body.is_none(), "sealed ice rejected: {r:?}");
    let Some(server_frame::Body::Call(c)) = bs[1].recv().await.unwrap().body else { panic!("no sealed ice") };
    assert!(matches!(c.payload, Some(call_signal::Payload::Ice(i)) if i.sealed == sealed && i.candidates.is_empty()));
    let ringing = call_signal::Payload::Ringing(call_signal::RingingNotice {});
    let (_, r) = a.request(client_frame::Body::Call(sig(0, ringing))).await;
    assert_eq!(error(&r).1, "calls: malformed call signal");
    let empty = call_signal::Payload::Offer(call_signal::SdpOffer::default());
    let (_, r) = a
        .request(client_frame::Body::Call(wire::CallSignal { to_user: Bytes::from(vec![9; 16]), ..sig(0, empty) }))
        .await;
    assert_eq!(error(&r).1, "calls: unknown callee or device", "unknown callee reported before payload validation");
    let (_, r) = a
        .request(client_frame::Body::Call(sig(
            0,
            call_signal::Payload::TurnRequest(call_signal::TurnCredentialsRequest {}),
        )))
        .await;
    let Some(server_frame::Body::Call(c)) = r.body else { panic!("no credentials") };
    let Some(call_signal::Payload::TurnCredentials(t)) = c.payload else { panic!("no credentials") };
    assert_eq!(t.username, format!("1800086400:{alice}"));
    assert_eq!(t.ttl_s, 86_400);
    // Hangups are stored for offline devices.
    let hang = call_signal::Payload::Hangup(call_signal::HangupDetail { reason: 1 });
    a.request(client_frame::Body::Call(sig(0, hang))).await;
    // (The call set-up stored for device 3 has expired a minute later; the hangup has not.)
    let later = 1_800_000_000_000 + 61_000;
    assert_eq!(e.store.pending(bob, 3, 0, later, 10).unwrap().len(), 1);
}

#[derive(Default)]
struct RecordingWaker {
    log: std::sync::Mutex<Vec<(&'static str, Ulid, u8)>>,
}

impl crate::Waker for RecordingWaker {
    fn wake(&self, user: Ulid, device: u8, _: &aether_store::PushEndpoint) {
        self.log.lock().unwrap().push(("wake", user, device));
    }
    fn cancel(&self, user: Ulid, device: u8) {
        self.log.lock().unwrap().push(("cancel", user, device));
    }
}

#[tokio::test]
async fn stored_messages_wake_offline_devices_with_a_push_endpoint() {
    let e = env();
    let w = Arc::new(RecordingWaker::default());
    e.relay.set_waker(w.clone());
    let alice = user(&e, 1, 1).await;
    let bob = user(&e, 2, 3).await;
    let ep = aether_store::PushEndpoint { kind: aether_store::PushKind::Fcm, address: "tok".into() };
    for d in [1, 2] {
        e.store.set_push_endpoint(bob, d, Some(ep.clone())).await.unwrap();
    }
    // bob/1 online; bob/2 offline with an endpoint; bob/3 offline without one.
    let (_b1, _) = connect(&e, p(bob, 1)).await;
    let (mut a, _) = connect(&e, p(alice, 1)).await;
    w.log.lock().unwrap().clear();
    let (_, r) = a.request(client_frame::Body::Send(msg(bob, 0, b"x"))).await;
    assert_eq!(receipt(&r).queued_devices, 3);
    assert_eq!(*w.log.lock().unwrap(), vec![("wake", bob, 2)]);

    // Live-only traffic never wakes.
    w.log.lock().unwrap().clear();
    a.request(client_frame::Body::Presence(wire::PresenceUpdate {
        user_id: Bytes::from(vec![0xee; 16]),
        state: 2,
        chat_id: Bytes::copy_from_slice(&bob.0),
        last_seen: 0,
        ..Default::default()
    }))
    .await;
    a.all().await;
    assert!(w.log.lock().unwrap().is_empty());

    let (_b2, _) = connect(&e, p(bob, 2)).await;
    assert_eq!(*w.log.lock().unwrap(), vec![("cancel", bob, 2)]);
}

#[tokio::test]
async fn sends_past_the_device_budget_are_rate_limited_across_reconnects() {
    let clock = Clock::manual(1_800_000_000_000);
    let e = env_with(clock.clone(), TurnConfig::default());
    e.relay.set_send_limits(crate::SendLimits { burst: 5, per_second: 2 });
    let alice = user(&e, 1, 1).await;
    let bob = user(&e, 2, 1).await;
    let limited = |f: &wire::ServerFrame| match &f.body {
        Some(server_frame::Body::Error(err)) if err.code == Code::RateLimited as i32 => Some(err.retry_after_ms),
        _ => None,
    };
    let (mut a, _) = connect(&e, p(alice, 1)).await;
    for _ in 0..5 {
        let (_, r) = a.request(client_frame::Body::Send(msg(bob, 0, b"m"))).await;
        assert_eq!(receipt(&r).queued_devices, 1);
    }
    let (_, r) = a.request(client_frame::Body::Send(msg(bob, 0, b"flood"))).await;
    assert_eq!(limited(&r), Some(500), "one token short at 2/s");
    // Free frames still work while the budget is spent.
    let (_, pong) = a.request(client_frame::Body::Ping(wire::Ping { client_ts: 7 })).await;
    assert!(matches!(pong.body, Some(server_frame::Body::Pong(_))));
    drop(a);
    tokio::time::sleep(Duration::from_millis(50)).await;

    // A new connection resumes the spent bucket instead of starting full.
    let (mut a, _) = connect(&e, p(alice, 1)).await;
    let (_, r) = a.request(client_frame::Body::Send(msg(bob, 0, b"again"))).await;
    assert!(limited(&r).is_some());
    clock.advance(Duration::from_secs(1));
    for _ in 0..2 {
        let (_, r) = a.request(client_frame::Body::Send(msg(bob, 0, b"refilled"))).await;
        assert_eq!(receipt(&r).queued_devices, 1);
    }
    assert!(limited(&a.request(client_frame::Body::Send(msg(bob, 0, b"x"))).await.1).is_some());

    // A fan-out costs one token per recipient account.
    clock.advance(Duration::from_secs(10));
    let fan = |n: usize| wire::EncryptedMessage {
        r#type: 3,
        fanout_recipients: Bytes::from((0..n).flat_map(|_| Ulid::new().0).collect::<Vec<u8>>()),
        ..msg(bob, 0, b"group")
    };
    let (_, r) = a.request(client_frame::Body::Send(fan(4))).await;
    assert!(limited(&r).is_none(), "1 + 4 recipients fit a full bucket of 5: {r:?}");
    let (_, r) = a.request(client_frame::Body::Send(fan(1))).await;
    assert_eq!(limited(&r), Some(1_000), "the bucket is empty and 1 + 1 tokens take a second");
    // Other devices have their own budget.
    let (mut b, _) = connect(&e, p(bob, 1)).await;
    let (_, r) = b.request(client_frame::Body::Send(msg(alice, 0, b"reply"))).await;
    assert!(limited(&r).is_none());
}

#[tokio::test]
async fn group_typing_reaches_the_named_members_only() {
    let e = env();
    let alice = user(&e, 1, 2).await;
    let bob = user(&e, 2, 1).await;
    let carol = user(&e, 3, 1).await;
    let dave = user(&e, 4, 1).await;
    let (mut a, _) = connect(&e, p(alice, 1)).await;
    let (mut a2, _) = connect(&e, p(alice, 2)).await;
    let (mut b, _) = connect(&e, p(bob, 1)).await;
    let (mut c, _) = connect(&e, p(carol, 1)).await;
    let (mut d, _) = connect(&e, p(dave, 1)).await;
    let group = Ulid::new();
    // A member named twice hears it once; alice's own entry reaches only her other device.
    let members: Vec<u8> = [alice, bob, carol, bob].iter().flat_map(|u| u.0).collect();
    let typing = |list: Vec<u8>| {
        client_frame::Body::Presence(wire::PresenceUpdate {
            state: 3,
            chat_id: Bytes::copy_from_slice(&group.0),
            fanout_recipients: Bytes::from(list),
            ..Default::default()
        })
    };
    let (early, _) = a.request(typing(members)).await;
    assert!(early.is_empty());
    for member in [&mut a2, &mut b, &mut c] {
        let got = member.all().await;
        let [wire::ServerFrame { body: Some(server_frame::Body::Presence(u)), .. }] = &got[..] else {
            panic!("expected one presence frame: {got:?}")
        };
        assert_eq!((&u.user_id[..], &u.chat_id[..], u.state), (&alice.0[..], &group.0[..], 3));
        assert!(u.fanout_recipients.is_empty(), "the member list is not forwarded");
    }
    assert!(d.all().await.is_empty());
    // A list that is not whole ids reaches nobody.
    a.request(typing(vec![0; 17])).await;
    assert!(b.all().await.is_empty());
}

#[tokio::test]
async fn receipts_and_presence_spend_the_device_budget() {
    let clock = Clock::manual(1_800_000_000_000);
    let e = env_with(clock.clone(), TurnConfig::default());
    e.relay.set_send_limits(crate::SendLimits { burst: 3, per_second: 1 });
    let alice = user(&e, 1, 1).await;
    let bob = user(&e, 2, 1).await;
    let (mut a, _) = connect(&e, p(alice, 1)).await;
    let (mut b, _) = connect(&e, p(bob, 1)).await;
    let read_receipt = || {
        client_frame::Body::Ack(wire::AckBatch {
            kind: 3,
            message_ids: Bytes::from(vec![7; 16 * 1000]),
            sender_user: Bytes::copy_from_slice(&bob.0),
            ..Default::default()
        })
    };
    for _ in 0..3 {
        let (_, r) = a.request(read_receipt()).await;
        assert!(r.body.is_none(), "receipt accepted: {r:?}");
    }
    // A receipt flood would fill the sender's mailbox; past the budget it is refused with a retry hint.
    let (_, r) = a.request(read_receipt()).await;
    assert!(matches!(r.body, Some(server_frame::Body::Error(ref x)) if x.code == Code::RateLimited as i32));
    assert_eq!(b.all().await.len(), 3, "only the receipts within budget reached bob");
    // Presence over budget is dropped without an error (the request is still acknowledged).
    let typing = || {
        client_frame::Body::Presence(wire::PresenceUpdate {
            chat_id: Bytes::copy_from_slice(&bob.0),
            state: 1,
            ..Default::default()
        })
    };
    let (early, r) = a.request(typing()).await;
    assert!(early.is_empty() && r.body.is_none(), "dropped silently: {r:?}");
    assert!(b.all().await.is_empty());
    // Server-delivery acks stay free: they only delete this device's own mailbox rows.
    let (_, r) = a
        .request(client_frame::Body::Ack(wire::AckBatch {
            kind: 1,
            message_ids: Bytes::from(vec![7; 16]),
            ..Default::default()
        }))
        .await;
    assert!(r.body.is_none(), "{r:?}");
    clock.advance(Duration::from_secs(1));
    let (_, r) = a.request(typing()).await;
    assert!(r.body.is_none());
    assert!(matches!(b.recv().await.and_then(|f| f.body), Some(server_frame::Body::Presence(_))));
}

#[tokio::test]
async fn sends_to_full_mailboxes_are_refused_with_a_retry_hint() {
    let opts = StoreOptions {
        durability: aether_store::Durability::Eventual,
        mailbox_max_envelopes: 2,
        ..StoreOptions::default()
    };
    let e = env_opts(Clock::system(), TurnConfig::default(), opts);
    let alice = user(&e, 1, 1).await;
    let bob = user(&e, 2, 2).await;
    let carol = user(&e, 3, 1).await;
    let full = |f: &wire::ServerFrame| match &f.body {
        Some(server_frame::Body::Error(err)) if err.code == Code::MailboxFull as i32 => Some(err.retry_after_ms),
        _ => None,
    };
    let (mut a, _) = connect(&e, p(alice, 1)).await;
    for _ in 0..2 {
        let (_, r) = a.request(client_frame::Body::Send(msg(bob, 0, b"m"))).await;
        assert_eq!(receipt(&r).queued_devices, 2);
    }
    // Both of bob's mailboxes are full: refused, and nothing is stored or published.
    let (_, r) = a.request(client_frame::Body::Send(msg(bob, 0, b"over"))).await;
    assert_eq!(full(&r), Some(crate::session::MAILBOX_FULL_RETRY_MS));
    assert_eq!(e.store.stats().mailbox_full, 2);
    // Device 1 drains one envelope: the next send is stored there only.
    let first = e.store.pending(bob, 1, 0, soon(), 10).expect("pending")[0].message_id;
    assert_eq!(e.store.ack(bob, 1, &[first]).await.expect("ack"), 1);
    let (_, r) = a.request(client_frame::Body::Send(msg(bob, 0, b"partial"))).await;
    assert_eq!(receipt(&r).queued_devices, 1);
    assert_eq!(e.store.pending(bob, 1, 0, soon(), 10).expect("pending").len(), 2);
    // A fan-out is refused only when every recipient is full; carol still gets hers.
    let fan = |users: &[Ulid]| wire::EncryptedMessage {
        r#type: 3,
        fanout_recipients: Bytes::from(users.iter().flat_map(|u| u.0).collect::<Vec<u8>>()),
        ..msg(bob, 0, b"group")
    };
    let (_, r) = a.request(client_frame::Body::Send(fan(&[bob]))).await;
    assert_eq!(full(&r), Some(crate::session::MAILBOX_FULL_RETRY_MS));
    let (_, r) = a.request(client_frame::Body::Send(fan(&[bob, carol]))).await;
    assert_eq!(receipt(&r).queued_devices, 1);
}

#[tokio::test]
async fn an_idle_session_task_stays_small() {
    // The session future lives as long as the connection: handlers are boxed so an idle phone does not reserve room
    // for the deepest handler (2.7 KiB inlined, 1 KiB boxed, of which the liveness timer is about 0.15 KiB).
    let e = env();
    let (_tx, rx) = mpsc::channel(1);
    let (conn, _body) = Conn::stream(http::Request::new(aether_core::http::boxed(ChannelBody { rx })));
    let who = p(Ulid::new(), 1);
    let live = e.relay.bus().subscribe(who.user_id, who.device_id);
    let f = crate::session::run(&e.relay, who, live, conn, Arc::default());
    assert!(std::mem::size_of_val(&f) <= 1100, "session future is {} bytes", std::mem::size_of_val(&f));
}

fn fcm() -> Option<aether_store::PushEndpoint> {
    Some(aether_store::PushEndpoint { kind: aether_store::PushKind::Fcm, address: "tok".into() })
}

fn wakes(w: &RecordingWaker) -> usize {
    w.log.lock().unwrap().iter().filter(|(k, ..)| *k == "wake").count()
}

async fn eventually(what: &str, mut ok: impl FnMut() -> bool) {
    for _ in 0..200 {
        if ok() {
            return;
        }
        tokio::time::sleep(Duration::from_millis(20)).await;
    }
    panic!("timed out waiting until {what}");
}

/// Acknowledges a frame the way the app does: by message id for deliveries, by mailbox id for the rest.
async fn ack(c: &mut Client, ids: &[Bytes]) {
    let batch = wire::AckBatch { kind: 1, message_ids: Bytes::from(ids.concat()), ..Default::default() };
    c.request(client_frame::Body::Ack(batch)).await;
}

#[tokio::test]
async fn a_reader_that_falls_behind_still_gets_everything() {
    let e = env();
    let alice = user(&e, 1, 1).await;
    let bob = user(&e, 2, 1).await;
    let (mut a, _) = connect(&e, p(alice, 1)).await;
    let (mut b, _) = connect(&e, p(bob, 1)).await;
    // Bob's client reads nothing while 600 messages arrive: more than the 8 queued frames and the 256-slot channel.
    let mut sent = std::collections::HashSet::new();
    for _ in 0..600 {
        let m = msg(bob, 0, b"x");
        sent.insert(m.id.clone());
        a.request(client_frame::Body::Send(m)).await;
    }
    let mut got = std::collections::HashSet::new();
    while let Some(f) = b.recv_within(Duration::from_secs(1)).await {
        got.insert(delivered(&f).id.clone());
    }
    assert_eq!(got.len(), 600);
    assert_eq!(got, sent);
}

#[tokio::test]
async fn an_unanswered_delivery_and_a_dead_session_wake_the_phone() {
    let e = env();
    e.relay.set_liveness(crate::Liveness {
        idle: Duration::from_millis(1500),
        ack_wait: Duration::from_millis(200),
        write: Duration::from_secs(5),
    });
    let w = Arc::new(RecordingWaker::default());
    e.relay.set_waker(w.clone());
    let alice = user(&e, 1, 1).await;
    let bob = user(&e, 2, 1).await;
    e.store.set_push_endpoint(bob, 1, fcm()).await.unwrap();
    let (mut b, _) = connect(&e, p(bob, 1)).await;
    let (mut a, _) = connect(&e, p(alice, 1)).await;

    // Acknowledged in time: no push.
    let m = msg(bob, 0, b"1");
    let id = m.id.clone();
    a.request(client_frame::Body::Send(m)).await;
    b.recv().await.expect("delivery");
    ack(&mut b, &[id]).await;
    tokio::time::sleep(Duration::from_millis(400)).await;
    assert_eq!(wakes(&w), 0);

    // The phone falls silent with the connection still open: a push goes out, then the session is given up, and its
    // end wakes the phone once more because the message is still unconfirmed.
    a.request(client_frame::Body::Send(msg(bob, 0, b"2"))).await;
    eventually("the unanswered delivery wakes the phone", || wakes(&w) == 1).await;
    eventually("the silent session is closed", || !e.relay.bus().is_online(bob, 1)).await;
    eventually("its unconfirmed mail wakes the phone", || wakes(&w) == 2).await;
    assert_eq!(e.store.pending(bob, 1, 0, soon(), 10).unwrap().len(), 1);
}

#[tokio::test]
async fn revoking_reaches_a_session_that_is_not_reading() {
    let e = env();
    let alice = user(&e, 1, 1).await;
    let bob = user(&e, 2, 1).await;
    let (mut a, _) = connect(&e, p(alice, 1)).await;
    let (mut b, _) = connect(&e, p(bob, 1)).await;
    for _ in 0..400 {
        a.request(client_frame::Body::Send(msg(bob, 0, b"x"))).await;
    }
    e.relay.revoke_sessions(bob, &[1]);
    let mut frames = 0;
    let mut last = None;
    while let Some(f) = b.recv_within(Duration::from_secs(1)).await {
        frames += 1;
        last = Some(f);
    }
    assert_eq!(error(&last.unwrap()).1, "device registration ended");
    assert!(frames < 50, "the backlog is not handed to a revoked device ({frames} frames)");
    assert!(!e.relay.bus().is_online(bob, 1));
}

#[tokio::test]
async fn a_call_wakes_a_sleeping_phone_and_its_signals_can_be_acknowledged() {
    let clock = Clock::manual(1_800_000_000_000);
    let e = env_with(clock.clone(), TurnConfig::default());
    let w = Arc::new(RecordingWaker::default());
    e.relay.set_waker(w.clone());
    let alice = user(&e, 1, 1).await;
    let bob = user(&e, 2, 1).await;
    e.store.set_push_endpoint(bob, 1, fcm()).await.unwrap();
    let (mut a, _) = connect(&e, p(alice, 1)).await;
    let sig = |payload| {
        client_frame::Body::Call(wire::CallSignal {
            call_id: Bytes::from_static(b"call-1"),
            to_user: Bytes::copy_from_slice(&bob.0),
            payload: Some(payload),
            ..Default::default()
        })
    };
    let offer = || call_signal::Payload::Offer(call_signal::SdpOffer { sdp: "v=0".into(), ..Default::default() });
    a.request(sig(offer())).await;
    assert_eq!(wakes(&w), 1, "the offer wakes the phone");

    let (mut b, early) = connect(&e, p(bob, 1)).await;
    let mut frames = early;
    frames.extend(b.all().await);
    assert_eq!(frames.len(), 1);
    assert!(matches!(frames[0].body, Some(server_frame::Body::Call(_))));
    assert_eq!(frames[0].mailbox_id.len(), 16);
    ack(&mut b, &[frames[0].mailbox_id.clone()]).await;
    assert!(e.store.pending(bob, 1, 0, clock.now_ms(), 10).unwrap().is_empty());
    drop(b);
    eventually("bob is offline", || !e.relay.bus().is_online(bob, 1)).await;

    // An offer nobody picked up is gone after a minute; the hangup stays, so the missed call can be recorded.
    a.request(sig(offer())).await;
    a.request(sig(call_signal::Payload::Hangup(call_signal::HangupDetail { reason: 4 }))).await;
    clock.advance(Duration::from_secs(61));
    let left = e.store.pending(bob, 1, 0, clock.now_ms(), 10).unwrap();
    assert_eq!(left.len(), 1);
    let f = wire::ServerFrame::decode(&left[0].payload[..]).unwrap();
    assert_eq!(f.mailbox_id, left[0].message_id.0[..]);
}

#[tokio::test]
async fn a_stored_receipt_is_deleted_once_acknowledged() {
    let e = env();
    let alice = user(&e, 1, 1).await;
    let bob = user(&e, 2, 1).await;
    let (mut b, _) = connect(&e, p(bob, 1)).await;
    let read = wire::AckBatch {
        kind: 3,
        message_ids: Bytes::from(vec![7; 16]),
        sender_user: Bytes::copy_from_slice(&alice.0),
        ..Default::default()
    };
    b.request(client_frame::Body::Ack(read)).await;
    let (mut a, early) = connect(&e, p(alice, 1)).await;
    let f = match early.into_iter().next() {
        Some(f) => f,
        None => a.recv().await.expect("receipt"),
    };
    assert!(matches!(f.body, Some(server_frame::Body::Ack(_))));
    ack(&mut a, &[f.mailbox_id]).await;
    assert!(e.store.pending(alice, 1, 0, soon(), 10).unwrap().is_empty());
}

#[tokio::test]
async fn an_offer_pushes_a_phone_whose_connection_only_looks_alive() {
    let e = env();
    let w = Arc::new(RecordingWaker::default());
    e.relay.set_waker(w.clone());
    let alice = user(&e, 1, 1).await;
    let bob = user(&e, 2, 1).await;
    e.store.set_push_endpoint(bob, 1, fcm()).await.unwrap();
    let (_b, _) = connect(&e, p(bob, 1)).await;
    let (mut a, _) = connect(&e, p(alice, 1)).await;
    w.log.lock().unwrap().clear();
    let offer = call_signal::Payload::Offer(call_signal::SdpOffer { sdp: "v=0".into(), ..Default::default() });
    a.request(client_frame::Body::Call(wire::CallSignal {
        call_id: Bytes::from_static(b"call-2"),
        to_user: Bytes::copy_from_slice(&bob.0),
        payload: Some(offer),
        ..Default::default()
    }))
    .await;
    assert_eq!(wakes(&w), 1);
}

#[tokio::test]
async fn declining_on_one_device_stops_the_others_ringing() {
    let e = env();
    let alice = user(&e, 1, 1).await;
    let bob = user(&e, 2, 2).await;
    let (mut a, _) = connect(&e, p(alice, 1)).await;
    let (mut b1, _) = connect(&e, p(bob, 1)).await;
    let (mut b2, _) = connect(&e, p(bob, 2)).await;
    b1.request(client_frame::Body::Call(wire::CallSignal {
        call_id: Bytes::from_static(b"call-3"),
        to_user: Bytes::copy_from_slice(&alice.0),
        to_device: 1,
        payload: Some(call_signal::Payload::Hangup(call_signal::HangupDetail { reason: 3 })),
        ..Default::default()
    }))
    .await;
    for c in [&mut a, &mut b2] {
        let f = c.recv_within(Duration::from_secs(1)).await.expect("the hangup");
        let Some(server_frame::Body::Call(s)) = f.body else { panic!("not a call signal") };
        assert!(matches!(s.payload, Some(call_signal::Payload::Hangup(h)) if h.reason == 3));
    }
}
