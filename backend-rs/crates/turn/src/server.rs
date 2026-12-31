//! The TURN server: listeners, request handling, relay tasks and the expiry sweep.
//!
//! Task layout (no thread of its own; everything runs on the caller's runtime):
//! * one task per UDP listener socket and per TCP/TLS accept socket;
//! * one task per TCP/TLS client connection (it is the connection);
//! * one task per allocation, owning its relay socket's receive side;
//! * one sweep task that expires allocations, permissions and channels.
//!
//! Every loop reuses one receive buffer and one response buffer: parsing borrows the packet, responses are built in
//! place, and peer data is framed in front of/behind the received payload without copying it.

use crate::alloc::{
    Allocation, BindError, ClientSink, FiveTuple, MAX_PERMISSIONS, NewAllocation, QuotaError, StreamSink, Table,
    Transport, bind_relay,
};
use crate::auth::{self, NonceCheck, Nonces};
use crate::config::{TurnConfig, canonical_ip, in_prefix};
use crate::stun::{self, Class, IntegrityKind, Message, MessageBuilder, attr, method};
use aether_core::Clock;
use std::io;
use std::net::{IpAddr, Ipv4Addr, SocketAddr};
use std::ops::Range;
use std::sync::Arc;
use std::sync::atomic::{AtomicU64, Ordering};
use std::time::Duration;
use tokio::io::{AsyncRead, AsyncReadExt, AsyncWrite};
use tokio::net::{TcpListener, UdpSocket};
use tokio::sync::{Semaphore, watch};
use tokio::task::JoinSet;
use tokio_rustls::TlsAcceptor;
use zeroize::{Zeroize, Zeroizing};

/// A snapshot of the server's counters.
#[derive(Debug, Clone, Copy, Default, PartialEq, Eq)]
pub struct TurnStats {
    /// Live allocations.
    pub allocations: u64,
    /// Allocations created since start.
    pub allocations_created: u64,
    /// Application bytes relayed (both directions, excluding TURN framing).
    pub bytes_relayed: u64,
    /// Packets relayed (both directions).
    pub packets_relayed: u64,
    /// Packets dropped: malformed, unauthorised (no permission/channel/allocation), over the bandwidth cap, oversized
    /// or undeliverable.
    pub packets_dropped: u64,
    /// STUN/TURN requests answered.
    pub requests: u64,
    /// Requests rejected by authentication (401/438/400 for missing credentials).
    pub auth_failures: u64,
    /// Open TCP/TLS client connections.
    pub tcp_connections: u64,
}

#[derive(Default)]
struct Counters {
    allocations_created: AtomicU64,
    /// Relayed bytes/packets of allocations that no longer exist (live ones count on the allocation itself).
    retired_bytes: AtomicU64,
    retired_packets: AtomicU64,
    retired_dropped: AtomicU64,
    /// Drops not attributable to an allocation.
    dropped: AtomicU64,
    requests: AtomicU64,
    auth_failures: AtomicU64,
    tcp_connections: AtomicU64,
}

/// Settings derived once from [`TurnConfig`].
struct Settings {
    realm: Box<str>,
    software: Box<str>,
    relay_ip: IpAddr,
    relay_bind_ip: IpAddr,
    relay_ports: (u16, u16),
    per_user: u32,
    total: u32,
    rate_bytes: u64,
    burst_bytes: u64,
    allow_peers: Box<[(IpAddr, u8)]>,
    local_peer_ports: Option<(u16, u16)>,
    nonce_lifetime_s: i64,
    default_lifetime_s: u32,
    max_lifetime_s: u32,
    permission_ms: i64,
    channel_ms: i64,
    max_datagram: usize,
    tcp_idle: Duration,
    tls_handshake: Duration,
    sweep: Duration,
}

/// State shared by every task of one server.
pub(crate) struct Shared {
    s: Settings,
    secret: Zeroizing<Vec<u8>>,
    nonces: Nonces,
    clock: Clock,
    table: Table,
    counters: Counters,
    /// The bound control addresses (never relayed to).
    listeners: Box<[SocketAddr]>,
    tcp_permits: Arc<Semaphore>,
}

/// Where a client packet came from and how to reach the client later.
pub(crate) struct Ctx<'a> {
    pub(crate) five: FiveTuple,
    pub(crate) sink: &'a ClientSink,
}

/// An authenticated request's credentials.
struct Auth<'m> {
    username: &'m str,
    key: [u8; 16],
    kind: IntegrityKind,
}

impl Drop for Auth<'_> {
    fn drop(&mut self) {
        self.key.zeroize();
    }
}

/// Unknown comprehension-required attributes of a message (up to eight are reported).
#[derive(Default)]
struct Unknown {
    n: usize,
    types: [u16; 8],
}

const KNOWN_REQUIRED: [u16; 17] = [
    attr::MAPPED_ADDRESS,
    attr::USERNAME,
    attr::MESSAGE_INTEGRITY,
    attr::ERROR_CODE,
    attr::CHANNEL_NUMBER,
    attr::LIFETIME,
    attr::XOR_PEER_ADDRESS,
    attr::DATA,
    attr::REALM,
    attr::NONCE,
    attr::REQUESTED_ADDRESS_FAMILY,
    attr::EVEN_PORT,
    attr::REQUESTED_TRANSPORT,
    attr::DONT_FRAGMENT,
    attr::MESSAGE_INTEGRITY_SHA256,
    attr::XOR_MAPPED_ADDRESS,
    attr::PRIORITY,
];

fn unknown_required(msg: &Message<'_>) -> Unknown {
    let mut u = Unknown::default();
    for (t, _) in msg.attributes() {
        // USE-CANDIDATE (ICE) is the only other comprehension-required type a client may legitimately send.
        if t < 0x8000
            && t != attr::USE_CANDIDATE
            && !KNOWN_REQUIRED.contains(&t)
            && u.n < u.types.len()
            && !u.types[..u.n].contains(&t)
        {
            u.types[u.n] = t;
            u.n += 1;
        }
    }
    u
}

const UDP: u8 = 17;
const FAMILY_V4: u8 = 0x01;
const FAMILY_V6: u8 = 0x02;

fn family_of(a: SocketAddr) -> u8 {
    if a.is_ipv4() { FAMILY_V4 } else { FAMILY_V6 }
}

/// Space reserved in front of a relayed payload for the largest Data indication prefix (header + IPv6
/// XOR-PEER-ADDRESS + DATA header), so peer data is framed in place.
const HEADROOM: usize = stun::HEADER_LEN + 4 + 20 + 4;
/// Space behind it for padding and FINGERPRINT.
const TAILROOM: usize = 3 + 8 + 5;
/// Largest TCP frame: a full STUN message (ChannelData frames are smaller).
const MAX_FRAME: usize = stun::MAX_MESSAGE_LEN;

impl Shared {
    fn drop_unattributed(&self) {
        self.counters.dropped.fetch_add(1, Ordering::Relaxed);
    }

    fn relay_family(&self) -> u8 {
        if self.s.relay_ip.is_ipv4() { FAMILY_V4 } else { FAMILY_V6 }
    }

