//! One device session (contract 03 §4–§6): the read loop, live deliveries and the initial mailbox drain,
//! multiplexed on one task.

use crate::budget::Bucket;
use crate::bus::{Delivery, REVOKE_MARKER, Subscription};
use crate::conn::{Closed, Conn, Inbound};
use crate::{Relay, calls, pb};
use aether_core::{Principal, Ulid};
use aether_proto::Message;
use aether_proto::wire::{self, client_frame, server_error::Code, server_frame};
use aether_store::{Envelope, StoreError};
use bytes::Bytes;
use std::collections::{HashSet, VecDeque};
use std::hash::{BuildHasherDefault, Hasher};
use std::sync::Arc;
use tokio::time::Instant;

const DRAIN_PAGE: usize = 100;
const MAX_SYNC_LIMIT: usize = 500;
const INITIAL_DRAIN_LIMIT: usize = MAX_SYNC_LIMIT * 1000;
pub(crate) const MAX_CIPHERTEXT: usize = 192 << 10;
const DEDUPE_WINDOW: usize = 4096;
/// How long the window stays open after the last catch-up page, for live deliveries still in flight on the bus.
const DEDUPE_GRACE_MS: i64 = 10_000;
const SCHEDULE_HORIZON_MS: i64 = 24 * 3600 * 1000;
const MAX_ACK_IDS: usize = 1000;
const MAX_FANOUT: usize = 1024;
const MAILBOX_RETENTION_MS: i64 = 30 * 24 * 3600 * 1000;
pub(crate) const MAX_DEVICE: u32 = 6;

const TYPE_SENDER_KEY: i32 = 3;
pub(crate) const TYPE_UNIDENTIFIED_SENDER: i32 = 5;
pub(crate) const FLAG_EPHEMERAL: u32 = 4;
const FLAG_SENDER_HIDDEN: u32 = 16;
const ACK_SERVER_DELIVERY: i32 = 1;

/// Why a session ended.
enum End {
    /// Transport gone or must close; WebSocket close reply and whether the peer initiated it.
    Transport(Option<(u16, String)>, bool),
    Revoked,
}

impl From<Closed> for End {
    fn from(_: Closed) -> End {
        End::Transport(None, false)
    }
}

/// A handler failure: the server's disk is full (answered with MAILBOX_FULL and a retry hint), a store/internal
/// error (answered with INTERNAL) or a dead transport.
pub(crate) enum Fail {
    Full,
    Internal(String),
    Closed,
}

impl From<StoreError> for Fail {
    fn from(e: StoreError) -> Fail {
        match e {
            StoreError::Full => Fail::Full,
            e => Fail::Internal(e.to_string()),
        }
    }
}

impl From<Closed> for Fail {
    fn from(_: Closed) -> Fail {
        Fail::Closed
    }
}

type Replies = Result<Vec<Vec<u8>>, Fail>;

/// Hashes the random tail of a ULID (bytes 8..16); ids are only compared within one connection.
#[derive(Default)]
struct IdHasher(u64);

impl Hasher for IdHasher {
    fn finish(&self) -> u64 {
        self.0
    }
    fn write(&mut self, bytes: &[u8]) {
        for chunk in bytes.chunks(8) {
            let mut b = [0u8; 8];
            b[..chunk.len()].copy_from_slice(chunk);
            self.0 = self.0.rotate_left(29) ^ u64::from_le_bytes(b).wrapping_mul(0x9E37_79B9_7F4A_7C15);
        }
    }
}

/// The per-connection de-duplication window (§4.3): FIFO of the last 4096 mailbox ids sent.
///
/// An id can only reach a connection twice while a mailbox page (the initial drain or a `SyncCursor` request)
/// overlaps live deliveries of the same envelopes; outside that the bus publishes each envelope once. So the window
/// is held only during catch-up plus [`DEDUPE_GRACE_MS`], and afterwards its memory is released: a full window costs
/// about 270 KiB (hash table plus ring), against 15 KiB for a whole idle session, and a phone connected for days in
/// busy groups would otherwise keep it full for the life of the connection.
struct Seen {
    set: HashSet<[u8; 16], BuildHasherDefault<IdHasher>>,
    ring: VecDeque<[u8; 16]>,
    /// Ids are remembered until this time (ms); `i64::MAX` while a catch-up is in progress.
    until: i64,
}

impl Default for Seen {
    fn default() -> Self {
        Seen { set: HashSet::default(), ring: VecDeque::new(), until: i64::MAX }
    }
}

impl Seen {
    /// Holds the window open until `until` (ms).
    fn hold_until(&mut self, until: i64) {
        self.until = until;
    }

    /// False if `id` was already sent on this connection. Zero ids are never de-duplicated. Once the hold has
    /// passed, nothing is remembered and the window's memory is released.
    fn mark(&mut self, id: &Ulid, now_ms: i64) -> bool {
        if id.is_zero() {
            return true;
        }
        if now_ms > self.until {
            if self.ring.capacity() > 0 {
                *self = Seen { until: self.until, ..Seen::default() };
            }
            return true;
        }
        if !self.set.insert(id.0) {
            return false;
        }
        self.ring.push_back(id.0);
        if self.ring.len() > DEDUPE_WINDOW
            && let Some(old) = self.ring.pop_front()
        {
            self.set.remove(&old);
        }
        true
    }
}

pub(crate) struct Session<'a> {
    relay: &'a Relay,
    p: Principal,
    seq: u32,
    #[cfg(all(feature = "software-observer", target_os = "linux"))]
    observation: u32,
    seen: Seen,
    /// The initial mailbox drain is still running.
    draining: bool,
    scratch: Vec<u8>,
    budget: Bucket,
    /// When this session last heard from the device.
    heard: Instant,
    slow_path: bool,
    /// When the oldest stored delivery since then was written; `None` while there is nothing to confirm (or the device
    /// was already woken about it).
    unconfirmed: Option<Instant>,
    /// A stored delivery stalled, or passed the wake deadline without inbound activity.
    quiet_presence: Option<Instant>,
    /// Per-session compact 0x20 framing state (lazily boxed on first 0x20 frame to keep idle sessions tiny).
    compact: Option<Box<crate::compact::CompactSession>>,
    counters: Arc<crate::SessionCounters>,
}

// An inbound frame can already be in flight at the wake deadline. On a slow
// relay session, avoid reopening optional traffic on the first such frame. A new
// unanswered delivery restarts the interval, unrelated inbound data never does.
fn delayed_delivery(slow_path: bool, outstanding: Option<Instant>, now: Instant) -> bool {
    slow_path
        && outstanding.is_some_and(|sent| now.saturating_duration_since(sent) >= std::time::Duration::from_secs(2))
}

fn still_quiet(wake: Instant, heard: Instant, now: Instant) -> bool {
    heard <= wake || now.saturating_duration_since(wake) < std::time::Duration::from_secs(120)
}

