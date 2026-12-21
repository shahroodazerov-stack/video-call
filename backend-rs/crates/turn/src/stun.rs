//! STUN message codec (RFC 8489) with the TURN attributes (RFC 8656) WebRTC clients use.
//!
//! Parsing borrows the datagram and never allocates: [`Message::parse`] validates the framing once, records where
//! the integrity and fingerprint attributes sit, and attribute lookups are linear scans over the (small) message.
//! Building appends to a caller-owned `Vec<u8>` that the hot loops reuse, so steady-state traffic allocates nothing.

use hmac::{Hmac, KeyInit, Mac};
use sha1::Sha1;
use sha2::Sha256;
use std::net::{IpAddr, Ipv4Addr, Ipv6Addr, SocketAddr};
use subtle::ConstantTimeEq;

/// The fixed magic cookie of RFC 5389+ messages.
pub const MAGIC_COOKIE: u32 = 0x2112_A442;
/// Length of the STUN header.
pub const HEADER_LEN: usize = 20;
/// Length of the ChannelData header.
pub const CHANNEL_HEADER_LEN: usize = 4;
/// Largest STUN message (`HEADER_LEN` + a 16-bit length).
pub const MAX_MESSAGE_LEN: usize = HEADER_LEN + u16::MAX as usize;
const FINGERPRINT_XOR: u32 = 0x5354_554E;
/// Lowest valid TURN channel number (RFC 8656 §12).
pub const CHANNEL_MIN: u16 = 0x4000;
/// Highest valid TURN channel number (RFC 8656 §12).
pub const CHANNEL_MAX: u16 = 0x4FFF;

/// STUN/TURN methods.
pub mod method {
    /// Binding (RFC 8489).
    pub const BINDING: u16 = 0x001;
    /// Allocate (RFC 8656).
    pub const ALLOCATE: u16 = 0x003;
    /// Refresh (RFC 8656).
    pub const REFRESH: u16 = 0x004;
    /// Send (indication only).
    pub const SEND: u16 = 0x006;
    /// Data (indication only).
    pub const DATA: u16 = 0x007;
    /// CreatePermission.
    pub const CREATE_PERMISSION: u16 = 0x008;
    /// ChannelBind.
    pub const CHANNEL_BIND: u16 = 0x009;
}

/// Attribute types.
pub mod attr {
    /// MAPPED-ADDRESS.
    pub const MAPPED_ADDRESS: u16 = 0x0001;
    /// USERNAME.
    pub const USERNAME: u16 = 0x0006;
    /// MESSAGE-INTEGRITY (HMAC-SHA1).
    pub const MESSAGE_INTEGRITY: u16 = 0x0008;
    /// ERROR-CODE.
    pub const ERROR_CODE: u16 = 0x0009;
    /// UNKNOWN-ATTRIBUTES.
    pub const UNKNOWN_ATTRIBUTES: u16 = 0x000A;
    /// CHANNEL-NUMBER.
    pub const CHANNEL_NUMBER: u16 = 0x000C;
    /// LIFETIME.
    pub const LIFETIME: u16 = 0x000D;
    /// XOR-PEER-ADDRESS.
    pub const XOR_PEER_ADDRESS: u16 = 0x0012;
    /// DATA.
    pub const DATA: u16 = 0x0013;
    /// REALM.
    pub const REALM: u16 = 0x0014;
    /// NONCE.
    pub const NONCE: u16 = 0x0015;
    /// XOR-RELAYED-ADDRESS.
    pub const XOR_RELAYED_ADDRESS: u16 = 0x0016;
    /// REQUESTED-ADDRESS-FAMILY (RFC 8656).
    pub const REQUESTED_ADDRESS_FAMILY: u16 = 0x0017;
    /// EVEN-PORT.
    pub const EVEN_PORT: u16 = 0x0018;
    /// REQUESTED-TRANSPORT.
    pub const REQUESTED_TRANSPORT: u16 = 0x0019;
    /// DONT-FRAGMENT.
    pub const DONT_FRAGMENT: u16 = 0x001A;
    /// MESSAGE-INTEGRITY-SHA256 (RFC 8489).
    pub const MESSAGE_INTEGRITY_SHA256: u16 = 0x001C;
    /// PASSWORD-ALGORITHM (RFC 8489).
    pub const PASSWORD_ALGORITHM: u16 = 0x001D;
    /// USERHASH (RFC 8489).
    pub const USERHASH: u16 = 0x001E;
    /// XOR-MAPPED-ADDRESS.
    pub const XOR_MAPPED_ADDRESS: u16 = 0x0020;
    /// RESERVATION-TOKEN.
    pub const RESERVATION_TOKEN: u16 = 0x0022;
    /// PRIORITY (ICE).
    pub const PRIORITY: u16 = 0x0024;
    /// USE-CANDIDATE (ICE).
    pub const USE_CANDIDATE: u16 = 0x0025;
    /// ADDITIONAL-ADDRESS-FAMILY (RFC 8656).
    pub const ADDITIONAL_ADDRESS_FAMILY: u16 = 0x8000;
    /// ADDRESS-ERROR-CODE (RFC 8656).
    pub const ADDRESS_ERROR_CODE: u16 = 0x8001;
    /// SOFTWARE.
    pub const SOFTWARE: u16 = 0x8022;
    /// FINGERPRINT.
    pub const FINGERPRINT: u16 = 0x8028;
    /// ICE-CONTROLLED.
    pub const ICE_CONTROLLED: u16 = 0x8029;
    /// ICE-CONTROLLING.
    pub const ICE_CONTROLLING: u16 = 0x802A;
}

