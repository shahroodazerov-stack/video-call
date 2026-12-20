//! Allocation state: the sharded 5-tuple table, per-allocation permissions and channel bindings, and the token
//! buckets that cap relayed bandwidth.
//!
//! Expiry is driven by one periodic sweep (no timer per permission): the hot paths only test for presence.

use parking_lot::{Mutex, RwLock};
use std::collections::HashMap;
use std::io;
use std::net::{IpAddr, SocketAddr};
use std::sync::Arc;
use std::sync::atomic::{AtomicBool, AtomicI64, AtomicU64, AtomicUsize, Ordering};
use std::time::Instant;
use tokio::io::{AsyncWrite, AsyncWriteExt};
use tokio::net::UdpSocket;
use tokio::sync::Notify;
use zeroize::Zeroize;

use crate::config::canonical_ip;

/// Client-to-server transport of a 5-tuple.
#[derive(Debug, Clone, Copy, PartialEq, Eq, Hash)]
pub enum Transport {
    /// UDP.
    Udp,
    /// TCP.
    Tcp,
    /// TLS over TCP.
    Tls,
}

/// The client-facing 5-tuple that names an allocation (RFC 8656 §2.2).
#[derive(Debug, Clone, Copy, PartialEq, Eq, Hash)]
pub struct FiveTuple {
    /// The client's source address as seen by the server.
    pub client: SocketAddr,
    /// The server address the client talks to.
    pub server: SocketAddr,
    /// The transport between them.
    pub transport: Transport,
}

/// Upper bound on permissions per allocation (bounds memory against a client spraying peers).
pub(crate) const MAX_PERMISSIONS: usize = 64;
/// Upper bound on channel bindings per allocation.
pub(crate) const MAX_CHANNELS: usize = 64;
/// A channel number or peer stays reserved this long after its binding expires (RFC 8656 §12).
pub(crate) const CHANNEL_COOLDOWN_MS: i64 = 300_000;

/// How the server reaches the client of an allocation.
#[derive(Clone)]
pub(crate) enum ClientSink {
    /// Through the UDP listener socket the allocation was made on.
    Udp(Arc<UdpSocket>),
    /// Through the client's TCP/TLS connection.
    Stream(Arc<StreamSink>),
}

type BoxedWriter = Box<dyn AsyncWrite + Send + Unpin>;

/// The write side of a TCP/TLS client connection, shared by the connection task (responses) and the allocation's
/// relay task (peer data).
pub(crate) struct StreamSink {
    writer: tokio::sync::Mutex<BoxedWriter>,
    dead: AtomicBool,
    /// Wakes the connection task when a write failed so it tears the connection down.
    pub(crate) dead_notify: Notify,
}

/// Longest a frame write may take before the connection is declared dead.
const STREAM_WRITE_TIMEOUT: std::time::Duration = std::time::Duration::from_secs(10);

impl StreamSink {
    pub(crate) fn new(writer: BoxedWriter) -> StreamSink {
        StreamSink { writer: tokio::sync::Mutex::new(writer), dead: AtomicBool::new(false), dead_notify: Notify::new() }
    }

    /// Writes one complete frame; false if the connection is (now) dead.
    pub(crate) async fn write(&self, frame: &[u8]) -> bool {
        if self.dead.load(Ordering::Relaxed) {
            return false;
        }
        let mut w = self.writer.lock().await;
        let ok = matches!(
            tokio::time::timeout(STREAM_WRITE_TIMEOUT, async {
                w.write_all(frame).await?;
                w.flush().await
            })
            .await,
            Ok(Ok(()))
        );
        if !ok {
            self.kill();
        }
        ok
    }

    pub(crate) fn kill(&self) {
        self.dead.store(true, Ordering::Relaxed);
        self.dead_notify.notify_one();
    }

    pub(crate) async fn shutdown(&self) {
        let mut w = self.writer.lock().await;
        let _ = tokio::time::timeout(STREAM_WRITE_TIMEOUT, w.shutdown()).await;
    }
}

/// A token bucket measured in bytes. Tokens are kept scaled by 10⁹ so refills are exact integer arithmetic.
pub(crate) struct Bucket {
    rate: u64,
    cap: u64,
    tokens: u64,
    last: Instant,
}