/// Only live hints can expire in the queue. Let explicit withdrawals and activity stops through.
fn optional_presence(d: &Delivery) -> bool {
    use wire::presence_update::State;
    if !d.message_id.is_zero() {
        return false;
    }
    let Ok(msg) = wire::ServerFrame::decode(d.frame.clone()) else {
        return false;
    };
    let Some(server_frame::Body::Presence(update)) = msg.body else {
        return false;
    };
    matches!(update.state(), State::Online | State::Typing | State::RecordingVoice)
}

/// Nonblocking local diagnostics on disposable runners. Never send a frame or peer address.
#[cfg(all(feature = "software-observer", target_os = "linux"))]
fn observe_session(stage: &[u8]) {
    if let Some(path) = std::env::var_os("S320_OBSERVER")
        && let Ok(socket) = std::os::unix::net::UnixDatagram::unbound()
        && socket.set_nonblocking(true).is_ok()
    {
        let _ = socket.send_to(stage, path);
    }
}

#[cfg(not(all(feature = "software-observer", target_os = "linux")))]
fn observe_session(_: &[u8]) {}

// Session ordinals are local to one disposable gateway process. Record the
// protobuf size, never the body, address, device identity or message id.
#[cfg(all(feature = "software-observer", target_os = "linux"))]
fn next_observation() -> u32 {
    use std::sync::atomic::{AtomicU32, Ordering};
    static NEXT: AtomicU32 = AtomicU32::new(1);
    NEXT.fetch_add(1, Ordering::Relaxed)
}

#[cfg(all(feature = "software-observer", target_os = "linux"))]
fn observe_client(session: u32, frame: &wire::ClientFrame, size: usize) {
    use client_frame::Body;
    let kind = match &frame.body {
        Some(Body::Send(_)) => 'M',
        Some(Body::Ack(a)) if a.kind == ACK_SERVER_DELIVERY => 'D',
        Some(Body::Ack(_)) => 'A',
        Some(Body::Ping(_)) => 'P',
        Some(Body::Sync(_)) => 'S',
        Some(Body::Presence(_)) => 'H',
        _ => 'X',
    };
    observe_session(format!("<{session}/{kind}/{size}").as_bytes());
}

#[cfg(all(feature = "software-observer", target_os = "linux"))]
fn observe_server(session: u32, buf: &[u8]) {
    use server_frame::Body;
    let Ok(frame) = wire::ServerFrame::decode(buf) else {
        return;
    };
    let kind = match frame.body {
        Some(Body::Deliver(_)) => 'M',
        Some(Body::Receipt(_)) => 'R',
        Some(Body::Ack(_)) => 'A',
        Some(Body::Pong(_)) => 'P',
        Some(Body::Sync(_)) => 'S',
        Some(Body::Presence(_)) => 'H',
        None => 'E',
        _ => 'X',
    };
    observe_session(format!(">{session}/{kind}/{}", buf.len()).as_bytes());
}

/// Initial catch-up progress.
struct Catchup {
    after: i64,
    sent: usize,
}

enum Event {
    Live(Option<Arc<Delivery>>),
    In(Inbound),
    Drain,
    Stop,
    /// Nothing was heard from the device by the deadline of [`Session::deadline`].
    Silent,
}

/// Runs one session. `live` was subscribed before the drain starts (§6.5): nothing published since can be missed.
pub(crate) async fn run(
    relay: &Relay,
    p: Principal,
    mut live: Subscription,
    mut conn: Conn,
    counters: Arc<crate::SessionCounters>,
) {
    if let Some(w) = relay.waker.get() {
        w.cancel(p.user_id, p.device_id);
    }
    let mut stop = relay.stop.subscribe();
    let limits = relay.send_limits();
    let budget = relay.parked.resume(p.user_id, p.device_id, limits, relay.clock.now_ms());
    let mut s = Session {
        relay,
        p,
        seq: 0,
        #[cfg(all(feature = "software-observer", target_os = "linux"))]
        observation: next_observation(),
        seen: Seen::default(),
        draining: true,
        scratch: Vec::new(),
        budget,
        heard: Instant::now(),
        slow_path: live.slow_path && relay.liveness.get().is_none(),
        unconfirmed: None,
        quiet_presence: None,
        compact: None,
        counters,
    };
    let mut first_frame = true;
    let mut catchup = Some(Catchup { after: 0, sent: 0 });
    let end = loop {
        if *stop.borrow() {
            break Box::pin(s.restarting(&mut conn)).await;
        }
        if live.revoked() {
            break Box::pin(s.revoked(&mut conn)).await;
        }
        if catchup.is_none() && live.rx.is_empty() && live.take_lagged() {
            // The channel overflowed: what it dropped is in the mailbox. Frames sent but not yet acknowledged go out
            // again; the device drops them by id, as after a reconnect.
            s.draining = true;
            s.seen.hold_until(i64::MAX);
            catchup = Some(Catchup { after: 0, sent: 0 });
        }
        let ev = tokio::select! {
            d = live.rx.recv() => Event::Live(d),
            i = conn.read() => Event::In(i),
            () = std::future::ready(()), if catchup.is_some() => Event::Drain,
            _ = stop.changed() => Event::Stop,
            () = tokio::time::sleep_until(s.deadline()) => Event::Silent,
        };
        if matches!(ev, Event::In(_)) {
            s.heard = Instant::now();
            // The first reply can be followed immediately by new live hints.
            // Preserve room for the actual read and delivery receipts.
            if delayed_delivery(s.slow_path, s.unconfirmed, s.heard) {
                s.quiet_presence = Some(s.heard);
            }
            s.unconfirmed = None;
            if !s.slow_path {
                s.quiet_presence = None;
            }
        }
        // Handlers are boxed: this future lives as long as the connection, and inlined it would reserve room for the
        // deepest handler (a send through the store) in every idle session.
        let step = match ev {
            Event::Live(Some(d)) => Box::pin(s.deliver(&mut conn, Arc::unwrap_or_clone(d))).await,
            Event::Stop => Err(Box::pin(s.restarting(&mut conn)).await),
            Event::Live(None) => Err(End::Transport(None, false)),
            Event::Silent => s.silent(),
            Event::In(Inbound::Frame(raw)) => {
                let result = Box::pin(s.on_frame(&mut conn, &raw)).await.map_err(End::from);
                if first_frame && result.is_ok() && !live.revoked() {
                    first_frame = false;
                    live.retire_older();
                }
                result
            }
            Event::In(Inbound::Ping(p)) => Box::pin(s.pong(&mut conn, &p)).await.map_err(End::from),
            Event::In(Inbound::End(reply)) => {
                observe_session(b"relay_read_end");
                let peer = reply.as_ref().is_some_and(|(_, r)| r.is_empty());
                Err(End::Transport(reply, peer))
            }
            Event::Drain => match Box::pin(s.catchup_page(&mut conn, catchup.as_mut())).await {
                Ok(true) => Ok(()),
                Ok(false) => {
                    catchup = None;
                    s.draining = false;
                    s.seen.hold_until(s.now().saturating_add(DEDUPE_GRACE_MS));
                    Ok(())
                }
                Err(Fail::Closed) => Err(End::Transport(None, false)),
                Err(Fail::Full) => Err(End::Transport(None, false)),
                Err(Fail::Internal(e)) => {
                    tracing::warn!(error = %e, "relay: mailbox drain failed");
                    Err(End::Transport(None, false))
                }
            },
        };
        if let Err(end) = step {
            break end;
        }
    };
    observe_session(b"relay_end");
    drop(live);
    if matches!(end, End::Transport(..)) && !*stop.borrow() {
        relay.wake_if_pending(p);
    }
    relay.parked.park(p.user_id, p.device_id, s.budget, limits, relay.clock.now_ms());
    match end {
        End::Transport(reply, peer_closed) => Box::pin(conn.close(reply, peer_closed)).await,
        End::Revoked => Box::pin(conn.close(None, false)).await,
    }
}