/// STUN message classes.
#[derive(Debug, Clone, Copy, PartialEq, Eq, Hash)]
pub enum Class {
    /// A request (expects a response).
    Request,
    /// An indication (no response).
    Indication,
    /// A success response.
    Success,
    /// An error response.
    Error,
}

impl Class {
    const fn bits(self) -> u16 {
        match self {
            Class::Request => 0b00,
            Class::Indication => 0b01,
            Class::Success => 0b10,
            Class::Error => 0b11,
        }
    }
}

/// Combines a method and a class into the 14-bit message type (RFC 8489 §5).
pub const fn message_type(method: u16, class: Class) -> u16 {
    let c = class.bits();
    (method & 0x000F) | ((method & 0x0070) << 1) | ((method & 0x0F80) << 2) | ((c & 0b01) << 4) | ((c & 0b10) << 7)
}

/// Splits a message type into method and class.
pub const fn split_message_type(t: u16) -> (u16, Class) {
    let method = (t & 0x000F) | ((t >> 1) & 0x0070) | ((t >> 2) & 0x0F80);
    let class = match ((t >> 4) & 0b01) | ((t >> 7) & 0b10) {
        0b00 => Class::Request,
        0b01 => Class::Indication,
        0b10 => Class::Success,
        _ => Class::Error,
    };
    (method, class)
}

/// Rounds `n` up to a multiple of four (attribute and TCP ChannelData padding).
pub const fn pad4(n: usize) -> usize {
    (n + 3) & !3
}

/// Why a datagram is not a well-formed STUN message.
#[derive(Debug, Clone, Copy, PartialEq, Eq, thiserror::Error)]
pub enum ParseError {
    /// Shorter than a STUN header.
    #[error("shorter than a STUN header")]
    TooShort,
    /// The two leading bits are not zero (ChannelData or garbage).
    #[error("not a STUN message")]
    NotStun,
    /// The magic cookie is missing (RFC 3489 messages are not served).
    #[error("missing magic cookie")]
    BadCookie,
    /// The header length is not a multiple of four or disagrees with the datagram.
    #[error("bad message length")]
    BadLength,
    /// An attribute overruns the message.
    #[error("malformed attribute")]
    BadAttribute,
    /// FINGERPRINT is not the last attribute.
    #[error("attribute after FINGERPRINT")]
    FingerprintNotLast,
    /// The FINGERPRINT CRC does not match.
    #[error("FINGERPRINT mismatch")]
    FingerprintMismatch,
}

/// Which message-integrity attribute a message carries.
#[derive(Debug, Clone, Copy, PartialEq, Eq, Hash)]
pub enum IntegrityKind {
    /// MESSAGE-INTEGRITY (HMAC-SHA1).
    Sha1,
    /// MESSAGE-INTEGRITY-SHA256 (HMAC-SHA256, possibly truncated).
    Sha256,
}

fn be16(b: &[u8], at: usize) -> u16 {
    u16::from_be_bytes([b[at], b[at + 1]])
}

fn be32(b: &[u8], at: usize) -> u32 {
    u32::from_be_bytes([b[at], b[at + 1], b[at + 2], b[at + 3]])
}

/// A parsed, borrowed STUN message.
#[derive(Clone, Copy)]
pub struct Message<'a> {
    buf: &'a [u8],
    typ: u16,
    /// End of the attributes covered by integrity: the first MESSAGE-INTEGRITY(-SHA256) or FINGERPRINT.
    covered_end: usize,
    mi: Option<usize>,
    mi256: Option<usize>,
    fingerprint: Option<usize>,
}

impl std::fmt::Debug for Message<'_> {
    fn fmt(&self, f: &mut std::fmt::Formatter<'_>) -> std::fmt::Result {
        let (m, c) = split_message_type(self.typ);
        // Attribute values may carry credentials; the shape is enough to debug.
        write!(f, "Message(method={m:#05x}, class={c:?}, len={})", self.buf.len())
    }
}

impl<'a> Message<'a> {
    /// Parses and validates one complete STUN message (`buf` must be exactly the message, as a UDP datagram or a
    /// TCP frame is). A present FINGERPRINT is verified here.
    pub fn parse(buf: &'a [u8]) -> Result<Message<'a>, ParseError> {
        if buf.len() < HEADER_LEN {
            return Err(ParseError::TooShort);
        }
        if buf[0] & 0xC0 != 0 {
            return Err(ParseError::NotStun);
        }
        let len = usize::from(be16(buf, 2));
        if len % 4 != 0 || HEADER_LEN + len != buf.len() {
            return Err(ParseError::BadLength);
        }
        if be32(buf, 4) != MAGIC_COOKIE {
            return Err(ParseError::BadCookie);
        }
        let end = buf.len();
        let mut msg = Message { buf, typ: be16(buf, 0), covered_end: end, mi: None, mi256: None, fingerprint: None };
        let mut pos = HEADER_LEN;
        while pos < end {
            if pos + 4 > end {
                return Err(ParseError::BadAttribute);
            }
            if msg.fingerprint.is_some() {
                return Err(ParseError::FingerprintNotLast);
            }
            let t = be16(buf, pos);
            let l = usize::from(be16(buf, pos + 2));
            let next = pos + 4 + pad4(l);
            if next > end {
                return Err(ParseError::BadAttribute);
            }
            match t {
                attr::MESSAGE_INTEGRITY if msg.mi.is_none() && msg.mi256.is_none() => {
                    msg.mi = Some(pos);
                    msg.covered_end = msg.covered_end.min(pos);
                }
                attr::MESSAGE_INTEGRITY_SHA256 if msg.mi256.is_none() => {
                    msg.mi256 = Some(pos);
                    msg.covered_end = msg.covered_end.min(pos);
                }
                attr::FINGERPRINT => {
                    if l != 4 {
                        return Err(ParseError::BadAttribute);
                    }
                    msg.fingerprint = Some(pos);
                    msg.covered_end = msg.covered_end.min(pos);
                }
                _ => {}
            }
            pos = next;
        }
        if let Some(fp) = msg.fingerprint {
            let want = crc32fast::hash(&buf[..fp]) ^ FINGERPRINT_XOR;
            if be32(buf, fp + 4) != want {
                return Err(ParseError::FingerprintMismatch);
            }
        }
        Ok(msg)
    }

    /// The raw message bytes.
    pub fn as_bytes(&self) -> &'a [u8] {
        self.buf
    }

