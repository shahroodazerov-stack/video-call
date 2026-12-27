//! Outbound-request guard shared by every component that fetches a client-supplied URL (link previews, UnifiedPush
//! endpoints): only public unicast addresses may be dialled, checked *after* DNS resolution so DNS rebinding cannot
//! bypass it. The classification reproduces the Go gateway's `linkpreview.IsPublic` exactly (contract 04 §3.6).

use std::net::{IpAddr, Ipv4Addr, Ipv6Addr, SocketAddr};

fn v4_in(a: Ipv4Addr, net: [u8; 4], bits: u32) -> bool {
    let mask = if bits == 0 { 0 } else { u32::MAX << (32 - bits) };
    (u32::from(a) & mask) == (u32::from(Ipv4Addr::from(net)) & mask)
}

fn v6_in(a: Ipv6Addr, net: [u16; 8], bits: u32) -> bool {
    let mask = if bits == 0 { 0 } else { u128::MAX << (128 - bits) };
    (u128::from(a) & mask) == (u128::from(Ipv6Addr::from(net)) & mask)
}

const V4_NON_PUBLIC: [([u8; 4], u32); 8] = [
    ([0, 0, 0, 0], 8),
    ([100, 64, 0, 0], 10),
    ([192, 0, 0, 0], 24),
    ([192, 0, 2, 0], 24),
    ([198, 18, 0, 0], 15),
    ([198, 51, 100, 0], 24),
    ([203, 0, 113, 0], 24),
    ([240, 0, 0, 0], 4),
];

fn v4_public(a: Ipv4Addr) -> bool {
    let o = a.octets();
    let global_unicast =
        !(a.is_unspecified() || a.is_broadcast() || a.is_loopback() || a.is_multicast() || a.is_link_local());
    if !global_unicast {
        return false;
    }
    let private = o[0] == 10 || (o[0] == 172 && (o[1] & 0xF0) == 16) || (o[0] == 192 && o[1] == 168);
    if private {
        return false;
    }
    !V4_NON_PUBLIC.iter().any(|(net, bits)| v4_in(a, *net, *bits))
}

fn v6_public(a: Ipv6Addr) -> bool {
    if a.is_unspecified() || a.is_loopback() || a.is_multicast() {
        return false;
    }
    let link_local = v6_in(a, [0xfe80, 0, 0, 0, 0, 0, 0, 0], 10);
    let unique_local = v6_in(a, [0xfc00, 0, 0, 0, 0, 0, 0, 0], 7);
    let nat64 = v6_in(a, [0x64, 0xff9b, 0, 0, 0, 0, 0, 0], 96);
    let documentation = v6_in(a, [0x2001, 0xdb8, 0, 0, 0, 0, 0, 0], 32);
    // Ranges that carry an IPv4 address inside them, which a translator or tunnel would forward to (possibly a
    // private one): local-use NAT64, 6to4 and the deprecated IPv4-compatible block.
    let local_nat64 = v6_in(a, [0x64, 0xff9b, 1, 0, 0, 0, 0, 0], 48);
    let six_to_four = v6_in(a, [0x2002, 0, 0, 0, 0, 0, 0, 0], 16);
    let v4_compatible = v6_in(a, [0; 8], 96);
    !(link_local || unique_local || nat64 || documentation || local_nat64 || six_to_four || v4_compatible)
}

/// Whether `ip` is a public unicast address (IPv4-mapped IPv6 addresses are judged as IPv4).
pub fn is_public(ip: IpAddr) -> bool {
    match ip {
        IpAddr::V4(a) => v4_public(a),
        IpAddr::V6(a) => match a.to_ipv4_mapped() {
            Some(v4) => v4_public(v4),
            None => v6_public(a),
        },
    }
}

/// Resolution failures of [`resolve_public`].
#[derive(Debug, thiserror::Error)]
pub enum GuardError {
    /// DNS failed or returned nothing.
    #[error("resolve {0}: no address")]
    Unresolvable(String),
    /// Some resolved address is not public: the destination is refused outright.
    #[error("destination is not a public web address")]
    Blocked,
}

/// Resolves `host:port` and returns its addresses only if every one of them is public. Refusing the whole name when
/// any address is private stops a hostile DNS answer from mixing a public decoy with an internal target.
pub async fn resolve_public(host: &str, port: u16) -> Result<Vec<SocketAddr>, GuardError> {
    if let Ok(ip) = host.trim_start_matches('[').trim_end_matches(']').parse::<IpAddr>() {
        return if is_public(ip) { Ok(vec![SocketAddr::new(ip, port)]) } else { Err(GuardError::Blocked) };
    }
    let addrs: Vec<SocketAddr> =
        tokio::net::lookup_host((host, port)).await.map_err(|_| GuardError::Unresolvable(host.to_owned()))?.collect();
    if addrs.is_empty() {
        return Err(GuardError::Unresolvable(host.to_owned()));
    }
    if addrs.iter().any(|a| !is_public(a.ip())) {
        return Err(GuardError::Blocked);
    }
    Ok(addrs)
}

#[cfg(test)]
mod tests {
    use super::*;

    fn p(s: &str) -> bool {
        is_public(s.parse().unwrap_or(IpAddr::V4(Ipv4Addr::UNSPECIFIED)))
    }

    #[test]
    fn go_is_public_table() {
        for blocked in [
            "0.0.0.0",
            "255.255.255.255",
            "127.0.0.1",
            "10.1.2.3",
            "172.16.0.1",
            "172.31.255.255",
            "192.168.1.1",
            "169.254.169.254",
            "224.0.0.1",
            "100.64.0.1",
            "192.0.0.1",
            "192.0.2.1",
            "198.18.0.1",
            "198.51.100.1",
            "203.0.113.1",
            "240.0.0.1",
            "0.1.2.3",
            "::",
            "::1",
            "ff02::1",
            "fe80::1",
            "fc00::1",
            "fd12::1",
            "64:ff9b::808:808",
            "2001:db8::1",
            "::ffff:127.0.0.1",
            "::ffff:10.0.0.1",
        ] {
            assert!(!p(blocked), "{blocked} should be blocked");
        }
        for embedded in ["64:ff9b:1::a00:1", "2002:a00:1::1", "::a00:1"] {
            assert!(!p(embedded), "{embedded} should be blocked");
        }
        for public in ["8.8.8.8", "1.1.1.1", "172.32.0.1", "192.88.99.1", "2001::1", "fec0::1"] {
            assert!(p(public), "{public} should be public");
        }
    }

    #[tokio::test]
    async fn literal_hosts_are_classified_without_dns() {
        assert!(matches!(resolve_public("127.0.0.1", 443).await, Err(GuardError::Blocked)));
        assert!(matches!(resolve_public("[::1]", 443).await, Err(GuardError::Blocked)));
        assert_eq!(resolve_public("8.8.8.8", 443).await.map(|v| v.len()).unwrap_or(0), 1);
    }
}