impl Session<'_> {
    fn now(&self) -> i64 {
        self.relay.clock.now_ms()
    }

    /// Writes a serialized `ServerFrame` (no seq), adding `ack_seq` when given and this connection's next seq.
    async fn write_raw(&mut self, conn: &mut Conn, frame: &[u8], ack: Option<u32>) -> Result<(), Closed> {
        self.seq = self.seq.wrapping_add(1);
        let buf = &mut self.scratch;
        buf.clear();
        buf.extend_from_slice(frame);
        if let Some(a) = ack {
            pb::put_len(buf, 13, pb::varint_len(u64::from(a)));
            pb::put_varint(buf, u64::from(a));
        }
        buf.push(0x08);
        pb::put_varint(buf, u64::from(self.seq));
        #[cfg(all(feature = "software-observer", target_os = "linux"))]
        observe_server(self.observation, buf);
        let limit = self.relay.liveness().write;
        let compact_frame = self
            .compact
            .as_deref_mut()
            .filter(|c| c.enabled)
            .and_then(|c| c.encode_server_protobuf(buf, self.p.user_id, self.p.device_id));
        let (written, r) = if let Some(cf) = compact_frame {
            (cf.len(), tokio::time::timeout(limit, conn.write_preencoded(&cf)).await.unwrap_or(Err(Closed)))
        } else {
            (buf.len(), tokio::time::timeout(limit, conn.write(self.relay.codec, buf)).await.unwrap_or(Err(Closed)))
        };
        if r.is_ok() {
            let n = written as u64;
            self.counters.bytes_tx.fetch_add(n, std::sync::atomic::Ordering::Relaxed);
            self.relay.count_tx(n);
        } else {
            observe_session(b"relay_write_error");
        }
        if self.scratch.capacity() > 2048 {
            self.scratch = Vec::new();
        }
        r
    }

    /// Answers a ping within the write limit: a peer that pings but never reads must not park the session.
    async fn pong(&mut self, conn: &mut Conn, payload: &[u8]) -> Result<(), Closed> {
        tokio::time::timeout(self.relay.liveness().write, conn.pong(payload)).await.unwrap_or(Err(Closed))
    }

    /// Shutdown: tells the device the gateway is restarting and how long to spread its reconnect over, then closes
    /// (WebSocket 1012 "service restart"; the HTTP/3 stream body just ends after the frame).
    async fn restarting(&mut self, conn: &mut Conn) -> End {
        let spread = self.relay.restart_spread_ms();
        let _ = self.write_raw(conn, &restarting_frame(spread), None).await;
        End::Transport(Some((crate::ws::CLOSE_SERVICE_RESTART, "service restart".into())), false)
    }

    /// The device's registration ended while it was connected.
    async fn revoked(&mut self, conn: &mut Conn) -> End {
        let _ = self.write_raw(conn, &error_frame(Code::Unauthorized, "device registration ended", 0), None).await;
        End::Revoked
    }

    /// When silence from the device next means something.
    fn deadline(&self) -> Instant {
        let l = self.relay.liveness();
        let idle = self.heard + relay_idle(l.idle, self.slow_path);
        self.unconfirmed.map_or(idle, |t| idle.min(t + l.ack_wait))
    }

    /// The device missed a deadline: past the idle limit the connection is dead; before that, a stored delivery went
    /// unanswered, so the device is woken by push too and the session stays (a slow link may still get there).
    fn silent(&mut self) -> Result<(), End> {
        self.unconfirmed = None;
        if self.heard.elapsed() >= relay_idle(self.relay.liveness().idle, self.slow_path) {
            observe_session(b"relay_idle");
            return Err(End::Transport(None, false));
        }
        observe_session(b"relay_wake");
        self.quiet_presence = Some(Instant::now());
        self.relay.wake(self.p.user_id, &[self.p.device_id]);
        Ok(())
    }

    /// §4.5: a live or drained delivery.
    async fn deliver(&mut self, conn: &mut Conn, d: Delivery) -> Result<(), End> {
        if d.message_id == REVOKE_MARKER && d.frame.is_empty() {
            return Err(self.revoked(conn).await);
        }
        let now = Instant::now();
        if (delayed_delivery(self.slow_path, self.unconfirmed, now)
            || self.quiet_presence.is_some_and(|wake| still_quiet(wake, self.heard, now)))
            && optional_presence(&d)
        {
            return Ok(());
        }
        if !self.seen.mark(&d.message_id, self.relay.clock.now_ms()) {
            return Ok(());
        }
        self.write_raw(conn, &d.frame, None).await.map_err(End::from)?;
        if !d.message_id.is_zero() && self.unconfirmed.is_none() {
            self.unconfirmed = Some(Instant::now());
        }
        Ok(())
    }

    async fn deliver_fail(&mut self, conn: &mut Conn, d: Delivery) -> Result<(), Fail> {
        match self.deliver(conn, d).await {
            Ok(()) => Ok(()),
            Err(_) => Err(Fail::Closed),
        }
    }

    /// One page of the initial catch-up; Ok(false) when it is complete.
    async fn catchup_page(&mut self, conn: &mut Conn, c: Option<&mut Catchup>) -> Result<bool, Fail> {
        let Some(c) = c else { return Ok(false) };
        let page = DRAIN_PAGE.min(INITIAL_DRAIN_LIMIT - c.sent);
        let envs = self.relay.store.pending(self.p.user_id, self.p.device_id, c.after, self.now(), page)?;
        let n = envs.len();
        for e in envs {
            c.after = e.seq;
            self.deliver_fail(conn, Delivery { message_id: e.message_id, frame: e.payload }).await?;
        }
        c.sent += n;
        Ok(n == page && c.sent < INITIAL_DRAIN_LIMIT)
    }

    /// §4.6: one inbound codec frame.
    async fn on_frame(&mut self, conn: &mut Conn, raw: &[u8]) -> Result<(), Closed> {
        let rx_n = raw.len() as u64;
        self.counters.bytes_rx.fetch_add(rx_n, std::sync::atomic::Ordering::Relaxed);
        self.relay.count_rx(rx_n);
        let (cf, raw_pb): (wire::ClientFrame, Option<Bytes>) = if raw.first() == Some(&aether_codec::HEADER_COMPACT_V1)
        {
            let compact = self.compact.get_or_insert_with(|| Box::new(crate::compact::CompactSession::new()));
            let Some(cf) = compact.decode_client(raw) else {
                return self.write_raw(conn, &error_frame(Code::BadFrame, "malformed compact frame", 0), None).await;
            };
            (cf, None)
        } else {
            let payload = match self.relay.codec.decode(raw) {
                Ok(p) => Bytes::from(p),
                Err(_) => {
                    return self.write_raw(conn, &error_frame(Code::BadFrame, "undecodable frame", 0), None).await;
                }
            };
            let Ok(cf) = wire::ClientFrame::decode(payload.clone()) else {
                return self.write_raw(conn, &error_frame(Code::BadFrame, "malformed ClientFrame", 0), None).await;
            };
            (cf, Some(payload))
        };
        #[cfg(all(feature = "software-observer", target_os = "linux"))]
        observe_client(self.observation, &cf, raw_pb.as_ref().map_or(raw.len(), Bytes::len));
        let seq = cf.seq;
        // Frames that make the gateway store, fan out or hand out something are charged to the device's budget:
        // sends, peer receipts (stored in the sender's and this account's mailboxes), presence (a live fan-out),
        // prekey requests and call signals. Server-delivery acks only delete this device's own rows.
        let cost = match &cf.body {
            Some(client_frame::Body::Send(m)) => 1 + (m.fanout_recipients.len() / 16).min(MAX_FANOUT) as u32,
            Some(client_frame::Body::Ack(a)) if a.kind != ACK_SERVER_DELIVERY => 1,
            Some(client_frame::Body::Presence(u)) => 1 + (u.fanout_recipients.len() / 16 / 16).min(MAX_FANOUT) as u32,
            Some(client_frame::Body::PrekeyRequest(_) | client_frame::Body::Call(_)) => 1,
            _ => 0,
        };
        if cost > 0
            && let Err(wait_ms) = self.budget.take(cost, self.relay.send_limits(), self.now())
        {
            self.relay.count_rate_limited();
            let ack = (seq != 0).then_some(seq);
            // Presence is best-effort and posted without waiting: over budget it is dropped, not answered with an
            // error the client would treat as a refused send.
            if matches!(cf.body, Some(client_frame::Body::Presence(_))) {
                return if ack.is_some() { self.write_raw(conn, &[], ack).await } else { Ok(()) };
            }
            return self.write_raw(conn, &rate_limited_frame(wait_ms, seq), ack).await;
        }
        let replies = match cf.body {
            Some(client_frame::Body::Send(m)) => {
                self.on_send(m, raw_pb.as_deref().and_then(|p| pb::single_message(p, 2)), seq).await
            }
            Some(client_frame::Body::Ack(a)) => self.on_ack(a, seq).await,
            Some(client_frame::Body::Presence(u)) => self.on_presence(u),
            Some(client_frame::Body::Sync(c)) => self.on_sync(conn, c).await,
            Some(client_frame::Body::Ping(p)) => Ok(vec![frame(server_frame::Body::Pong(wire::Pong {
                client_ts: p.client_ts,
                server_ts: self.now() as u64,
            }))]),
            Some(client_frame::Body::PrekeyRequest(r)) => self.on_prekey_request(r, seq).await,
            Some(client_frame::Body::Call(c)) => {
                calls::handle(self.relay, self.p, c, raw_pb.as_deref().and_then(|p| pb::single_message(p, 5)), seq)
                    .await
            }
            Some(client_frame::Body::Group(_) | client_frame::Body::Story(_)) | None => {
                Ok(vec![error_frame(Code::BadFrame, "frame type not accepted by the relay", seq)])
            }
        };
        let replies = match replies {
            Ok(r) => r,
            Err(Fail::Closed) => return Err(Closed),
            // Nothing was stored: the sender keeps the message and retries, as for a full mailbox.
            Err(Fail::Full) => vec![mailbox_full_frame(seq)],
            Err(Fail::Internal(e)) => {
                tracing::warn!(error = %e, "relay frame failed");
                vec![error_frame(Code::Internal, "internal error", seq)]
            }
        };
        for (i, f) in replies.iter().enumerate() {
            let ack = (i == 0 && seq != 0).then_some(seq);
            self.write_raw(conn, f, ack).await?;
        }
        Ok(())
    }

    /// §5.1 / §5.2.
    async fn on_send(&mut self, m: wire::EncryptedMessage, raw: Option<&[u8]>, seq: u32) -> Replies {
        let e = |code, msg| Ok(vec![error_frame(code, msg, seq)]);
        if m.id.len() != 16 {
            return e(Code::BadFrame, "message id must be a 16-byte ULID");
        }
        if m.recipient.len() != 16 {
            return e(Code::UnknownRecipient, "recipient must be a 16-byte user id");
        }
        if m.ciphertext.is_empty() || m.ciphertext.len() > MAX_CIPHERTEXT {
            return e(Code::PayloadTooLarge, "ciphertext empty or too large");
        }
        let now = self.now();
        let recipient = ulid(&m.recipient);
        let id = ulid(&m.id);
        let deliver_at = if m.deliver_at > 0 { m.deliver_at as i64 } else { 0 };
        if !m.fanout_recipients.is_empty() {
            if m.r#type != TYPE_SENDER_KEY {
                return e(Code::BadFrame, "fan-out requires a SENDER_KEY envelope");
            }
            let list = &m.fanout_recipients;
            if !list.len().is_multiple_of(16) || list.len() / 16 > MAX_FANOUT {
                return e(Code::BadFrame, "fanout_recipients must be at most 1024 16-byte ids");
            }
            if m.recipient_device != 0 || m.flags & FLAG_EPHEMERAL != 0 {
                return e(Code::BadFrame, "fan-out envelopes address every device and are stored");
            }
            let Some(expires_at) = expiry_of(m.expires_at, now) else {
                return e(Code::BadFrame, "envelope already expired");
            };
            let sender = (m.flags & FLAG_SENDER_HIDDEN == 0).then_some(self.p);
            let frame = deliver_frame(raw, &m, &[2, 3, 8, 13], sender, now as u64);
            // Each recipient routes independently, so order is free: sort + dedup is O(n log n) where a linear
            // `contains` scan was O(n²) (~500k id compares for a 1024-member group).
            let mut users: Vec<&[u8; 16]> = list.as_chunks::<16>().0.iter().collect();
            users.sort_unstable();
            users.dedup();
            let mut targets = Vec::with_capacity(users.len());
            for user in users {
                let user = Ulid(*user);
                let devices = self.relay.devices_of(user, 0, Some(self.p))?;
                if !devices.is_empty() {
                    targets.push((user, devices));
                }
            }
            let (live, queued, full) = self.relay.route_many(&targets, id, &frame, deliver_at, expires_at).await?;
            if queued == 0 && full {
                return Ok(vec![mailbox_full_frame(seq)]);
            }
            if queued == 0 {
                return e(Code::UnknownRecipient, "no fan-out recipient has a device");
            }
            self.counters.messages_sent.fetch_add(1, std::sync::atomic::Ordering::Relaxed);
            self.relay.count_message(m.ciphertext.len() as u64, live, queued);
            return Ok(vec![receipt(&m.id, now as u64, live, queued, 0)]);
        }
        let Some(expires_at) = expiry_of(m.expires_at, now) else {
            return e(Code::BadFrame, "envelope already expired");
        };
        if m.recipient_device > MAX_DEVICE {
            return e(Code::UnknownRecipient, "no such device");
        }
        let devices = self.relay.devices_of(recipient, m.recipient_device as u8, Some(self.p))?;
        if devices.is_empty() {
            return e(Code::UnknownRecipient, "recipient has no such devices");
        }
        let sender = (m.r#type != TYPE_UNIDENTIFIED_SENDER).then_some(self.p);
        let frame = deliver_frame(raw, &m, &[2, 3, 8], sender, now as u64);
        let (msg_id, deliver_at) = if m.flags & FLAG_EPHEMERAL != 0 { (Ulid([0; 16]), 0) } else { (id, deliver_at) };
        let Some((live, queued)) = self.relay.route(recipient, &devices, msg_id, frame, deliver_at, expires_at).await?
        else {
            return Ok(vec![mailbox_full_frame(seq)]);
        };
        self.counters.messages_sent.fetch_add(1, std::sync::atomic::Ordering::Relaxed);
        self.relay.count_message(m.ciphertext.len() as u64, live, queued);
        #[cfg(all(feature = "software-observer", target_os = "linux"))]
        if !msg_id.is_zero() && queued > 0 {
            // Disposable software trials only. A local observer timestamps committed direct
            // envelopes independently of the sender and recipient. Never wait for a reader.
            observe_session(msg_id.to_string().as_bytes());
        }
        let registered = match m.recipient_device {
            0 => 0,
            _ => self.relay.devices_of(recipient, 0, Some(self.p))?.len() as u32,
        };
        Ok(vec![receipt(&m.id, now as u64, live, queued, registered)])
    }

    /// §5.3.
    async fn on_ack(&mut self, a: wire::AckBatch, seq: u32) -> Replies {
        if !a.message_ids.len().is_multiple_of(16) || a.message_ids.len() / 16 > MAX_ACK_IDS {
            return Ok(vec![error_frame(
                Code::BadFrame,
                "message_ids must be concatenated 16-byte ids (max 1000)",
                seq,
            )]);
        }
        if a.kind == ACK_SERVER_DELIVERY {
            let ids: Vec<Ulid> = a.message_ids.as_chunks::<16>().0.iter().map(|b| Ulid(*b)).collect();
            self.relay.store.ack(self.p.user_id, self.p.device_id, &ids).await?;
            // A sequence-zero post has no reply waiter. Keep sequenced confirmations
            // and every store error on the original response path.
            return Ok(if seq == 0 { Vec::new() } else { vec![Vec::new()] });
        }
        if a.sender_user.len() != 16 {
            return Ok(vec![error_frame(Code::BadFrame, "receipt needs sender_user", seq)]);
        }
        let sender = ulid(&a.sender_user);
        let receipt = wire::AckBatch {
            kind: a.kind,
            message_ids: a.message_ids,
            chat_id: a.chat_id,
            sender_user: Bytes::copy_from_slice(&self.p.user_id.0),
            ts: self.now() as u64,
            sender_device: self.p.device_id.into(),
        };
        let id = Ulid::new();
        let f = Bytes::from(with_mailbox_id(frame(server_frame::Body::Ack(receipt)), id));
        let mut targets = Vec::with_capacity(2);
        for t in [sender, self.p.user_id] {
            if targets.iter().any(|(u, _)| *u == t) {
                continue;
            }
            let devices = self.relay.devices_of(t, 0, Some(self.p))?;
            if !devices.is_empty() {
                targets.push((t, devices));
            }
        }
        // The sender's copy and the reader's other devices' copy share one id and one mailbox commit (dedup keys
        // are per device).
        self.relay.route_many(&targets, id, &f, 0, 0).await?;
        Ok(vec![Vec::new()])
    }

    /// §5.4: typing/online, live only, to the user whose id is `chat_id`, or to a group's `fanout_recipients`.
    fn on_presence(&mut self, u: wire::PresenceUpdate) -> Replies {
        let list = &u.fanout_recipients;
        // Best-effort like all presence: a malformed scope or list reaches nobody.
        if u.chat_id.len() != 16 || !list.len().is_multiple_of(16) || list.len() / 16 > MAX_FANOUT {
            return Ok(vec![Vec::new()]);
        }
        // A group names its members; otherwise the scope is the peer itself.
        let mut users: Vec<Ulid> = if list.is_empty() {
            vec![ulid(&u.chat_id)]
        } else {
            list.as_chunks::<16>().0.iter().map(|b| Ulid(*b)).collect()
        };
        users.sort_unstable_by_key(|u| u.0);
        users.dedup();
        let out = wire::PresenceUpdate {
            user_id: Bytes::copy_from_slice(&self.p.user_id.0),
            state: u.state,
            chat_id: u.chat_id,
            // The server's clock replaces the client's (no back-dating), but only when the client chose to share a
            // last-seen time: a zero means "hidden" and must stay zero.
            last_seen: if u.last_seen == 0 { 0 } else { self.now() as u64 },
            fanout_recipients: Bytes::new(),
        };
        let d = Delivery { message_id: Ulid([0; 16]), frame: Bytes::from(frame(server_frame::Body::Presence(out))) };
        // Live only, so the bus is asked directly: no device-list read per member of a large group.
        for user in users {
            for device in 1..=MAX_DEVICE as u8 {
                if user != self.p.user_id || device != self.p.device_id {
                    self.relay.bus.publish_live(user, device, &d);
                }
            }
        }
        Ok(vec![Vec::new()])
    }

    /// §5.5: an explicit catch-up page, answered with a cursor frame and then the (acking) empty frame.
    async fn on_sync(&mut self, conn: &mut Conn, c: wire::SyncCursor) -> Replies {
        // The page may overlap envelopes already sent live or by the drain: hold the de-duplication window.
        self.seen.hold_until(i64::MAX);
        let r = self.sync_page(conn, c).await;
        if !self.draining {
            self.seen.hold_until(self.now().saturating_add(DEDUPE_GRACE_MS));
        }
        r
    }

    async fn sync_page(&mut self, conn: &mut Conn, c: wire::SyncCursor) -> Replies {
        let mut after: i64 = c.stream_pos.parse().unwrap_or(0);
        let limit = if c.limit == 0 || c.limit as usize > MAX_SYNC_LIMIT { MAX_SYNC_LIMIT } else { c.limit as usize };
        let mut sent = 0;
        let mut has_more = true;
        while sent < limit {
            let page = DRAIN_PAGE.min(limit - sent);
            let envs = self.relay.store.pending(self.p.user_id, self.p.device_id, after, self.now(), page)?;
            let n = envs.len();
            for e in envs {
                after = e.seq;
                self.deliver_fail(conn, Delivery { message_id: e.message_id, frame: e.payload }).await?;
            }
            sent += n;
            if n < page {
                has_more = false;
                break;
            }
        }
        let cursor = wire::SyncCursor {
            stream_pos: after.to_string(),
            has_more,
            server_ts: self.now() as u64,
            ..Default::default()
        };
        self.write_raw(conn, &frame(server_frame::Body::Sync(cursor)), None).await?;
        Ok(vec![Vec::new()])
    }

    /// §5.7: consumes one bundle per requested device.
    async fn on_prekey_request(&mut self, r: wire::PreKeyBundleRequest, seq: u32) -> Replies {
        if r.user_id.len() != 16 {
            return Ok(vec![error_frame(Code::UnknownRecipient, "bad user id", seq)]);
        }
        let user = ulid(&r.user_id);
        let devices = if r.device_id != 0 { vec![r.device_id as u8] } else { self.relay.devices_of(user, 0, None)? };
        let out: Vec<_> = self
            .relay
            .store
            .take_bundles(user, devices)
            .await?
            .into_iter()
            .map(|b| frame(server_frame::Body::PrekeyBundle(aether_auth::wire_bundle(b))))
            .collect();
        if out.is_empty() {
            return Ok(vec![error_frame(Code::PrekeysExhausted, "no bundles available", seq)]);
        }
        Ok(out)
    }
}