const SCALE: u64 = 1_000_000_000;

impl Bucket {
    /// `rate` bytes per second (0 = unlimited) with `burst` bytes of depth; starts full.
    pub(crate) fn new(rate: u64, burst: u64) -> Bucket {
        let cap = burst.max(1).saturating_mul(SCALE);
        Bucket { rate, cap, tokens: cap, last: Instant::now() }
    }

    /// Takes `n` bytes now; false (and nothing taken) if the bucket is short.
    pub(crate) fn take(&mut self, n: usize) -> bool {
        // Unlimited buckets skip the clock read.
        self.rate == 0 || self.take_at(n, Instant::now())
    }

    /// Takes `n` bytes at `now`.
    pub(crate) fn take_at(&mut self, n: usize, now: Instant) -> bool {
        if self.rate == 0 {
            return true;
        }
        let elapsed = u64::try_from(now.saturating_duration_since(self.last).as_nanos()).unwrap_or(u64::MAX);
        self.last = now;
        self.tokens = self.tokens.saturating_add(elapsed.saturating_mul(self.rate)).min(self.cap);
        let need = (n as u64).saturating_mul(SCALE);
        if self.tokens >= need {
            self.tokens -= need;
            true
        } else {
            false
        }
    }
}

#[derive(Debug, Clone, Copy)]
pub(crate) struct Permission {
    pub(crate) ip: IpAddr,
    pub(crate) expires_ms: i64,
}

#[derive(Debug, Clone, Copy)]
pub(crate) struct Channel {
    pub(crate) number: u16,
    pub(crate) peer: SocketAddr,
    pub(crate) expires_ms: i64,
    /// False once the binding expired: the number and peer stay reserved until the cooldown ends.
    pub(crate) active: bool,
}

/// Permissions and channel bindings of one allocation (typically a handful of entries: linear scans win).
#[derive(Default)]
pub(crate) struct Peers {
    pub(crate) perms: Vec<Permission>,
    pub(crate) channels: Vec<Channel>,
}

impl Peers {
    pub(crate) fn permitted(&self, ip: IpAddr) -> bool {
        let ip = canonical_ip(ip);
        self.perms.iter().any(|p| p.ip == ip)
    }

    /// The active channel bound to `peer`.
    pub(crate) fn channel_for(&self, peer: SocketAddr) -> Option<u16> {
        self.channels.iter().find(|c| c.active && c.peer == peer).map(|c| c.number)
    }

    /// The peer of active channel `number`.
    pub(crate) fn peer_of(&self, number: u16) -> Option<SocketAddr> {
        self.channels.iter().find(|c| c.active && c.number == number).map(|c| c.peer)
    }

    /// Installs or refreshes a permission; false if the per-allocation limit is reached.
    pub(crate) fn permit(&mut self, ip: IpAddr, expires_ms: i64) -> bool {
        let ip = canonical_ip(ip);
        if let Some(p) = self.perms.iter_mut().find(|p| p.ip == ip) {
            p.expires_ms = p.expires_ms.max(expires_ms);
            return true;
        }
        if self.perms.len() >= MAX_PERMISSIONS {
            return false;
        }
        self.perms.push(Permission { ip, expires_ms });
        true
    }

    /// Removes expired permissions, deactivates expired channels and forgets channels past their cooldown.
    pub(crate) fn sweep(&mut self, now_ms: i64) {
        self.perms.retain(|p| p.expires_ms > now_ms);
        for c in &mut self.channels {
            if c.active && c.expires_ms <= now_ms {
                c.active = false;
            }
        }
        self.channels.retain(|c| c.expires_ms + CHANNEL_COOLDOWN_MS > now_ms);
    }

    pub(crate) fn needs_sweep(&self, now_ms: i64) -> bool {
        self.perms.iter().any(|p| p.expires_ms <= now_ms)
            || self
                .channels
                .iter()
                .any(|c| (c.active && c.expires_ms <= now_ms) || c.expires_ms + CHANNEL_COOLDOWN_MS <= now_ms)
    }
}

