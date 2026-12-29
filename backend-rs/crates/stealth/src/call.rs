//! Compact, E2EE-ready real-time call framing (`MuxKind::CallMedia`) for ultra-low-bandwidth
//! stealth calls (`1 Mbps -> 320 bit/s`) over REALITY TLS 1.3 and CDN WebSocket bridges.
//!
//! Wire layout (`CallMediaPacket`, 24-byte fixed header + bounded SFrame/sealed payload):
//! - `version_flags: u8` (upper 4 bits = version `1`; lower 4 bits = flags)
//! - `call_id: [u8; 16]` (ephemeral random routing ID; carries no user identity)
//! - `room_slot: u8` (`0` for 1:1 calls; `1..=6` reserved for small stealth rooms)
//! - `sender_slot: u8` (ephemeral participant slot `0..=5`)
//! - `media_kind: u8` (`CallMediaKind`)
//! - `seq: u16` (wrapping per-stream sequence number)
//! - `ts_ms_delta: u16` (milliseconds since previous frame or low-16 call clock)
//! - `payload: [u8]` (SFrame-encrypted media or Double-Ratchet sealed 1-RTT setup)

use bytes::{Buf, BufMut, Bytes, BytesMut};
use std::io;

pub const CALL_MEDIA_VERSION: u8 = 1;
pub const CALL_MEDIA_HEADER_LEN: usize = 24;
pub const MAX_CALL_MEDIA_PAYLOAD: usize = 14_000;

/// Control/setup/portrait/walkie frames that must not be evicted by real-time media drops.
pub const FLAG_RELIABLE_CONTROL: u8 = 0x01;
/// Marks an independently decodable keyframe (e.g. full FaceMesh state or Surroundings ROI keyframe).
pub const FLAG_KEYFRAME: u8 = 0x02;
/// Marks a DTX silence / comfort-noise tick.
pub const FLAG_SILENCE_DTX: u8 = 0x04;
/// Marks a constant-cadence cover frame emitted for traffic-analysis resistance.
pub const FLAG_CONSTANT_COVER: u8 = 0x08;

/// Codec and visual capability bitmask carried in 1-RTT binary call setup.
pub mod caps {
    pub const OPUS: u16 = 1 << 0;
    pub const CODEC2_1300: u16 = 1 << 1;
    pub const CODEC2_700C: u16 = 1 << 2;
    pub const CODEC2_450: u16 = 1 << 3;
    pub const LPC10: u16 = 1 << 4;
    pub const SEMANTIC_FA: u16 = 1 << 5;
    pub const SEMANTIC_EN: u16 = 1 << 6;
    pub const FACE_MESH: u16 = 1 << 7;
    pub const SURROUNDINGS_ROI: u16 = 1 << 8;
    pub const NEURAL_ENHANCER: u16 = 1 << 9;
}

/// Discriminator for frames multiplexed inside `MuxKind::CallMedia`.
#[derive(Debug, Clone, Copy, PartialEq, Eq)]
#[repr(u8)]
pub enum CallMediaKind {
    SetupOffer = 0x01,
    SetupAccept = 0x02,
    SetupHangup = 0x03,
    GearHint = 0x04,
    VoiceCodec2 = 0x10,
    VoiceLpc10 = 0x11,
    VoiceOpus = 0x12,
    SemanticSpeech = 0x13,
    FaceMesh = 0x20,
    SurroundingsRoi = 0x21,
    RoiRequest = 0x22,
    PortraitChunk = 0x23,
    RealitySnapshot = 0x24,
    WalkieChunk = 0x30,
    CoverPad = 0x3f,
}

