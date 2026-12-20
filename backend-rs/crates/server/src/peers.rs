//! Per-network connection cap: one host (an IPv4 address or an IPv6 /64) may hold at most `max` connections, so
//! it cannot take every slot of the global `max_connections` and lock out everyone else.
//!
//! The default leaves room for carrier-grade NAT, where thousands of phones share one IPv4 address and each keeps
//! one long-lived relay connection. Loopback is exempt (a co-located TLS proxy or load test).
//!
//! Cost: one map entry (key + count, about 40 bytes) per network with an open connection, and one short mutex
//! section per connection open and close; never on the request path.

use aether_core::http::network_key;
use std::collections::HashMap;
use std::net::IpAddr;
use std::sync::{Arc, Mutex};

/// Default `AETHER_MAX_CONNECTIONS_PER_NETWORK`: generous enough for a large carrier NAT, small enough that one
/// host holds at most a few percent of the default 100 000 slots.
pub const DEFAULT_PER_NETWORK: u32 = 4096;

/// Open connections per network.
#[derive(Debug)]
pub struct PeerLimit {
    max: u32,
    open: Mutex<HashMap<[u8; 9], u32>>,
}

/// One admitted connection; dropping it frees the slot.
#[derive(Debug)]
pub struct Slot {
    limit: Option<(Arc<PeerLimit>, [u8; 9])>,
}

impl Drop for Slot {
    fn drop(&mut self) {
        let Some((limit, key)) = self.limit.take() else { return };
        let mut open = limit.open.lock().unwrap_or_else(std::sync::PoisonError::into_inner);
        if let Some(n) = open.get_mut(&key) {
            *n -= 1;
            if *n == 0 {
                open.remove(&key);
            }
        }
    }
}

impl PeerLimit {
    /// At most `max` connections per network; 0 disables the cap.
    pub fn new(max: u32) -> Arc<PeerLimit> {
        Arc::new(PeerLimit { max, open: Mutex::new(HashMap::new()) })
    }

    /// A slot for a connection from `ip`, or `None` when its network already holds `max`.
    pub fn admit(self: &Arc<Self>, ip: IpAddr) -> Option<Slot> {
        let key = match network_key(ip) {
            Some(k) if self.max > 0 => k,
            _ => return Some(Slot { limit: None }),
        };
        let mut open = self.open.lock().unwrap_or_else(std::sync::PoisonError::into_inner);
        let n = open.entry(key).or_insert(0);
        if *n >= self.max {
            return None;
        }
        *n += 1;
        Some(Slot { limit: Some((self.clone(), key)) })
    }

    /// Networks with at least one open connection.
    #[cfg(test)]
    fn networks(&self) -> usize {
        self.open.lock().unwrap().len()
    }
}

#[cfg(test)]
mod tests {
    use super::*;

    fn ip(s: &str) -> IpAddr {
        s.parse().unwrap()
    }

    #[test]
    fn a_network_holds_at_most_max_and_closing_frees_a_slot() {
        let limit = PeerLimit::new(2);
        let a = limit.admit(ip("203.0.113.7")).unwrap();
        let b = limit.admit(ip("::ffff:203.0.113.7")).unwrap();
        assert!(limit.admit(ip("203.0.113.7")).is_none(), "IPv4-mapped is the same host");
        assert!(limit.admit(ip("203.0.113.8")).is_some(), "other hosts are unaffected");
        drop(a);
        let c = limit.admit(ip("203.0.113.7")).unwrap();
        drop((b, c));
        assert_eq!(limit.networks(), 0, "an emptied network leaves no entry");
    }

    #[test]
    fn an_ipv6_64_is_one_network_and_loopback_is_exempt() {
        let limit = PeerLimit::new(1);
        let _a = limit.admit(ip("2001:db8:1:2::1")).unwrap();
        assert!(limit.admit(ip("2001:db8:1:2:ffff::9")).is_none(), "same /64");
        assert!(limit.admit(ip("2001:db8:1:3::1")).is_some(), "next /64");
        let held: Vec<_> = (0..10).map(|_| limit.admit(ip("127.0.0.1")).unwrap()).collect();
        assert_eq!(held.len(), 10);
        assert!(limit.admit(ip("::1")).is_some());
        assert_eq!(limit.networks(), 1, "loopback is not tracked");
    }

    #[test]
    fn zero_disables_the_cap() {
        let limit = PeerLimit::new(0);
        let held: Vec<_> = (0..100).map(|_| limit.admit(ip("198.51.100.1")).unwrap()).collect();
        assert_eq!(held.len(), 100);
        assert_eq!(limit.networks(), 0);
    }
}