impl Relay {
    /// §6.1: the device ids of `user` (optionally only `only`), minus `exclude`.
    pub(crate) fn devices_of(&self, user: Ulid, only: u8, exclude: Option<Principal>) -> Result<Vec<u8>, StoreError> {
        let devs = match self.store.list_devices(user) {
            Ok(d) => d,
            Err(StoreError::NotFound) => return Ok(Vec::new()),
            Err(e) => return Err(e),
        };
        Ok(devs
            .iter()
            .map(|d| d.device_id)
            .filter(|&d| only == 0 || d == only)
            .filter(|&d| exclude.is_none_or(|x| x.user_id != user || x.device_id != d))
            .collect())
    }

    /// §6.2: persist (non-zero id) then publish, or schedule the publish for `deliver_at`. Returns (published,
    /// stored), or `None` when every device's mailbox was full: then nothing is published either, and the sender
    /// is told to retry (`MAILBOX_FULL`), so the message is neither lost nor delivered twice.
    pub(crate) async fn route(
        &self,
        user: Ulid,
        devices: &[u8],
        msg_id: Ulid,
        frame: Bytes,
        deliver_at: i64,
        expires_at: i64,
    ) -> Result<Option<(u32, u32)>, StoreError> {
        let now = self.clock.now_ms();
        let mut queued = 0;
        if !msg_id.is_zero() {
            let envs = envelopes(user, devices, msg_id, &frame, now, deliver_at, expires_at).collect();
            let full = self.store.enqueue(envs).await?;
            if full >= devices.len() {
                return Ok(None);
            }
            queued = (devices.len() - full) as u32;
        }
        Ok(Some(self.publish_or_schedule(user, devices, Delivery { message_id: msg_id, frame }, deliver_at, queued)))
    }

