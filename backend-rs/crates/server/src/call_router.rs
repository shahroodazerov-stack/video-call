//! In-memory, zero-disk, drop-oldest ephemeral call media router for `MuxKind::CallMedia`.
//!
//! Routes SFrame-encrypted voice, semantic speech, face-mesh, surroundings ROI, and 1-RTT binary
//! call setup packets between stealth sessions keyed strictly by ephemeral 16-byte `call_id`
//! (zero user identity metadata and zero database persistence).
//!
//! Each participant inbox maintains:
//! - a non-evicting control queue (capacity 32) for `SetupOffer`, `SetupAccept`, `SetupHangup`,
//!   `GearHint`, `RoiRequest`, `PortraitChunk`, `RealitySnapshot`, and `WalkieChunk`;
//! - a strict drop-oldest real-time media ring (capacity 4) for `Voice*`, `SemanticSpeech`,
//!   `FaceMesh`, and `SurroundingsRoi` so stalled 320 b/s links never build multi-second TCP
//!   bufferbloat or delay fresh speech.

use aether_stealth::call::{CallMediaKind, CallMediaPacket};
use bytes::Bytes;
use std::collections::{HashMap, VecDeque};
use std::sync::atomic::{AtomicU64, Ordering};
use std::sync::{Arc, Mutex};
use std::time::{Duration, Instant};
use tokio::sync::Notify;

const MAX_ACTIVE_CALLS: usize = 8_192;
const MAX_PARTICIPANTS_PER_CALL: usize = 6;
const CONTROL_QUEUE_CAP: usize = 32;
const MEDIA_RING_CAP: usize = 4;
const CALL_IDLE_TTL: Duration = Duration::from_secs(120);

#[derive(Default)]
struct InboxState {
    control: VecDeque<Bytes>,
    media: VecDeque<Bytes>,
    closed: bool,
}

/// Per-connection outbound inbox prioritizing control frames ahead of drop-oldest real-time media.
pub struct PeerMediaInbox {
    state: Mutex<InboxState>,
    notify: Notify,
}

impl PeerMediaInbox {
    pub fn new() -> Arc<Self> {
        Arc::new(Self { state: Mutex::new(InboxState::default()), notify: Notify::new() })
    }

    /// Enqueues a control or drop-oldest media frame. Returns `true` if a stale media frame was
    /// evicted to keep latency fresh.
    pub fn push(&self, raw: Bytes, is_control: bool) -> (bool, bool) {
        let Ok(mut st) = self.state.lock() else {
            return (false, false);
        };
        if st.closed {
            return (false, false);
        }
        let mut evicted_stale = false;
        if is_control {
            if st.control.len() >= CONTROL_QUEUE_CAP {
                // Control queue saturated by hostile or dead peer; drop oldest non-critical entry.
                st.control.pop_front();
                evicted_stale = true;
            }
            st.control.push_back(raw);
        } else {
            if st.media.len() >= MEDIA_RING_CAP {
                st.media.pop_front();
                evicted_stale = true;
            }
            st.media.push_back(raw);
        }
        drop(st);
        self.notify.notify_one();
        (true, evicted_stale)
    }

    /// Waits for the next outbound frame, always draining control frames ahead of real-time media.
    pub async fn recv(&self) -> Option<Bytes> {
        loop {
            let notified = self.notify.notified();
            {
                let Ok(mut st) = self.state.lock() else {
                    return None;
                };
                if let Some(frame) = st.control.pop_front() {
                    return Some(frame);
                }
                if let Some(frame) = st.media.pop_front() {
                    return Some(frame);
                }
                if st.closed {
                    return None;
                }
            }
            notified.await;
        }
    }

    /// Closes the inbox so any waiter exits cleanly.
    pub fn close(&self) {
        if let Ok(mut st) = self.state.lock() {
            st.closed = true;
        }
        self.notify.notify_waiters();
    }
}

struct CallRoom {
    participants: HashMap<u64, Arc<PeerMediaInbox>>,
    pending_offer: Option<(u64, Bytes)>,
    last_activity: Instant,
}

/// Snapshot of live and cumulative stealth `MuxKind::CallMedia` activity.
#[derive(Debug, Default, Clone, Copy)]
pub struct StealthCallStats {
    pub active_calls: usize,
    pub active_participants: usize,
    pub calls_started: u64,
    pub voice_frames: u64,
    pub video_frames: u64,
    pub semantic_frames: u64,
    #[allow(dead_code)]
    pub routed_frames: u64,
    pub routed_bytes: u64,
    #[allow(dead_code)]
    pub dropped_stale_frames: u64,
}

