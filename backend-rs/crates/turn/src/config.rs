//! Server configuration. Defaults mirror the coturn deployment this server replaces (`backend/coturn/
//! turnserver.conf`: ports 3478 UDP/TCP, relay range 49160-49200, `stale-nonce=600`, no SOFTWARE attribute), except
//! where the Rust port's resource budget asks for tighter limits (see the field docs).

use std::fmt;
use std::io;
use std::net::{IpAddr, Ipv4Addr, Ipv6Addr, SocketAddr};
use std::ops::RangeInclusive;
use std::time::Duration;

/// STUN/TURN server configuration.
#[derive(Clone)]
pub struct TurnConfig {
    /// REALM sent in 401/438 responses and used in the long-term key (coturn `realm`).
    pub realm: String,
    /// Shared REST secret (coturn `static-auth-secret`, the gateway's `AETHER_TURN_SECRET` bytes). The server moves it
    /// into zeroize-on-drop storage at [`crate::TurnServer::bind`].
    pub secret: Vec<u8>,
    /// UDP listener (STUN + TURN), usually `0.0.0.0:3478`.
    pub listen_udp: Option<SocketAddr>,
    /// TCP listener (TURN over TCP, relay still UDP), usually `0.0.0.0:3478`.
    pub listen_tcp: Option<SocketAddr>,
    /// The external address advertised in XOR-RELAYED-ADDRESS (coturn `external-ip`).
    pub relay_ip: IpAddr,
    /// The local address relay sockets bind to (same family as `relay_ip`; unspecified binds all interfaces).
    pub relay_bind_ip: IpAddr,
    /// Relay port range (coturn `min-port`/`max-port`).
    pub relay_ports: RangeInclusive<u16>,
    /// Live allocations per user (the account part of the REST username). Default 10 (coturn's file used 12).
    pub max_allocations_per_user: u32,
    /// Live allocations in total (coturn `total-quota`). Default 1200.
    pub max_allocations: u32,
    /// Per-allocation, per-direction bandwidth cap in bits per second; 0 disables the cap. Default 1.5 Mbit/s.
    pub bandwidth_bps: u64,
    /// Token-bucket burst in bytes; 0 means one second's worth of `bandwidth_bps`.
    pub bandwidth_burst_bytes: u64,
    /// Peer networks allowed even though they are not public (tests, LAN deployments): `(network, prefix length)`.
    pub allow_peers: Vec<(IpAddr, u8)>,
    /// Ports of a media server on this same machine that relaying to is allowed, such as its own LiveKit's; all other
    /// local services stay out of reach.
    pub local_peer_ports: Option<RangeInclusive<u16>>,
    /// SOFTWARE attribute value; empty omits the attribute (the coturn deployment ran `no-software-attribute`).
    pub software: String,
    /// How long a NONCE stays valid before 438 Stale Nonce (coturn `stale-nonce=600`).
    pub nonce_lifetime: Duration,
    /// Allocation lifetime granted when the client asks for less (RFC 8656 default 600 s).
    pub default_lifetime: Duration,
    /// Longest allocation lifetime granted (3600 s).
    pub max_lifetime: Duration,
    /// Permission lifetime (RFC 8656: 300 s).
    pub permission_lifetime: Duration,
    /// Channel binding lifetime (RFC 8656: 600 s).
    pub channel_lifetime: Duration,
    /// Largest datagram relayed from a peer; larger ones are dropped. Sizes each relay task's single buffer.
    pub max_datagram: usize,
    /// Concurrent TCP + TLS client connections.
    pub max_tcp_connections: usize,
    /// A TCP/TLS connection without an allocation and without traffic for this long is closed.
    pub tcp_idle_timeout: Duration,
    /// Deadline for the TLS handshake.
    pub tls_handshake_timeout: Duration,
    /// Period of the expiry sweep (allocations, permissions, channels).
    pub sweep_interval: Duration,
    /// SO_RCVBUF/SO_SNDBUF of the UDP listener (0 keeps the kernel default).
    pub udp_socket_buffer: usize,
}

