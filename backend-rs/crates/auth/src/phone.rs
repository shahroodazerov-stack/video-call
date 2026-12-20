//! Phone numbers, one-time codes and the minimum-interval limiter (contract 01 §5).

use hmac::{Hmac, KeyInit, Mac};
use sha2::{Digest, Sha256};
use std::collections::HashMap;
use std::sync::Mutex;
use std::time::Duration;

/// Domain prefix of web-deletion code hashes.
pub const DELETE_CODE_DOMAIN: &[u8] = b"AETHER-DELETE-OTP-V1";

/// Normalises a phone number to E.164 (`+` and 8..15 digits, first digit not 0), or `None`.
pub fn normalize(raw: &str) -> Option<String> {
    let mut out = String::with_capacity(16);
    for (i, c) in raw.trim().char_indices() {
        match c {
            '+' if i == 0 => out.push(c),
            '0'..='9' => out.push(c),
            ' ' | '-' | '(' | ')' | '.' => {}
            _ => return None,
        }
    }
    let b = out.as_bytes();
    if b.len() < 9 || b.len() > 16 || b[0] != b'+' || b[1] == b'0' {
        return None;
    }
    Some(out)
}

/// `HMAC-SHA256(pepper, e164)`.
pub fn phone_hash(pepper: &[u8], e164: &str) -> Vec<u8> {
    let mut mac = <Hmac<Sha256> as KeyInit>::new_from_slice(pepper).unwrap_or_else(|_| unreachable_hmac());
    mac.update(e164.as_bytes());
    mac.finalize().into_bytes().to_vec()
}

fn unreachable_hmac() -> Hmac<Sha256> {
    // HMAC accepts keys of any length; this branch cannot run.
    <Hmac<Sha256> as KeyInit>::new_from_slice(&[0u8; 32]).unwrap_or_else(|_| std::process::abort())
}

/// A uniformly random six-digit code (rejection sampling over a u64, like Go).
pub fn random_code() -> String {
    const LIMIT: u64 = u64::MAX / 1_000_000 * 1_000_000;
    loop {
        let v = u64::from_be_bytes(aether_core::rand::bytes::<8>());
        if v < LIMIT {
            return format!("{:06}", v % 1_000_000);
        }
    }
}

/// The stored code hash: `SHA-256(domain ‖ session ‖ code)` (`domain` empty for registration).
pub fn code_hash(domain: &[u8], session: &[u8; 16], code: &str) -> Vec<u8> {
    let mut h = Sha256::new();
    h.update(domain);
    h.update(session);
    h.update(code.as_bytes());
    h.finalize().to_vec()
}

/// Lowercase hex.
pub fn hex(b: &[u8]) -> String {
    const D: &[u8; 16] = b"0123456789abcdef";
    let mut s = String::with_capacity(b.len() * 2);
    for &x in b {
        s.push(D[usize::from(x >> 4)] as char);
        s.push(D[usize::from(x & 15)] as char);
    }
    s
}

/// Go's in-memory minimum-interval limiter: denies when the last *allowed* call was less than `interval` ago
/// (denials do not refresh it); prunes stale entries past 100 000 keys.
pub struct Limiter {
    interval_ms: i64,
    last: Mutex<HashMap<Vec<u8>, i64>>,
}

impl Limiter {
    pub fn new(interval: Duration) -> Limiter {
        Limiter { interval_ms: interval.as_millis() as i64, last: Mutex::new(HashMap::new()) }
    }

    /// Takes the slot for `key` at `now_ms` if it is free.
    pub fn allow(&self, key: &[u8], now_ms: i64) -> bool {
        let Ok(mut m) = self.last.lock() else { return false };
        if let Some(&t) = m.get(key)
            && now_ms - t < self.interval_ms
        {
            return false;
        }
        if m.len() > 100_000 {
            let iv = self.interval_ms;
            m.retain(|_, t| now_ms - *t < iv);
        }
        m.insert(key.to_vec(), now_ms);
        true
    }
}

/// SMS spend limits: verification codes a network (an IPv4 address or an IPv6 /64) and the whole gateway may
/// trigger per hour. Bounds the bill an SMS-pumping client can run up by cycling through premium numbers, which
/// the per-number limiter alone does not.
#[derive(Debug, Clone, Copy, PartialEq, Eq)]
pub struct SmsLimits {
    pub per_network_hourly: u32,
    pub global_hourly: u32,
}

impl Default for SmsLimits {
    fn default() -> Self {
        SmsLimits { per_network_hourly: 10, global_hourly: 1000 }
    }
}