    /// The 14-bit message type.
    pub fn message_type(&self) -> u16 {
        self.typ
    }

    /// The method.
    pub fn method(&self) -> u16 {
        split_message_type(self.typ).0
    }

    /// The class.
    pub fn class(&self) -> Class {
        split_message_type(self.typ).1
    }

    /// The 96-bit transaction id.
    pub fn transaction_id(&self) -> [u8; 12] {
        let mut t = [0u8; 12];
        t.copy_from_slice(&self.buf[8..20]);
        t
    }

    /// Iterates the attributes that precede MESSAGE-INTEGRITY / FINGERPRINT (attributes after MESSAGE-INTEGRITY
    /// other than MESSAGE-INTEGRITY-SHA256 and FINGERPRINT are ignored, RFC 8489 §14.5).
    pub fn attributes(&self) -> Attributes<'a> {
        Attributes { buf: self.buf, pos: HEADER_LEN, end: self.covered_end }
    }

    /// The value of the first attribute of type `t`.
    pub fn get(&self, t: u16) -> Option<&'a [u8]> {
        self.attributes().find(|(at, _)| *at == t).map(|(_, v)| v)
    }

    /// Whether an attribute of type `t` is present.
    pub fn has(&self, t: u16) -> bool {
        self.get(t).is_some()
    }

    /// Decodes the first XOR-address attribute of type `t`: `None` if absent, `Some(None)` if malformed.
    pub fn xor_address(&self, t: u16) -> Option<Option<SocketAddr>> {
        self.get(t).map(|v| decode_xor_address(v, &self.buf[8..20]))
    }

    /// A 32-bit attribute value (LIFETIME, CHANNEL-NUMBER, REQUESTED-TRANSPORT ...): `Some(None)` if malformed.
    pub fn u32_attr(&self, t: u16) -> Option<Option<u32>> {
        self.get(t).map(|v| if v.len() == 4 { Some(be32(v, 0)) } else { None })
    }

    /// The integrity attribute that will be checked (SHA-256 wins when both are present, RFC 8489 §14.6).
    pub fn integrity_kind(&self) -> Option<IntegrityKind> {
        if self.mi256.is_some() {
            Some(IntegrityKind::Sha256)
        } else if self.mi.is_some() {
            Some(IntegrityKind::Sha1)
        } else {
            None
        }
    }

    /// Whether a FINGERPRINT attribute was present (and therefore verified by [`Message::parse`]).
    pub fn has_fingerprint(&self) -> bool {
        self.fingerprint.is_some()
    }

    /// Verifies the message integrity with `key` (for long-term credentials `MD5(username:realm:password)`, for
    /// short-term credentials the password). Returns false when no integrity attribute is present.
    pub fn verify_integrity(&self, key: &[u8]) -> bool {
        if let Some(at) = self.mi256 {
            let l = usize::from(be16(self.buf, at + 2));
            // RFC 8489 §14.6: at least 16 bytes, a multiple of 4, at most 32.
            if !(16..=32).contains(&l) || l % 4 != 0 {
                return false;
            }
            let Ok(mut mac) = Hmac::<Sha256>::new_from_slice(key) else { return false };
            mac_prefix(&mut mac, self.buf, at, 4 + l);
            let full = mac.finalize().into_bytes();
            return bool::from(full[..l].ct_eq(&self.buf[at + 4..at + 4 + l]));
        }
        if let Some(at) = self.mi {
            if be16(self.buf, at + 2) != 20 {
                return false;
            }
            let Ok(mut mac) = Hmac::<Sha1>::new_from_slice(key) else { return false };
            mac_prefix(&mut mac, self.buf, at, 24);
            let full = mac.finalize().into_bytes();
            return bool::from(full[..].ct_eq(&self.buf[at + 4..at + 24]));
        }
        false
    }
}

/// Feeds the HMAC input for an integrity attribute at `at` whose total encoded size is `attr_total`: the header
/// with its length rewritten to end right after that attribute, then every byte before it (RFC 8489 §14.5).
fn mac_prefix<M: Mac>(mac: &mut M, buf: &[u8], at: usize, attr_total: usize) {
    let len = (at + attr_total - HEADER_LEN) as u16;
    mac.update(&buf[0..2]);
    mac.update(&len.to_be_bytes());
    mac.update(&buf[4..at]);
}

/// Iterator over `(type, value)` attribute pairs.
#[derive(Clone)]
pub struct Attributes<'a> {
    buf: &'a [u8],
    pos: usize,
    end: usize,
}

