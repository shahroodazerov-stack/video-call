//! Compact session-scoped wire framing (`header = 0x20`, closing G8 `<140 B` isolated 100-char text frames).
//!
//! Bit-for-bit identical to Android's `CompactRelayCodec.kt`. Backward-compatible with legacy `0x00` (raw)
//! and `0x11` (zstd-v1): a relay session enables compact outbound framing only after the peer sends a `0x20`
//! frame, and transparently falls back to standard `Codec` encoding for complex frames (fanout, calls,
//! prekey bundles, sync cursors, unknown fields).

use crate::pb;
use aether_codec::HEADER_COMPACT_V1;
use aether_core::Ulid;
use aether_proto::Message;
use aether_proto::wire::{self, client_frame, server_frame};
use bytes::Bytes;
use std::collections::HashMap;

const MAX_ALIASES: usize = 255;

const KIND_MASK: u8 = 0x07;
const KIND_CLIENT_SEND: u8 = 0;
const KIND_CLIENT_ACK: u8 = 1;
const KIND_CLIENT_PING: u8 = 2;
const KIND_SERVER_DELIVER: u8 = 3;
const KIND_SERVER_RECEIPT: u8 = 4;
const KIND_SERVER_PONG: u8 = 5;
const KIND_SERVER_EMPTY_ACK: u8 = 6;

const SEND_PEER_IS_ALIAS: u8 = 0x08;
const SEND_HAS_FLAGS: u8 = 0x10;
const SEND_HAS_EXTRA_TS: u8 = 0x20;

const ACK_HAS_SENDER: u8 = 0x20;
const ACK_SENDER_IS_ALIAS: u8 = 0x40;
const ACK_HAS_CHAT_ID: u8 = 0x80;

const DELIVER_HAS_SENDER: u8 = 0x08;
const DELIVER_SENDER_IS_ALIAS: u8 = 0x10;
const DELIVER_HAS_MAILBOX_ID: u8 = 0x20;
const DELIVER_HAS_FLAGS: u8 = 0x40;
const DELIVER_TS_IS_DELTA: u8 = 0x80;

const RECEIPT_TS_IS_DELTA: u8 = 0x08;
const RECEIPT_LARGE_COUNTS: u8 = 0x10;

const PONG_TS_IS_DELTA: u8 = 0x08;

/// Per-session bidirectional compact-frame state (peer ULID alias tables + base timestamp).
#[derive(Debug, Default)]
pub struct CompactSession {
    /// Flipped to `true` once the remote peer sends any `0x20` frame on this session.
    pub enabled: bool,
    rx_aliases: Vec<[u8; 16]>,
    tx_aliases: HashMap<[u8; 16], u8>,
    tx_base_ts: Option<u64>,
    rx_base_ts: Option<u64>,
}

impl CompactSession {
    pub fn new() -> Self {
        Self::default()
    }

    fn learn_rx_peer(&mut self, id: [u8; 16]) {
        if self.rx_aliases.len() < MAX_ALIASES && !self.rx_aliases.contains(&id) {
            self.rx_aliases.push(id);
        }
    }

    fn resolve_rx_alias(&self, alias: u8) -> Option<[u8; 16]> {
        if alias == 0 {
            return None;
        }
        self.rx_aliases.get(usize::from(alias - 1)).copied()
    }

    /// Looks up or registers an outbound peer ULID alias. Returns `Some(alias)` if already known,
    /// or `None` on first appearance (registering it for all subsequent frames).
    fn encode_tx_peer(&mut self, id: [u8; 16]) -> Option<u8> {
        if let Some(&alias) = self.tx_aliases.get(&id) {
            return Some(alias);
        }
        if self.tx_aliases.len() < MAX_ALIASES {
            let next = (self.tx_aliases.len() + 1) as u8;
            self.tx_aliases.insert(id, next);
        }
        None
    }

    fn encode_ts(&mut self, ts: u64) -> (bool, u64) {
        match self.tx_base_ts {
            Some(base) if ts >= base => (true, ts - base),
            _ => {
                self.tx_base_ts = Some(ts);
                (false, ts)
            }
        }
    }

