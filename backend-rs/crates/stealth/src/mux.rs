//! Blackout-resumable multiplexed framing over a stealth record stream.
//!
//! One stealth TCP/443 connection multiplexes:
//! * Authenticated duplex relay frames (`RelayOpen`, `RelayOpenResp`, `RelayData`)
//! * Unauthenticated sealed-sender submissions (`UnauthSealedReq`, `UnauthSealedResp` — zero bearer token)
//! * Compact HTTP/REST/media proxying (`HttpReq`, `HttpResp`)
//! * TCP-tunneled TURN/media relay frames (`TurnData`)
//! * Mid-stream blackout resumption (`ResumeReq`, `ResumeResp`, `Ack`) with a 64 KiB replay ring buffer.

use bytes::{Buf, BufMut, Bytes, BytesMut};
use std::collections::VecDeque;
use std::io;

pub const MAX_RESUME_BYTES: usize = 65_536;
pub const MAX_MUX_PAYLOAD: usize = 15_500;
const HEADER_LEN: usize = 9; // kind(1) + seq(4) + ack(4)

#[derive(Debug, Clone, Copy, PartialEq, Eq)]
#[repr(u8)]
pub enum MuxKind {
    RelayOpen = 0x01,
    RelayOpenResp = 0x02,
    RelayData = 0x03,
    UnauthSealedReq = 0x04,
    UnauthSealedResp = 0x05,
    HttpReq = 0x06,
    HttpResp = 0x07,
    TurnData = 0x08,
    ResumeReq = 0x09,
    ResumeResp = 0x0a,
    Ack = 0x0b,
    Ping = 0x0c,
    Pong = 0x0d,
    /// Ephemeral, drop-stale real-time voice/face-mesh/surroundings call media (`call.rs`).
    CallMedia = 0x0e,
}

impl MuxKind {
    pub fn from_byte(b: u8) -> Option<Self> {
        match b {
            0x01 => Some(Self::RelayOpen),
            0x02 => Some(Self::RelayOpenResp),
            0x03 => Some(Self::RelayData),
            0x04 => Some(Self::UnauthSealedReq),
            0x05 => Some(Self::UnauthSealedResp),
            0x06 => Some(Self::HttpReq),
            0x07 => Some(Self::HttpResp),
            0x08 => Some(Self::TurnData),
            0x09 => Some(Self::ResumeReq),
            0x0a => Some(Self::ResumeResp),
            0x0b => Some(Self::Ack),
            0x0c => Some(Self::Ping),
            0x0d => Some(Self::Pong),
            0x0e => Some(Self::CallMedia),
            _ => None,
        }
    }
}

/// One multiplexed frame traveling inside a `StealthRecordStream` TLS ApplicationData record.
#[derive(Debug, Clone, PartialEq, Eq)]
pub struct MuxFrame {
    pub kind: MuxKind,
    /// Monotonic sequence number for reliable frames (`RelayData`), or 0 for control/stateless frames.
    pub seq: u32,
    /// Piggybacked cumulative acknowledgement of the peer's last received reliable `seq`.
    pub ack: u32,
    pub payload: Bytes,
}

impl MuxFrame {
    /// Returns the 9-byte mux frame header on the stack so callers can send without allocating.
    #[inline]
    pub fn header_bytes(&self) -> [u8; HEADER_LEN] {
        let mut hdr = [0u8; HEADER_LEN];
        hdr[0] = self.kind as u8;
        hdr[1..5].copy_from_slice(&self.seq.to_be_bytes());
        hdr[5..9].copy_from_slice(&self.ack.to_be_bytes());
        hdr
    }

    pub fn encode(&self) -> io::Result<Bytes> {
        if self.payload.len() > MAX_MUX_PAYLOAD {
            return Err(io::Error::new(io::ErrorKind::InvalidInput, "mux payload too large"));
        }
        let mut buf = BytesMut::with_capacity(HEADER_LEN + self.payload.len());
        buf.extend_from_slice(&self.header_bytes());
        buf.extend_from_slice(&self.payload);
        Ok(buf.freeze())
    }

    pub fn decode(mut bytes: Bytes) -> io::Result<Self> {
        if bytes.len() < HEADER_LEN {
            return Err(io::Error::new(io::ErrorKind::InvalidData, "truncated mux header"));
        }
        let kind = MuxKind::from_byte(bytes.get_u8())
            .ok_or_else(|| io::Error::new(io::ErrorKind::InvalidData, "unknown mux kind"))?;
        let seq = bytes.get_u32();
        let ack = bytes.get_u32();
        if bytes.len() > MAX_MUX_PAYLOAD {
            return Err(io::Error::new(io::ErrorKind::InvalidData, "mux payload exceeds limit"));
        }
        Ok(Self { kind, seq, ack, payload: bytes })
    }

