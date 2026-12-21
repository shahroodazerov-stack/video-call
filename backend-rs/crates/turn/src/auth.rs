//! Long-term credentials in coturn's `use-auth-secret` REST scheme (draft-uberti-behave-turn-rest), as minted by
//! `GET /v1/calls/turn` (contract 05 §3): `username = "<expiry-unix-seconds>:<user ULID>"`,
//! `password = base64(HMAC-SHA1(secret, username))`, and the STUN long-term key `MD5(username:realm:password)`.
//!
//! Nonces are stateless: `hex(issued_at_secs ‖ HMAC-SHA256(process key, issued_at ‖ client IP)[..12])`, so a nonce
//! costs no memory, cannot be forged, is bound to the client's address and goes stale after a fixed lifetime.

use hmac::{Hmac, KeyInit, Mac};
use md5::{Digest, Md5};
use sha1::Sha1;
use sha2::Sha256;
use std::net::IpAddr;
use subtle::ConstantTimeEq;
use zeroize::Zeroize;

/// `base64(HMAC-SHA1(secret, username))`, standard alphabet, padded (always 28 characters).
pub fn rest_password(secret: &[u8], username: &str) -> String {
    let mut out = String::new();
    if let Ok(mut mac) = Hmac::<Sha1>::new_from_slice(secret) {
        mac.update(username.as_bytes());
        out = aether_core::b64::encode(&mac.finalize().into_bytes());
    }
    out
}

/// REST credentials for `user` valid until `expiry_unix` (what the calls service hands to clients).
pub fn rest_credentials(secret: &[u8], user: &str, expiry_unix: i64) -> (String, String) {
    let username = format!("{expiry_unix}:{user}");
    let password = rest_password(secret, &username);
    (username, password)
}

/// The STUN long-term credential key `MD5(username ":" realm ":" password)` (RFC 8489 §9.2.2). Inputs are used as
/// given: REST usernames and passwords are ASCII, so OpaqueString/SASLprep processing is the identity for them.
pub fn long_term_key(username: &str, realm: &str, password: &str) -> [u8; 16] {
    let mut h = Md5::new();
    h.update(username.as_bytes());
    h.update(b":");
    h.update(realm.as_bytes());
    h.update(b":");
    h.update(password.as_bytes());
    h.finalize().into()
}

/// The expiry (Unix seconds) encoded in a REST username: the decimal prefix before the first `:` (or the whole
/// username when it has no `:`). `None` if it is not a plain decimal number.
pub fn rest_expiry(username: &str) -> Option<i64> {
    let ts = username.split_once(':').map_or(username, |(t, _)| t);
    if ts.is_empty() || ts.len() > 18 || !ts.bytes().all(|b| b.is_ascii_digit()) {
        return None;
    }
    ts.parse().ok()
}

/// The account a REST username belongs to (the part after the first `:`), used as the per-user quota key.
pub fn rest_user(username: &str) -> &str {
    username.split_once(':').map_or(username, |(_, u)| u)
}

/// Outcome of checking a NONCE.
#[derive(Debug, Clone, Copy, PartialEq, Eq)]
pub enum NonceCheck {
    /// Minted by this process for this client and still fresh.
    Valid,
    /// Authentic but older than the nonce lifetime (or from the future).
    Stale,
    /// Not minted by this process for this client.
    Invalid,
}

/// Length of a nonce in bytes (ASCII hex).
pub const NONCE_LEN: usize = 40;

/// Stateless nonce minting and checking with a per-process random key.
pub struct Nonces {
    key: [u8; 32],
}

impl Drop for Nonces {
    fn drop(&mut self) {
        self.key.zeroize();
    }
}

impl Default for Nonces {
    fn default() -> Self {
        Nonces::new()
    }
}

impl std::fmt::Debug for Nonces {
    fn fmt(&self, f: &mut std::fmt::Formatter<'_>) -> std::fmt::Result {
        f.write_str("Nonces([REDACTED])")
    }
}

const HEX: &[u8; 16] = b"0123456789abcdef";

fn unhex(c: u8) -> Option<u8> {
    match c {
        b'0'..=b'9' => Some(c - b'0'),
        b'a'..=b'f' => Some(c - b'a' + 10),
        _ => None,
    }
}

impl Nonces {
    /// A minter with a fresh random key (nonces do not survive a restart: clients get one 438 and retry).
    pub fn new() -> Nonces {
        Nonces { key: aether_core::rand::bytes::<32>() }
    }

    fn mac(&self, issued: u64, ip: IpAddr) -> [u8; 12] {
        let mut out = [0u8; 12];
        if let Ok(mut mac) = Hmac::<Sha256>::new_from_slice(&self.key) {
            mac.update(b"aether-turn-nonce-v1");
            mac.update(&issued.to_be_bytes());
            let v6 = match ip {
                IpAddr::V4(a) => a.to_ipv6_mapped(),
                IpAddr::V6(a) => a,
            };
            mac.update(&v6.octets());
            out.copy_from_slice(&mac.finalize().into_bytes()[..12]);
        }
        out
    }