    /// Handles one packet from a client; returns true when `out` holds a response for it.
    pub(crate) fn on_packet(self: &Arc<Self>, ctx: &Ctx<'_>, pkt: &[u8], out: &mut Vec<u8>) -> bool {
        match pkt.first().map(|b| b >> 6) {
            Some(0) => self.on_stun(ctx, pkt, out),
            Some(1) => {
                self.on_channel_data(&ctx.five, pkt);
                false
            }
            _ => {
                self.drop_unattributed();
                false
            }
        }
    }

    fn on_channel_data(&self, five: &FiveTuple, pkt: &[u8]) {
        let Some((ch, data)) = stun::parse_channel_data(pkt) else {
            return self.drop_unattributed();
        };
        let handled = self.table.with(five, |a| {
            let peer = {
                let p = a.peers.read();
                p.peer_of(ch).filter(|peer| p.permitted(peer.ip()))
            };
            let sent = match peer {
                Some(peer) if a.up.lock().take(data.len()) => a.relay.try_send_to(data, peer).is_ok(),
                _ => false,
            };
            a.count(sent, data.len());
        });
        if handled.is_none() {
            self.drop_unattributed();
        }
    }

    fn on_send(&self, five: &FiveTuple, msg: &Message<'_>) {
        let (Some(Some(peer)), Some(data)) = (msg.xor_address(attr::XOR_PEER_ADDRESS), msg.get(attr::DATA)) else {
            return self.drop_unattributed();
        };
        if unknown_required(msg).n > 0 {
            // RFC 8489 §6.3.2: indications with unknown comprehension-required attributes are discarded.
            return self.drop_unattributed();
        }
        let handled = self.table.with(five, |a| {
            let ok = family_of(peer) == family_of(a.relayed)
                && a.peers.read().permitted(peer.ip())
                && a.up.lock().take(data.len());
            let sent = ok && a.relay.try_send_to(data, peer).is_ok();
            a.count(sent, data.len());
        });
        if handled.is_none() {
            self.drop_unattributed();
        }
    }

    fn on_stun(self: &Arc<Self>, ctx: &Ctx<'_>, pkt: &[u8], out: &mut Vec<u8>) -> bool {
        let Ok(msg) = Message::parse(pkt) else {
            self.drop_unattributed();
            return false;
        };
        match msg.class() {
            Class::Request => {}
            Class::Indication => {
                // Binding indications are keep-alives; Data indications only flow server → client.
                if msg.method() == method::SEND {
                    self.on_send(&ctx.five, &msg);
                }
                return false;
            }
            Class::Success | Class::Error => {
                self.drop_unattributed();
                return false;
            }
        }
        self.counters.requests.fetch_add(1, Ordering::Relaxed);
        match msg.method() {
            method::BINDING => self.on_binding(ctx, &msg, out),
            method::ALLOCATE | method::REFRESH | method::CREATE_PERMISSION | method::CHANNEL_BIND => {
                self.on_turn_request(ctx, &msg, out)
            }
            _ => self.error(out, &msg, 400, None),
        }
        true
    }

    /// SOFTWARE, integrity (mirroring the request's kind) and FINGERPRINT.
    fn finish(&self, b: &mut MessageBuilder<'_>, auth: Option<&Auth<'_>>) {
        if !self.s.software.is_empty() {
            b.add(attr::SOFTWARE, self.s.software.as_bytes());
        }
        if let Some(a) = auth {
            match a.kind {
                IntegrityKind::Sha1 => b.add_integrity(&a.key),
                IntegrityKind::Sha256 => b.add_integrity_sha256(&a.key),
            };
        }
        b.add_fingerprint();
    }

    /// An error response, integrity-protected when the request was authenticated.
    fn error(&self, out: &mut Vec<u8>, msg: &Message<'_>, code: u16, auth: Option<&Auth<'_>>) {
        let mut b = MessageBuilder::new(out, stun::message_type(msg.method(), Class::Error), &msg.transaction_id());
        b.add_error_code(code);
        self.finish(&mut b, auth);
    }

    /// 401/438 with REALM and a fresh NONCE.
    fn challenge(&self, out: &mut Vec<u8>, msg: &Message<'_>, code: u16, client: IpAddr, now_s: i64) {
        let mut b = MessageBuilder::new(out, stun::message_type(msg.method(), Class::Error), &msg.transaction_id());
        b.add_error_code(code);
        b.add(attr::REALM, self.s.realm.as_bytes());
        b.add(attr::NONCE, &self.nonces.mint(now_s, client));
        self.finish(&mut b, None);
    }

    fn unknown_attributes(&self, out: &mut Vec<u8>, msg: &Message<'_>, u: &Unknown, auth: Option<&Auth<'_>>) {
        let mut b = MessageBuilder::new(out, stun::message_type(msg.method(), Class::Error), &msg.transaction_id());
        b.add_error_code(420);
        b.add_unknown_attributes(&u.types[..u.n]);
        self.finish(&mut b, auth);
    }

    fn success<'o>(&self, out: &'o mut Vec<u8>, msg: &Message<'_>) -> MessageBuilder<'o> {
        MessageBuilder::new(out, stun::message_type(msg.method(), Class::Success), &msg.transaction_id())
    }

    fn on_binding(&self, ctx: &Ctx<'_>, msg: &Message<'_>, out: &mut Vec<u8>) {
        let u = unknown_required(msg);
        if u.n > 0 {
            return self.unknown_attributes(out, msg, &u, None);
        }
        let mut b = self.success(out, msg);
        b.add_xor_address(attr::XOR_MAPPED_ADDRESS, ctx.five.client);
        self.finish(&mut b, None);
    }