/// A token bucket of `hourly` capacity refilling `hourly` tokens an hour: (tokens, last refill ms).
#[derive(Debug, Clone, Copy)]
struct Bucket(f64, i64);

const HOUR_MS: f64 = 3_600_000.0;

impl Bucket {
    fn refill(&mut self, hourly: u32, now_ms: i64) {
        let cap = f64::from(hourly);
        let elapsed = (now_ms - self.1).max(0) as f64;
        self.0 = (self.0 + elapsed * cap / HOUR_MS).min(cap);
        self.1 = now_ms;
    }

    /// Takes one token, or returns the milliseconds until one is available.
    fn take(&mut self, hourly: u32, now_ms: i64) -> Result<(), u64> {
        self.refill(hourly, now_ms);
        if self.0 >= 1.0 {
            self.0 -= 1.0;
            Ok(())
        } else {
            Err(((1.0 - self.0) * HOUR_MS / f64::from(hourly.max(1))).ceil() as u64)
        }
    }
}

/// Per-network buckets (keyed by [`network_key`]) and the gateway's bucket (created on first use).
type Buckets = (HashMap<[u8; 9], Bucket>, Option<Bucket>);

/// [`SmsLimits`] in force: one bucket per network plus the global one.
pub(crate) struct SmsBudget {
    limits: Mutex<SmsLimits>,
    state: Mutex<Buckets>,
}

impl SmsBudget {
    pub(crate) fn new(limits: SmsLimits) -> SmsBudget {
        SmsBudget { limits: Mutex::new(limits), state: Mutex::new((HashMap::new(), None)) }
    }

    pub(crate) fn set_limits(&self, limits: SmsLimits) {
        if let Ok(mut l) = self.limits.lock() {
            *l = limits;
        }
    }

    /// Charges one SMS to `peer`'s network and to the gateway; `Err(retry_after_ms)` when either is spent (a
    /// refused request charges neither). Loopback peers (a local reverse proxy, tests) only count globally.
    pub(crate) fn take(&self, peer: Option<std::net::IpAddr>, now_ms: i64) -> Result<(), u64> {
        let limits = self.limits.lock().map(|l| *l).unwrap_or_default();
        let Ok(mut st) = self.state.lock() else { return Err(1000) };
        let (nets, global) = &mut *st;
        let key = peer.and_then(network_key);
        if let Some(k) = key {
            if nets.len() > 100_000 {
                // Buckets that refilled completely carry no state.
                nets.retain(|_, b| {
                    b.refill(limits.per_network_hourly, now_ms);
                    b.0 < f64::from(limits.per_network_hourly)
                });
            }
            let b = nets.entry(k).or_insert_with(|| Bucket(f64::from(limits.per_network_hourly), now_ms));
            b.take(limits.per_network_hourly, now_ms)?;
        }
        let g = global.get_or_insert_with(|| Bucket(f64::from(limits.global_hourly), now_ms));
        if let Err(wait) = g.take(limits.global_hourly, now_ms) {
            if let Some(b) = key.and_then(|k| nets.get_mut(&k)) {
                b.0 += 1.0;
            }
            return Err(wait);
        }
        Ok(())
    }
}

/// The rate-limited unit of an address: the IPv4 address (also when IPv4-mapped) or the IPv6 /64. `None` for
/// loopback.
fn network_key(ip: std::net::IpAddr) -> Option<[u8; 9]> {
    let ip = match ip {
        std::net::IpAddr::V6(v6) => v6.to_ipv4_mapped().map_or(std::net::IpAddr::V6(v6), std::net::IpAddr::V4),
        v4 => v4,
    };
    if ip.is_loopback() {
        return None;
    }
    let mut k = [0u8; 9];
    match ip {
        std::net::IpAddr::V4(v4) => {
            k[0] = 4;
            k[1..5].copy_from_slice(&v4.octets());
        }
        std::net::IpAddr::V6(v6) => {
            k[0] = 6;
            k[1..].copy_from_slice(&v6.octets()[..8]);
        }
    }
    Some(k)
}

#[cfg(test)]
mod tests {
    use super::*;

    #[test]
    fn normalizes_like_go() {
        for (i, o) in [
            ("+1 (415) 555-0100", "+14155550100"),
            ("+44 20 7946 0958", "+442079460958"),
            (" +44 20 7946 0958 ", "+442079460958"),
            ("+12345678", "+12345678"),
            ("+123456789012345", "+123456789012345"),
        ] {
            assert_eq!(normalize(i).as_deref(), Some(o));
        }
        for bad in [
            "+1234567890123456",
            "+1234567",
            "4155550100",
            "+0123456789",
            "+1 415 abc",
            "++4420",
            "+4420+79460958",
            "+４４2079460958",
        ] {
            assert_eq!(normalize(bad), None, "{bad}");
        }
    }