    /// [`Relay::route`] for a fan-out of the stored message `msg_id` to every `(user, devices)` target: one
    /// mailbox transaction (one commit) for all of them instead of one per account. A target whose devices'
    /// mailboxes are all full is skipped (not published), as `route` does. Returns (published, stored,
    /// whether any target was skipped for a full mailbox).
    pub(crate) async fn route_many(
        &self,
        targets: &[(Ulid, Vec<u8>)],
        msg_id: Ulid,
        frame: &Bytes,
        deliver_at: i64,
        expires_at: i64,
    ) -> Result<(u32, u32, bool), StoreError> {
        let now = self.clock.now_ms();
        let envs = targets
            .iter()
            .flat_map(|(user, devices)| envelopes(*user, devices, msg_id, frame, now, deliver_at, expires_at))
            .collect();
        let mut refused = self.store.enqueue_each(envs).await?.into_iter().peekable();
        let (mut live, mut queued, mut skipped) = (0u32, 0u32, false);
        let mut end = 0;
        for (user, devices) in targets {
            end += devices.len();
            let mut full = 0;
            while refused.next_if(|&i| i < end).is_some() {
                full += 1;
            }
            if full >= devices.len() {
                skipped = true;
                continue;
            }
            let d = Delivery { message_id: msg_id, frame: frame.clone() };
            let (l, q) = self.publish_or_schedule(*user, devices, d, deliver_at, (devices.len() - full) as u32);
            live += l;
            queued += q;
        }
        Ok((live, queued, skipped))
    }