    pub fn resume_req(session_id: [u8; 16], last_rx_seq: u32) -> Self {
        let mut p = BytesMut::with_capacity(20);
        p.extend_from_slice(&session_id);
        p.put_u32(last_rx_seq);
        Self { kind: MuxKind::ResumeReq, seq: 0, ack: last_rx_seq, payload: p.freeze() }
    }

    pub fn parse_resume_req(&self) -> io::Result<([u8; 16], u32)> {
        if self.kind != MuxKind::ResumeReq || self.payload.len() != 20 {
            return Err(io::Error::new(io::ErrorKind::InvalidData, "invalid resume request"));
        }
        let mut sid = [0u8; 16];
        sid.copy_from_slice(&self.payload[..16]);
        let last_rx = u32::from_be_bytes([self.payload[16], self.payload[17], self.payload[18], self.payload[19]]);
        Ok((sid, last_rx))
    }

    pub fn resume_resp(accepted: bool, last_rx_seq: u32) -> Self {
        let mut p = BytesMut::with_capacity(5);
        p.put_u8(u8::from(accepted));
        p.put_u32(last_rx_seq);
        Self { kind: MuxKind::ResumeResp, seq: 0, ack: last_rx_seq, payload: p.freeze() }
    }

    pub fn parse_resume_resp(&self) -> io::Result<(bool, u32)> {
        if self.kind != MuxKind::ResumeResp || self.payload.len() != 5 {
            return Err(io::Error::new(io::ErrorKind::InvalidData, "invalid resume response"));
        }
        let accepted = self.payload[0] != 0;
        let last_rx = u32::from_be_bytes([self.payload[1], self.payload[2], self.payload[3], self.payload[4]]);
        Ok((accepted, last_rx))
    }
}

/// Compact HTTP request tunneled over the stealth connection (used for REST, prekeys, media,
/// and unauthenticated sealed-sender `POST /v1/messages/sealed`).
#[derive(Debug, Clone, PartialEq, Eq)]
pub struct TunneledHttpRequest {
    pub req_id: u16,
    pub method: String,
    pub path: String,
    pub headers: Vec<(String, String)>,
    pub body: Bytes,
}

#[derive(Debug, Clone, PartialEq, Eq)]
pub struct TunneledHttpResponse {
    pub req_id: u16,
    pub status: u16,
    pub headers: Vec<(String, String)>,
    pub body: Bytes,
}

impl TunneledHttpRequest {
    pub fn encode(&self) -> io::Result<Bytes> {
        let mut out = BytesMut::with_capacity(64 + self.path.len() + self.body.len());
        out.put_u16(self.req_id);
        let m = self.method.as_bytes();
        if m.len() > 16 || self.path.len() > 2048 || self.headers.len() > 32 {
            return Err(io::Error::new(io::ErrorKind::InvalidInput, "tunneled http request bounds"));
        }
        out.put_u8(m.len() as u8);
        out.extend_from_slice(m);
        out.put_u16(self.path.len() as u16);
        out.extend_from_slice(self.path.as_bytes());
        out.put_u8(self.headers.len() as u8);
        for (k, v) in &self.headers {
            if k.len() > 128 || v.len() > 4096 {
                return Err(io::Error::new(io::ErrorKind::InvalidInput, "header too long"));
            }
            out.put_u8(k.len() as u8);
            out.extend_from_slice(k.as_bytes());
            out.put_u16(v.len() as u16);
            out.extend_from_slice(v.as_bytes());
        }
        out.extend_from_slice(&self.body);
        Ok(out.freeze())
    }