impl<'a> Iterator for Attributes<'a> {
    type Item = (u16, &'a [u8]);
    fn next(&mut self) -> Option<Self::Item> {
        if self.pos + 4 > self.end {
            return None;
        }
        let t = be16(self.buf, self.pos);
        let l = usize::from(be16(self.buf, self.pos + 2));
        let v = self.buf.get(self.pos + 4..self.pos + 4 + l)?;
        self.pos += 4 + pad4(l);
        Some((t, v))
    }
}

/// Decodes an XOR-*-ADDRESS value with the message's transaction id (RFC 8489 §14.2).
pub fn decode_xor_address(v: &[u8], tid: &[u8]) -> Option<SocketAddr> {
    if v.len() < 4 || tid.len() != 12 {
        return None;
    }
    let port = be16(v, 2) ^ (MAGIC_COOKIE >> 16) as u16;
    match (v[1], v.len()) {
        (0x01, 8) => {
            let ip = be32(v, 4) ^ MAGIC_COOKIE;
            Some(SocketAddr::new(IpAddr::V4(Ipv4Addr::from(ip)), port))
        }
        (0x02, 20) => {
            let mut key = [0u8; 16];
            key[..4].copy_from_slice(&MAGIC_COOKIE.to_be_bytes());
            key[4..].copy_from_slice(tid);
            let mut a = [0u8; 16];
            for (i, b) in a.iter_mut().enumerate() {
                *b = v[4 + i] ^ key[i];
            }
            Some(SocketAddr::new(IpAddr::V6(Ipv6Addr::from(a)), port))
        }
        _ => None,
    }
}

/// Encodes an XOR-*-ADDRESS value into `out` (8 bytes for IPv4, 20 for IPv6); returns the length written.
pub fn encode_xor_address(addr: SocketAddr, tid: &[u8; 12], out: &mut [u8; 20]) -> usize {
    let port = addr.port() ^ (MAGIC_COOKIE >> 16) as u16;
    out[0] = 0;
    out[2..4].copy_from_slice(&port.to_be_bytes());
    match addr.ip() {
        IpAddr::V4(ip) => {
            out[1] = 0x01;
            out[4..8].copy_from_slice(&(u32::from(ip) ^ MAGIC_COOKIE).to_be_bytes());
            8
        }
        IpAddr::V6(ip) => {
            out[1] = 0x02;
            let o = ip.octets();
            let c = MAGIC_COOKIE.to_be_bytes();
            for i in 0..16 {
                let k = if i < 4 { c[i] } else { tid[i - 4] };
                out[4 + i] = o[i] ^ k;
            }
            20
        }
    }
}

/// The RFC reason phrase for the error codes this server emits.
pub fn reason_phrase(code: u16) -> &'static str {
    match code {
        300 => "Try Alternate",
        400 => "Bad Request",
        401 => "Unauthorized",
        403 => "Forbidden",
        420 => "Unknown Attribute",
        437 => "Allocation Mismatch",
        438 => "Stale Nonce",
        440 => "Address Family not Supported",
        441 => "Wrong Credentials",
        442 => "Unsupported Transport Protocol",
        443 => "Peer Address Family Mismatch",
        486 => "Allocation Quota Reached",
        500 => "Server Error",
        508 => "Insufficient Capacity",
        _ => "Error",
    }
}

/// Decodes an ERROR-CODE value into `(code, reason)`.
pub fn decode_error_code(v: &[u8]) -> Option<(u16, &str)> {
    if v.len() < 4 {
        return None;
    }
    let code = u16::from(v[2] & 0x07) * 100 + u16::from(v[3]);
    Some((code, std::str::from_utf8(&v[4..]).unwrap_or("")))
}

/// Builds one STUN message into a reused buffer. The header length is kept current after every attribute.
pub struct MessageBuilder<'b> {
    buf: &'b mut Vec<u8>,
}

