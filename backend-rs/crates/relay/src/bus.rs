//! The live bus (contract 03 §8.1): per-device fan-out of frames to the sessions of this process.
//!
//! Single-replica by design — the whole gateway runs on one box — so the bus is a sharded map of bounded channels.
//! A full channel drops the delivery and marks the session as lagging: once it has worked through its channel it reads
//! the mailbox again (every persisted frame is still there; only ephemeral ones are lost). Publishing never blocks a
//! sender behind a slow reader.

use aether_core::Ulid;
use aether_core::http::DedicatedRelay;
use bytes::Bytes;
use std::collections::HashMap;
use std::sync::atomic::{AtomicBool, AtomicU64, Ordering};
use std::sync::{Arc, Mutex};
use tokio::sync::mpsc;

/// Per-subscriber channel capacity (Go: 256).
pub const SUBSCRIBER_CAPACITY: usize = 256;

const SHARDS: usize = 32;

/// One frame for one device: its mailbox message id (zero for live-only frames) and the serialized `ServerFrame`
/// without `seq`.
#[derive(Debug, Clone)]
pub struct Delivery {
    pub message_id: Ulid,
    pub frame: Bytes,
}

/// The revoke marker: an empty delivery with this id ends a session (account deletion §10, device removal, a new
/// registration of the account).
pub const REVOKE_MARKER: Ulid = Ulid([0xff; 16]);

type Key = (Ulid, u8);
/// Channels carry an `Arc`: tokio allocates a channel's slots 32 at a time, so every idle session holds 32 slots, and
/// at 8 bytes instead of 48 that block is 1.3 KiB smaller. One allocation per publish is shared by all subscribers.
type Subscribers = Vec<Subscriber>;

struct Subscriber {
    id: u64,
    transport: Option<DedicatedRelay>,
    tx: mpsc::Sender<Arc<Delivery>>,
    flags: Arc<Flags>,
}

/// What a session must learn even when its channel is full.
#[derive(Default)]
struct Flags {
    /// A stored delivery was dropped: the mailbox holds frames this session was never handed.
    lagged: AtomicBool,
    /// The device's registration ended.
    revoked: AtomicBool,
}

/// In-process bus.
pub struct Bus {
    shards: Box<[Mutex<HashMap<Key, Subscribers>>]>,
    next_id: AtomicU64,
}

impl Default for Bus {
    fn default() -> Self {
        Bus { shards: (0..SHARDS).map(|_| Mutex::new(HashMap::new())).collect(), next_id: AtomicU64::new(1) }
    }
}

impl Bus {
    fn shard(&self, key: &Key) -> &Mutex<HashMap<Key, Subscribers>> {
        // ULID bytes 6.. are random: a cheap, well-spread shard index.
        let i = (usize::from(key.0.0[15]) ^ usize::from(key.1)) % SHARDS;
        &self.shards[i]
    }

    /// Sends `d` to every current subscriber of `(user, device)` without blocking. Returns whether the bus
    /// accepted it (always true, as Go's memory bus: a missing or full subscriber is not an error).
    pub fn publish(&self, user: Ulid, device: u8, d: &Delivery) -> bool {
        self.publish_live(user, device, d);
        true
    }

    /// Like [`Bus::publish`], returning whether a live session took the delivery. A session whose channel is full is
    /// not reading (a slow link, or a phone that is gone), so it does not count: the caller wakes the device instead.
    pub fn publish_live(&self, user: Ulid, device: u8, d: &Delivery) -> bool {
        let key = (user, device);
        let shard = self.shard(&key).lock().unwrap_or_else(|e| e.into_inner());
        let Some(subs) = shard.get(&key) else { return false };
        let shared = Arc::new(d.clone());
        let mut taken = false;
        for s in subs {
            // A closed channel is about to unsubscribe.
            match s.tx.try_send(shared.clone()) {
                Ok(()) => taken = true,
                Err(mpsc::error::TrySendError::Full(d)) if !d.message_id.is_zero() => {
                    s.flags.lagged.store(true, Ordering::Release);
                    // The session looks at the flag when its channel is empty. If it emptied it before the flag was
                    // set, this send succeeds and wakes it; otherwise there is still something queued to wake it.
                    taken |= s.tx.try_send(d).is_ok();
                }
                Err(_) => {}
            }
        }
        taken
    }

    /// Ends the live sessions of `(user, device)`, however far behind they are.
    pub fn revoke(&self, user: Ulid, device: u8) {
        let key = (user, device);
        let shard = self.shard(&key).lock().unwrap_or_else(|e| e.into_inner());
        let marker = Arc::new(Delivery { message_id: REVOKE_MARKER, frame: Bytes::new() });
        for s in shard.get(&key).into_iter().flatten() {
            s.flags.revoked.store(true, Ordering::Release);
            let _ = s.tx.try_send(marker.clone());
        }
    }

    /// Whether `(user, device)` has any session.
    pub fn is_online(&self, user: Ulid, device: u8) -> bool {
        let key = (user, device);
        self.shard(&key).lock().unwrap_or_else(|e| e.into_inner()).contains_key(&key)
    }

    /// Subscribes to `(user, device)`; deliveries published after this returns are received until the
    /// subscription is dropped.
    pub fn subscribe(self: &Arc<Self>, user: Ulid, device: u8) -> Subscription {
        self.subscribe_transport(user, device, None)
    }