impl CallMediaKind {
    pub fn from_byte(b: u8) -> Option<Self> {
        match b {
            0x01 => Some(Self::SetupOffer),
            0x02 => Some(Self::SetupAccept),
            0x03 => Some(Self::SetupHangup),
            0x04 => Some(Self::GearHint),
            0x10 => Some(Self::VoiceCodec2),
            0x11 => Some(Self::VoiceLpc10),
            0x12 => Some(Self::VoiceOpus),
            0x13 => Some(Self::SemanticSpeech),
            0x20 => Some(Self::FaceMesh),
            0x21 => Some(Self::SurroundingsRoi),
            0x22 => Some(Self::RoiRequest),
            0x23 => Some(Self::PortraitChunk),
            0x24 => Some(Self::RealitySnapshot),
            0x30 => Some(Self::WalkieChunk),
            0x3f => Some(Self::CoverPad),
            _ => None,
        }
    }

    /// Returns true if this kind is a control or chunked transfer frame that should be placed in
    /// the non-evicting control queue rather than the drop-oldest real-time media ring.
    pub fn is_control_priority(self) -> bool {
        matches!(
            self,
            Self::SetupOffer
                | Self::SetupAccept
                | Self::SetupHangup
                | Self::GearHint
                | Self::RoiRequest
                | Self::PortraitChunk
                | Self::RealitySnapshot
                | Self::WalkieChunk
        )
    }
}

/// One stealth real-time call packet routed by ephemeral `call_id` with zero plaintext metadata.
#[derive(Debug, Clone, PartialEq, Eq)]
pub struct CallMediaPacket {
    pub flags: u8,
    pub call_id: [u8; 16],
    pub room_slot: u8,
    pub sender_slot: u8,
    pub media_kind: CallMediaKind,
    pub seq: u16,
    pub ts_ms_delta: u16,
    pub payload: Bytes,
}

impl CallMediaPacket {
    pub fn encode(&self) -> io::Result<Bytes> {
        if self.payload.len() > MAX_CALL_MEDIA_PAYLOAD {
            return Err(io::Error::new(io::ErrorKind::InvalidInput, "call media payload too large"));
        }
        if self.room_slot > 6 || self.sender_slot > 5 {
            return Err(io::Error::new(io::ErrorKind::InvalidInput, "call participant slot out of range"));
        }
        let mut out = BytesMut::with_capacity(CALL_MEDIA_HEADER_LEN + self.payload.len());
        out.put_u8((CALL_MEDIA_VERSION << 4) | (self.flags & 0x0f));
        out.extend_from_slice(&self.call_id);
        out.put_u8(self.room_slot);
        out.put_u8(self.sender_slot);
        out.put_u8(self.media_kind as u8);
        out.put_u16(self.seq);
        out.put_u16(self.ts_ms_delta);
        out.extend_from_slice(&self.payload);
        Ok(out.freeze())
    }

    pub fn decode(mut bytes: Bytes) -> io::Result<Self> {
        if bytes.len() < CALL_MEDIA_HEADER_LEN {
            return Err(io::Error::new(io::ErrorKind::InvalidData, "truncated call media header"));
        }
        let vf = bytes.get_u8();
        let version = vf >> 4;
        if version != CALL_MEDIA_VERSION {
            return Err(io::Error::new(io::ErrorKind::InvalidData, "unsupported call media version"));
        }
        let flags = vf & 0x0f;
        let mut call_id = [0u8; 16];
        bytes.copy_to_slice(&mut call_id);
        let room_slot = bytes.get_u8();
        let sender_slot = bytes.get_u8();
        if room_slot > 6 || sender_slot > 5 {
            return Err(io::Error::new(io::ErrorKind::InvalidData, "invalid call participant slot"));
        }
        let media_kind = CallMediaKind::from_byte(bytes.get_u8())
            .ok_or_else(|| io::Error::new(io::ErrorKind::InvalidData, "unknown call media kind"))?;
        let seq = bytes.get_u16();
        let ts_ms_delta = bytes.get_u16();
        if bytes.len() > MAX_CALL_MEDIA_PAYLOAD {
            return Err(io::Error::new(io::ErrorKind::InvalidData, "call media payload exceeds limit"));
        }
        Ok(Self { flags, call_id, room_slot, sender_slot, media_kind, seq, ts_ms_delta, payload: bytes })
    }