    /// Long-term credential check in RFC 8489 §9.2.4 order. `Err((code, challenge))`: the error code and whether
    /// the response carries REALM + NONCE.
    fn authenticate<'m>(&self, five: &FiveTuple, msg: &Message<'m>, now_s: i64) -> Result<Auth<'m>, (u16, bool)> {
        let Some(kind) = msg.integrity_kind() else { return Err((401, true)) };
        let (Some(user), Some(realm), Some(nonce)) =
            (msg.get(attr::USERNAME), msg.get(attr::REALM), msg.get(attr::NONCE))
        else {
            return Err((400, false));
        };
        let Ok(username) = std::str::from_utf8(user) else { return Err((401, true)) };
        if realm != self.s.realm.as_bytes() {
            return Err((401, true));
        }
        match auth::rest_expiry(username) {
            Some(expiry) if expiry >= now_s => {}
            _ => return Err((401, true)),
        }
        // The allocation caches its key: refreshes and permissions skip the HMAC + MD5 derivation.
        let cached = self.table.with(five, |a| (*a.username == *username).then_some(a.key)).flatten();
        let key = cached.unwrap_or_else(|| {
            let password = Zeroizing::new(auth::rest_password(&self.secret, username));
            auth::long_term_key(username, &self.s.realm, &password)
        });
        let auth = Auth { username, key, kind };
        if !msg.verify_integrity(&auth.key) {
            return Err((401, true));
        }
        match self.nonces.check(nonce, now_s, five.client.ip(), self.s.nonce_lifetime_s) {
            NonceCheck::Valid => Ok(auth),
            NonceCheck::Stale | NonceCheck::Invalid => Err((438, true)),
        }
    }

    fn on_turn_request(self: &Arc<Self>, ctx: &Ctx<'_>, msg: &Message<'_>, out: &mut Vec<u8>) {
        let now_ms = self.clock.now_ms();
        let now_s = now_ms.div_euclid(1000);
        let auth = match self.authenticate(&ctx.five, msg, now_s) {
            Ok(a) => a,
            Err((code, challenge)) => {
                self.counters.auth_failures.fetch_add(1, Ordering::Relaxed);
                if challenge {
                    self.challenge(out, msg, code, ctx.five.client.ip(), now_s);
                } else {
                    self.error(out, msg, code, None);
                }
                return;
            }
        };
        let u = unknown_required(msg);
        if u.n > 0 {
            return self.unknown_attributes(out, msg, &u, Some(&auth));
        }
        if msg.method() == method::ALLOCATE {
            return self.on_allocate(ctx, msg, &auth, now_ms, out);
        }
        let Some(a) = self.table.get(&ctx.five) else {
            return self.error(out, msg, 437, Some(&auth));
        };
        if *a.username != *auth.username {
            return self.error(out, msg, 441, Some(&auth));
        }
        match msg.method() {
            method::REFRESH => self.on_refresh(ctx, msg, &auth, &a, now_ms, out),
            method::CREATE_PERMISSION => self.on_create_permission(msg, &auth, &a, now_ms, out),
            _ => self.on_channel_bind(msg, &auth, &a, now_ms, out),
        }
    }

    /// RFC 8656 desired lifetime: `None` if LIFETIME is malformed, `Some(0)` for an explicit zero.
    fn desired_lifetime(&self, msg: &Message<'_>) -> Option<u32> {
        match msg.u32_attr(attr::LIFETIME) {
            None => Some(self.s.default_lifetime_s),
            Some(None) => None,
            Some(Some(0)) => Some(0),
            Some(Some(v)) => Some(v.min(self.s.max_lifetime_s).max(self.s.default_lifetime_s)),
        }
    }

    #[allow(clippy::too_many_arguments)]
    fn allocate_success(
        &self,
        out: &mut Vec<u8>,
        msg: &Message<'_>,
        auth: &Auth<'_>,
        client: SocketAddr,
        relayed: SocketAddr,
        lifetime: u32,
        address_error: bool,
    ) {
        let mut b = self.success(out, msg);
        b.add_xor_address(attr::XOR_RELAYED_ADDRESS, relayed);
        if address_error {
            // No dual allocation: the IPv6 half of ADDITIONAL-ADDRESS-FAMILY is refused with 440 (RFC 8656 §7.2).
            let reason = stun::reason_phrase(440).as_bytes();
            let mut v = [0u8; 4 + 28];
            v[0] = FAMILY_V6;
            v[2] = 4;
            v[3] = 40;
            v[4..4 + reason.len()].copy_from_slice(reason);
            b.add(attr::ADDRESS_ERROR_CODE, &v[..4 + reason.len()]);
        }
        b.add_u32(attr::LIFETIME, lifetime);
        b.add_xor_address(attr::XOR_MAPPED_ADDRESS, client);
        self.finish(&mut b, Some(auth));
    }

    fn on_allocate(
        self: &Arc<Self>,
        ctx: &Ctx<'_>,
        msg: &Message<'_>,
        auth: &Auth<'_>,
        now_ms: i64,
        out: &mut Vec<u8>,
    ) {
        let tid = msg.transaction_id();
        let existing = self.table.with(&ctx.five, |a| {
            let retransmit = a.alloc_tid == tid && *a.username == *auth.username;
            let left = (a.expires_ms.load(Ordering::Relaxed) - now_ms).max(0) / 1000;
            (retransmit, a.relayed, u32::try_from(left).unwrap_or(0))
        });
        if let Some((retransmit, relayed, left)) = existing {
            if retransmit {
                return self.allocate_success(out, msg, auth, ctx.five.client, relayed, left, false);
            }
            return self.error(out, msg, 437, Some(auth));
        }
        match msg.u32_attr(attr::REQUESTED_TRANSPORT) {
            Some(Some(v)) if (v >> 24) as u8 == UDP => {}
            Some(Some(_)) => return self.error(out, msg, 442, Some(auth)),
            _ => return self.error(out, msg, 400, Some(auth)),
        }
        let family = self.relay_family();
        if let Some(v) = msg.get(attr::REQUESTED_ADDRESS_FAMILY) {
            if msg.has(attr::ADDITIONAL_ADDRESS_FAMILY) || v.len() != 4 || !matches!(v[0], FAMILY_V4 | FAMILY_V6) {
                return self.error(out, msg, 400, Some(auth));
            }
            if v[0] != family {
                return self.error(out, msg, 440, Some(auth));
            }
        }
        let mut address_error = false;
        if let Some(v) = msg.get(attr::ADDITIONAL_ADDRESS_FAMILY) {
            if v.len() != 4 || v[0] != FAMILY_V6 {
                return self.error(out, msg, 400, Some(auth));
            }
            address_error = family == FAMILY_V4;
        }
        // EVEN-PORT is honoured; its R bit (reserve the next port) is not, and no RESERVATION-TOKEN is returned.
        let even = match msg.get(attr::EVEN_PORT) {
            None => false,
            Some(v) if !v.is_empty() => true,
            Some(_) => return self.error(out, msg, 400, Some(auth)),
        };
        let lifetime = match self.desired_lifetime(msg) {
            Some(0) => self.s.default_lifetime_s,
            Some(l) => l,
            None => return self.error(out, msg, 400, Some(auth)),
        };
        let user = auth::rest_user(auth.username);
        match self.table.reserve(user, self.s.per_user, self.s.total) {
            Ok(()) => {}
            Err(QuotaError::User) => return self.error(out, msg, 486, Some(auth)),
            Err(QuotaError::Total) => return self.error(out, msg, 508, Some(auth)),
        }
        let relay = match bind_relay(self.s.relay_bind_ip, self.s.relay_ports, even).and_then(|s| {
            s.set_nonblocking(true)?;
            UdpSocket::from_std(s)
        }) {
            Ok(s) => s,
            Err(e) => {
                self.table.release(user);
                tracing::warn!(error = %e, "turn: no relay port available");
                return self.error(out, msg, 508, Some(auth));
            }
        };
        let port = match relay.local_addr() {
            Ok(a) => a.port(),
            Err(_) => {
                self.table.release(user);
                return self.error(out, msg, 508, Some(auth));
            }
        };
        let relayed = SocketAddr::new(self.s.relay_ip, port);
        let alloc = Arc::new(Allocation::new(NewAllocation {
            five: ctx.five,
            relay,
            relayed,
            username: auth.username.into(),
            key: auth.key,
            alloc_tid: tid,
            expires_ms: now_ms + i64::from(lifetime) * 1000,
            rate: self.s.rate_bytes,
            burst: self.s.burst_bytes,
            sink: ctx.sink.clone(),
        }));
        if self.table.insert(alloc.clone()).is_err() {
            self.table.release(user);
            return self.error(out, msg, 437, Some(auth));
        }
        self.counters.allocations_created.fetch_add(1, Ordering::Relaxed);
        tracing::debug!(relayed = %relayed, transport = ?ctx.five.transport, "turn: allocation created");
        tokio::spawn(relay_loop(self.clone(), alloc));
        self.allocate_success(out, msg, auth, ctx.five.client, relayed, lifetime, address_error);
    }

    fn on_refresh(
        &self,
        ctx: &Ctx<'_>,
        msg: &Message<'_>,
        auth: &Auth<'_>,
        a: &Allocation,
        now_ms: i64,
        out: &mut Vec<u8>,
    ) {
        if let Some(v) = msg.get(attr::REQUESTED_ADDRESS_FAMILY)
            && (v.len() != 4 || v[0] != family_of(a.relayed))
        {
            return self.error(out, msg, 443, Some(auth));
        }
        let Some(lifetime) = self.desired_lifetime(msg) else {
            return self.error(out, msg, 400, Some(auth));
        };
        if lifetime == 0 {
            self.retire(&ctx.five);
            tracing::debug!(relayed = %a.relayed, "turn: allocation released");
        } else {
            a.expires_ms.store(now_ms + i64::from(lifetime) * 1000, Ordering::Relaxed);
        }
        let mut b = self.success(out, msg);
        b.add_u32(attr::LIFETIME, lifetime);
        self.finish(&mut b, Some(auth));
    }

    /// Validates a peer for CreatePermission/ChannelBind: `Err(code)` is 443 or 403.
    fn check_peer(&self, a: &Allocation, peer: SocketAddr) -> Result<(), u16> {
        if family_of(peer) != family_of(a.relayed) {
            return Err(443);
        }
        if !self.peer_allowed(peer) {
            return Err(403);
        }
        Ok(())
    }

    fn on_create_permission(&self, msg: &Message<'_>, auth: &Auth<'_>, a: &Allocation, now_ms: i64, out: &mut Vec<u8>) {
        let tid = msg.transaction_id();
        let peers = || {
            msg.attributes()
                .filter(|(t, _)| *t == attr::XOR_PEER_ADDRESS)
                .map(|(_, v)| stun::decode_xor_address(v, &tid))
        };
        let mut count = 0usize;
        for peer in peers() {
            let Some(peer) = peer else { return self.error(out, msg, 400, Some(auth)) };
            if let Err(code) = self.check_peer(a, peer) {
                return self.error(out, msg, code, Some(auth));
            }
            count += 1;
        }
        if count == 0 {
            return self.error(out, msg, 400, Some(auth));
        }
        {
            let mut p = a.peers.write();
            let fresh = peers().flatten().filter(|peer| !p.permitted(peer.ip())).count();
            if p.perms.len() + fresh > MAX_PERMISSIONS {
                drop(p);
                return self.error(out, msg, 508, Some(auth));
            }
            let expires = now_ms + self.s.permission_ms;
            for peer in peers().flatten() {
                p.permit(peer.ip(), expires);
            }
        }
        let mut b = self.success(out, msg);
        self.finish(&mut b, Some(auth));
    }

    fn on_channel_bind(&self, msg: &Message<'_>, auth: &Auth<'_>, a: &Allocation, now_ms: i64, out: &mut Vec<u8>) {
        let number = match msg.u32_attr(attr::CHANNEL_NUMBER) {
            Some(Some(v)) if stun::is_channel_number((v >> 16) as u16) => (v >> 16) as u16,
            _ => return self.error(out, msg, 400, Some(auth)),
        };
        let Some(Some(peer)) = msg.xor_address(attr::XOR_PEER_ADDRESS) else {
            return self.error(out, msg, 400, Some(auth));
        };
        if let Err(code) = self.check_peer(a, peer) {
            return self.error(out, msg, code, Some(auth));
        }
        let result = {
            let mut p = a.peers.write();
            if !p.permitted(peer.ip()) && p.perms.len() >= MAX_PERMISSIONS {
                Err(BindError::Full)
            } else {
                p.bind(number, peer, now_ms + self.s.channel_ms).map(|()| {
                    p.permit(peer.ip(), now_ms + self.s.permission_ms);
                })
            }
        };
        match result {
            Ok(()) => {
                let mut b = self.success(out, msg);
                self.finish(&mut b, Some(auth));
            }
            Err(BindError::Conflict) => self.error(out, msg, 400, Some(auth)),
            Err(BindError::Full) => self.error(out, msg, 508, Some(auth)),
        }
    }

    /// Whether relaying to `peer` is allowed: public addresses (or allow-listed networks), never the server's
    /// control ports, and the server's own public address only on relay ports (another allocation's relayed
    /// address, which two relay-only clients of the same server need).
    pub(crate) fn peer_allowed(&self, peer: SocketAddr) -> bool {
        let ip = canonical_ip(peer.ip());
        let port = peer.port();
        if port == 0 || ip.is_unspecified() || ip.is_multicast() || ip == IpAddr::V4(Ipv4Addr::BROADCAST) {
            return false;
        }
        let public = aether_core::netguard::is_public(ip);
        let own = self.is_own_ip(ip);
        for l in self.listeners.iter() {
            if l.port() != port {
                continue;
            }
            let lip = canonical_ip(l.ip());
            if lip == ip || (lip.is_unspecified() && (own || !public)) {
                return false;
            }
        }
        if own {
            // Our own address (public, or private behind NAT): only another allocation's relay port or the media
            // server's is a valid peer, never the control listeners or any other local service.
            let within = |(low, high): (u16, u16)| (low..=high).contains(&port);
            return !ip.is_loopback() && (within(self.s.relay_ports) || self.s.local_peer_ports.is_some_and(within));
        }
        public || self.s.allow_peers.iter().any(|(net, prefix)| in_prefix(ip, *net, *prefix))
    }

    fn is_own_ip(&self, ip: IpAddr) -> bool {
        ip.is_loopback()
            || ip == canonical_ip(self.s.relay_ip)
            || ip == canonical_ip(self.s.relay_bind_ip)
            || self.listeners.iter().any(|l| canonical_ip(l.ip()) == ip)
    }

    /// Removes an allocation and folds its counters into the retired totals.
    fn retire(&self, five: &FiveTuple) {
        if let Some(a) = self.table.remove(five) {
            self.fold(&a);
        }
    }

    fn fold(&self, a: &Allocation) {
        let (bytes, packets, dropped) = a.take_counts();
        self.counters.retired_bytes.fetch_add(bytes, Ordering::Relaxed);
        self.counters.retired_packets.fetch_add(packets, Ordering::Relaxed);
        self.counters.retired_dropped.fetch_add(dropped, Ordering::Relaxed);
    }

    fn sweep(&self, scratch: &mut Vec<Arc<Allocation>>) {
        let now = self.clock.now_ms();
        self.table.sweep(now, scratch);
        for a in scratch.drain(..) {
            tracing::debug!(relayed = %a.relayed, "turn: allocation expired");
            self.fold(&a);
        }
    }

    fn stats(&self) -> TurnStats {
        let c = &self.counters;
        let (mut bytes, mut packets, mut dropped) = (0u64, 0u64, 0u64);
        self.table.for_each(|a| {
            let (b, p, d) = a.counts();
            bytes += b;
            packets += p;
            dropped += d;
        });
        TurnStats {
            allocations: self.table.len() as u64,
            allocations_created: c.allocations_created.load(Ordering::Relaxed),
            bytes_relayed: bytes + c.retired_bytes.load(Ordering::Relaxed),
            packets_relayed: packets + c.retired_packets.load(Ordering::Relaxed),
            packets_dropped: dropped + c.retired_dropped.load(Ordering::Relaxed) + c.dropped.load(Ordering::Relaxed),
            requests: c.requests.load(Ordering::Relaxed),
            auth_failures: c.auth_failures.load(Ordering::Relaxed),
            tcp_connections: c.tcp_connections.load(Ordering::Relaxed),
        }
    }
}