impl fmt::Debug for TurnConfig {
    fn fmt(&self, f: &mut fmt::Formatter<'_>) -> fmt::Result {
        f.debug_struct("TurnConfig")
            .field("realm", &self.realm)
            .field("secret", &"[REDACTED]")
            .field("listen_udp", &self.listen_udp)
            .field("listen_tcp", &self.listen_tcp)
            .field("relay_ip", &self.relay_ip)
            .field("relay_bind_ip", &self.relay_bind_ip)
            .field("relay_ports", &self.relay_ports)
            .field("max_allocations_per_user", &self.max_allocations_per_user)
            .field("max_allocations", &self.max_allocations)
            .field("bandwidth_bps", &self.bandwidth_bps)
            .field("bandwidth_burst_bytes", &self.bandwidth_burst_bytes)
            .field("allow_peers", &self.allow_peers)
            .field("local_peer_ports", &self.local_peer_ports)
            .field("software", &self.software)
            .field("nonce_lifetime", &self.nonce_lifetime)
            .field("default_lifetime", &self.default_lifetime)
            .field("max_lifetime", &self.max_lifetime)
            .field("permission_lifetime", &self.permission_lifetime)
            .field("channel_lifetime", &self.channel_lifetime)
            .field("max_datagram", &self.max_datagram)
            .field("max_tcp_connections", &self.max_tcp_connections)
            .field("tcp_idle_timeout", &self.tcp_idle_timeout)
            .field("tls_handshake_timeout", &self.tls_handshake_timeout)
            .field("sweep_interval", &self.sweep_interval)
            .field("udp_socket_buffer", &self.udp_socket_buffer)
            .finish()
    }
}

impl TurnConfig {
    /// A configuration with the deployment defaults, advertising `relay_ip` and listening on port 3478 (UDP and
    /// TCP) on all interfaces of `relay_ip`'s family.
    pub fn new(realm: impl Into<String>, secret: impl Into<Vec<u8>>, relay_ip: IpAddr) -> TurnConfig {
        let any = match relay_ip {
            IpAddr::V4(_) => IpAddr::V4(Ipv4Addr::UNSPECIFIED),
            IpAddr::V6(_) => IpAddr::V6(Ipv6Addr::UNSPECIFIED),
        };
        TurnConfig {
            realm: realm.into(),
            secret: secret.into(),
            listen_udp: Some(SocketAddr::new(any, 3478)),
            listen_tcp: Some(SocketAddr::new(any, 3478)),
            relay_ip,
            relay_bind_ip: any,
            relay_ports: 49160..=49200,
            max_allocations_per_user: 10,
            max_allocations: 1200,
            bandwidth_bps: 1_500_000,
            bandwidth_burst_bytes: 0,
            allow_peers: Vec::new(),
            local_peer_ports: None,
            software: String::new(),
            nonce_lifetime: Duration::from_secs(600),
            default_lifetime: Duration::from_secs(600),
            max_lifetime: Duration::from_secs(3600),
            permission_lifetime: Duration::from_secs(300),
            channel_lifetime: Duration::from_secs(600),
            max_datagram: 4096,
            max_tcp_connections: 2048,
            tcp_idle_timeout: Duration::from_secs(60),
            tls_handshake_timeout: Duration::from_secs(10),
            sweep_interval: Duration::from_secs(1),
            udp_socket_buffer: 1 << 20,
        }
    }

    /// Rejects configurations the server cannot run with.
    pub fn validate(&self) -> io::Result<()> {
        let bad = |m: &str| Err(io::Error::new(io::ErrorKind::InvalidInput, format!("turn config: {m}")));
        if self.secret.is_empty() {
            return bad("secret is empty");
        }
        if self.realm.is_empty() || self.realm.len() > 763 {
            return bad("realm must be 1..=763 bytes");
        }
        if self.software.len() > 763 {
            return bad("software must be at most 763 bytes");
        }
        if self.relay_ports.is_empty() || *self.relay_ports.start() == 0 {
            return bad("relay port range is empty");
        }
        if self.relay_ip.is_unspecified() {
            return bad("relay_ip must be the advertised address, not unspecified");
        }
        if self.relay_ip.is_ipv4() != self.relay_bind_ip.is_ipv4() {
            return bad("relay_ip and relay_bind_ip must be of the same family");
        }
        if self.default_lifetime.is_zero() || self.max_lifetime < self.default_lifetime {
            return bad("lifetimes must satisfy 0 < default <= max");
        }
        if self.permission_lifetime.is_zero() || self.channel_lifetime.is_zero() || self.nonce_lifetime.is_zero() {
            return bad("permission, channel and nonce lifetimes must be positive");
        }
        if self.sweep_interval.is_zero() {
            return bad("sweep interval must be positive");
        }
        if !(548..=65_507).contains(&self.max_datagram) {
            return bad("max_datagram must be within 548..=65507");
        }
        if self.max_allocations == 0 || self.max_allocations_per_user == 0 {
            return bad("allocation quotas must be positive");
        }
        for (net, prefix) in &self.allow_peers {
            let max = if net.is_ipv4() { 32 } else { 128 };
            if *prefix > max {
                return bad("allow_peers prefix longer than the address");
            }
        }
        Ok(())
    }
}