    /// Mints a nonce for `client` at `now_secs`.
    pub fn mint(&self, now_secs: i64, client: IpAddr) -> [u8; NONCE_LEN] {
        let issued = now_secs.max(0) as u64;
        let mut raw = [0u8; 20];
        raw[..8].copy_from_slice(&issued.to_be_bytes());
        raw[8..].copy_from_slice(&self.mac(issued, client));
        let mut out = [0u8; NONCE_LEN];
        for (i, b) in raw.iter().enumerate() {
            out[2 * i] = HEX[usize::from(b >> 4)];
            out[2 * i + 1] = HEX[usize::from(b & 0x0F)];
        }
        out
    }

    /// Checks a nonce presented by `client` at `now_secs` against `lifetime_secs`.
    pub fn check(&self, nonce: &[u8], now_secs: i64, client: IpAddr, lifetime_secs: i64) -> NonceCheck {
        if nonce.len() != NONCE_LEN {
            return NonceCheck::Invalid;
        }
        let mut raw = [0u8; 20];
        for (i, pair) in nonce.as_chunks::<2>().0.iter().enumerate() {
            match (unhex(pair[0]), unhex(pair[1])) {
                (Some(h), Some(l)) => raw[i] = (h << 4) | l,
                _ => return NonceCheck::Invalid,
            }
        }
        let mut ts = [0u8; 8];
        ts.copy_from_slice(&raw[..8]);
        let issued = u64::from_be_bytes(ts);
        if !bool::from(self.mac(issued, client).ct_eq(&raw[8..])) {
            return NonceCheck::Invalid;
        }
        let issued = i64::try_from(issued).unwrap_or(i64::MAX);
        let age = now_secs.saturating_sub(issued);
        // A small allowance for clock steps; anything else from the future is not ours to trust.
        if !(-5..lifetime_secs).contains(&age) {
            return NonceCheck::Stale;
        }
        NonceCheck::Valid
    }
}

#[cfg(test)]
mod tests {
    use super::*;

    /// Go `TestTURNCredentialsMatchCoturnRESTScheme` (contract 05 §8.1).
    #[test]
    fn coturn_rest_scheme_vectors() {
        let now = 1_800_000_000i64;
        let (u, p) = rest_credentials(b"aether-turn-secret", "01J9ZQ4V6K3M8N2P5R7T9W1X3Y", now + 24 * 3600);
        assert_eq!(u, "1800086400:01J9ZQ4V6K3M8N2P5R7T9W1X3Y");
        assert_eq!(p, "5UOcveF92H7kWtj1And+75JNYes=");
        assert_eq!(p.len(), 28);
        // Contract 05 §3.2 verified example.
        assert_eq!(rest_password(b"s", "1797738472:01MA8NJD6JWHSZY5VS47QFSCJ2"), "M1H1UTo9XsB16ivxEYLqL92Yv54=");
        assert_eq!(rest_expiry(&u), Some(1_800_086_400));
        assert_eq!(rest_user(&u), "01J9ZQ4V6K3M8N2P5R7T9W1X3Y");
    }

    #[test]
    fn rest_username_parsing() {
        assert_eq!(rest_expiry("1800000000"), Some(1_800_000_000));
        assert_eq!(rest_expiry("1800000000:a:b"), Some(1_800_000_000));
        assert_eq!(rest_user("1800000000:a:b"), "a:b");
        assert_eq!(rest_user("1800000000"), "1800000000");
        for bad in ["", ":u", "-5:u", "+5:u", "12a:u", "abc", " 1:u", "9999999999999999999:u"] {
            assert_eq!(rest_expiry(bad), None, "{bad}");
        }
    }

    #[test]
    fn long_term_key_is_md5_of_triplet() {
        // MD5("user:realm:pass") computed independently.
        let k = long_term_key("user", "realm", "pass");
        let hex: String = k.iter().map(|b| format!("{b:02x}")).collect();
        assert_eq!(hex, "8493fbc53ba582fb4c044c456bdc40eb");
    }

    #[test]
    fn nonce_lifecycle() {
        let n = Nonces::new();
        let ip: IpAddr = "203.0.113.9".parse().expect("ip");
        let other: IpAddr = "203.0.113.10".parse().expect("ip");
        let nonce = n.mint(1000, ip);
        assert!(nonce.iter().all(|c| c.is_ascii_hexdigit()));
        assert_eq!(n.check(&nonce, 1000, ip, 600), NonceCheck::Valid);
        assert_eq!(n.check(&nonce, 1599, ip, 600), NonceCheck::Valid);
        assert_eq!(n.check(&nonce, 1600, ip, 600), NonceCheck::Stale);
        assert_eq!(n.check(&nonce, 900, ip, 600), NonceCheck::Stale);
        assert_eq!(n.check(&nonce, 1000, other, 600), NonceCheck::Invalid);
        let mut forged = nonce;
        forged[3] = if forged[3] == b'0' { b'1' } else { b'0' };
        assert_eq!(n.check(&forged, 1000, ip, 600), NonceCheck::Invalid);
        assert_eq!(n.check(b"short", 1000, ip, 600), NonceCheck::Invalid);
        assert_eq!(n.check(&[b'Z'; NONCE_LEN], 1000, ip, 600), NonceCheck::Invalid);
        assert_eq!(Nonces::new().check(&nonce, 1000, ip, 600), NonceCheck::Invalid);
    }
}