/// Why a channel cannot be bound.
#[derive(Debug, Clone, Copy, PartialEq, Eq)]
pub(crate) enum BindError {
    /// The number or the peer is bound (or reserved) to something else: 400.
    Conflict,
    /// Per-allocation limit: 508.
    Full,
}

impl Peers {
    /// Binds or refreshes `number ↔ peer` (RFC 8656 §11.2 rules).
    pub(crate) fn bind(&mut self, number: u16, peer: SocketAddr, expires_ms: i64) -> Result<(), BindError> {
        for c in &mut self.channels {
            if c.number == number || c.peer == peer {
                if c.number != number || c.peer != peer {
                    return Err(BindError::Conflict);
                }
                c.expires_ms = expires_ms;
                c.active = true;
                return Ok(());
            }
        }
        if self.channels.len() >= MAX_CHANNELS {
            return Err(BindError::Full);
        }
        self.channels.push(Channel { number, peer, expires_ms, active: true });
        Ok(())
    }
}

/// One TURN allocation.
pub(crate) struct Allocation {
    pub(crate) five: FiveTuple,
    pub(crate) relay: UdpSocket,
    /// The advertised relayed transport address.
    pub(crate) relayed: SocketAddr,
    pub(crate) username: Box<str>,
    /// Long-term key of `username`, reused for the allocation's later requests.
    pub(crate) key: [u8; 16],
    /// Transaction id of the Allocate that created it (retransmissions get the same answer).
    pub(crate) alloc_tid: [u8; 12],
    pub(crate) expires_ms: AtomicI64,
    pub(crate) peers: RwLock<Peers>,
    /// Client → peer bandwidth.
    pub(crate) up: Mutex<Bucket>,
    /// Peer → client bandwidth.
    pub(crate) down: Mutex<Bucket>,
    closed: AtomicBool,
    close_notify: Notify,
    pub(crate) sink: ClientSink,
    relayed_bytes: AtomicU64,
    relayed_packets: AtomicU64,
    dropped: AtomicU64,
}

impl Drop for Allocation {
    fn drop(&mut self) {
        self.key.zeroize();
    }
}

pub(crate) struct NewAllocation {
    pub(crate) five: FiveTuple,
    pub(crate) relay: UdpSocket,
    pub(crate) relayed: SocketAddr,
    pub(crate) username: Box<str>,
    pub(crate) key: [u8; 16],
    pub(crate) alloc_tid: [u8; 12],
    pub(crate) expires_ms: i64,
    pub(crate) rate: u64,
    pub(crate) burst: u64,
    pub(crate) sink: ClientSink,
}

impl Allocation {
    pub(crate) fn new(n: NewAllocation) -> Allocation {
        Allocation {
            five: n.five,
            relay: n.relay,
            relayed: n.relayed,
            username: n.username,
            key: n.key,
            alloc_tid: n.alloc_tid,
            expires_ms: AtomicI64::new(n.expires_ms),
            peers: RwLock::new(Peers::default()),
            up: Mutex::new(Bucket::new(n.rate, n.burst)),
            down: Mutex::new(Bucket::new(n.rate, n.burst)),
            closed: AtomicBool::new(false),
            close_notify: Notify::new(),
            sink: n.sink,
            relayed_bytes: AtomicU64::new(0),
            relayed_packets: AtomicU64::new(0),
            dropped: AtomicU64::new(0),
        }
    }

    /// Counts one relayed packet of `n` application bytes, or one drop. Per-allocation counters keep the hot
    /// paths off shared cache lines; [`crate::TurnStats`] sums them on demand.
    pub(crate) fn count(&self, sent: bool, n: usize) {
        if sent {
            self.relayed_bytes.fetch_add(n as u64, Ordering::Relaxed);
            self.relayed_packets.fetch_add(1, Ordering::Relaxed);
        } else {
            self.dropped.fetch_add(1, Ordering::Relaxed);
        }
    }

    /// `(bytes, packets, dropped)`.
    pub(crate) fn counts(&self) -> (u64, u64, u64) {
        (
            self.relayed_bytes.load(Ordering::Relaxed),
            self.relayed_packets.load(Ordering::Relaxed),
            self.dropped.load(Ordering::Relaxed),
        )
    }