    pub fn decode(mut bytes: Bytes) -> io::Result<Self> {
        let err = || io::Error::new(io::ErrorKind::InvalidData, "malformed tunneled http req");
        if bytes.len() < 6 {
            return Err(err());
        }
        let req_id = bytes.get_u16();
        let mlen = usize::from(bytes.get_u8());
        if bytes.len() < mlen + 3 {
            return Err(err());
        }
        let method = std::str::from_utf8(&bytes.split_to(mlen)).map_err(|_| err())?.to_owned();
        let plen = usize::from(bytes.get_u16());
        if bytes.len() < plen + 1 {
            return Err(err());
        }
        let path = std::str::from_utf8(&bytes.split_to(plen)).map_err(|_| err())?.to_owned();
        let hcount = usize::from(bytes.get_u8());
        if hcount > 32 {
            return Err(err());
        }
        let mut headers = Vec::with_capacity(hcount);
        for _ in 0..hcount {
            if bytes.is_empty() {
                return Err(err());
            }
            let klen = usize::from(bytes.get_u8());
            if bytes.len() < klen + 2 {
                return Err(err());
            }
            let k = std::str::from_utf8(&bytes.split_to(klen)).map_err(|_| err())?.to_owned();
            let vlen = usize::from(bytes.get_u16());
            if bytes.len() < vlen {
                return Err(err());
            }
            let v = std::str::from_utf8(&bytes.split_to(vlen)).map_err(|_| err())?.to_owned();
            headers.push((k, v));
        }
        Ok(Self { req_id, method, path, headers, body: bytes })
    }
}

impl TunneledHttpResponse {
    pub fn encode(&self) -> io::Result<Bytes> {
        let mut out = BytesMut::with_capacity(32 + self.body.len());
        out.put_u16(self.req_id);
        out.put_u16(self.status);
        if self.headers.len() > 32 {
            return Err(io::Error::new(io::ErrorKind::InvalidInput, "too many headers"));
        }
        out.put_u8(self.headers.len() as u8);
        for (k, v) in &self.headers {
            if k.len() > 128 || v.len() > 4096 {
                return Err(io::Error::new(io::ErrorKind::InvalidInput, "header too long"));
            }
            out.put_u8(k.len() as u8);
            out.extend_from_slice(k.as_bytes());
            out.put_u16(v.len() as u16);
            out.extend_from_slice(v.as_bytes());
        }
        out.extend_from_slice(&self.body);
        Ok(out.freeze())
    }

    pub fn decode(mut bytes: Bytes) -> io::Result<Self> {
        let err = || io::Error::new(io::ErrorKind::InvalidData, "malformed tunneled http resp");
        if bytes.len() < 5 {
            return Err(err());
        }
        let req_id = bytes.get_u16();
        let status = bytes.get_u16();
        let hcount = usize::from(bytes.get_u8());
        if hcount > 32 {
            return Err(err());
        }
        let mut headers = Vec::with_capacity(hcount);
        for _ in 0..hcount {
            if bytes.is_empty() {
                return Err(err());
            }
            let klen = usize::from(bytes.get_u8());
            if bytes.len() < klen + 2 {
                return Err(err());
            }
            let k = std::str::from_utf8(&bytes.split_to(klen)).map_err(|_| err())?.to_owned();
            let vlen = usize::from(bytes.get_u16());
            if bytes.len() < vlen {
                return Err(err());
            }
            let v = std::str::from_utf8(&bytes.split_to(vlen)).map_err(|_| err())?.to_owned();
            headers.push((k, v));
        }
        Ok(Self { req_id, status, headers, body: bytes })
    }
}

/// Bounded 64 KiB replay buffer that retains unacknowledged reliable frames across TCP blackout drops.
#[derive(Debug, Default)]
pub struct ResumeBuffer {
    next_seq: u32,
    queued_bytes: usize,
    entries: VecDeque<(u32, Bytes)>,
    last_rx_seq: u32,
}

impl ResumeBuffer {
    pub fn new() -> Self {
        Self::default()
    }

    /// Assigns the next sequence number and stores `payload` for blackout replay until acknowledged.
    pub fn record_outbound(&mut self, payload: Bytes) -> (u32, u32) {
        self.next_seq = self.next_seq.wrapping_add(1).max(1);
        let seq = self.next_seq;
        self.queued_bytes += payload.len();
        self.entries.push_back((seq, payload));
        while self.queued_bytes > MAX_RESUME_BYTES && self.entries.len() > 1 {
            if let Some((_, dropped)) = self.entries.pop_front() {
                self.queued_bytes = self.queued_bytes.saturating_sub(dropped.len());
            }
        }
        (seq, self.last_rx_seq)
    }

    /// Retires all outbound frames up through `peer_ack_seq` and releases empty queue storage.
    pub fn acknowledge(&mut self, peer_ack_seq: u32) {
        while let Some((seq, _)) = self.entries.front() {
            if *seq <= peer_ack_seq {
                if let Some((_, done)) = self.entries.pop_front() {
                    self.queued_bytes = self.queued_bytes.saturating_sub(done.len());
                }
            } else {
                break;
            }
        }
        if self.entries.is_empty() && self.entries.capacity() > 8 {
            self.entries = VecDeque::new();
        }
    }