    /// Publishes `d` to `devices` now, or schedules the publish for `deliver_at`; `queued` devices hold it in
    /// their mailbox. Returns (published, stored).
    fn publish_or_schedule(&self, user: Ulid, devices: &[u8], d: Delivery, deliver_at: i64, queued: u32) -> (u32, u32) {
        let now = self.clock.now_ms();
        if deliver_at != 0 && deliver_at > now {
            let wait = deliver_at - now;
            if wait <= SCHEDULE_HORIZON_MS {
                let bus = self.bus.clone();
                let devices = devices.to_vec();
                let mut stop = self.stop.subscribe();
                let wake = self.waker.get().cloned().map(|w| (w, self.store.clone()));
                tokio::spawn(async move {
                    tokio::select! {
                        () = tokio::time::sleep(std::time::Duration::from_millis(wait as u64)) => {
                            let missed: Vec<u8> =
                                devices.into_iter().filter(|&dev| !bus.publish_live(user, dev, &d)).collect();
                            if let Some((w, store)) = wake {
                                wake_missed(&*w, &store, user, &missed);
                            }
                        }
                        _ = stop.changed() => {}
                    }
                });
            }
            return (0, queued);
        }
        let mut missed: Vec<u8> = Vec::new();
        for &dev in devices {
            if !self.bus.publish_live(user, dev, &d) {
                missed.push(dev);
            }
        }
        // Go counts every publish the bus accepted (all of them), not live receivers.
        let delivered = devices.len() as u32;
        // Only stored frames are worth a wake-up: live-only traffic (typing) is gone by the time the
        // device connects.
        if queued > 0
            && let Some(w) = self.waker.get()
        {
            wake_missed(&**w, &self.store, user, &missed);
        }
        (delivered, queued)
    }

    /// Sends a push wake-up to those of `user`'s `devices` that registered an endpoint.
    pub(crate) fn wake(&self, user: Ulid, devices: &[u8]) {
        if let Some(w) = self.waker.get() {
            wake_missed(&**w, &self.store, user, devices);
        }
    }