    /// `(bytes, packets, dropped)`, resetting them (when the allocation is retired).
    pub(crate) fn take_counts(&self) -> (u64, u64, u64) {
        (
            self.relayed_bytes.swap(0, Ordering::Relaxed),
            self.relayed_packets.swap(0, Ordering::Relaxed),
            self.dropped.swap(0, Ordering::Relaxed),
        )
    }

    pub(crate) fn user(&self) -> &str {
        crate::auth::rest_user(&self.username)
    }

    pub(crate) fn is_closed(&self) -> bool {
        self.closed.load(Ordering::Relaxed)
    }

    /// Marks the allocation closed and wakes its relay task.
    pub(crate) fn close(&self) {
        self.closed.store(true, Ordering::Relaxed);
        // notify_one stores a permit if the relay task is busy, so the wake-up is never lost.
        self.close_notify.notify_one();
    }

    pub(crate) async fn closed(&self) {
        self.close_notify.notified().await;
    }
}

const SHARDS: usize = 16;

/// Why an allocation cannot be reserved.
#[derive(Debug, Clone, Copy, PartialEq, Eq)]
pub(crate) enum QuotaError {
    /// 486 Allocation Quota Reached.
    User,
    /// 508 Insufficient Capacity.
    Total,
}

/// The allocation table: 16 read-mostly shards keyed by 5-tuple, plus quota accounting.
pub(crate) struct Table {
    shards: [RwLock<HashMap<FiveTuple, Arc<Allocation>>>; SHARDS],
    users: Mutex<HashMap<Box<str>, u32>>,
    /// Reserved + live allocations.
    total: AtomicUsize,
}

fn shard_of(k: &FiveTuple) -> usize {
    // A multiplicative mix of the client address: cheap, and it only spreads load (each shard's map keeps its
    // randomly keyed SipHash, so a client cannot aim collisions at one bucket chain).
    let ip = match k.client.ip() {
        IpAddr::V4(a) => u64::from(u32::from(a)),
        IpAddr::V6(a) => {
            let v = u128::from(a);
            (v as u64) ^ ((v >> 64) as u64)
        }
    };
    let x = (ip ^ (u64::from(k.client.port()) << 32)).wrapping_mul(0x9E37_79B9_7F4A_7C15);
    (x >> 60) as usize % SHARDS
}

impl Table {
    pub(crate) fn new() -> Table {
        Table {
            shards: std::array::from_fn(|_| RwLock::new(HashMap::new())),
            users: Mutex::new(HashMap::new()),
            total: AtomicUsize::new(0),
        }
    }

    pub(crate) fn get(&self, k: &FiveTuple) -> Option<Arc<Allocation>> {
        self.shards[shard_of(k)].read().get(k).cloned()
    }

    /// Runs `f` on the allocation without cloning the `Arc` (the packet hot path).
    pub(crate) fn with<R>(&self, k: &FiveTuple, f: impl FnOnce(&Allocation) -> R) -> Option<R> {
        let g = self.shards[shard_of(k)].read();
        g.get(k).map(|a| f(a))
    }

    pub(crate) fn len(&self) -> usize {
        self.total.load(Ordering::Relaxed)
    }

    /// Reserves quota for one allocation of `user`.
    pub(crate) fn reserve(&self, user: &str, per_user: u32, total: u32) -> Result<(), QuotaError> {
        let mut users = self.users.lock();
        let n = users.get(user).copied().unwrap_or(0);
        if n >= per_user {
            return Err(QuotaError::User);
        }
        if self.total.load(Ordering::Relaxed) >= total as usize {
            return Err(QuotaError::Total);
        }
        self.total.fetch_add(1, Ordering::Relaxed);
        users.insert(user.into(), n + 1);
        Ok(())
    }

    /// Returns quota reserved with [`Table::reserve`].
    pub(crate) fn release(&self, user: &str) {
        let mut users = self.users.lock();
        if let Some(n) = users.get_mut(user) {
            *n -= 1;
            if *n == 0 {
                users.remove(user);
            }
            self.total.fetch_sub(1, Ordering::Relaxed);
        }
    }