/// Frames `buf[head..head + n]` as ChannelData in place; returns the frame's range.
fn frame_channel_data(buf: &mut [u8], head: usize, n: usize, channel: u16, pad: bool) -> Range<usize> {
    let start = head - stun::CHANNEL_HEADER_LEN;
    buf[start..start + 2].copy_from_slice(&channel.to_be_bytes());
    buf[start + 2..head].copy_from_slice(&(n as u16).to_be_bytes());
    let mut end = head + n;
    if pad {
        let padded = head + stun::pad4(n);
        buf[end..padded].fill(0);
        end = padded;
    }
    start..end
}

/// Frames `buf[head..head + n]` as a Data indication from `peer` in place (with FINGERPRINT); `None` if the
/// payload is too large for a STUN message.
fn frame_data_indication(
    buf: &mut [u8],
    head: usize,
    n: usize,
    peer: SocketAddr,
    tid: &mut [u8; 12],
) -> Option<Range<usize>> {
    // Counter-based transaction ids: unique per relay task without a syscall per packet. Bump first so the
    // XOR-PEER-ADDRESS (which an IPv6 peer XORs with the id) is encoded with the id that goes on the wire.
    let ctr = u32::from_be_bytes([tid[8], tid[9], tid[10], tid[11]]).wrapping_add(1);
    tid[8..].copy_from_slice(&ctr.to_be_bytes());
    let mut addr = [0u8; 20];
    let addr_len = stun::encode_xor_address(peer, tid, &mut addr);
    let prefix = stun::HEADER_LEN + 4 + addr_len + 4;
    let padded = stun::pad4(n);
    let body = prefix - stun::HEADER_LEN + padded + 8;
    if body > usize::from(u16::MAX) || head < prefix {
        return None;
    }
    let start = head - prefix;
    let h = &mut buf[start..];
    h[0..2].copy_from_slice(&stun::message_type(method::DATA, Class::Indication).to_be_bytes());
    h[2..4].copy_from_slice(&(body as u16).to_be_bytes());
    h[4..8].copy_from_slice(&stun::MAGIC_COOKIE.to_be_bytes());
    h[8..20].copy_from_slice(tid);
    h[20..22].copy_from_slice(&attr::XOR_PEER_ADDRESS.to_be_bytes());
    h[22..24].copy_from_slice(&(addr_len as u16).to_be_bytes());
    h[24..24 + addr_len].copy_from_slice(&addr[..addr_len]);
    let d = 24 + addr_len;
    h[d..d + 2].copy_from_slice(&attr::DATA.to_be_bytes());
    h[d + 2..d + 4].copy_from_slice(&(n as u16).to_be_bytes());
    let fp = head + padded;
    buf[head + n..fp].fill(0);
    let crc = stun::fingerprint_of(&buf[start..fp]);
    buf[fp..fp + 2].copy_from_slice(&attr::FINGERPRINT.to_be_bytes());
    buf[fp + 2..fp + 4].copy_from_slice(&4u16.to_be_bytes());
    buf[fp + 4..fp + 8].copy_from_slice(&crc.to_be_bytes());
    Some(start..fp + 8)
}