    /// A session ended: whatever it was handed and never confirmed is still in the mailbox, and was published to a
    /// live session, so no push was sent for it. Wakes the device unless it is already back.
    fn wake_if_pending(&self, p: Principal) {
        if self.bus.is_online(p.user_id, p.device_id) {
            return;
        }
        match self.store.pending(p.user_id, p.device_id, 0, self.clock.now_ms(), 1) {
            Ok(left) if left.is_empty() => {}
            Ok(_) => self.wake(p.user_id, &[p.device_id]),
            Err(e) => tracing::warn!(error = %e, "relay: mailbox check after a session failed"),
        }
    }
}

/// One mailbox envelope per device of `user`.
fn envelopes<'a>(
    user: Ulid,
    devices: &'a [u8],
    msg_id: Ulid,
    frame: &'a Bytes,
    now: i64,
    deliver_at: i64,
    expires_at: i64,
) -> impl Iterator<Item = Envelope> + 'a {
    devices.iter().map(move |&d| Envelope {
        user_id: user,
        device_id: d,
        message_id: msg_id,
        seq: 0,
        payload: frame.clone(),
        server_ts: now,
        deliver_at: deliver_at.max(0),
        expires_at,
    })
}

/// Wakes the `missed` devices of `user` that registered a push endpoint (one device-list read).
fn wake_missed(w: &dyn crate::Waker, store: &aether_store::Store, user: Ulid, missed: &[u8]) {
    if missed.is_empty() {
        return;
    }
    let Ok(devs) = store.list_devices(user) else { return };
    for d in devs {
        if let Some(ep) = &d.push
            && missed.contains(&d.device_id)
        {
            w.wake(user, d.device_id, ep);
        }
    }
}

/// §6.4: the stored expiry (0 = mailbox default), or None when already expired.
pub(crate) fn expiry_of(expires_at: u64, now: i64) -> Option<i64> {
    if expires_at == 0 {
        return Some(0);
    }
    let at = expires_at as i64;
    if at <= now {
        return None;
    }
    Some(at.min(now.saturating_add(MAILBOX_RETENTION_MS)))
}

fn ulid(b: &[u8]) -> Ulid {
    let mut a = [0u8; 16];
    a.copy_from_slice(&b[..16]);
    Ulid(a)
}

/// A serialized `ServerFrame` with only `body` set (no seq, no ack).
pub(crate) fn frame(body: server_frame::Body) -> Vec<u8> {
    wire::ServerFrame { body: Some(body), ..Default::default() }.encode_to_vec()
}

/// Adds `ServerFrame.mailbox_id` to a serialized frame whose body has no id the device could acknowledge.
pub(crate) fn with_mailbox_id(mut frame: Vec<u8>, id: Ulid) -> Vec<u8> {
    pb::put_bytes(&mut frame, 14, &id.0);
    frame
}

pub(crate) fn error_frame(code: Code, message: &str, ref_seq: u32) -> Vec<u8> {
    frame(server_frame::Body::Error(wire::ServerError {
        code: code as i32,
        message: message.to_owned(),
        ref_seq,
        retry_after_ms: 0,
    }))
}

/// `RATE_LIMITED` with the time until the device's budget covers the frame.
pub(crate) fn rate_limited_frame(retry_after_ms: u32, ref_seq: u32) -> Vec<u8> {
    frame(server_frame::Body::Error(wire::ServerError {
        code: Code::RateLimited as i32,
        message: "send budget exhausted".to_owned(),
        ref_seq,
        retry_after_ms,
    }))
}

/// How long a sender waits before retrying a message whose recipient's mailboxes are all full.
pub(crate) const MAILBOX_FULL_RETRY_MS: u32 = 60_000;

/// `SERVER_RESTARTING` with the window the device should spread its reconnect over.
fn restarting_frame(spread_ms: u32) -> Vec<u8> {
    frame(server_frame::Body::Error(wire::ServerError {
        code: Code::ServerRestarting as i32,
        message: "gateway restarting".to_owned(),
        ref_seq: 0,
        retry_after_ms: spread_ms,
    }))
}

fn mailbox_full_frame(ref_seq: u32) -> Vec<u8> {
    frame(server_frame::Body::Error(wire::ServerError {
        code: Code::MailboxFull as i32,
        message: "recipient mailbox full".to_owned(),
        ref_seq,
        retry_after_ms: MAILBOX_FULL_RETRY_MS,
    }))
}

fn receipt(id: &Bytes, server_ts: u64, delivered: u32, queued: u32, registered: u32) -> Vec<u8> {
    frame(server_frame::Body::Receipt(wire::ServerReceipt {
        message_id: id.clone(),
        server_ts,
        delivered_devices: delivered,
        queued_devices: queued,
        recipient_devices: registered,
    }))
}

/// `ServerFrame{deliver: m'}` where m' is the client's message with fields `drop` removed and the server's sender
/// stamp (`sender`, None for sealed sender) and `server_ts` appended. Forwards the client's bytes when available.
pub(crate) fn deliver_frame(
    raw: Option<&[u8]>,
    m: &wire::EncryptedMessage,
    drop: &[u32],
    sender: Option<Principal>,
    server_ts: u64,
) -> Bytes {
    let mut inner = Vec::with_capacity(raw.map_or(0, <[u8]>::len) + 40);
    let copied = raw.is_some_and(|r| pb::copy_without(r, drop, &mut inner));
    if !copied {
        inner.clear();
        let mut c = m.clone();
        c.sender_user = Bytes::new();
        c.sender_device = 0;
        c.server_ts = 0;
        if drop.contains(&13) {
            c.fanout_recipients = Bytes::new();
        }
        c.encode(&mut inner).ok();
    }
    if let Some(p) = sender {
        pb::put_bytes(&mut inner, 2, &p.user_id.0);
        pb::put_uint(&mut inner, 3, u64::from(p.device_id));
    }
    pb::put_uint(&mut inner, 8, server_ts);
    let mut out = Vec::with_capacity(inner.len() + 6);
    pb::put_len(&mut out, 2, inner.len());
    out.extend_from_slice(&inner);
    Bytes::from(out)
}

// Only the dedicated listener can set this flag, after relay authentication.
// Allow 110 s before the client's single ping plus up to 330 s of waiting and
// 10 s scheduling slack. Do not override an operator's custom idle interval.
fn relay_idle(base: std::time::Duration, probes: bool) -> std::time::Duration {
    if probes && base == crate::Liveness::default().idle { std::time::Duration::from_secs(450) } else { base }
}

#[test]
fn dedicated_idle_window_respects_explicit_bounds() {
    use std::time::Duration;
    let base = crate::Liveness::default().idle;
    assert_eq!(relay_idle(base, false), base);
    assert_eq!(relay_idle(base, true), Duration::from_secs(450));
    assert_eq!(relay_idle(Duration::from_secs(15), true), Duration::from_secs(15));
}