    #[test]
    fn go_vectors() {
        assert_eq!(
            hex(&phone_hash(b"pepper-pepper-pepper-pepper-0123", "+14155550100")),
            "e2d6cccdf6dc766f8af1b5d0102695d6af6f33a388227b3097a37b58391db1a6"
        );
        let s: [u8; 16] = [0x01, 0x8f, 0x3a, 0x6b, 0x2c, 0x00, 1, 2, 3, 4, 5, 6, 7, 8, 9, 10];
        assert_eq!(
            hex(&code_hash(b"", &s, "123456")),
            "e245862826a82619d9c2d40f2c725cef1a6969c4fe34c9c895ddc08784de2370"
        );
        assert_eq!(
            hex(&code_hash(DELETE_CODE_DOMAIN, &s, "123456")),
            "d4d95e390d03a3adf39ba688258084d26681609fbbb92c6aa020723450dcb4ce"
        );
    }

    #[test]
    fn limiter_semantics() {
        let l = Limiter::new(Duration::from_secs(30));
        assert!(l.allow(b"k", 0));
        assert!(!l.allow(b"k", 29_999));
        assert!(l.allow(b"k", 30_000));
        assert!(l.allow(b"other", 30_001));
    }

    #[test]
    fn codes_are_six_digits() {
        for _ in 0..100 {
            let c = random_code();
            assert_eq!(c.len(), 6);
            assert!(c.bytes().all(|b| b.is_ascii_digit()));
        }
    }

    #[test]
    fn hostile_numbers_never_panic_and_normal_forms_are_e164() {
        let mut rng = aether_core::fuzz::Rng::new(0xe164);
        let alphabet = "+0123456789 ()-.٣\u{ff11}x#*\t".as_bytes();
        rng.exercise(&[b"+1 (415) 555-0100", b"00447700900123"], 20_000, 30, |b| {
            if let Some(n) = normalize(&String::from_utf8_lossy(b)) {
                assert!(n.starts_with('+') && n[1..].bytes().all(|c| c.is_ascii_digit()), "{n}");
                assert_eq!(normalize(&n).as_deref(), Some(n.as_str()), "normal forms are fixed points");
            }
        });
        for _ in 0..5000 {
            let n = rng.below(24);
            let _ = normalize(&String::from_utf8_lossy(&rng.text(n, alphabet)));
        }
    }

    #[test]
    fn sms_budget_limits_networks_and_the_gateway() {
        let ip = |s: &str| Some(s.parse::<std::net::IpAddr>().unwrap());
        let b = SmsBudget::new(SmsLimits { per_network_hourly: 3, global_hourly: 5 });
        let t = 1_000_000;
        for _ in 0..3 {
            assert_eq!(b.take(ip("203.0.113.7"), t), Ok(()));
        }
        // A fourth code from the same address waits 20 minutes (one token at 3/h).
        assert_eq!(b.take(ip("203.0.113.7"), t), Err(1_200_000));
        assert_eq!(b.take(ip("::ffff:203.0.113.7"), t), Err(1_200_000), "IPv4-mapped is the same network");
        // One IPv6 /64 is one network.
        assert_eq!(b.take(ip("2001:db8:1:2::1"), t), Ok(()));
        assert_eq!(b.take(ip("2001:db8:1:2:ffff::9"), t), Ok(()));
        // The gateway's 5 are spent; the refusal does not charge the network either.
        assert_eq!(b.take(ip("198.51.100.1"), t), Err(720_000));
        assert_eq!(b.take(ip("127.0.0.1"), t), Err(720_000), "loopback still counts globally");
        // 12 minutes refill one global token; the refused attempts left the network's three intact.
        let t = t + 720_000;
        assert_eq!(b.take(ip("198.51.100.1"), t), Ok(()));
        b.set_limits(SmsLimits { per_network_hourly: 3, global_hourly: 1000 });
        let t = t + 3_600_000;
        for _ in 0..3 {
            assert_eq!(b.take(ip("198.51.100.1"), t), Ok(()));
        }
        assert!(b.take(ip("198.51.100.1"), t).is_err(), "3 per hour, refilled to 3");
        for _ in 0..50 {
            assert_eq!(b.take(ip("127.0.0.1"), t), Ok(()), "loopback has no per-network bucket");
        }
    }
}