impl<'b> MessageBuilder<'b> {
    /// Clears `buf` and writes a header of type `typ` with transaction id `tid`.
    pub fn new(buf: &'b mut Vec<u8>, typ: u16, tid: &[u8; 12]) -> MessageBuilder<'b> {
        buf.clear();
        buf.extend_from_slice(&typ.to_be_bytes());
        buf.extend_from_slice(&[0, 0]);
        buf.extend_from_slice(&MAGIC_COOKIE.to_be_bytes());
        buf.extend_from_slice(tid);
        MessageBuilder { buf }
    }

    fn set_len(&mut self, body: usize) {
        let l = (body as u16).to_be_bytes();
        self.buf[2] = l[0];
        self.buf[3] = l[1];
    }

    fn tid(&self) -> [u8; 12] {
        let mut t = [0u8; 12];
        t.copy_from_slice(&self.buf[8..20]);
        t
    }

    /// Appends an attribute (zero padded). Values longer than 65535 bytes are truncated by the caller's contract:
    /// every caller bounds them well below that.
    pub fn add(&mut self, t: u16, v: &[u8]) -> &mut Self {
        let l = v.len().min(usize::from(u16::MAX));
        self.buf.extend_from_slice(&t.to_be_bytes());
        self.buf.extend_from_slice(&(l as u16).to_be_bytes());
        self.buf.extend_from_slice(&v[..l]);
        let padded = pad4(l);
        self.buf.resize(self.buf.len() + (padded - l), 0);
        let body = self.buf.len() - HEADER_LEN;
        self.set_len(body);
        self
    }

    /// Appends a 32-bit attribute.
    pub fn add_u32(&mut self, t: u16, v: u32) -> &mut Self {
        self.add(t, &v.to_be_bytes())
    }

    /// Appends an XOR-*-ADDRESS attribute.
    pub fn add_xor_address(&mut self, t: u16, addr: SocketAddr) -> &mut Self {
        let tid = self.tid();
        let mut v = [0u8; 20];
        let n = encode_xor_address(addr, &tid, &mut v);
        self.add(t, &v[..n])
    }

    /// Appends ERROR-CODE with the standard reason phrase.
    pub fn add_error_code(&mut self, code: u16) -> &mut Self {
        let reason = reason_phrase(code).as_bytes();
        let mut v = [0u8; 4 + 32];
        v[2] = (code / 100) as u8;
        v[3] = (code % 100) as u8;
        v[4..4 + reason.len()].copy_from_slice(reason);
        self.add(attr::ERROR_CODE, &v[..4 + reason.len()])
    }

    /// Appends UNKNOWN-ATTRIBUTES listing `types`.
    pub fn add_unknown_attributes(&mut self, types: &[u16]) -> &mut Self {
        let mut v = [0u8; 2 * 16];
        let n = types.len().min(16);
        for (i, t) in types[..n].iter().enumerate() {
            v[2 * i..2 * i + 2].copy_from_slice(&t.to_be_bytes());
        }
        self.add(attr::UNKNOWN_ATTRIBUTES, &v[..2 * n])
    }

    /// Appends MESSAGE-INTEGRITY (HMAC-SHA1 with `key`).
    pub fn add_integrity(&mut self, key: &[u8]) -> &mut Self {
        let at = self.buf.len();
        self.set_len(at + 24 - HEADER_LEN);
        let mut out = [0u8; 20];
        if let Ok(mut mac) = Hmac::<Sha1>::new_from_slice(key) {
            mac.update(&self.buf[..at]);
            out.copy_from_slice(&mac.finalize().into_bytes());
        }
        self.add(attr::MESSAGE_INTEGRITY, &out)
    }

    /// Appends a full-length MESSAGE-INTEGRITY-SHA256 (HMAC-SHA256 with `key`).
    pub fn add_integrity_sha256(&mut self, key: &[u8]) -> &mut Self {
        let at = self.buf.len();
        self.set_len(at + 36 - HEADER_LEN);
        let mut out = [0u8; 32];
        if let Ok(mut mac) = Hmac::<Sha256>::new_from_slice(key) {
            mac.update(&self.buf[..at]);
            out.copy_from_slice(&mac.finalize().into_bytes());
        }
        self.add(attr::MESSAGE_INTEGRITY_SHA256, &out)
    }

    /// Appends FINGERPRINT (must be last).
    pub fn add_fingerprint(&mut self) -> &mut Self {
        let at = self.buf.len();
        self.set_len(at + 8 - HEADER_LEN);
        let crc = crc32fast::hash(&self.buf[..at]) ^ FINGERPRINT_XOR;
        self.add_u32(attr::FINGERPRINT, crc)
    }

    /// The bytes built so far (mutable, for tests that reproduce non-zero padding of published vectors).
    pub fn bytes_mut(&mut self) -> &mut [u8] {
        self.buf
    }

    /// The finished message length.
    pub fn len(&self) -> usize {
        self.buf.len()
    }

    /// Whether only the header has been written (never true once built; present for clippy's `len` convention).
    pub fn is_empty(&self) -> bool {
        self.buf.len() <= HEADER_LEN
    }
}

/// Whether `n` is a valid TURN channel number.
pub const fn is_channel_number(n: u16) -> bool {
    n >= CHANNEL_MIN && n <= CHANNEL_MAX
}

/// Parses a ChannelData message: `(channel, application data)`. Trailing bytes beyond the length field (padding)
/// are ignored; a channel number outside 0x4000-0x4FFF or a short buffer yields `None`.
pub fn parse_channel_data(buf: &[u8]) -> Option<(u16, &[u8])> {
    if buf.len() < CHANNEL_HEADER_LEN {
        return None;
    }
    let ch = be16(buf, 0);
    if !is_channel_number(ch) {
        return None;
    }
    let len = usize::from(be16(buf, 2));
    let data = buf.get(CHANNEL_HEADER_LEN..CHANNEL_HEADER_LEN + len)?;
    Some((ch, data))
}

/// Writes a ChannelData message into `out` (cleared first); `pad` adds the 4-byte alignment required on streams.
pub fn write_channel_data(out: &mut Vec<u8>, channel: u16, data: &[u8], pad: bool) {
    out.clear();
    out.extend_from_slice(&channel.to_be_bytes());
    out.extend_from_slice(&(data.len().min(usize::from(u16::MAX)) as u16).to_be_bytes());
    out.extend_from_slice(data);
    if pad {
        let n = pad4(out.len());
        out.resize(n, 0);
    }
}

/// Length of the next frame on a TURN stream (TCP/TLS) given at least its first four bytes: `Ok(None)` if more
/// bytes are needed to tell, `Err(())` if the stream carries neither STUN nor ChannelData.
#[allow(clippy::result_unit_err)]
pub fn stream_frame_len(head: &[u8]) -> Result<Option<usize>, ()> {
    if head.len() < 4 {
        return Ok(None);
    }
    let len = usize::from(be16(head, 2));
    match head[0] >> 6 {
        0b00 if len % 4 == 0 => Ok(Some(HEADER_LEN + len)),
        0b01 if is_channel_number(be16(head, 0)) => Ok(Some(CHANNEL_HEADER_LEN + pad4(len))),
        _ => Err(()),
    }
}

/// Computes the FINGERPRINT value for `msg_prefix` (all bytes before the FINGERPRINT attribute, with the header
/// length already covering it).
pub fn fingerprint_of(msg_prefix: &[u8]) -> u32 {
    crc32fast::hash(msg_prefix) ^ FINGERPRINT_XOR
}

#[cfg(test)]
mod tests {
    use super::*;