/// Whether `ip` lies in `net/prefix` (IPv4-mapped IPv6 addresses are compared as IPv4).
pub(crate) fn in_prefix(ip: IpAddr, net: IpAddr, prefix: u8) -> bool {
    match (canonical_ip(ip), canonical_ip(net)) {
        (IpAddr::V4(a), IpAddr::V4(n)) => {
            let bits = u32::from(prefix.min(32));
            let mask = if bits == 0 { 0 } else { u32::MAX << (32 - bits) };
            u32::from(a) & mask == u32::from(n) & mask
        }
        (IpAddr::V6(a), IpAddr::V6(n)) => {
            let bits = u32::from(prefix.min(128));
            let mask = if bits == 0 { 0 } else { u128::MAX << (128 - bits) };
            u128::from(a) & mask == u128::from(n) & mask
        }
        _ => false,
    }
}

/// IPv4-mapped IPv6 addresses as IPv4, everything else unchanged.
pub(crate) fn canonical_ip(ip: IpAddr) -> IpAddr {
    match ip {
        IpAddr::V6(a) => a.to_ipv4_mapped().map_or(ip, IpAddr::V4),
        v4 => v4,
    }
}

#[cfg(test)]
mod tests {
    use super::*;

    fn cfg() -> TurnConfig {
        TurnConfig::new("aether.local", b"s".to_vec(), "203.0.113.7".parse().expect("ip"))
    }

    #[test]
    fn defaults_validate_and_mirror_coturn() {
        let c = cfg();
        assert!(c.validate().is_ok());
        assert_eq!(c.relay_ports, 49160..=49200);
        assert_eq!(c.listen_udp.map(|a| a.port()), Some(3478));
        assert_eq!(c.nonce_lifetime, Duration::from_secs(600));
        assert!(!format!("{c:?}").contains("secret: [115]"));
        assert!(format!("{c:?}").contains("[REDACTED]"));
    }

    #[test]
    fn invalid_configs_rejected() {
        let mut c = cfg();
        c.secret.clear();
        assert!(c.validate().is_err());
        let mut c = cfg();
        c.relay_bind_ip = "::".parse().expect("ip");
        assert!(c.validate().is_err());
        let mut c = cfg();
        c.relay_ports = RangeInclusive::new(10, 9);
        assert!(c.validate().is_err());
        let mut c = cfg();
        c.allow_peers = vec![("10.0.0.0".parse().expect("ip"), 33)];
        assert!(c.validate().is_err());
        let mut c = cfg();
        c.max_lifetime = Duration::from_secs(1);
        assert!(c.validate().is_err());
    }

    #[test]
    fn prefixes() {
        let ip = |s: &str| s.parse::<IpAddr>().expect("ip");
        assert!(in_prefix(ip("10.1.2.3"), ip("10.0.0.0"), 8));
        assert!(!in_prefix(ip("11.1.2.3"), ip("10.0.0.0"), 8));
        assert!(in_prefix(ip("::ffff:127.0.0.1"), ip("127.0.0.0"), 8));
        assert!(in_prefix(ip("fd00::1"), ip("fd00::"), 8));
        assert!(!in_prefix(ip("fd00::1"), ip("10.0.0.0"), 0));
        assert!(in_prefix(ip("1.2.3.4"), ip("0.0.0.0"), 0));
    }
}