    pub(crate) fn subscribe_transport(
        self: &Arc<Self>,
        user: Ulid,
        device: u8,
        transport: Option<DedicatedRelay>,
    ) -> Subscription {
        let (tx, rx) = mpsc::channel(SUBSCRIBER_CAPACITY);
        let id = self.next_id.fetch_add(1, Ordering::Relaxed);
        let key = (user, device);
        let flags = Arc::new(Flags::default());
        let contact_probes = transport.as_ref().is_some_and(|t| t.contact_probes);
        let sub = Subscriber { id, transport, tx, flags: flags.clone() };
        self.shard(&key).lock().unwrap_or_else(|e| e.into_inner()).entry(key).or_default().push(sub);
        Subscription { bus: self.clone(), key, id, flags, rx, contact_probes }
    }

    /// Number of live subscriptions (tests and metrics).
    pub fn subscriptions(&self) -> usize {
        self.shards
            .iter()
            .map(|s| s.lock().unwrap_or_else(|e| e.into_inner()).values().map(Vec::len).sum::<usize>())
            .sum()
    }
}

/// A live subscription; unregisters on drop.
pub struct Subscription {
    pub(crate) contact_probes: bool,
    bus: Arc<Bus>,
    key: Key,
    id: u64,
    flags: Arc<Flags>,
    pub rx: mpsc::Receiver<Arc<Delivery>>,
}

impl Subscription {
    /// Called once after authentication and the first handled client frame. A losing
    /// handshake, a delayed older session or another device must not retire this session.
    pub(crate) fn retire_older(&self) {
        let mut close = Vec::new();
        {
            let mut shard = self.bus.shard(&self.key).lock().unwrap_or_else(|e| e.into_inner());
            let Some(subs) = shard.get_mut(&self.key) else { return };
            let current = subs.iter().find(|s| s.id == self.id).and_then(|s| s.transport.as_ref()).map(|t| t.id);
            for sub in subs {
                if sub.id < self.id && sub.transport.as_ref().is_some_and(|t| Some(t.id) != current) {
                    close.extend(sub.transport.take());
                }
            }
        }
        // Transport callbacks must never run under the shard lock.
        for handle in close {
            (handle.retire)();
        }
    }

    /// Whether stored deliveries were dropped since the last call.
    pub fn take_lagged(&self) -> bool {
        self.flags.lagged.load(Ordering::Acquire) && self.flags.lagged.swap(false, Ordering::AcqRel)
    }

    /// Whether the device's registration ended ([`Bus::revoke`]).
    pub fn revoked(&self) -> bool {
        self.flags.revoked.load(Ordering::Acquire)
    }
}

impl Drop for Subscription {
    fn drop(&mut self) {
        let mut shard = self.bus.shard(&self.key).lock().unwrap_or_else(|e| e.into_inner());
        if let Some(subs) = shard.get_mut(&self.key) {
            subs.retain(|s| s.id != self.id);
            if subs.is_empty() {
                shard.remove(&self.key);
            }
        }
    }
}

#[cfg(test)]
mod tests {
    use super::*;

    fn d(n: u8) -> Delivery {
        Delivery { message_id: Ulid([n; 16]), frame: Bytes::from(vec![n]) }
    }

    #[tokio::test]
    async fn fans_out_to_every_subscriber_of_the_device_only() {
        let bus = Arc::new(Bus::default());
        let u = Ulid([7; 16]);
        let mut a = bus.subscribe(u, 1);
        let mut b = bus.subscribe(u, 1);
        let mut other = bus.subscribe(u, 2);
        assert!(bus.publish(u, 1, &d(1)));
        assert_eq!(a.rx.recv().await.unwrap().frame[0], 1);
        assert_eq!(b.rx.recv().await.unwrap().frame[0], 1);
        assert!(other.rx.try_recv().is_err());
        drop(a);
        drop(b);
        drop(other);
        assert_eq!(bus.subscriptions(), 0);
    }

    #[tokio::test]
    async fn only_older_opted_in_connections_of_the_same_device_retire() {
        let bus = Arc::new(Bus::default());
        let u = Ulid([1; 16]);
        let closed = Arc::new(AtomicU64::new(0));
        let handle = |id: usize| {
            let count = closed.clone();
            Some(DedicatedRelay {
                contact_probes: true,
                id,
                retire: Arc::new(move || {
                    count.fetch_add(1, Ordering::Relaxed);
                }),
            })
        };
        let old = bus.subscribe_transport(u, 1, handle(1));
        let legacy = bus.subscribe(u, 1);
        let _other = bus.subscribe_transport(u, 2, handle(2));
        let _peer = bus.subscribe_transport(Ulid([2; 16]), 1, handle(3));
        let _same = bus.subscribe_transport(u, 1, handle(4));
        let current = bus.subscribe_transport(u, 1, handle(4));
        let _future = bus.subscribe_transport(u, 1, handle(5));
        assert!(old.contact_probes);
        assert!(!legacy.contact_probes);
        old.retire_older();
        assert_eq!(closed.load(Ordering::Relaxed), 0);
        current.retire_older();
        current.retire_older();
        assert_eq!(closed.load(Ordering::Relaxed), 1);
        let ws = bus.subscribe(u, 1);
        ws.retire_older();
        assert_eq!(closed.load(Ordering::Relaxed), 4);
        assert!(!old.revoked());
    }

    #[tokio::test]
    async fn full_channel_drops_instead_of_blocking() {
        let bus = Arc::new(Bus::default());
        let u = Ulid([1; 16]);
        let mut s = bus.subscribe(u, 1);
        for i in 0..(SUBSCRIBER_CAPACITY + 10) {
            bus.publish(u, 1, &d(i as u8));
        }
        let mut n = 0;
        while s.rx.try_recv().is_ok() {
            n += 1;
        }
        assert_eq!(n, SUBSCRIBER_CAPACITY);
    }
}