    fn hex(s: &str) -> Vec<u8> {
        let s: String = s.split_whitespace().collect();
        (0..s.len()).step_by(2).map(|i| u8::from_str_radix(&s[i..i + 2], 16).expect("hex")).collect()
    }

    // RFC 5769 §2.1
    const REQ: &str = "00 01 00 58 21 12 a4 42 b7 e7 a7 01 bc 34 d6 86 fa 87 df ae
        80 22 00 10 53 54 55 4e 20 74 65 73 74 20 63 6c 69 65 6e 74
        00 24 00 04 6e 00 01 ff 80 29 00 08 93 2f f9 b1 51 26 3b 36
        00 06 00 09 65 76 74 6a 3a 68 36 76 59 20 20 20
        00 08 00 14 9a ea a7 0c bf d8 cb 56 78 1e f2 b5 b2 d3 f2 49 c1 b5 71 a2
        80 28 00 04 e5 7a 3b cf";
    // RFC 5769 §2.2
    const RESP4: &str = "01 01 00 3c 21 12 a4 42 b7 e7 a7 01 bc 34 d6 86 fa 87 df ae
        80 22 00 0b 74 65 73 74 20 76 65 63 74 6f 72 20
        00 20 00 08 00 01 a1 47 e1 12 a6 43
        00 08 00 14 2b 91 f5 99 fd 9e 90 c3 8c 74 89 f9 2a f9 ba 53 f0 6b e7 d7
        80 28 00 04 c0 7d 4c 96";
    // RFC 5769 §2.3
    const RESP6: &str = "01 01 00 48 21 12 a4 42 b7 e7 a7 01 bc 34 d6 86 fa 87 df ae
        80 22 00 0b 74 65 73 74 20 76 65 63 74 6f 72 20
        00 20 00 14 00 02 a1 47 01 13 a9 fa a5 d3 f1 79 bc 25 f4 b5 be d2 b9 d9
        00 08 00 14 a3 82 95 4e 4b e6 7b f1 17 84 c9 7c 82 92 c2 75 bf e3 ed 41
        80 28 00 04 c8 fb 0b 4c";
    // RFC 5769 §2.4
    const REQ_LT: &str = "00 01 00 60 21 12 a4 42 78 ad 34 33 c6 ad 72 c0 29 da 41 2e
        00 06 00 12 e3 83 9e e3 83 88 e3 83 aa e3 83 83 e3 82 af e3 82 b9 00 00
        00 15 00 1c 66 2f 2f 34 39 39 6b 39 35 34 64 36 4f 4c 33 34 6f 4c 39 46 53 54 76 79 36 34 73 41
        00 14 00 0b 65 78 61 6d 70 6c 65 2e 6f 72 67 00
        00 08 00 14 f6 70 24 65 6d d6 4a 3e 02 b8 e0 71 2e 85 c9 a2 8c a8 96 66";
    const SHORT_TERM_PASSWORD: &[u8] = b"VOkJxbRl1RmTxUk/WvJxBt";

    #[test]
    fn rfc5769_sample_request_verifies() {
        let raw = hex(REQ);
        let m = Message::parse(&raw).expect("parse");
        assert_eq!(m.method(), method::BINDING);
        assert_eq!(m.class(), Class::Request);
        assert!(m.has_fingerprint());
        assert_eq!(m.get(attr::SOFTWARE), Some(&b"STUN test client"[..]));
        assert_eq!(m.get(attr::USERNAME), Some(&b"evtj:h6vY"[..]));
        assert_eq!(m.u32_attr(attr::PRIORITY), Some(Some(0x6e00_01ff)));
        assert_eq!(m.integrity_kind(), Some(IntegrityKind::Sha1));
        assert!(m.verify_integrity(SHORT_TERM_PASSWORD));
        assert!(!m.verify_integrity(b"wrong"));
    }

    fn rebuild_response(software_pad: u8, mapped: SocketAddr, tid: [u8; 12]) -> Vec<u8> {
        let mut out = Vec::new();
        let mut b = MessageBuilder::new(&mut out, message_type(method::BINDING, Class::Success), &tid);
        b.add(attr::SOFTWARE, b"test vector");
        // The RFC pads with a space instead of zero; reproduce it so the MAC and CRC can be compared byte-exact.
        let at = b.len() - 1;
        b.bytes_mut()[at] = software_pad;
        b.add_xor_address(attr::XOR_MAPPED_ADDRESS, mapped);
        b.add_integrity(SHORT_TERM_PASSWORD);
        b.add_fingerprint();
        out
    }

    #[test]
    fn rfc5769_ipv4_response_byte_exact() {
        let raw = hex(RESP4);
        let m = Message::parse(&raw).expect("parse");
        assert_eq!(m.class(), Class::Success);
        assert!(m.verify_integrity(SHORT_TERM_PASSWORD));
        let mapped: SocketAddr = "192.0.2.1:32853".parse().expect("addr");
        assert_eq!(m.xor_address(attr::XOR_MAPPED_ADDRESS), Some(Some(mapped)));
        assert_eq!(rebuild_response(0x20, mapped, m.transaction_id()), raw);
    }