/// Relays peer → client for one allocation until it is closed.
async fn relay_loop(shared: Arc<Shared>, a: Arc<Allocation>) {
    let max = shared.s.max_datagram;
    let mut buf = vec![0u8; HEADROOM + max + 1 + TAILROOM];
    let mut tid = aether_core::rand::bytes::<12>();
    let stream = matches!(a.sink, ClientSink::Stream(_));
    let closed = a.closed();
    tokio::pin!(closed);
    loop {
        let (n, peer) = tokio::select! {
            biased;
            _ = &mut closed => break,
            r = a.relay.recv_from(&mut buf[HEADROOM..HEADROOM + max + 1]) => match r {
                Ok(v) => v,
                // ICMP errors surface here on some platforms; the socket stays usable.
                Err(_) => continue,
            },
        };
        if a.is_closed() {
            break;
        }
        if n > max {
            a.count(false, 0);
            continue;
        }
        let (permitted, channel) = {
            let p = a.peers.read();
            (p.permitted(peer.ip()), p.channel_for(peer))
        };
        if !permitted || !a.down.lock().take(n) {
            a.count(false, 0);
            continue;
        }
        let frame = match channel {
            Some(ch) => frame_channel_data(&mut buf, HEADROOM, n, ch, stream),
            None => match frame_data_indication(&mut buf, HEADROOM, n, peer, &mut tid) {
                Some(r) => r,
                None => {
                    a.count(false, 0);
                    continue;
                }
            },
        };
        let sent = match &a.sink {
            ClientSink::Udp(sock) => sock.send_to(&buf[frame], a.five.client).await.is_ok(),
            ClientSink::Stream(s) => s.write(&buf[frame]).await,
        };
        a.count(sent, n);
    }
}

/// Resolves when shutdown is requested (or the sender is gone).
async fn stopped(rx: &mut watch::Receiver<bool>) {
    let _ = rx.wait_for(|v| *v).await;
}

async fn udp_loop(shared: Arc<Shared>, sock: Arc<UdpSocket>, mut shutdown: watch::Receiver<bool>) {
    let Ok(local) = sock.local_addr() else { return };
    let sink = ClientSink::Udp(sock.clone());
    let mut inb = vec![0u8; 1 << 16];
    let mut out = Vec::with_capacity(512);
    let stop = stopped(&mut shutdown);
    tokio::pin!(stop);
    loop {
        let (n, from) = tokio::select! {
            biased;
            _ = &mut stop => break,
            r = sock.recv_from(&mut inb) => match r {
                Ok(v) => v,
                Err(_) => {
                    tokio::task::yield_now().await;
                    continue;
                }
            },
        };
        let ctx = Ctx { five: FiveTuple { client: from, server: local, transport: Transport::Udp }, sink: &sink };
        if shared.on_packet(&ctx, &inb[..n], &mut out) {
            let _ = sock.send_to(&out, from).await;
        }
    }
}