    /// Inserts a new allocation (quota already reserved). Fails if the 5-tuple is taken.
    pub(crate) fn insert(&self, a: Arc<Allocation>) -> Result<(), Arc<Allocation>> {
        let mut g = self.shards[shard_of(&a.five)].write();
        if g.contains_key(&a.five) {
            return Err(a);
        }
        g.insert(a.five, a);
        Ok(())
    }

    /// Removes and closes the allocation of `k`, releasing its quota.
    pub(crate) fn remove(&self, k: &FiveTuple) -> Option<Arc<Allocation>> {
        let removed = self.shards[shard_of(k)].write().remove(k);
        if let Some(a) = &removed {
            a.close();
            self.release(a.user());
        }
        removed
    }

    /// Removes `k` only if it is still expired at `now_ms` (a Refresh may have raced the sweep).
    fn remove_if_expired(&self, k: &FiveTuple, now_ms: i64) -> bool {
        let mut g = self.shards[shard_of(k)].write();
        let expired = g.get(k).is_some_and(|a| a.expires_ms.load(Ordering::Relaxed) <= now_ms);
        if !expired {
            return false;
        }
        let removed = g.remove(k);
        drop(g);
        if let Some(a) = removed {
            a.close();
            self.release(a.user());
        }
        true
    }

    /// Expires allocations, permissions and channels at `now_ms`. The removed allocations are left in `out` (a
    /// reused buffer) so their counters can be folded into the totals.
    pub(crate) fn sweep(&self, now_ms: i64, out: &mut Vec<Arc<Allocation>>) {
        out.clear();
        for shard in &self.shards {
            let g = shard.read();
            for a in g.values() {
                if a.expires_ms.load(Ordering::Relaxed) <= now_ms {
                    out.push(a.clone());
                } else if a.peers.read().needs_sweep(now_ms) {
                    a.peers.write().sweep(now_ms);
                }
            }
        }
        out.retain(|a| self.remove_if_expired(&a.five, now_ms));
    }

    /// Visits every live allocation.
    pub(crate) fn for_each(&self, mut f: impl FnMut(&Allocation)) {
        for shard in &self.shards {
            for a in shard.read().values() {
                f(a);
            }
        }
    }

    /// Removes and closes every allocation (shutdown), leaving them in `out`.
    pub(crate) fn drain(&self, out: &mut Vec<Arc<Allocation>>) {
        for shard in &self.shards {
            let drained: Vec<Arc<Allocation>> = shard.write().drain().map(|(_, a)| a).collect();
            for a in drained {
                a.close();
                self.release(a.user());
                out.push(a);
            }
        }
    }
}

/// Binds a relay socket on a random port of `range` (even if asked), retrying random picks and then scanning the
/// whole range from a random start, so a free port is found whenever one exists.
pub(crate) fn bind_relay(ip: IpAddr, range: (u16, u16), even: bool) -> io::Result<std::net::UdpSocket> {
    let (lo, hi) = range;
    let span = u32::from(hi) - u32::from(lo) + 1;
    let try_port = |p: u32| -> io::Result<Option<std::net::UdpSocket>> {
        let port = (u32::from(lo) + p) as u16;
        if even && port % 2 == 1 {
            return Ok(None);
        }
        match std::net::UdpSocket::bind(SocketAddr::new(ip, port)) {
            Ok(s) => Ok(Some(s)),
            Err(e) if e.kind() == io::ErrorKind::AddrInUse => Ok(None),
            Err(e) => Err(e),
        }
    };
    for _ in 0..span.min(16) {
        let p = aether_core::rand::below(u64::from(span)) as u32;
        if let Some(s) = try_port(p)? {
            return Ok(s);
        }
    }
    let start = aether_core::rand::below(u64::from(span)) as u32;
    for i in 0..span {
        if let Some(s) = try_port((start + i) % span)? {
            return Ok(s);
        }
    }
    Err(io::Error::new(io::ErrorKind::AddrInUse, "relay port range exhausted"))
}

#[cfg(test)]
mod tests {
    use super::*;
    use std::time::Duration;