/// Zero-disk in-memory router binding stealth sessions to ephemeral `call_id` rooms.
pub struct EphemeralCallRouter {
    next_conn_id: AtomicU64,
    rooms: Mutex<HashMap<[u8; 16], CallRoom>>,
    calls_started: AtomicU64,
    voice_frames: AtomicU64,
    video_frames: AtomicU64,
    semantic_frames: AtomicU64,
    routed_frames: AtomicU64,
    routed_bytes: AtomicU64,
    dropped_stale_frames: AtomicU64,
}

impl EphemeralCallRouter {
    pub fn new() -> Arc<Self> {
        Arc::new(Self {
            next_conn_id: AtomicU64::new(1),
            rooms: Mutex::new(HashMap::new()),
            calls_started: AtomicU64::new(0),
            voice_frames: AtomicU64::new(0),
            video_frames: AtomicU64::new(0),
            semantic_frames: AtomicU64::new(0),
            routed_frames: AtomicU64::new(0),
            routed_bytes: AtomicU64::new(0),
            dropped_stale_frames: AtomicU64::new(0),
        })
    }

    /// Allocates a unique connection handle with an RAII cleanup guard for one stealth session.
    pub fn register_connection(self: &Arc<Self>) -> CallSessionGuard {
        let conn_id = self.next_conn_id.fetch_add(1, Ordering::Relaxed);
        CallSessionGuard {
            conn_id,
            inbox: PeerMediaInbox::new(),
            router: Arc::clone(self),
            joined_calls: Mutex::new(Vec::new()),
        }
    }

    /// Routes one inbound `MuxKind::CallMedia` payload from `conn_id` to all other participants in
    /// the ephemeral room `packet.call_id`.
    ///
    /// * Joins `conn_id` into `packet.call_id` on first packet (up to 6 participants).
    /// * Retains the latest `< 200 B` `SetupOffer` so an asymmetric 320 b/s callee joining after
    ///   the caller receives it immediately without a race.
    /// * Absorbs `CoverPad` frames at the origin so uplink traffic-analysis padding never wastes
    ///   the peer's constrained downlink.
    /// * Forwards `SetupHangup` to remaining peers and removes `conn_id` from that room.
    pub fn route(&self, guard: &CallSessionGuard, raw: Bytes) -> Result<usize, std::io::Error> {
        let pkt = CallMediaPacket::decode(raw.clone())?;
        if pkt.media_kind == CallMediaKind::CoverPad {
            return Ok(0);
        }
        let is_control = pkt.is_control();
        let is_offer = pkt.media_kind == CallMediaKind::SetupOffer;
        let is_hangup = pkt.media_kind == CallMediaKind::SetupHangup;
        let kind = pkt.media_kind;
        let raw_len = raw.len() as u64;
        let call_id = pkt.call_id;

        let (targets, catchup_offer): (Vec<Arc<PeerMediaInbox>>, Option<Bytes>) = {
            let Ok(mut rooms) = self.rooms.lock() else {
                return Ok(0);
            };
            let now = Instant::now();
            // Opportunistic TTL eviction when table grows.
            if rooms.len() >= MAX_ACTIVE_CALLS / 2 {
                rooms.retain(|_, room| {
                    !room.participants.is_empty() && now.duration_since(room.last_activity) < CALL_IDLE_TTL
                });
            }
            if !rooms.contains_key(&call_id)
                && rooms.len() >= MAX_ACTIVE_CALLS
                && let Some(oldest) = rooms.iter().min_by_key(|(_, room)| room.last_activity).map(|(id, _)| *id)
            {
                rooms.remove(&oldest);
            }

            let room = rooms.entry(call_id).or_insert_with(|| CallRoom {
                participants: HashMap::with_capacity(2),
                pending_offer: None,
                last_activity: now,
            });
            room.last_activity = now;

            let mut catchup = None;
            if !is_hangup
                && !room.participants.contains_key(&guard.conn_id)
                && room.participants.len() < MAX_PARTICIPANTS_PER_CALL
            {
                room.participants.insert(guard.conn_id, Arc::clone(&guard.inbox));
                if let Ok(mut joined) = guard.joined_calls.lock()
                    && !joined.contains(&call_id)
                {
                    joined.push(call_id);
                }
                if !is_offer
                    && let Some((offer_sender, offer_bytes)) = &room.pending_offer
                    && *offer_sender != guard.conn_id
                {
                    catchup = Some(offer_bytes.clone());
                }
            }

            if is_offer {
                room.pending_offer = Some((guard.conn_id, raw.clone()));
                self.calls_started.fetch_add(1, Ordering::Relaxed);
            }

            let peers = room
                .participants
                .iter()
                .filter(|(id, _)| **id != guard.conn_id)
                .map(|(_, inbox)| Arc::clone(inbox))
                .collect::<Vec<_>>();

            if is_hangup {
                room.participants.remove(&guard.conn_id);
                room.pending_offer = None;
                if room.participants.is_empty() {
                    rooms.remove(&call_id);
                }
            }
            (peers, catchup)
        };

        if let Some(offer_bytes) = catchup_offer {
            let _ = guard.inbox.push(offer_bytes, true);
        }

        let mut delivered = 0usize;
        for peer in targets {
            let (ok, evicted) = peer.push(raw.clone(), is_control);
            if ok {
                delivered += 1;
            }
            if evicted {
                self.dropped_stale_frames.fetch_add(1, Ordering::Relaxed);
            }
        }
        if delivered > 0 {
            let d = delivered as u64;
            self.routed_frames.fetch_add(d, Ordering::Relaxed);
            self.routed_bytes.fetch_add(raw_len.saturating_mul(d), Ordering::Relaxed);
            match kind {
                CallMediaKind::VoiceCodec2
                | CallMediaKind::VoiceLpc10
                | CallMediaKind::VoiceOpus
                | CallMediaKind::WalkieChunk => {
                    self.voice_frames.fetch_add(d, Ordering::Relaxed);
                }
                CallMediaKind::FaceMesh
                | CallMediaKind::SurroundingsRoi
                | CallMediaKind::PortraitChunk
                | CallMediaKind::RealitySnapshot => {
                    self.video_frames.fetch_add(d, Ordering::Relaxed);
                }
                CallMediaKind::SemanticSpeech => {
                    self.semantic_frames.fetch_add(d, Ordering::Relaxed);
                }
                _ => {}
            }
        }
        Ok(delivered)
    }