    #[test]
    fn rfc5769_ipv6_response_byte_exact() {
        let raw = hex(RESP6);
        let m = Message::parse(&raw).expect("parse");
        assert!(m.verify_integrity(SHORT_TERM_PASSWORD));
        let mapped: SocketAddr = "[2001:db8:1234:5678:11:2233:4455:6677]:32853".parse().expect("addr");
        assert_eq!(m.xor_address(attr::XOR_MAPPED_ADDRESS), Some(Some(mapped)));
        assert_eq!(rebuild_response(0x20, mapped, m.transaction_id()), raw);
    }

    #[test]
    fn rfc5769_long_term_request_byte_exact() {
        let raw = hex(REQ_LT);
        let m = Message::parse(&raw).expect("parse");
        let username = "\u{30DE}\u{30C8}\u{30EA}\u{30C3}\u{30AF}\u{30B9}";
        assert_eq!(m.get(attr::USERNAME), Some(username.as_bytes()));
        assert_eq!(m.get(attr::REALM), Some(&b"example.org"[..]));
        assert_eq!(m.get(attr::NONCE), Some(&b"f//499k954d6OL34oL9FSTvy64sA"[..]));
        // The password after SASLprep.
        let key = crate::auth::long_term_key(username, "example.org", "TheMatrIX");
        assert!(m.verify_integrity(&key));
        let mut out = Vec::new();
        let mut b = MessageBuilder::new(&mut out, message_type(method::BINDING, Class::Request), &m.transaction_id());
        b.add(attr::USERNAME, username.as_bytes())
            .add(attr::NONCE, b"f//499k954d6OL34oL9FSTvy64sA")
            .add(attr::REALM, b"example.org")
            .add_integrity(&key);
        assert_eq!(out, raw);
    }

    #[test]
    fn fingerprint_and_integrity_tampering_detected() {
        let mut raw = hex(REQ);
        raw[30] ^= 1; // inside SOFTWARE
        assert_eq!(Message::parse(&raw).err(), Some(ParseError::FingerprintMismatch));
        let raw = hex(REQ_LT);
        let mut tampered = raw.clone();
        tampered[40] ^= 1; // inside NONCE (no FINGERPRINT in this vector)
        let m = Message::parse(&tampered).expect("parse");
        let key =
            crate::auth::long_term_key("\u{30DE}\u{30C8}\u{30EA}\u{30C3}\u{30AF}\u{30B9}", "example.org", "TheMatrIX");
        assert!(!m.verify_integrity(&key));
    }

    #[test]
    fn message_type_round_trip() {
        for m in [
            method::BINDING,
            method::ALLOCATE,
            method::REFRESH,
            method::SEND,
            method::DATA,
            method::CREATE_PERMISSION,
            method::CHANNEL_BIND,
            0xFFF,
        ] {
            for c in [Class::Request, Class::Indication, Class::Success, Class::Error] {
                assert_eq!(split_message_type(message_type(m, c)), (m, c));
            }
        }
        assert_eq!(message_type(method::BINDING, Class::Success), 0x0101);
        assert_eq!(message_type(method::ALLOCATE, Class::Error), 0x0113);
        assert_eq!(message_type(method::SEND, Class::Indication), 0x0016);
        assert_eq!(message_type(method::DATA, Class::Indication), 0x0017);
    }

    #[test]
    fn builder_round_trip_with_sha256_integrity() {
        let tid = [7u8; 12];
        let mut out = Vec::new();
        let peer: SocketAddr = "[2001:db8::5]:3478".parse().expect("addr");
        let mut b = MessageBuilder::new(&mut out, message_type(method::CREATE_PERMISSION, Class::Request), &tid);
        b.add(attr::USERNAME, b"1800000000:user")
            .add_xor_address(attr::XOR_PEER_ADDRESS, peer)
            .add_u32(attr::LIFETIME, 600)
            .add_error_code(438)
            .add_unknown_attributes(&[0x0022, 0x7777, 0x0018])
            .add_integrity(b"k1")
            .add_integrity_sha256(b"k1")
            .add_fingerprint();
        let m = Message::parse(&out).expect("parse");
        assert_eq!(m.integrity_kind(), Some(IntegrityKind::Sha256));
        assert!(m.verify_integrity(b"k1"));
        assert!(!m.verify_integrity(b"k2"));
        assert_eq!(m.xor_address(attr::XOR_PEER_ADDRESS), Some(Some(peer)));
        assert_eq!(m.u32_attr(attr::LIFETIME), Some(Some(600)));
        assert_eq!(m.get(attr::ERROR_CODE).and_then(decode_error_code), Some((438, "Stale Nonce")));
        assert_eq!(m.get(attr::UNKNOWN_ATTRIBUTES), Some(&[0x00, 0x22, 0x77, 0x77, 0x00, 0x18][..]));
        // Attributes after the integrity attributes are not exposed.
        assert!(m.get(attr::FINGERPRINT).is_none());
    }