    #[test]
    fn bucket_caps_and_refills() {
        let t0 = Instant::now();
        let mut b = Bucket::new(1000, 1500);
        b.last = t0;
        assert!(b.take_at(1500, t0));
        assert!(!b.take_at(1, t0));
        assert!(b.take_at(500, t0 + Duration::from_millis(500)));
        assert!(!b.take_at(10, t0 + Duration::from_millis(500)));
        // Long idle refills only up to the burst.
        assert!(!b.take_at(1501, t0 + Duration::from_secs(3600)));
        assert!(b.take_at(1500, t0 + Duration::from_secs(3600)));
        let mut unlimited = Bucket::new(0, 0);
        assert!(unlimited.take_at(1 << 30, t0));
    }

    #[test]
    fn channel_binding_rules() {
        let p1: SocketAddr = "198.51.100.1:5000".parse().expect("addr");
        let p2: SocketAddr = "198.51.100.2:5000".parse().expect("addr");
        let mut peers = Peers::default();
        assert_eq!(peers.bind(0x4000, p1, 1000), Ok(()));
        assert_eq!(peers.bind(0x4000, p1, 2000), Ok(()));
        assert_eq!(peers.bind(0x4000, p2, 2000), Err(BindError::Conflict));
        assert_eq!(peers.bind(0x4001, p1, 2000), Err(BindError::Conflict));
        assert_eq!(peers.peer_of(0x4000), Some(p1));
        assert_eq!(peers.channel_for(p1), Some(0x4000));
        // Expired: inactive but reserved during the cooldown.
        peers.sweep(2000);
        assert_eq!(peers.peer_of(0x4000), None);
        assert_eq!(peers.bind(0x4000, p2, 9000), Err(BindError::Conflict));
        // Rebinding the same pair revives it.
        assert_eq!(peers.bind(0x4000, p1, 9000), Ok(()));
        assert_eq!(peers.peer_of(0x4000), Some(p1));
        peers.sweep(9000 + CHANNEL_COOLDOWN_MS);
        assert!(peers.channels.is_empty());
        assert_eq!(peers.bind(0x4000, p2, 1), Ok(()));
        for i in 1..MAX_CHANNELS as u16 {
            let p = SocketAddr::new(p1.ip(), 6000 + i);
            assert_eq!(peers.bind(0x4000 + i, p, 1), Ok(()));
        }
        assert_eq!(peers.bind(0x4FFF, "198.51.100.9:1".parse().expect("addr"), 1), Err(BindError::Full));
    }

    #[test]
    fn permissions_refresh_and_expire() {
        let mut peers = Peers::default();
        let ip: IpAddr = "198.51.100.1".parse().expect("ip");
        assert!(peers.permit(ip, 100));
        assert!(peers.permit("::ffff:198.51.100.1".parse().expect("ip"), 200));
        assert_eq!(peers.perms.len(), 1);
        assert!(peers.permitted(ip));
        assert!(!peers.needs_sweep(199));
        assert!(peers.needs_sweep(200));
        peers.sweep(200);
        assert!(!peers.permitted(ip));
        for i in 0..MAX_PERMISSIONS as u32 {
            assert!(peers.permit(IpAddr::from(std::net::Ipv4Addr::from(0x0A00_0000 + i)), 1));
        }
        assert!(!peers.permit(ip, 1));
    }

    #[test]
    fn relay_ports_come_from_the_range() {
        let ip: IpAddr = "127.0.0.1".parse().expect("ip");
        let mut held = Vec::new();
        for _ in 0..6 {
            match bind_relay(ip, (61000, 61009), true) {
                Ok(s) => {
                    let port = s.local_addr().expect("addr").port();
                    assert!((61000..=61009).contains(&port) && port % 2 == 0, "{port}");
                    held.push(s);
                }
                Err(e) => {
                    // Five even ports exist; once they are taken (by us or another process) the range is exhausted.
                    assert_eq!(e.kind(), io::ErrorKind::AddrInUse);
                    break;
                }
            }
        }
        assert!(held.len() <= 5);
        assert!(bind_relay(ip, (61000, 61009), true).is_err() || held.len() < 5);
    }
}