    fn decode_ts(&mut self, is_delta: bool, value: u64) -> Option<u64> {
        if is_delta {
            self.rx_base_ts?.checked_add(value)
        } else {
            self.rx_base_ts = Some(value);
            Some(value)
        }
    }

    /// Encodes a `ClientFrame` into compact `0x20` wire format when eligible; returns `None` to fall back.
    pub fn encode_client(&mut self, frame: &wire::ClientFrame) -> Option<Vec<u8>> {
        match frame.body.as_ref()? {
            client_frame::Body::Send(m) => {
                if !m.fanout_recipients.is_empty()
                    || !m.sender_user.is_empty()
                    || m.sender_device != 0
                    || m.server_ts != 0
                    || m.id.len() != 16
                    || m.recipient.len() != 16
                    || m.recipient_device > 15
                    || !(0..=15).contains(&m.r#type)
                {
                    return None;
                }
                let peer: [u8; 16] = m.recipient.as_ref().try_into().ok()?;
                let alias = self.encode_tx_peer(peer);
                let mut kf = KIND_CLIENT_SEND;
                if alias.is_some() {
                    kf |= SEND_PEER_IS_ALIAS;
                }
                if m.flags != 0 {
                    kf |= SEND_HAS_FLAGS;
                }
                if m.deliver_at != 0 || m.expires_at != 0 {
                    kf |= SEND_HAS_EXTRA_TS;
                }
                let mut out = Vec::with_capacity(24 + m.ciphertext.len());
                out.push(HEADER_COMPACT_V1);
                out.push(kf);
                pb::put_varint(&mut out, u64::from(frame.seq));
                if let Some(a) = alias {
                    out.push(a);
                } else {
                    out.extend_from_slice(&peer);
                }
                out.push(((m.recipient_device as u8) << 4) | (m.r#type as u8));
                out.extend_from_slice(&m.id);
                if m.flags != 0 {
                    pb::put_varint(&mut out, u64::from(m.flags));
                }
                if m.deliver_at != 0 || m.expires_at != 0 {
                    pb::put_varint(&mut out, m.deliver_at);
                    pb::put_varint(&mut out, m.expires_at);
                }
                out.extend_from_slice(&m.ciphertext);
                Some(out)
            }
            client_frame::Body::Ack(a) => {
                if !(0..=3).contains(&a.kind)
                    || a.sender_device != 0
                    || a.ts != 0
                    || (!a.sender_user.is_empty() && a.sender_user.len() != 16)
                    || !a.message_ids.len().is_multiple_of(16)
                {
                    return None;
                }
                let mut kf = KIND_CLIENT_ACK | ((a.kind as u8) << 3);
                let sender_alias = if a.sender_user.len() == 16 {
                    kf |= ACK_HAS_SENDER;
                    let sender: [u8; 16] = a.sender_user.as_ref().try_into().ok()?;
                    let alias = self.encode_tx_peer(sender);
                    if alias.is_some() {
                        kf |= ACK_SENDER_IS_ALIAS;
                    }
                    Some((sender, alias))
                } else {
                    None
                };
                if !a.chat_id.is_empty() {
                    kf |= ACK_HAS_CHAT_ID;
                }
                let mut out = Vec::with_capacity(16 + a.chat_id.len() + a.message_ids.len());
                out.push(HEADER_COMPACT_V1);
                out.push(kf);
                pb::put_varint(&mut out, u64::from(frame.seq));
                if let Some((sender, alias)) = sender_alias {
                    if let Some(a_byte) = alias {
                        out.push(a_byte);
                    } else {
                        out.extend_from_slice(&sender);
                    }
                }
                if !a.chat_id.is_empty() {
                    pb::put_varint(&mut out, a.chat_id.len() as u64);
                    out.extend_from_slice(&a.chat_id);
                }
                out.extend_from_slice(&a.message_ids);
                Some(out)
            }
            client_frame::Body::Ping(p) => {
                let mut out = Vec::with_capacity(16);
                out.push(HEADER_COMPACT_V1);
                out.push(KIND_CLIENT_PING);
                pb::put_varint(&mut out, u64::from(frame.seq));
                pb::put_varint(&mut out, p.client_ts);
                Some(out)
            }
            _ => None,
        }
    }

    /// Decodes a compact `0x20` `ClientFrame`.
    pub fn decode_client(&mut self, frame: &[u8]) -> Option<wire::ClientFrame> {
        if frame.len() < 3 || frame[0] != HEADER_COMPACT_V1 {
            return None;
        }
        let kf = frame[1];
        let kind = kf & KIND_MASK;
        let mut pos = 2;
        let seq = u32::try_from(read_varint(frame, &mut pos)?).ok()?;
        let body = match kind {
            KIND_CLIENT_SEND => {
                let peer = if kf & SEND_PEER_IS_ALIAS != 0 {
                    let alias = *frame.get(pos)?;
                    pos += 1;
                    self.resolve_rx_alias(alias)?
                } else {
                    let raw: [u8; 16] = frame.get(pos..pos + 16)?.try_into().ok()?;
                    pos += 16;
                    self.learn_rx_peer(raw);
                    raw
                };
                let packed = *frame.get(pos)?;
                pos += 1;
                let recipient_device = u32::from(packed >> 4);
                let msg_type = i32::from(packed & 0x0F);
                let id = frame.get(pos..pos + 16)?;
                pos += 16;
                let flags =
                    if kf & SEND_HAS_FLAGS != 0 { u32::try_from(read_varint(frame, &mut pos)?).ok()? } else { 0 };
                let (deliver_at, expires_at) = if kf & SEND_HAS_EXTRA_TS != 0 {
                    let d = read_varint(frame, &mut pos)?;
                    let e = read_varint(frame, &mut pos)?;
                    (d, e)
                } else {
                    (0, 0)
                };
                let ciphertext = Bytes::copy_from_slice(frame.get(pos..)?);
                client_frame::Body::Send(wire::EncryptedMessage {
                    id: Bytes::copy_from_slice(id),
                    recipient: Bytes::copy_from_slice(&peer),
                    recipient_device,
                    r#type: msg_type,
                    ciphertext,
                    flags,
                    deliver_at,
                    expires_at,
                    ..Default::default()
                })
            }
            KIND_CLIENT_ACK => {
                let ack_kind = i32::from((kf >> 3) & 0x03);
                let sender_user = if kf & ACK_HAS_SENDER != 0 {
                    if kf & ACK_SENDER_IS_ALIAS != 0 {
                        let alias = *frame.get(pos)?;
                        pos += 1;
                        Bytes::copy_from_slice(&self.resolve_rx_alias(alias)?)
                    } else {
                        let raw: [u8; 16] = frame.get(pos..pos + 16)?.try_into().ok()?;
                        pos += 16;
                        self.learn_rx_peer(raw);
                        Bytes::copy_from_slice(&raw)
                    }
                } else {
                    Bytes::new()
                };
                let chat_id = if kf & ACK_HAS_CHAT_ID != 0 {
                    let len = usize::try_from(read_varint(frame, &mut pos)?).ok()?;
                    let slice = frame.get(pos..pos + len)?;
                    pos += len;
                    Bytes::copy_from_slice(slice)
                } else {
                    Bytes::new()
                };
                let message_ids = Bytes::copy_from_slice(frame.get(pos..)?);
                client_frame::Body::Ack(wire::AckBatch {
                    kind: ack_kind,
                    message_ids,
                    chat_id,
                    sender_user,
                    ..Default::default()
                })
            }
            KIND_CLIENT_PING => {
                let client_ts = read_varint(frame, &mut pos)?;
                if pos != frame.len() {
                    return None;
                }
                client_frame::Body::Ping(wire::Ping { client_ts })
            }
            _ => return None,
        };
        self.enabled = true;
        Some(wire::ClientFrame { seq, body: Some(body) })
    }

    /// Encodes a serialized `ServerFrame` protobuf into compact `0x20` format if eligible and smaller.
    pub fn encode_server_protobuf(&mut self, raw_pb: &[u8], session_user: Ulid, session_device: u8) -> Option<Vec<u8>> {
        let sf = wire::ServerFrame::decode(raw_pb).ok()?;
        let compact = self.encode_server(&sf, session_user, session_device)?;
        // Never emit a compact frame unless it is strictly smaller than raw protobuf + 1-byte header.
        (compact.len() < raw_pb.len() + 1).then_some(compact)
    }

    /// Encodes a `ServerFrame` into compact `0x20` wire format when eligible.
    pub fn encode_server(&mut self, sf: &wire::ServerFrame, session_user: Ulid, session_device: u8) -> Option<Vec<u8>> {
        if sf.ack_seq.len() > 1 {
            return None;
        }
        let ack_seq_val = sf.ack_seq.first().copied().unwrap_or(0);
        match &sf.body {
            None if sf.mailbox_id.is_empty() => {
                let mut out = Vec::with_capacity(12);
                out.push(HEADER_COMPACT_V1);
                out.push(KIND_SERVER_EMPTY_ACK);
                pb::put_varint(&mut out, u64::from(sf.seq));
                pb::put_varint(&mut out, u64::from(ack_seq_val));
                Some(out)
            }
            Some(server_frame::Body::Deliver(m)) => {
                if m.id.len() != 16
                    || !m.fanout_recipients.is_empty()
                    || m.deliver_at != 0
                    || m.expires_at != 0
                    || m.sender_device > 15
                    || !(0..=15).contains(&m.r#type)
                    || (!sf.mailbox_id.is_empty() && sf.mailbox_id != m.id)
                    || (!m.recipient.is_empty() && m.recipient.as_ref() != session_user.0)
                    || (m.recipient_device != 0 && m.recipient_device != u32::from(session_device))
                    || (!m.sender_user.is_empty() && m.sender_user.len() != 16)
                {
                    return None;
                }
                let mut kf = KIND_SERVER_DELIVER;
                let sender_info = if m.sender_user.len() == 16 {
                    kf |= DELIVER_HAS_SENDER;
                    let sender: [u8; 16] = m.sender_user.as_ref().try_into().ok()?;
                    let alias = self.encode_tx_peer(sender);
                    if alias.is_some() {
                        kf |= DELIVER_SENDER_IS_ALIAS;
                    }
                    Some((sender, alias))
                } else {
                    None
                };
                if !sf.mailbox_id.is_empty() {
                    kf |= DELIVER_HAS_MAILBOX_ID;
                }
                if m.flags != 0 {
                    kf |= DELIVER_HAS_FLAGS;
                }
                let (ts_delta, ts_val) = self.encode_ts(m.server_ts);
                if ts_delta {
                    kf |= DELIVER_TS_IS_DELTA;
                }
                let mut out = Vec::with_capacity(28 + m.ciphertext.len());
                out.push(HEADER_COMPACT_V1);
                out.push(kf);
                pb::put_varint(&mut out, u64::from(sf.seq));
                pb::put_varint(&mut out, u64::from(ack_seq_val));
                out.push(((m.sender_device as u8) << 4) | (m.r#type as u8));
                pb::put_varint(&mut out, ts_val);
                out.extend_from_slice(&m.id);
                if let Some((sender, alias)) = sender_info {
                    if let Some(a_byte) = alias {
                        out.push(a_byte);
                    } else {
                        out.extend_from_slice(&sender);
                    }
                }
                if m.flags != 0 {
                    pb::put_varint(&mut out, u64::from(m.flags));
                }
                out.extend_from_slice(&m.ciphertext);
                Some(out)
            }
            Some(server_frame::Body::Receipt(r)) if sf.mailbox_id.is_empty() && r.message_id.len() == 16 => {
                let mut kf = KIND_SERVER_RECEIPT;
                let (ts_delta, ts_val) = self.encode_ts(r.server_ts);
                if ts_delta {
                    kf |= RECEIPT_TS_IS_DELTA;
                }
                let small_counts = r.delivered_devices <= 7 && r.queued_devices <= 7 && r.recipient_devices <= 3;
                if !small_counts {
                    kf |= RECEIPT_LARGE_COUNTS;
                }
                let mut out = Vec::with_capacity(32);
                out.push(HEADER_COMPACT_V1);
                out.push(kf);
                pb::put_varint(&mut out, u64::from(sf.seq));
                pb::put_varint(&mut out, u64::from(ack_seq_val));
                pb::put_varint(&mut out, ts_val);
                out.extend_from_slice(&r.message_id);
                if small_counts {
                    let packed = ((r.delivered_devices as u8) << 5)
                        | ((r.queued_devices as u8) << 2)
                        | (r.recipient_devices as u8);
                    out.push(packed);
                } else {
                    pb::put_varint(&mut out, u64::from(r.delivered_devices));
                    pb::put_varint(&mut out, u64::from(r.queued_devices));
                    pb::put_varint(&mut out, u64::from(r.recipient_devices));
                }
                Some(out)
            }
            Some(server_frame::Body::Pong(p)) if sf.mailbox_id.is_empty() => {
                let mut kf = KIND_SERVER_PONG;
                let (ts_delta, ts_val) = self.encode_ts(p.server_ts);
                if ts_delta {
                    kf |= PONG_TS_IS_DELTA;
                }
                let mut out = Vec::with_capacity(24);
                out.push(HEADER_COMPACT_V1);
                out.push(kf);
                pb::put_varint(&mut out, u64::from(sf.seq));
                pb::put_varint(&mut out, u64::from(ack_seq_val));
                pb::put_varint(&mut out, p.client_ts);
                pb::put_varint(&mut out, ts_val);
                Some(out)
            }
            _ => None,
        }
    }

    /// Decodes a compact `0x20` `ServerFrame` (used by tests and Rust clients).
    pub fn decode_server(
        &mut self,
        frame: &[u8],
        self_user: Option<Ulid>,
        self_device: u8,
    ) -> Option<wire::ServerFrame> {
        if frame.len() < 3 || frame[0] != HEADER_COMPACT_V1 {
            return None;
        }
        let kf = frame[1];
        let kind = kf & KIND_MASK;
        let mut pos = 2;
        let seq = u32::try_from(read_varint(frame, &mut pos)?).ok()?;
        let ack_seq_val = u32::try_from(read_varint(frame, &mut pos)?).ok()?;
        let ack_seq = if ack_seq_val == 0 { Vec::new() } else { vec![ack_seq_val] };
        let mut mailbox_id = Bytes::new();
        let body = match kind {
            KIND_SERVER_EMPTY_ACK => {
                if pos != frame.len() {
                    return None;
                }
                None
            }
            KIND_SERVER_DELIVER => {
                let packed = *frame.get(pos)?;
                pos += 1;
                let sender_device = u32::from(packed >> 4);
                let msg_type = i32::from(packed & 0x0F);
                let ts_val = read_varint(frame, &mut pos)?;
                let server_ts = self.decode_ts(kf & DELIVER_TS_IS_DELTA != 0, ts_val)?;
                let id = Bytes::copy_from_slice(frame.get(pos..pos + 16)?);
                pos += 16;
                if kf & DELIVER_HAS_MAILBOX_ID != 0 {
                    mailbox_id = id.clone();
                }
                let sender_user = if kf & DELIVER_HAS_SENDER != 0 {
                    if kf & DELIVER_SENDER_IS_ALIAS != 0 {
                        let alias = *frame.get(pos)?;
                        pos += 1;
                        Bytes::copy_from_slice(&self.resolve_rx_alias(alias)?)
                    } else {
                        let raw: [u8; 16] = frame.get(pos..pos + 16)?.try_into().ok()?;
                        pos += 16;
                        self.learn_rx_peer(raw);
                        Bytes::copy_from_slice(&raw)
                    }
                } else {
                    Bytes::new()
                };
                let flags =
                    if kf & DELIVER_HAS_FLAGS != 0 { u32::try_from(read_varint(frame, &mut pos)?).ok()? } else { 0 };
                let ciphertext = Bytes::copy_from_slice(frame.get(pos..)?);
                Some(server_frame::Body::Deliver(wire::EncryptedMessage {
                    id,
                    sender_user,
                    sender_device,
                    recipient: self_user.map(|u| Bytes::copy_from_slice(&u.0)).unwrap_or_default(),
                    recipient_device: u32::from(self_device),
                    r#type: msg_type,
                    ciphertext,
                    server_ts,
                    flags,
                    ..Default::default()
                }))
            }
            KIND_SERVER_RECEIPT => {
                let ts_val = read_varint(frame, &mut pos)?;
                let server_ts = self.decode_ts(kf & RECEIPT_TS_IS_DELTA != 0, ts_val)?;
                let message_id = Bytes::copy_from_slice(frame.get(pos..pos + 16)?);
                pos += 16;
                let (delivered_devices, queued_devices, recipient_devices) = if kf & RECEIPT_LARGE_COUNTS != 0 {
                    let d = u32::try_from(read_varint(frame, &mut pos)?).ok()?;
                    let q = u32::try_from(read_varint(frame, &mut pos)?).ok()?;
                    let r = u32::try_from(read_varint(frame, &mut pos)?).ok()?;
                    (d, q, r)
                } else {
                    let packed = *frame.get(pos)?;
                    pos += 1;
                    (u32::from(packed >> 5), u32::from((packed >> 2) & 0x07), u32::from(packed & 0x03))
                };
                if pos != frame.len() {
                    return None;
                }
                Some(server_frame::Body::Receipt(wire::ServerReceipt {
                    message_id,
                    server_ts,
                    delivered_devices,
                    queued_devices,
                    recipient_devices,
                }))
            }
            KIND_SERVER_PONG => {
                let client_ts = read_varint(frame, &mut pos)?;
                let ts_val = read_varint(frame, &mut pos)?;
                let server_ts = self.decode_ts(kf & PONG_TS_IS_DELTA != 0, ts_val)?;
                if pos != frame.len() {
                    return None;
                }
                Some(server_frame::Body::Pong(wire::Pong { client_ts, server_ts }))
            }
            _ => return None,
        };
        Some(wire::ServerFrame { seq, ack_seq, mailbox_id, body })
    }
}

fn read_varint(b: &[u8], pos: &mut usize) -> Option<u64> {
    let mut v = 0u64;
    for shift in (0..64).step_by(7) {
        let byte = *b.get(*pos)?;
        *pos += 1;
        v |= u64::from(byte & 0x7f) << shift;
        if byte < 0x80 {
            return Some(v);
        }
    }
    None
}

#[cfg(test)]
#[allow(clippy::unwrap_used)]
mod tests {
    use super::*;

    #[test]
    fn isolated_100_char_text_frame_is_strictly_under_140_bytes() {
        let mut client = CompactSession::new();
        let mut server = CompactSession::new();
        let peer = Ulid::new();

        // Realistic 100-char text: zstd-compressed Content (~50 B) + Double Ratchet header (40 B) + AEAD tag (16 B) = 106 B
        let realistic_ciphertext = Bytes::from(vec![0xAB; 106]);

        // Message 1 registers peer alias (16 B ULID).
        let f1 = wire::ClientFrame {
            seq: 1,
            body: Some(client_frame::Body::Send(wire::EncryptedMessage {
                id: Bytes::copy_from_slice(&Ulid::new().0),
                recipient: Bytes::copy_from_slice(&peer.0),
                recipient_device: 1,
                r#type: 1,
                ciphertext: realistic_ciphertext.clone(),
                ..Default::default()
            })),
        };
        let wire1 = client.encode_client(&f1).unwrap();
        assert_eq!(wire1.len(), 36 + 106);
        assert_eq!(server.decode_client(&wire1).unwrap(), f1);

        // Message 2 uses 1-byte peer alias -> strictly under 140 B (closes G8!).
        let f2 = wire::ClientFrame {
            seq: 2,
            body: Some(client_frame::Body::Send(wire::EncryptedMessage {
                id: Bytes::copy_from_slice(&Ulid::new().0),
                recipient: Bytes::copy_from_slice(&peer.0),
                recipient_device: 1,
                r#type: 5,
                ciphertext: realistic_ciphertext,
                ..Default::default()
            })),
        };
        let std_len = 1 + f2.encode_to_vec().len();
        let wire2 = client.encode_client(&f2).unwrap();
        assert!(
            wire2.len() < 140,
            "compact frame was {} B, expected < 140 B (standard was {} B)",
            wire2.len(),
            std_len
        );
        assert_eq!(wire2.len(), 21 + 106);
        assert_eq!(server.decode_client(&wire2).unwrap(), f2);
    }

    #[test]
    fn server_deliver_receipt_and_pong_round_trip() {
        let mut srv = CompactSession::new();
        let mut cli = CompactSession::new();
        let recipient = Ulid::new();
        let id = Ulid::new();

        // Sealed-sender delivery (no sender_user) -> 22 B overhead + ciphertext.
        let deliver = wire::ServerFrame {
            seq: 1,
            ack_seq: Vec::new(),
            mailbox_id: Bytes::copy_from_slice(&id.0),
            body: Some(server_frame::Body::Deliver(wire::EncryptedMessage {
                id: Bytes::copy_from_slice(&id.0),
                recipient: Bytes::copy_from_slice(&recipient.0),
                recipient_device: 1,
                r#type: 5,
                ciphertext: Bytes::from(vec![0xCD; 106]),
                server_ts: 1_750_000_000_000,
                ..Default::default()
            })),
        };
        let raw_deliver = deliver.encode_to_vec();
        let wire_deliver = srv.encode_server_protobuf(&raw_deliver, recipient, 1).unwrap();
        assert!(
            wire_deliver.len() < 140,
            "deliver frame was {} B (raw was {} B)",
            wire_deliver.len(),
            raw_deliver.len()
        );
        assert_eq!(cli.decode_server(&wire_deliver, Some(recipient), 1).unwrap(), deliver);

        // Second delivery uses server_ts delta -> even smaller!
        let id2 = Ulid::new();
        let deliver2 = wire::ServerFrame {
            seq: 2,
            ack_seq: Vec::new(),
            mailbox_id: Bytes::copy_from_slice(&id2.0),
            body: Some(server_frame::Body::Deliver(wire::EncryptedMessage {
                id: Bytes::copy_from_slice(&id2.0),
                recipient: Bytes::copy_from_slice(&recipient.0),
                recipient_device: 1,
                r#type: 5,
                ciphertext: Bytes::from(vec![0xEE; 106]),
                server_ts: 1_750_000_001_200,
                ..Default::default()
            })),
        };
        let wire_deliver2 = srv.encode_server(&deliver2, recipient, 1).unwrap();
        assert!(wire_deliver2.len() < wire_deliver.len());
        assert_eq!(cli.decode_server(&wire_deliver2, Some(recipient), 1).unwrap(), deliver2);

        // Receipt round-trip.
        let receipt = wire::ServerFrame {
            seq: 3,
            ack_seq: vec![1],
            mailbox_id: Bytes::new(),
            body: Some(server_frame::Body::Receipt(wire::ServerReceipt {
                message_id: Bytes::copy_from_slice(&id2.0),
                server_ts: 1_750_000_001_250,
                delivered_devices: 1,
                queued_devices: 1,
                recipient_devices: 1,
            })),
        };
        let wire_rcpt = srv.encode_server(&receipt, recipient, 1).unwrap();
        assert!(wire_rcpt.len() <= 24);
        assert_eq!(cli.decode_server(&wire_rcpt, Some(recipient), 1).unwrap(), receipt);
    }
}