    fn unregister_all(&self, conn_id: u64, call_ids: &[[u8; 16]]) {
        let Ok(mut rooms) = self.rooms.lock() else {
            return;
        };
        for id in call_ids {
            if let Some(room) = rooms.get_mut(id) {
                room.participants.remove(&conn_id);
                if room.participants.is_empty() {
                    rooms.remove(id);
                }
            }
        }
    }

    /// Detailed snapshot for the operator dashboard.
    pub fn snapshot(&self) -> StealthCallStats {
        let (active_calls, active_participants) = self
            .rooms
            .lock()
            .map(|r| (r.len(), r.values().map(|room| room.participants.len()).sum()))
            .unwrap_or((0, 0));
        StealthCallStats {
            active_calls,
            active_participants,
            calls_started: self.calls_started.load(Ordering::Relaxed),
            voice_frames: self.voice_frames.load(Ordering::Relaxed),
            video_frames: self.video_frames.load(Ordering::Relaxed),
            semantic_frames: self.semantic_frames.load(Ordering::Relaxed),
            routed_frames: self.routed_frames.load(Ordering::Relaxed),
            routed_bytes: self.routed_bytes.load(Ordering::Relaxed),
            dropped_stale_frames: self.dropped_stale_frames.load(Ordering::Relaxed),
        }
    }

    #[cfg(test)]
    pub fn stats(&self) -> (usize, u64, u64) {
        let s = self.snapshot();
        (s.active_calls, s.routed_frames, s.dropped_stale_frames)
    }
}

/// RAII registration for one stealth connection; cleans up all active call memberships on drop.
pub struct CallSessionGuard {
    conn_id: u64,
    inbox: Arc<PeerMediaInbox>,
    router: Arc<EphemeralCallRouter>,
    joined_calls: Mutex<Vec<[u8; 16]>>,
}

impl CallSessionGuard {
    pub async fn recv(&self) -> Option<Bytes> {
        self.inbox.recv().await
    }
}

impl Drop for CallSessionGuard {
    fn drop(&mut self) {
        self.inbox.close();
        if let Ok(mut joined) = self.joined_calls.lock() {
            let ids = std::mem::take(&mut *joined);
            self.router.unregister_all(self.conn_id, &ids);
        }
    }
}

#[cfg(test)]
#[allow(clippy::unwrap_used)]
mod tests {
    use super::*;
    use aether_stealth::call::{FLAG_CONSTANT_COVER, FLAG_RELIABLE_CONTROL};

    fn make_pkt(call_id: [u8; 16], kind: CallMediaKind, seq: u16, payload: &[u8]) -> Bytes {
        CallMediaPacket {
            flags: if kind.is_control_priority() { FLAG_RELIABLE_CONTROL } else { 0 },
            call_id,
            room_slot: 0,
            sender_slot: 0,
            media_kind: kind,
            seq,
            ts_ms_delta: 200,
            payload: Bytes::copy_from_slice(payload),
        }
        .encode()
        .unwrap()
    }