    #[test]
    fn truncated_sha256_integrity_accepted() {
        let tid = [9u8; 12];
        let mut out = Vec::new();
        let mut b = MessageBuilder::new(&mut out, message_type(method::REFRESH, Class::Request), &tid);
        b.add(attr::USERNAME, b"u");
        // Hand-build a 16-byte truncated MESSAGE-INTEGRITY-SHA256.
        let at = out.len();
        let len = (at + 20 - HEADER_LEN) as u16;
        out[2..4].copy_from_slice(&len.to_be_bytes());
        let mut mac = Hmac::<Sha256>::new_from_slice(b"key").expect("hmac");
        mac.update(&out);
        let full = mac.finalize().into_bytes();
        out.extend_from_slice(&attr::MESSAGE_INTEGRITY_SHA256.to_be_bytes());
        out.extend_from_slice(&16u16.to_be_bytes());
        out.extend_from_slice(&full[..16]);
        let m = Message::parse(&out).expect("parse");
        assert!(m.verify_integrity(b"key"));
        assert!(!m.verify_integrity(b"other"));
    }

    #[test]
    fn channel_data_round_trip_and_padding() {
        let mut out = Vec::new();
        write_channel_data(&mut out, 0x4001, b"hello", true);
        assert_eq!(out.len(), 12);
        assert_eq!(stream_frame_len(&out), Ok(Some(12)));
        assert_eq!(parse_channel_data(&out), Some((0x4001, &b"hello"[..])));
        write_channel_data(&mut out, 0x4FFF, b"hello", false);
        assert_eq!(out.len(), 9);
        assert_eq!(parse_channel_data(&out), Some((0x4FFF, &b"hello"[..])));
        write_channel_data(&mut out, 0x5000, b"x", false);
        assert_eq!(parse_channel_data(&out), None);
        assert_eq!(stream_frame_len(&out), Err(()));
        assert_eq!(parse_channel_data(&[0x40, 0x00, 0x00, 0x05, 1, 2]), None);
        assert_eq!(stream_frame_len(&[0x40, 0x00]), Ok(None));
        assert_eq!(stream_frame_len(&[0x00, 0x01, 0x00, 0x08]), Ok(Some(28)));
        assert_eq!(stream_frame_len(&[0x00, 0x01, 0x00, 0x07]), Err(()));
        assert_eq!(stream_frame_len(&[0xC0, 0x01, 0x00, 0x08]), Err(()));
    }

    #[test]
    fn malformed_messages_rejected() {
        assert_eq!(Message::parse(&[0; 4]).err(), Some(ParseError::TooShort));
        let mut raw = hex(REQ);
        raw[0] |= 0x40;
        assert_eq!(Message::parse(&raw).err(), Some(ParseError::NotStun));
        let mut raw = hex(REQ);
        raw[4] = 0;
        assert_eq!(Message::parse(&raw).err(), Some(ParseError::BadCookie));
        let raw = hex(REQ);
        assert_eq!(Message::parse(&raw[..raw.len() - 4]).err(), Some(ParseError::BadLength));
        let mut raw = hex(REQ);
        raw[23] = 0x40; // SOFTWARE length overruns the message
        assert_eq!(Message::parse(&raw).err(), Some(ParseError::BadAttribute));
        // An attribute after FINGERPRINT.
        let mut raw = hex(REQ);
        raw.extend_from_slice(&[0x80, 0x22, 0x00, 0x00]);
        let len = (raw.len() - HEADER_LEN) as u16;
        raw[2..4].copy_from_slice(&len.to_be_bytes());
        assert_eq!(Message::parse(&raw).err(), Some(ParseError::FingerprintNotLast));
    }

    /// xorshift64*: deterministic pseudo-random input for the fuzz-style tests.
    fn rng(state: &mut u64) -> u64 {
        *state ^= *state >> 12;
        *state ^= *state << 25;
        *state ^= *state >> 27;
        state.wrapping_mul(0x2545_F491_4F6C_DD1D)
    }

    #[test]
    fn random_and_mutated_input_never_panics() {
        let mut s = 0x9E37_79B9_7F4A_7C15u64;
        let seeds = [hex(REQ), hex(RESP4), hex(RESP6), hex(REQ_LT)];
        let mut buf = Vec::new();
        for i in 0..200_000 {
            buf.clear();
            if i % 2 == 0 {
                let n = (rng(&mut s) % 128) as usize;
                for _ in 0..n {
                    buf.push(rng(&mut s) as u8);
                }
                // Make a good share of the random inputs look like STUN so the attribute walker is exercised.
                if n >= 20 && i % 4 == 0 {
                    buf[0] &= 0x3F;
                    buf[2..4].copy_from_slice(&((n - 20) as u16).to_be_bytes());
                    buf[4..8].copy_from_slice(&MAGIC_COOKIE.to_be_bytes());
                }
            } else {
                buf.extend_from_slice(&seeds[(i / 2) % seeds.len()]);
                for _ in 0..1 + rng(&mut s) % 4 {
                    let at = (rng(&mut s) as usize) % buf.len();
                    buf[at] ^= 1 << (rng(&mut s) % 8);
                }
                if rng(&mut s).is_multiple_of(8) {
                    let cut = (rng(&mut s) as usize) % buf.len();
                    buf.truncate(cut);
                }
            }
            if let Ok(m) = Message::parse(&buf) {
                for (t, v) in m.attributes() {
                    let _ = (t, v.len());
                }
                let _ = m.xor_address(attr::XOR_PEER_ADDRESS);
                let _ = m.xor_address(attr::XOR_MAPPED_ADDRESS);
                let _ = m.u32_attr(attr::LIFETIME);
                let _ = m.get(attr::ERROR_CODE).map(decode_error_code);
                let _ = m.verify_integrity(b"k");
            }
            let _ = parse_channel_data(&buf);
            let _ = stream_frame_len(&buf);
        }
    }
}