async fn accept_loop(
    shared: Arc<Shared>,
    listener: TcpListener,
    tls: Option<TlsAcceptor>,
    shutdown: watch::Receiver<bool>,
) {
    let mut stop_rx = shutdown.clone();
    let stop = stopped(&mut stop_rx);
    tokio::pin!(stop);
    loop {
        let (tcp, client) = tokio::select! {
            biased;
            _ = &mut stop => break,
            r = listener.accept() => match r {
                Ok(v) => v,
                Err(_) => {
                    // EMFILE or a transient error: back off instead of spinning.
                    tokio::time::sleep(Duration::from_millis(20)).await;
                    continue;
                }
            },
        };
        let Ok(permit) = shared.tcp_permits.clone().try_acquire_owned() else {
            // Over the connection limit: refuse by closing.
            continue;
        };
        let Ok(server) = tcp.local_addr() else { continue };
        let _ = tcp.set_nodelay(true);
        let shared = shared.clone();
        let rx = shutdown.clone();
        let tls = tls.clone();
        tokio::spawn(async move {
            let _permit = permit;
            match tls {
                None => {
                    let five = FiveTuple { client, server, transport: Transport::Tcp };
                    serve_stream(shared, tcp, five, rx).await;
                }
                Some(acceptor) => {
                    let handshake = shared.s.tls_handshake;
                    if let Ok(Ok(stream)) = tokio::time::timeout(handshake, acceptor.accept(tcp)).await {
                        let five = FiveTuple { client, server, transport: Transport::Tls };
                        serve_stream(shared, stream, five, rx).await;
                    }
                }
            }
        });
    }
}

/// Serves one TCP/TLS client connection: STUN messages and padded ChannelData frames in, responses and relayed
/// data out. Closing the connection deletes its allocation (RFC 8656 §3.1).
async fn serve_stream<S>(shared: Arc<Shared>, stream: S, five: FiveTuple, mut shutdown: watch::Receiver<bool>)
where
    S: AsyncRead + AsyncWrite + Send + Unpin + 'static,
{
    shared.counters.tcp_connections.fetch_add(1, Ordering::Relaxed);
    let (mut rd, wr) = tokio::io::split(stream);
    let sink = Arc::new(StreamSink::new(Box::new(wr)));
    let client_sink = ClientSink::Stream(sink.clone());
    const INITIAL: usize = 2048;
    let mut buf = vec![0u8; INITIAL];
    let (mut lo, mut hi) = (0usize, 0usize);
    let mut out = Vec::with_capacity(512);
    let idle = shared.s.tcp_idle;
    let mut active = false;
    let tick = tokio::time::sleep(idle);
    tokio::pin!(tick);
    let stop = stopped(&mut shutdown);
    tokio::pin!(stop);
    let dead = sink.dead_notify.notified();
    tokio::pin!(dead);
    'conn: loop {
        // Handle every complete frame in the buffer.
        let mut need = 4;
        while hi > lo {
            match stun::stream_frame_len(&buf[lo..hi]) {
                Err(()) => break 'conn,
                Ok(None) => break,
                Ok(Some(n)) if n > hi - lo => {
                    need = n;
                    break;
                }
                Ok(Some(n)) => {
                    let ctx = Ctx { five, sink: &client_sink };
                    let reply = shared.on_packet(&ctx, &buf[lo..lo + n], &mut out);
                    lo += n;
                    if reply && !sink.write(&out).await {
                        break 'conn;
                    }
                }
            }
        }
        if lo == hi {
            lo = 0;
            hi = 0;
            if buf.len() > 4 * INITIAL {
                buf = vec![0u8; INITIAL];
            }
        }
        if need > MAX_FRAME {
            break;
        }
        if lo > 0 && (hi == buf.len() || need > buf.len() - lo) {
            buf.copy_within(lo..hi, 0);
            hi -= lo;
            lo = 0;
        }
        if need > buf.len() {
            buf.resize(need, 0);
        }
        let read = tokio::select! {
            biased;
            _ = &mut stop => break,
            _ = &mut dead => break,
            r = rd.read(&mut buf[hi..]) => r,
            _ = &mut tick => {
                if active || shared.table.get(&five).is_some() {
                    active = false;
                    tick.as_mut().reset(tokio::time::Instant::now() + idle);
                    continue;
                }
                break;
            }
        };
        match read {
            Ok(0) | Err(_) => break,
            Ok(n) => {
                hi += n;
                active = true;
            }
        }
    }
    shared.retire(&five);
    sink.kill();
    sink.shutdown().await;
    shared.counters.tcp_connections.fetch_sub(1, Ordering::Relaxed);
}

async fn sweep_loop(shared: Arc<Shared>, mut shutdown: watch::Receiver<bool>) {
    let mut every = tokio::time::interval(shared.s.sweep);
    every.set_missed_tick_behavior(tokio::time::MissedTickBehavior::Delay);
    let mut scratch = Vec::new();
    let stop = stopped(&mut shutdown);
    tokio::pin!(stop);
    loop {
        tokio::select! {
            biased;
            _ = &mut stop => break,
            _ = every.tick() => shared.sweep(&mut scratch),
        }
    }
}

fn bind_udp(addr: SocketAddr, buffer: usize) -> io::Result<UdpSocket> {
    let s =
        socket2::Socket::new(socket2::Domain::for_address(addr), socket2::Type::DGRAM, Some(socket2::Protocol::UDP))?;
    if addr.is_ipv6() {
        s.set_only_v6(false)?;
    }
    if buffer > 0 {
        // Best effort: the kernel caps these at net.core.{r,w}mem_max.
        let _ = s.set_recv_buffer_size(buffer);
        let _ = s.set_send_buffer_size(buffer);
    }
    s.set_nonblocking(true)?;
    s.bind(&addr.into())?;
    UdpSocket::from_std(s.into())
}

fn bind_tcp(addr: SocketAddr) -> io::Result<TcpListener> {
    let s =
        socket2::Socket::new(socket2::Domain::for_address(addr), socket2::Type::STREAM, Some(socket2::Protocol::TCP))?;
    if addr.is_ipv6() {
        s.set_only_v6(false)?;
    }
    s.set_reuse_address(true)?;
    s.set_nonblocking(true)?;
    s.bind(&addr.into())?;
    s.listen(1024)?;
    TcpListener::from_std(s.into())
}

/// A STUN/TURN server bound to its sockets, ready to [`run`](TurnServer::run).
pub struct TurnServer {
    shared: Arc<Shared>,
    udp: Option<Arc<UdpSocket>>,
    tcp: Option<TcpListener>,
    tls: Option<(TcpListener, TlsAcceptor)>,
}

impl std::fmt::Debug for TurnServer {
    fn fmt(&self, f: &mut std::fmt::Formatter<'_>) -> std::fmt::Result {
        f.debug_struct("TurnServer")
            .field("udp", &self.local_udp_addr())
            .field("tcp", &self.local_tcp_addr())
            .field("tls", &self.local_tls_addr())
            .finish()
    }
}

/// A cheap, cloneable handle to a server (also after [`TurnServer::run`] consumed it).
#[derive(Clone)]
pub struct TurnHandle {
    shared: Arc<Shared>,
}

impl std::fmt::Debug for TurnHandle {
    fn fmt(&self, f: &mut std::fmt::Formatter<'_>) -> std::fmt::Result {
        f.write_str("TurnHandle")
    }
}