    #[tokio::test]
    async fn drop_oldest_evicts_stale_media_without_dropping_control_frames() {
        let router = EphemeralCallRouter::new();
        let alice = router.register_connection();
        let bob = router.register_connection();
        let cid = [0x42; 16];

        // Both join via offer / accept. Bob immediately receives the cached SetupOffer catch-up!
        assert_eq!(router.route(&alice, make_pkt(cid, CallMediaKind::SetupOffer, 1, b"offer")).unwrap(), 0);
        assert_eq!(router.route(&bob, make_pkt(cid, CallMediaKind::SetupAccept, 1, b"accept")).unwrap(), 1);
        let _ = alice.recv().await.unwrap(); // accept received
        assert_eq!(CallMediaPacket::decode(bob.recv().await.unwrap()).unwrap().media_kind, CallMediaKind::SetupOffer);

        // Alice sends 10 voice frames while Bob is stalled at 320 b/s, plus 1 urgent GearHint control frame.
        for seq in 1..=10u16 {
            router.route(&alice, make_pkt(cid, CallMediaKind::VoiceCodec2, seq, &[seq as u8])).unwrap();
        }
        router.route(&alice, make_pkt(cid, CallMediaKind::GearHint, 99, b"drop-to-g1")).unwrap();

        // Bob drains: control frame MUST arrive first, followed ONLY by the 4 freshest voice frames (7..=10)!
        let first = CallMediaPacket::decode(bob.recv().await.unwrap()).unwrap();
        assert_eq!(first.media_kind, CallMediaKind::GearHint);
        assert_eq!(first.seq, 99);

        let mut received_seqs = Vec::new();
        for _ in 0..MEDIA_RING_CAP {
            let p = CallMediaPacket::decode(bob.recv().await.unwrap()).unwrap();
            assert_eq!(p.media_kind, CallMediaKind::VoiceCodec2);
            received_seqs.push(p.seq);
        }
        assert_eq!(received_seqs, vec![7, 8, 9, 10]);

        let (active, routed, dropped) = router.stats();
        assert_eq!(active, 1);
        assert!(routed >= 12);
        assert_eq!(dropped, 6); // frames 1..=6 evicted as stale
    }

    #[tokio::test]
    async fn cover_pad_is_absorbed_at_origin_and_hangup_cleans_up_room() {
        let router = EphemeralCallRouter::new();
        let alice = router.register_connection();
        let bob = router.register_connection();
        let cid = [0x99; 16];

        router.route(&alice, make_pkt(cid, CallMediaKind::SetupOffer, 1, b"o")).unwrap();
        router.route(&bob, make_pkt(cid, CallMediaKind::SetupAccept, 1, b"a")).unwrap();
        let _ = alice.recv().await.unwrap();
        assert_eq!(CallMediaPacket::decode(bob.recv().await.unwrap()).unwrap().media_kind, CallMediaKind::SetupOffer);

        let pad = CallMediaPacket {
            flags: FLAG_CONSTANT_COVER,
            call_id: cid,
            room_slot: 0,
            sender_slot: 0,
            media_kind: CallMediaKind::CoverPad,
            seq: 2,
            ts_ms_delta: 250,
            payload: Bytes::from_static(&[0u8; 64]),
        }
        .encode()
        .unwrap();
        assert_eq!(router.route(&alice, pad).unwrap(), 0);

        // Hangup delivered to Bob, then both leave -> 0 active calls.
        assert_eq!(router.route(&alice, make_pkt(cid, CallMediaKind::SetupHangup, 3, b"bye")).unwrap(), 1);
        let h = CallMediaPacket::decode(bob.recv().await.unwrap()).unwrap();
        assert_eq!(h.media_kind, CallMediaKind::SetupHangup);

        drop(bob);
        drop(alice);
        assert_eq!(router.stats().0, 0);
    }

    #[tokio::test]
    async fn room_ready_fanout_delivers_to_multiple_peers() {
        let router = EphemeralCallRouter::new();
        let p1 = router.register_connection();
        let p2 = router.register_connection();
        let p3 = router.register_connection();
        let cid = [0x77; 16];

        router.route(&p1, make_pkt(cid, CallMediaKind::SetupOffer, 1, b"j1")).unwrap();
        router.route(&p2, make_pkt(cid, CallMediaKind::SetupAccept, 1, b"j2")).unwrap();
        router.route(&p3, make_pkt(cid, CallMediaKind::SetupAccept, 1, b"j3")).unwrap();
        let _ = p1.recv().await; // p2 accept
        let _ = p1.recv().await; // p3 accept
        let _ = p2.recv().await; // cached SetupOffer catch-up
        let _ = p2.recv().await; // p3 accept
        let _ = p3.recv().await; // cached SetupOffer catch-up

        let delivered = router.route(&p1, make_pkt(cid, CallMediaKind::FaceMesh, 5, b"mesh")).unwrap();
        assert_eq!(delivered, 2);
        assert_eq!(CallMediaPacket::decode(p2.recv().await.unwrap()).unwrap().seq, 5);
        assert_eq!(CallMediaPacket::decode(p3.recv().await.unwrap()).unwrap().seq, 5);
    }
}