    /// True if the frame must use the reliable control queue rather than the drop-oldest media ring.
    pub fn is_control(&self) -> bool {
        (self.flags & FLAG_RELIABLE_CONTROL) != 0 || self.media_kind.is_control_priority()
    }
}

pub const SETUP_FLAG_VIDEO: u8 = 0x01;
pub const SETUP_FLAG_STEALTH_ONLY: u8 = 0x02;
pub const SETUP_FLAG_HAS_PORTRAIT_HASH: u8 = 0x04;
pub const SETUP_FLAG_CONSTANT_CADENCE: u8 = 0x08;

/// Ultra-compact 1-RTT binary call setup payload (< 200 B total including `CallMediaPacket` header),
/// replacing multi-kilobyte WebRTC SDP/ICE handshakes inside stealth bridges.
#[derive(Debug, Clone, PartialEq, Eq)]
pub struct CallSetupPayload {
    pub flags: u8,
    pub codec_caps: u16,
    pub initial_gear: u8,
    pub portrait_sha256: Option<[u8; 32]>,
    pub sealed_key_bundle: Bytes,
}

impl CallSetupPayload {
    pub fn encode(&self) -> io::Result<Bytes> {
        if !(1..=5).contains(&self.initial_gear) {
            return Err(io::Error::new(io::ErrorKind::InvalidInput, "initial gear must be 1..=5"));
        }
        if self.sealed_key_bundle.len() > 1024 {
            return Err(io::Error::new(io::ErrorKind::InvalidInput, "sealed key bundle too large"));
        }
        let mut flags = self.flags & !SETUP_FLAG_HAS_PORTRAIT_HASH;
        if self.portrait_sha256.is_some() {
            flags |= SETUP_FLAG_HAS_PORTRAIT_HASH;
        }
        let cap = 6 + if self.portrait_sha256.is_some() { 32 } else { 0 } + self.sealed_key_bundle.len();
        let mut out = BytesMut::with_capacity(cap);
        out.put_u8(flags);
        out.put_u16(self.codec_caps);
        out.put_u8(self.initial_gear);
        if let Some(hash) = &self.portrait_sha256 {
            out.extend_from_slice(hash);
        }
        out.put_u16(self.sealed_key_bundle.len() as u16);
        out.extend_from_slice(&self.sealed_key_bundle);
        Ok(out.freeze())
    }

    pub fn decode(mut bytes: Bytes) -> io::Result<Self> {
        if bytes.len() < 6 {
            return Err(io::Error::new(io::ErrorKind::InvalidData, "truncated call setup payload"));
        }
        let flags = bytes.get_u8();
        let codec_caps = bytes.get_u16();
        let initial_gear = bytes.get_u8();
        if !(1..=5).contains(&initial_gear) {
            return Err(io::Error::new(io::ErrorKind::InvalidData, "invalid initial gear"));
        }
        let portrait_sha256 = if (flags & SETUP_FLAG_HAS_PORTRAIT_HASH) != 0 {
            if bytes.len() < 34 {
                return Err(io::Error::new(io::ErrorKind::InvalidData, "truncated portrait hash"));
            }
            let mut hash = [0u8; 32];
            bytes.copy_to_slice(&mut hash);
            Some(hash)
        } else {
            None
        };
        if bytes.len() < 2 {
            return Err(io::Error::new(io::ErrorKind::InvalidData, "truncated key bundle length"));
        }
        let key_len = usize::from(bytes.get_u16());
        if key_len > 1024 || bytes.len() != key_len {
            return Err(io::Error::new(io::ErrorKind::InvalidData, "invalid sealed key bundle length"));
        }
        Ok(Self {
            flags: flags & !SETUP_FLAG_HAS_PORTRAIT_HASH,
            codec_caps,
            initial_gear,
            portrait_sha256,
            sealed_key_bundle: bytes,
        })
    }
}