impl TurnServer {
    /// Validates `cfg` and binds the UDP, TCP and (with `tls`) TURN-over-TLS listeners. `clock` drives credential
    /// expiry, nonces and allocation lifetimes.
    pub async fn bind(
        mut cfg: TurnConfig,
        tls: Option<(SocketAddr, Arc<rustls::ServerConfig>)>,
        clock: Clock,
    ) -> io::Result<TurnServer> {
        cfg.validate()?;
        let udp = match cfg.listen_udp {
            Some(a) => Some(Arc::new(bind_udp(a, cfg.udp_socket_buffer)?)),
            None => None,
        };
        let tcp = match cfg.listen_tcp {
            Some(a) => Some(bind_tcp(a)?),
            None => None,
        };
        let tls = match tls {
            Some((a, config)) => Some((bind_tcp(a)?, TlsAcceptor::from(config))),
            None => None,
        };
        let mut listeners = Vec::new();
        if let Some(u) = &udp {
            listeners.push(u.local_addr()?);
        }
        if let Some(t) = &tcp {
            listeners.push(t.local_addr()?);
        }
        if let Some((t, _)) = &tls {
            listeners.push(t.local_addr()?);
        }
        let rate_bytes = cfg.bandwidth_bps / 8;
        let burst_bytes = if cfg.bandwidth_burst_bytes > 0 { cfg.bandwidth_burst_bytes } else { rate_bytes };
        let secs = |d: Duration| u32::try_from(d.as_secs()).unwrap_or(u32::MAX);
        let ms = |d: Duration| i64::try_from(d.as_millis()).unwrap_or(i64::MAX);
        let s = Settings {
            realm: cfg.realm.as_str().into(),
            software: cfg.software.as_str().into(),
            relay_ip: cfg.relay_ip,
            relay_bind_ip: cfg.relay_bind_ip,
            relay_ports: (*cfg.relay_ports.start(), *cfg.relay_ports.end()),
            per_user: cfg.max_allocations_per_user,
            total: cfg.max_allocations,
            rate_bytes,
            burst_bytes,
            allow_peers: cfg.allow_peers.clone().into_boxed_slice(),
            local_peer_ports: cfg.local_peer_ports.as_ref().map(|r| (*r.start(), *r.end())),
            nonce_lifetime_s: i64::from(secs(cfg.nonce_lifetime).max(1)),
            default_lifetime_s: secs(cfg.default_lifetime).max(1),
            max_lifetime_s: secs(cfg.max_lifetime).max(1),
            permission_ms: ms(cfg.permission_lifetime),
            channel_ms: ms(cfg.channel_lifetime),
            max_datagram: cfg.max_datagram,
            tcp_idle: cfg.tcp_idle_timeout,
            tls_handshake: cfg.tls_handshake_timeout,
            sweep: cfg.sweep_interval,
        };
        let secret = Zeroizing::new(std::mem::take(&mut cfg.secret));
        cfg.secret.zeroize();
        let shared = Arc::new(Shared {
            s,
            secret,
            nonces: Nonces::new(),
            clock,
            table: Table::new(),
            counters: Counters::default(),
            listeners: listeners.into_boxed_slice(),
            tcp_permits: Arc::new(Semaphore::new(cfg.max_tcp_connections.max(1))),
        });
        tracing::info!(
            udp = ?shared.listeners.first(),
            relay_ip = %cfg.relay_ip,
            relay_ports = ?cfg.relay_ports,
            "turn: listening"
        );
        Ok(TurnServer { shared, udp, tcp, tls })
    }

    /// The bound UDP listener address.
    pub fn local_udp_addr(&self) -> Option<SocketAddr> {
        self.udp.as_ref().and_then(|s| s.local_addr().ok())
    }

    /// The bound TCP listener address.
    pub fn local_tcp_addr(&self) -> Option<SocketAddr> {
        self.tcp.as_ref().and_then(|s| s.local_addr().ok())
    }

    /// The bound TURN-over-TLS listener address.
    pub fn local_tls_addr(&self) -> Option<SocketAddr> {
        self.tls.as_ref().and_then(|(s, _)| s.local_addr().ok())
    }

    /// A snapshot of the counters.
    pub fn stats(&self) -> TurnStats {
        self.shared.stats()
    }

    /// A handle that outlives [`TurnServer::run`] (stats, externally accepted connections).
    pub fn handle(&self) -> TurnHandle {
        TurnHandle { shared: self.shared.clone() }
    }

    /// Serves until `shutdown` becomes true (or its sender is dropped), then closes every allocation.
    pub async fn run(self, shutdown: watch::Receiver<bool>) {
        let TurnServer { shared, udp, tcp, tls } = self;
        let mut tasks = JoinSet::new();
        if let Some(u) = udp {
            tasks.spawn(udp_loop(shared.clone(), u, shutdown.clone()));
        }
        if let Some(t) = tcp {
            tasks.spawn(accept_loop(shared.clone(), t, None, shutdown.clone()));
        }
        if let Some((t, acceptor)) = tls {
            tasks.spawn(accept_loop(shared.clone(), t, Some(acceptor), shutdown.clone()));
        }
        tasks.spawn(sweep_loop(shared.clone(), shutdown.clone()));
        while tasks.join_next().await.is_some() {}
        let mut drained = Vec::new();
        shared.table.drain(&mut drained);
        for a in drained {
            shared.fold(&a);
        }
        tracing::info!("turn: stopped");
    }
}

impl TurnHandle {
    /// A snapshot of the counters.
    pub fn stats(&self) -> TurnStats {
        self.shared.stats()
    }

    /// Serves a client connection accepted elsewhere (e.g. TURN-over-TLS demultiplexed by ALPN from a shared
    /// port 443). `client`/`server` name the connection's 5-tuple; `tls` marks it as TLS. Counts against
    /// `max_tcp_connections`; over the limit the stream is dropped.
    pub async fn serve_stream<S>(
        &self,
        stream: S,
        client: SocketAddr,
        server: SocketAddr,
        tls: bool,
        shutdown: watch::Receiver<bool>,
    ) where
        S: AsyncRead + AsyncWrite + Send + Unpin + 'static,
    {
        let Ok(_permit) = self.shared.tcp_permits.clone().try_acquire_owned() else { return };
        let transport = if tls { Transport::Tls } else { Transport::Tcp };
        serve_stream(self.shared.clone(), stream, FiveTuple { client, server, transport }, shutdown).await;
    }
}

#[cfg(test)]
mod tests {
    use super::*;

    fn shared(allow: Vec<(IpAddr, u8)>) -> Arc<Shared> {
        let listeners: Box<[SocketAddr]> =
            vec!["0.0.0.0:3478".parse().expect("addr"), "203.0.113.7:443".parse().expect("addr")].into();
        Arc::new(Shared {
            s: Settings {
                realm: "aether.local".into(),
                software: "".into(),
                relay_ip: "203.0.113.7".parse().expect("ip"),
                relay_bind_ip: "0.0.0.0".parse().expect("ip"),
                relay_ports: (49160, 49200),
                per_user: 10,
                total: 100,
                rate_bytes: 0,
                burst_bytes: 0,
                allow_peers: allow.into_boxed_slice(),
                local_peer_ports: Some((50_000, 50_060)),
                nonce_lifetime_s: 600,
                default_lifetime_s: 600,
                max_lifetime_s: 3600,
                permission_ms: 300_000,
                channel_ms: 600_000,
                max_datagram: 4096,
                tcp_idle: Duration::from_secs(60),
                tls_handshake: Duration::from_secs(10),
                sweep: Duration::from_secs(1),
            },
            secret: Zeroizing::new(b"secret".to_vec()),
            nonces: Nonces::new(),
            clock: Clock::manual(1_800_000_000_000),
            table: Table::new(),
            counters: Counters::default(),
            listeners,
            tcp_permits: Arc::new(Semaphore::new(4)),
        })
    }