#[cfg(test)]
mod tests {
    use super::*;

    #[test]
    fn only_slow_sessions_with_an_unanswered_delivery_suppress_early_hints() {
        use std::time::Duration;
        let sent = Instant::now();
        let now = sent + Duration::from_secs(2);
        assert!(!delayed_delivery(false, Some(sent), now));
        assert!(!delayed_delivery(true, None, now));
        assert!(!delayed_delivery(true, Some(sent), sent + Duration::from_millis(1999)));
        assert!(delayed_delivery(true, Some(sent), now));
    }

    #[test]
    fn live_hints_resume_after_recovery_and_a_bounded_quiet_period() {
        use std::time::Duration;
        let wake = Instant::now();
        let heard = wake + Duration::from_secs(1);
        let later = wake + Duration::from_secs(120);
        assert!(still_quiet(wake, heard, heard));
        assert!(still_quiet(wake, wake, later));
        assert!(!still_quiet(wake, heard, later));
        assert!(!still_quiet(wake, later, later));
    }

    #[test]
    fn quiet_mode_preserves_durable_frames_activity_stops_and_control() {
        use wire::presence_update::State;
        let live = |state: State| {
            let update = wire::PresenceUpdate { state: state as i32, ..Default::default() };
            let frame = Bytes::from(frame(server_frame::Body::Presence(update)));
            Delivery { message_id: Ulid([0; 16]), frame }
        };
        for state in [State::Typing, State::Online, State::RecordingVoice] {
            let mut d = live(state);
            assert!(optional_presence(&d));
            d.message_id = Ulid([1; 16]);
            assert!(!optional_presence(&d));
        }
        for state in [State::Offline, State::Paused, State::InCall] {
            assert!(!optional_presence(&live(state)));
        }
        let control = Bytes::from(frame(server_frame::Body::Pong(wire::Pong::default())));
        assert!(!optional_presence(&Delivery { message_id: Ulid([0; 16]), frame: control }));
    }

    #[test]
    fn dedupe_window_is_fifo_4096() {
        let mut s = Seen::default();
        let id = |n: u32| {
            let mut a = [1u8; 16];
            a[12..].copy_from_slice(&n.to_be_bytes());
            Ulid(a)
        };
        assert!(s.mark(&Ulid([0; 16]), 0) && s.mark(&Ulid([0; 16]), 0), "zero ids are never deduplicated");
        for n in 0..4096 {
            assert!(s.mark(&id(n), 0));
        }
        assert!(!s.mark(&id(0), 0));
        assert!(s.mark(&id(4096), 0), "evicts id 0");
        assert!(s.mark(&id(0), 0));
        assert!(!s.mark(&id(4096), 0));
    }

    #[test]
    fn dedupe_window_is_released_after_catch_up() {
        let mut s = Seen::default();
        let id = Ulid([7; 16]);
        assert!(s.mark(&id, 1_000));
        s.hold_until(1_000 + DEDUPE_GRACE_MS);
        assert!(!s.mark(&id, 1_000 + DEDUPE_GRACE_MS), "still deduplicated within the grace period");
        assert!(s.mark(&id, 1_001 + DEDUPE_GRACE_MS), "forgotten after it");
        assert_eq!((s.set.capacity(), s.ring.capacity()), (0, 0), "memory released");
        assert!(s.mark(&id, 2_000 + DEDUPE_GRACE_MS) && s.ring.capacity() == 0, "nothing is remembered outside a hold");
        s.hold_until(i64::MAX);
        assert!(s.mark(&id, i64::MAX - 1));
        assert!(!s.mark(&id, i64::MAX - 1), "a new catch-up holds the window again");
    }

    #[test]
    fn expiry_rules() {
        assert_eq!(expiry_of(0, 1000), Some(0));
        assert_eq!(expiry_of(1000, 1000), None);
        assert_eq!(expiry_of(1001, 1000), Some(1001));
        assert_eq!(expiry_of(u64::MAX, 1000), None, "wraps negative as in Go");
        assert_eq!(expiry_of(1000 + 90 * 86_400_000, 1000), Some(1000 + MAILBOX_RETENTION_MS));
    }

    #[test]
    fn go_reference_frames() {
        // §4.2 table: Pong{42, 1765000000000} with ack_seq [1] parses equal to the Go bytes.
        let f = frame(server_frame::Body::Pong(wire::Pong { client_ts: 42, server_ts: 1_765_000_000_000 }));
        let mut b = f.clone();
        pb::put_len(&mut b, 13, 1);
        b.push(1);
        b.extend_from_slice(&[0x08, 0x03]);
        let go = hex("6a01014a09082a1080e4ca91af330803");
        assert_eq!(wire::ServerFrame::decode(&b[..]).unwrap(), wire::ServerFrame::decode(&go[..]).unwrap());
        let e = error_frame(Code::UnknownRecipient, "no such device", 7);
        assert_eq!(hex_of(&e), "62140804120e6e6f2073756368206465766963651807");
    }

    #[test]
    fn deliver_frame_matches_go_and_keeps_unknown_fields() {
        let m = wire::EncryptedMessage {
            id: Bytes::from((1..=16).collect::<Vec<u8>>()),
            sender_user: Bytes::from(vec![9; 16]),
            sender_device: 5,
            recipient: Bytes::from((0x40..=0x4f).collect::<Vec<u8>>()),
            r#type: 1,
            ciphertext: Bytes::from_static(b"sealed"),
            ..Default::default()
        };
        let mut raw = m.encode_to_vec();
        pb::put_bytes(&mut raw, 200, b"future");
        let p = Principal { user_id: Ulid(std::array::from_fn(|i| 0x20 + i as u8)), device_id: 1 };
        let f = deliver_frame(Some(&raw), &m, &[2, 3, 8], Some(p), 1_765_000_000_000);
        let go = hex(
            "12490a100102030405060708090a0b0c0d0e0f101210202122232425262728292a2b2c2d2e2f18012210404142434445464748494a4b4c4d4e4f30013a067365616c65644080e4ca91af33",
        );
        assert_eq!(wire::ServerFrame::decode(&f[..]).unwrap(), wire::ServerFrame::decode(&go[..]).unwrap());
        assert!(f.windows(6).any(|w| w == b"future"), "unknown field forwarded");
        let sealed = deliver_frame(None, &m, &[2, 3, 8], None, 7);
        let Some(server_frame::Body::Deliver(d)) = wire::ServerFrame::decode(&sealed[..]).unwrap().body else {
            panic!("not a delivery")
        };
        assert!(d.sender_user.is_empty() && d.sender_device == 0 && d.server_ts == 7);
    }

    fn hex(s: &str) -> Vec<u8> {
        (0..s.len()).step_by(2).map(|i| u8::from_str_radix(&s[i..i + 2], 16).unwrap()).collect()
    }

    fn hex_of(b: &[u8]) -> String {
        b.iter().map(|x| format!("{x:02x}")).collect()
    }
}