    /// Checks whether a peer can cleanly resume from `peer_last_rx` without gaps.
    pub fn can_resume_from(&self, peer_last_rx: u32) -> bool {
        if peer_last_rx >= self.next_seq {
            return true;
        }
        self.entries.front().is_some_and(|(first, _)| *first <= peer_last_rx + 1)
    }

    /// Returns unacknowledged outbound frames strictly after `peer_last_rx` in order for replay.
    pub fn replay_after(&self, peer_last_rx: u32) -> Vec<(u32, Bytes)> {
        self.entries.iter().filter(|(seq, _)| *seq > peer_last_rx).cloned().collect()
    }

    /// Filters inbound reliable sequence numbers: returns `true` only once per unique in-order frame.
    pub fn accept_inbound(&mut self, seq: u32) -> bool {
        if seq == 0 {
            return true;
        }
        if seq <= self.last_rx_seq {
            return false;
        }
        self.last_rx_seq = seq;
        true
    }

    pub fn last_rx_seq(&self) -> u32 {
        self.last_rx_seq
    }

    pub fn unacked_count(&self) -> usize {
        self.entries.len()
    }

    pub fn queued_bytes(&self) -> usize {
        self.queued_bytes
    }

    /// Evicts oldest unacknowledged entries until `queued_bytes <= max_bytes`; returns bytes freed.
    pub fn trim_to_budget(&mut self, max_bytes: usize) -> usize {
        let mut freed = 0;
        while self.queued_bytes > max_bytes {
            let Some((_, dropped)) = self.entries.pop_front() else {
                break;
            };
            let len = dropped.len();
            self.queued_bytes = self.queued_bytes.saturating_sub(len);
            freed += len;
        }
        if self.entries.is_empty() && self.entries.capacity() > 0 {
            self.entries = VecDeque::new();
        }
        freed
    }

    /// Releases unused queue capacity when idle.
    pub fn shrink_idle(&mut self) {
        if self.entries.is_empty() && self.entries.capacity() > 0 {
            self.entries = VecDeque::new();
        } else if self.entries.capacity() > self.entries.len().saturating_mul(2).max(8) {
            self.entries.shrink_to_fit();
        }
    }
}

#[cfg(test)]
#[allow(clippy::unwrap_used)]
mod tests {
    use super::*;

    #[test]
    fn resume_buffer_replays_only_unacked_frames_across_blackout() {
        let mut client = ResumeBuffer::new();
        let mut bridge = ResumeBuffer::new();

        let (s1, _) = client.record_outbound(Bytes::from_static(b"msg-1"));
        let (s2, _) = client.record_outbound(Bytes::from_static(b"msg-2"));
        let (s3, _) = client.record_outbound(Bytes::from_static(b"msg-3"));
        assert_eq!((s1, s2, s3), (1, 2, 3));

        // Bridge received msg-1 before blackout killed TCP; msg-2 and msg-3 were dropped in flight.
        assert!(bridge.accept_inbound(s1));
        assert!(!bridge.accept_inbound(s1)); // duplicate rejected

        // Client reconnects after blackout; bridge reports last_rx_seq = 1.
        assert!(client.can_resume_from(bridge.last_rx_seq()));
        client.acknowledge(bridge.last_rx_seq());
        let replay = client.replay_after(bridge.last_rx_seq());
        assert_eq!(replay.len(), 2);
        assert_eq!(replay[0], (2, Bytes::from_static(b"msg-2")));
        assert_eq!(replay[1], (3, Bytes::from_static(b"msg-3")));

        for (seq, _) in replay {
            assert!(bridge.accept_inbound(seq));
        }
        assert_eq!(bridge.last_rx_seq(), 3);
        client.acknowledge(3);
        assert_eq!(client.unacked_count(), 0);
    }

    #[test]
    fn tunneled_http_and_mux_round_trip() {
        let req = TunneledHttpRequest {
            req_id: 7,
            method: "POST".into(),
            path: "/v1/messages/sealed".into(),
            headers: vec![("content-type".into(), "application/x-protobuf".into())],
            body: Bytes::from_static(b"ciphertext"),
        };
        let decoded = TunneledHttpRequest::decode(req.encode().unwrap()).unwrap();
        assert_eq!(decoded, req);

        let frame =
            MuxFrame { kind: MuxKind::RelayData, seq: 42, ack: 19, payload: Bytes::from_static(b"compact-frame") };
        assert_eq!(MuxFrame::decode(frame.encode().unwrap()).unwrap(), frame);
    }
}