    fn addr(s: &str) -> SocketAddr {
        s.parse().expect("addr")
    }

    #[test]
    fn peer_policy() {
        let s = shared(vec![("10.0.0.0".parse().expect("ip"), 8)]);
        assert!(s.peer_allowed(addr("8.8.8.8:5000")));
        assert!(s.peer_allowed(addr("[2a00:1450::1]:5000")));
        // Not public.
        for denied in ["127.0.0.1:5000", "192.168.1.1:5000", "169.254.169.254:80", "[::1]:5000", "[fe80::1]:5000"] {
            assert!(!s.peer_allowed(addr(denied)), "{denied}");
        }
        // Allow-listed network, but never its control port (listener on the unspecified address).
        assert!(s.peer_allowed(addr("10.1.2.3:5000")));
        assert!(!s.peer_allowed(addr("10.1.2.3:3478")));
        // Own public address: relay ports only (another allocation), never control or other ports.
        assert!(s.peer_allowed(addr("203.0.113.7:49170")));
        assert!(s.peer_allowed(addr("203.0.113.7:50000")), "the media server on this machine");
        assert!(!s.peer_allowed(addr("203.0.113.7:50061")));
        assert!(!s.peer_allowed(addr("127.0.0.1:50000")));
        assert!(!s.peer_allowed(addr("203.0.113.7:3478")));
        assert!(!s.peer_allowed(addr("203.0.113.7:443")));
        assert!(!s.peer_allowed(addr("203.0.113.7:22")));
        // A remote public host on port 3478 is fine.
        assert!(s.peer_allowed(addr("8.8.8.8:3478")));
        // Degenerate destinations.
        for denied in ["8.8.8.8:0", "0.0.0.0:5000", "224.0.0.1:5000", "255.255.255.255:5000", "[ff02::1]:5000"] {
            assert!(!s.peer_allowed(addr(denied)), "{denied}");
        }
        // IPv4-mapped addresses are judged as IPv4.
        assert!(!s.peer_allowed(addr("[::ffff:127.0.0.1]:5000")));
        assert!(s.peer_allowed(addr("[::ffff:10.0.0.1]:5000")));
    }

    #[test]
    fn data_indication_framing_in_place() {
        let peer = addr("198.51.100.4:7000");
        let payload = b"hello world";
        let mut buf = vec![0u8; HEADROOM + 64 + TAILROOM];
        buf[HEADROOM..HEADROOM + payload.len()].copy_from_slice(payload);
        let mut tid = [1u8; 12];
        let r = frame_data_indication(&mut buf, HEADROOM, payload.len(), peer, &mut tid).expect("frame");
        let m = Message::parse(&buf[r]).expect("parse");
        assert_eq!(m.method(), method::DATA);
        assert_eq!(m.class(), Class::Indication);
        assert!(m.has_fingerprint());
        assert_eq!(m.transaction_id(), tid);
        assert_eq!(m.xor_address(attr::XOR_PEER_ADDRESS), Some(Some(peer)));
        assert_eq!(m.get(attr::DATA), Some(&payload[..]));
        // IPv6 peer uses the whole headroom.
        let peer6 = addr("[2001:db8::9]:7000");
        let r = frame_data_indication(&mut buf, HEADROOM, payload.len(), peer6, &mut tid).expect("frame");
        assert_eq!(r.start, 0);
        let m = Message::parse(&buf[r]).expect("parse");
        assert_eq!(m.xor_address(attr::XOR_PEER_ADDRESS), Some(Some(peer6)));
        assert_eq!(m.get(attr::DATA), Some(&payload[..]));
    }

    #[test]
    fn channel_data_framing_in_place() {
        let mut buf = vec![0u8; HEADROOM + 16 + TAILROOM];
        buf[HEADROOM..HEADROOM + 5].copy_from_slice(b"abcde");
        let r = frame_channel_data(&mut buf, HEADROOM, 5, 0x4003, true);
        assert_eq!(r.len(), 12);
        assert_eq!(stun::parse_channel_data(&buf[r.clone()]), Some((0x4003, &b"abcde"[..])));
        assert_eq!(stun::stream_frame_len(&buf[r]), Ok(Some(12)));
        let r = frame_channel_data(&mut buf, HEADROOM, 5, 0x4003, false);
        assert_eq!(r.len(), 9);
    }

    /// Random and mutated packets through the full request handler never panic, and the server keeps answering.
    #[tokio::test]
    async fn handler_survives_random_input() {
        let s = shared(vec![("127.0.0.0".parse().expect("ip"), 8)]);
        let sock = Arc::new(UdpSocket::bind("127.0.0.1:0").await.expect("bind"));
        let sink = ClientSink::Udp(sock);
        let ctx = Ctx {
            five: FiveTuple {
                client: addr("127.0.0.1:40000"),
                server: addr("127.0.0.1:3478"),
                transport: Transport::Udp,
            },
            sink: &sink,
        };
        let mut out = Vec::new();
        let mut state = 0x1234_5678_9ABC_DEF0u64;
        let mut next = move || {
            state ^= state << 13;
            state ^= state >> 7;
            state ^= state << 17;
            state
        };
        // A valid Binding request as mutation seed.
        let mut seed = Vec::new();
        MessageBuilder::new(&mut seed, stun::message_type(method::BINDING, Class::Request), &[3; 12]).add_fingerprint();
        let mut alloc = Vec::new();
        MessageBuilder::new(&mut alloc, stun::message_type(method::ALLOCATE, Class::Request), &[4; 12])
            .add_u32(attr::REQUESTED_TRANSPORT, 17 << 24)
            .add(attr::USERNAME, b"1900000000:u")
            .add(attr::REALM, b"aether.local")
            .add(attr::NONCE, &[b'0'; 40])
            .add_integrity(b"k");
        let mut pkt = Vec::new();
        for i in 0..50_000u32 {
            pkt.clear();
            match i % 3 {
                0 => {
                    let n = (next() % 96) as usize;
                    pkt.extend((0..n).map(|_| next() as u8));
                }
                1 => {
                    pkt.extend_from_slice(if i % 2 == 0 { &seed } else { &alloc });
                    let at = (next() as usize) % pkt.len();
                    pkt[at] ^= 1 << (next() % 8);
                }
                _ => {
                    pkt.extend_from_slice(&[0x40, 0x00]);
                    let n = (next() % 40) as usize;
                    pkt.extend_from_slice(&(n as u16).to_be_bytes());
                    pkt.extend((0..n).map(|_| next() as u8));
                }
            }
            let _ = s.on_packet(&ctx, &pkt, &mut out);
        }
        assert!(s.on_packet(&ctx, &seed, &mut out));
        let m = Message::parse(&out).expect("response");
        assert_eq!(m.class(), Class::Success);
        assert_eq!(m.xor_address(attr::XOR_MAPPED_ADDRESS), Some(Some(ctx.five.client)));
        assert!(s.stats().packets_dropped > 0);
    }
}
