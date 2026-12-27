//! What the proxy may fetch: Go `validateURL`, `portAllowed`, `guardDial` and `IsPublic` (contract §3.3, §3.6).

use crate::gourl::{self, GoUrl};
use std::net::{IpAddr, Ipv4Addr, Ipv6Addr, SocketAddr};

/// `maxURLLength`.
pub(crate) const MAX_URL_LENGTH: usize = 2048;

/// A rejected client URL, carrying Go's message.
#[derive(Debug, PartialEq, Eq)]
pub(crate) struct BadUrl(pub &'static str);

/// Go `validateURL`: the parsed URL with its fragment cleared.
pub(crate) fn validate(raw: &[u8], extra_ports: &[u16]) -> Result<GoUrl, BadUrl> {
    if raw.is_empty() || raw.len() > MAX_URL_LENGTH {
        return Err(BadUrl("url is required and must be at most 2048 bytes"));
    }
    let bad = || BadUrl("only absolute http(s) URLs without credentials are allowed");
    let mut u = gourl::parse(raw).map_err(|_| bad())?;
    if (u.scheme != b"http" && u.scheme != b"https") || u.hostname().is_empty() || u.has_user() {
        return Err(bad());
    }
    if !port_allowed(u.port(), extra_ports) {
        return Err(BadUrl("only ports 80 and 443 are allowed"));
    }
    u.clear_fragment();
    Ok(u)
}

/// Go `portAllowed`.
pub(crate) fn port_allowed(port: &[u8], extra: &[u16]) -> bool {
    match port {
        b"" | b"80" | b"443" => true,
        p => std::str::from_utf8(p).ok().and_then(|p| p.parse::<u16>().ok()).is_some_and(|p| {
            // Go compares the port *string*: "0443" is not "443".
            extra.contains(&p) && p.to_string().as_bytes() == port
        }),
    }
}

/// Which addresses the client may dial.
#[derive(Debug, Clone, Default)]
pub(crate) struct Policy {
    /// Extra URL-level ports (test hook; production has none).
    pub extra_ports: Vec<u16>,
    /// Admit loopback addresses on any port at dial time (test hook for loopback upstreams); every other address
    /// still goes through the production rule.
    pub allow_loopback: bool,
}

impl Policy {
    /// Go `guardDial`: public address, port 80 or 443.
    pub(crate) fn may_dial(&self, addr: SocketAddr) -> bool {
        (self.allow_loopback && addr.ip().is_loopback()) || (matches!(addr.port(), 80 | 443) && is_public(addr.ip()))
    }
}

/// Go `IsPublic`: a globally routable unicast address outside the special-purpose ranges the gateway refuses.
pub fn is_public(addr: IpAddr) -> bool {
    match addr {
        IpAddr::V4(a) => public_v4(a),
        IpAddr::V6(a) => match a.to_ipv4_mapped() {
            Some(v4) => public_v4(v4),
            None => public_v6(a),
        },
    }
}

fn in_v4(a: Ipv4Addr, net: [u8; 4], bits: u32) -> bool {
    let mask = if bits == 0 { 0 } else { u32::MAX << (32 - bits) };
    u32::from(a) & mask == u32::from(Ipv4Addr::from(net)) & mask
}

fn public_v4(a: Ipv4Addr) -> bool {
    // Go IsGlobalUnicast is false for 0.0.0.0, the broadcast address, loopback, multicast and link-local.
    if a.is_unspecified() || a.is_broadcast() || a.is_loopback() || a.is_multicast() || a.is_link_local() {
        return false;
    }
    if a.is_private() {
        return false;
    }
    const NON_PUBLIC: [([u8; 4], u32); 8] = [
        ([0, 0, 0, 0], 8),
        ([100, 64, 0, 0], 10),
        ([192, 0, 0, 0], 24),
        ([192, 0, 2, 0], 24),
        ([198, 18, 0, 0], 15),
        ([198, 51, 100, 0], 24),
        ([203, 0, 113, 0], 24),
        ([240, 0, 0, 0], 4),
    ];
    !NON_PUBLIC.iter().any(|&(net, bits)| in_v4(a, net, bits))
}

fn in_v6(a: Ipv6Addr, net: Ipv6Addr, bits: u32) -> bool {
    let mask = if bits == 0 { 0 } else { u128::MAX << (128 - bits) };
    u128::from(a) & mask == u128::from(net) & mask
}

fn public_v6(a: Ipv6Addr) -> bool {
    let seg = a.segments();
    let unspecified = a.is_unspecified();
    let loopback = a.is_loopback();
    let multicast = seg[0] & 0xff00 == 0xff00;
    let link_local = seg[0] & 0xffc0 == 0xfe80;
    let private = seg[0] & 0xfe00 == 0xfc00;
    if unspecified || loopback || multicast || link_local || private {
        return false;
    }
    !(in_v6(a, Ipv6Addr::new(0x64, 0xff9b, 0, 0, 0, 0, 0, 0), 96)
        || in_v6(a, Ipv6Addr::new(0x2001, 0xdb8, 0, 0, 0, 0, 0, 0), 32)
        // These carry an IPv4 address inside them (local-use NAT64, 6to4, IPv4-compatible).
        || in_v6(a, Ipv6Addr::new(0x64, 0xff9b, 1, 0, 0, 0, 0, 0), 48)
        || in_v6(a, Ipv6Addr::new(0x2002, 0, 0, 0, 0, 0, 0, 0), 16)
        || in_v6(a, Ipv6Addr::UNSPECIFIED, 96))
}

#[cfg(test)]
mod tests {
    use super::*;

    #[test]
    fn is_public_matches_go() {
        for a in ["8.8.8.8", "2606:4700::1111", "192.88.99.1", "fec0::1"] {
            assert!(is_public(a.parse().unwrap()), "{a}");
        }
        for a in [
            "127.0.0.1",
            "10.1.2.3",
            "172.16.0.1",
            "192.168.1.1",
            "169.254.169.254",
            "100.64.0.1",
            "0.0.0.0",
            "::1",
            "fe80::1",
            "fd00::1",
            "::ffff:10.0.0.1",
            "64:ff9b::a00:1",
            "64:ff9b:1::a00:1",
            "2002:a00:1::1",
            "::a00:1",
            "224.0.0.1",
            "255.255.255.255",
            "198.18.0.1",
            "240.0.0.1",
            "2001:db8::1",
            "ff02::1",
            "::",
        ] {
            assert!(!is_public(a.parse().unwrap()), "{a}");
        }
    }

    #[test]
    fn dial_guard_matches_go() {
        let p = Policy::default();
        for a in ["[::1]:443", "127.0.0.1:80", "10.0.0.1:443", "169.254.169.254:80", "8.8.8.8:8080"] {
            assert!(!p.may_dial(a.parse().unwrap()), "{a}");
        }
        assert!(p.may_dial("8.8.8.8:443".parse().unwrap()));
    }

    #[test]
    fn validation_messages_match_go() {
        let msg = |raw: &str| validate(raw.as_bytes(), &[]).err().map(|e| e.0);
        assert_eq!(msg(""), Some("url is required and must be at most 2048 bytes"));
        assert_eq!(
            msg(&format!("https://e.com/{}", "a".repeat(2040))),
            Some("url is required and must be at most 2048 bytes")
        );
        for raw in ["ftp://e.com/", "javascript:alert(1)", "https://user:pw@e.com/", "http://@e.com/", "/relative"] {
            assert_eq!(msg(raw), Some("only absolute http(s) URLs without credentials are allowed"), "{raw}");
        }
        assert_eq!(msg("https://e.com:8080/"), Some("only ports 80 and 443 are allowed"));
        for raw in ["HTTP://e.com/", "https://e.com:80/", "http://e.com:443/", "http://e.com:/"] {
            assert_eq!(msg(raw), None, "{raw}");
        }
        let u = validate(b"http://example.com:443/a/../b?x=1#f", &[]).unwrap();
        assert_eq!(u.to_bytes(), b"http://example.com:443/a/../b?x=1");
        assert_eq!(validate(b"http://Example.COM", &[]).unwrap().to_bytes(), b"http://Example.COM");
        assert_eq!(validate(b"http://example.com/a b", &[]).unwrap().to_bytes(), b"http://example.com/a%20b");
        assert!(validate(b"http://127.0.0.1:8080/", &[8080]).is_ok());
    }
}