/// 6-byte normalized Tap-to-Sharpen Region-of-Interest request (`0..=255` mapped to `0.0..=1.0`).
#[derive(Debug, Clone, Copy, PartialEq, Eq)]
pub struct RoiRequestPayload {
    pub x: u8,
    pub y: u8,
    pub width: u8,
    pub height: u8,
    pub quality_boost: u8,
    pub ttl_seconds: u8,
}

impl RoiRequestPayload {
    pub fn encode(self) -> Bytes {
        Bytes::copy_from_slice(&[self.x, self.y, self.width, self.height, self.quality_boost, self.ttl_seconds])
    }

    pub fn decode(bytes: &[u8]) -> io::Result<Self> {
        if bytes.len() != 6 {
            return Err(io::Error::new(io::ErrorKind::InvalidData, "roi request must be 6 bytes"));
        }
        Ok(Self {
            x: bytes[0],
            y: bytes[1],
            width: bytes[2],
            height: bytes[3],
            quality_boost: bytes[4],
            ttl_seconds: bytes[5],
        })
    }
}

#[cfg(test)]
#[allow(clippy::unwrap_used)]
mod tests {
    use super::*;

    #[test]
    fn one_rtt_binary_setup_packet_stays_strictly_under_200_bytes() {
        let setup = CallSetupPayload {
            flags: SETUP_FLAG_VIDEO | SETUP_FLAG_STEALTH_ONLY,
            codec_caps: caps::OPUS
                | caps::CODEC2_1300
                | caps::CODEC2_700C
                | caps::CODEC2_450
                | caps::LPC10
                | caps::SEMANTIC_FA
                | caps::SEMANTIC_EN
                | caps::FACE_MESH
                | caps::SURROUNDINGS_ROI,
            initial_gear: 3,
            portrait_sha256: Some([0x5a; 32]),
            sealed_key_bundle: Bytes::from(vec![0xab; 80]),
        };
        let encoded_setup = setup.encode().unwrap();
        let pkt = CallMediaPacket {
            flags: FLAG_RELIABLE_CONTROL,
            call_id: [0x11; 16],
            room_slot: 0,
            sender_slot: 0,
            media_kind: CallMediaKind::SetupOffer,
            seq: 1,
            ts_ms_delta: 0,
            payload: encoded_setup,
        };
        let wire = pkt.encode().unwrap();
        assert!(wire.len() < 200, "1-RTT call setup packet was {} B, expected < 200 B", wire.len());
        assert_eq!(wire.len(), 24 + 6 + 32 + 80);

        let decoded_pkt = CallMediaPacket::decode(wire).unwrap();
        assert_eq!(decoded_pkt, pkt);
        assert!(decoded_pkt.is_control());
        let decoded_setup = CallSetupPayload::decode(decoded_pkt.payload).unwrap();
        assert_eq!(decoded_setup, setup);
    }

    #[test]
    fn call_media_packet_and_roi_request_round_trip() {
        let roi = RoiRequestPayload { x: 64, y: 48, width: 120, height: 120, quality_boost: 3, ttl_seconds: 10 };
        let pkt = CallMediaPacket {
            flags: FLAG_RELIABLE_CONTROL,
            call_id: [0x22; 16],
            room_slot: 2,
            sender_slot: 1,
            media_kind: CallMediaKind::RoiRequest,
            seq: 7,
            ts_ms_delta: 250,
            payload: roi.encode(),
        };
        let wire = pkt.encode().unwrap();
        let back = CallMediaPacket::decode(wire).unwrap();
        assert_eq!(back, pkt);
        assert_eq!(RoiRequestPayload::decode(&back.payload).unwrap(), roi);
    }

    #[test]
    fn malformed_packets_are_rejected_without_panicking() {
        assert!(CallMediaPacket::decode(Bytes::from_static(&[0x10; 10])).is_err());
        assert!(CallMediaPacket::decode(Bytes::from_static(&[0x20; 24])).is_err()); // wrong version
        assert!(CallSetupPayload::decode(Bytes::from_static(&[0, 0, 0, 9, 0, 0])).is_err()); // invalid gear
        assert!(RoiRequestPayload::decode(&[1, 2, 3]).is_err());
    }
}
