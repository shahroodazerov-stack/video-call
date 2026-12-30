//! Live in-memory connection registry for the local operator dashboard.
//!
//! Tracks active TCP/TLS, HTTP/3 (QUIC), and Stealth (REALITY/CDN) peer connections with exact
//! peer IP/port, transport kind, duration, byte counters, and instant operator kick handles.
//! Holds zero message plaintext and writes nothing to disk.

use std::collections::HashMap;
use std::net::SocketAddr;
use std::sync::atomic::{AtomicU64, Ordering};
use std::sync::{Arc, Mutex};
use std::time::{SystemTime, UNIX_EPOCH};
use tokio::sync::Notify;

/// Snapshot of one active network connection.
#[derive(Debug, Clone)]
pub struct ActivePeer {
    pub id: u64,
    pub peer_ip: String,
    pub peer_port: u16,
    pub transport: &'static str,
    pub connected_at_secs: i64,
    pub bytes_rx: u64,
    pub bytes_tx: u64,
}

struct PeerEntry {
    addr: SocketAddr,
    transport: &'static str,
    connected_at_secs: i64,
    bytes_rx: Arc<AtomicU64>,
    bytes_tx: Arc<AtomicU64>,
    kick: Arc<Notify>,
}

/// Shared registry of currently open client connections across all listeners.
#[derive(Default)]
pub struct PeerRegistry {
    next_id: AtomicU64,
    peers: Mutex<HashMap<u64, PeerEntry>>,
    total_bytes_rx: AtomicU64,
    total_bytes_tx: AtomicU64,
}

impl std::fmt::Debug for PeerRegistry {
    fn fmt(&self, f: &mut std::fmt::Formatter<'_>) -> std::fmt::Result {
        f.debug_struct("PeerRegistry").finish_non_exhaustive()
    }
}

/// Resolves once `handle` is kicked by an operator, or pends forever when `None`.
pub async fn wait_kicked(handle: Option<&PeerHandle>) {
    match handle {
        Some(h) => h.kicked().await,
        None => std::future::pending().await,
    }
}

/// RAII handle keeping a peer registered until the connection closes.
pub struct PeerHandle {
    id: u64,
    registry: Arc<PeerRegistry>,
    bytes_rx: Arc<AtomicU64>,
    bytes_tx: Arc<AtomicU64>,
    kick: Arc<Notify>,
}

impl PeerHandle {
    /// Resolves immediately if an operator kicked this connection from the dashboard.
    pub fn kicked(&self) -> tokio::sync::futures::Notified<'_> {
        self.kick.notified()
    }

    pub fn add_rx(&self, n: u64) {
        self.bytes_rx.fetch_add(n, Ordering::Relaxed);
        self.registry.total_bytes_rx.fetch_add(n, Ordering::Relaxed);
    }

    pub fn add_tx(&self, n: u64) {
        self.bytes_tx.fetch_add(n, Ordering::Relaxed);
        self.registry.total_bytes_tx.fetch_add(n, Ordering::Relaxed);
    }
}

impl Drop for PeerHandle {
    fn drop(&mut self) {
        if let Ok(mut map) = self.registry.peers.lock() {
            map.remove(&self.id);
        }
    }
}

impl PeerRegistry {
    pub fn new() -> Arc<Self> {
        Arc::new(Self::default())
    }

    /// Registers a newly accepted peer connection until the returned [`PeerHandle`] drops.
    pub fn register(self: &Arc<Self>, addr: SocketAddr, transport: &'static str) -> PeerHandle {
        let id = self.next_id.fetch_add(1, Ordering::Relaxed) + 1;
        let bytes_rx = Arc::new(AtomicU64::new(0));
        let bytes_tx = Arc::new(AtomicU64::new(0));
        let kick = Arc::new(Notify::new());
        let connected_at_secs = SystemTime::now().duration_since(UNIX_EPOCH).map_or(0, |d| d.as_secs() as i64);
        if let Ok(mut map) = self.peers.lock() {
            map.insert(
                id,
                PeerEntry {
                    addr,
                    transport,
                    connected_at_secs,
                    bytes_rx: bytes_rx.clone(),
                    bytes_tx: bytes_tx.clone(),
                    kick: kick.clone(),
                },
            );
        }
        PeerHandle { id, registry: self.clone(), bytes_rx, bytes_tx, kick }
    }

    /// Kicks an active connection by `id`. Returns `true` if found.
    pub fn kick(&self, id: u64) -> bool {
        let notify = self.peers.lock().ok().and_then(|map| map.get(&id).map(|e| e.kick.clone()));
        if let Some(n) = notify {
            n.notify_waiters();
            true
        } else {
            false
        }
    }

    /// Returns a snapshot of every currently connected peer.
    pub fn snapshot(&self) -> Vec<ActivePeer> {
        let Ok(map) = self.peers.lock() else {
            return Vec::new();
        };
        let mut out: Vec<ActivePeer> = map
            .iter()
            .map(|(&id, e)| ActivePeer {
                id,
                peer_ip: e.addr.ip().to_string(),
                peer_port: e.addr.port(),
                transport: e.transport,
                connected_at_secs: e.connected_at_secs,
                bytes_rx: e.bytes_rx.load(Ordering::Relaxed),
                bytes_tx: e.bytes_tx.load(Ordering::Relaxed),
            })
            .collect();
        out.sort_by_key(|p| p.id);
        out
    }

    pub fn total_bytes(&self) -> (u64, u64) {
        (self.total_bytes_rx.load(Ordering::Relaxed), self.total_bytes_tx.load(Ordering::Relaxed))
    }
}

#[cfg(test)]
mod tests {
    #![allow(clippy::unwrap_used)]

    use super::*;

    #[tokio::test]
    async fn registers_tracks_kicks_and_drops_peers() {
        let reg = PeerRegistry::new();
        let handle = reg.register("192.168.1.44:51234".parse().unwrap(), "tcp");
        handle.add_rx(512);
        handle.add_tx(1024);

        let snap = reg.snapshot();
        assert_eq!(snap.len(), 1);
        assert_eq!(snap[0].peer_ip, "192.168.1.44");
        assert_eq!(snap[0].bytes_rx, 512);
        assert_eq!(snap[0].bytes_tx, 1024);
        assert_eq!(reg.total_bytes(), (512, 1024));

        let id = snap[0].id;
        let notified = handle.kicked();
        assert!(reg.kick(id));
        notified.await;

        drop(handle);
        assert!(reg.snapshot().is_empty());
    }
}
