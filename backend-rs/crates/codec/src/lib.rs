//! Aether's payload compression framing, shared bit-for-bit with the Android client (`ZstdDictionaryCompressor`)
//! and the Go gateway (`backend/internal/codec`); wire contract: `docs/contract/03-relay.md` §2.
//!
//! ```text
//! +--------+---------------------------------------------+
//! | header | body                                        |
//! +--------+---------------------------------------------+
//! header = (codec << 4) | dictionary version
//!   codec 0 (raw):       body is the payload itself; version nibble is 0
//!   codec 1 (zstd+dict): body is a magicless zstd frame without dictionary id or checksum, compressed with
//!                        the static dictionary named by the version nibble (1 = chat_v1.zdict)
//! ```
//!
//! Encoding: payloads of at most [`MIN_COMPRESS_SIZE`] bytes are framed raw without touching the compressor; larger
//! ones are compressed with `chat_v1` (zstd level [`DEFAULT_LEVEL`], content size recorded, no dictionary id, no
//! checksum, no magic) and sent compressed only when the body is strictly shorter than the payload.
//!
//! Decoding rejects exactly what the Go codec rejects (see [`CodecError`]) and bounds the decompressed size *while*
//! decoding: a declared content size above the limit fails before anything is allocated, and frames without a
//! content size stop at the limit.
//!
//! Resource use: the dictionary is parsed once per [`Codec`] (about 0.45 MiB of tables at level 3; share one codec,
//! e.g. [`Codec::shared`]). Compression and decompression contexts are reused through a small bounded pool, so a
//! steady-state [`Codec::encode_into`] / [`Codec::decode_into`] allocates nothing beyond growing the caller's buffer;
//! [`Codec::encode`] / [`Codec::decode`] allocate exactly the returned vector.

mod pool;

use std::borrow::Cow;
use std::fmt;
use std::sync::OnceLock;

use pool::Pool;
use zstd_rs::{
    CompressionConfig, Compressor, DecoderDictionary, Decompressor, Dictionary, DictionaryFormat, EncoderDictionary,
    FrameFormat, FrameHeader,
};

/// Only payloads strictly larger than this many bytes are compressed.
pub const MIN_COMPRESS_SIZE: usize = 48;
/// High-nibble codec flag: the body is the payload.
pub const CODEC_RAW: u8 = 0x0;
/// High-nibble codec flag: the body is a magicless zstd frame compressed with a static dictionary.
pub const CODEC_ZSTD_DICT: u8 = 0x1;
/// High-nibble codec flag: compact session-scoped binary relay frame (v3, <=320 b/s optimization).
pub const CODEC_COMPACT: u8 = 0x2;
/// Version nibble of `chat_v1.zdict`, the only registered dictionary.
pub const DICT_CHAT_V1: u8 = 1;
/// Header byte of a raw frame.
pub const HEADER_RAW: u8 = CODEC_RAW << 4;
/// Header byte of a frame compressed with `chat_v1`.
pub const HEADER_ZSTD_CHAT_V1: u8 = (CODEC_ZSTD_DICT << 4) | DICT_CHAT_V1;
/// Header byte of a compact session-scoped relay frame.
pub const HEADER_COMPACT_V1: u8 = CODEC_COMPACT << 4;
/// Default bound on the decompressed size of a compressed frame (zip-bomb guard): 4 MiB.
pub const DEFAULT_MAX_DECODED: usize = 4 << 20;
/// Default zstd level for outgoing frames. On the chat corpus it saves 54.5 % at about 2 µs per frame (the Go
/// gateway saves 48.4 %, the Android client 55 % at level 19).
pub const DEFAULT_LEVEL: i32 = 3;
/// Lowest accepted compression level.
pub const MIN_LEVEL: i32 = 1;
/// Highest accepted compression level.
pub const MAX_LEVEL: i32 = 22;
/// Default number of idle compressors, and separately of idle decompressors, kept for reuse.
pub const DEFAULT_POOL_CAPACITY: usize = 4;
/// Default size above which a context is dropped after use instead of pooled (16 KiB; see
/// [`CodecOptions::retain_limit`]).
pub const DEFAULT_RETAIN_LIMIT: usize = 16 << 10;

/// `chat_v1.zdict`, byte-identical to `backend/internal/codec/chat_v1.zdict` and the Android asset
/// `core/network/src/main/assets/zdict/chat_v1.zdict` (32 922 bytes, SHA-256 `9727139e…a8bb47`, dictionary id 1).
const CHAT_V1: &[u8] = include_bytes!("../dict/chat_v1.zdict");

/// Frame_Header_Descriptor `Dictionary_ID_flag` bits (RFC 8878 §3.1.1.1.1).
const FHD_DICT_ID_MASK: u8 = 0x03;
/// Largest window the encoder announces (4 MiB): the Go decoder rejects windows above its 4 MiB limit, so every frame
/// written here stays acceptable to it. Payloads up to 4 MiB are single-segment frames whatever this value is.
const ENCODER_WINDOW_LOG: u32 = 22;
/// Bytes zstd-rs keeps writable past the logical end of the output while decoding; reserving them together with the
/// declared content size keeps a decoded payload to one exact allocation.
const DECODE_SLACK: usize = 32;

/// The embedded `chat_v1` zstd dictionary (dictionary version 1, zstd dictionary id 1).
pub fn chat_v1_dictionary() -> &'static [u8] {
    CHAT_V1
}

/// Frames `payload` raw (header `0x00`), which every peer accepts. This is what [`Codec::encode`] produces for
/// payloads of at most [`MIN_COMPRESS_SIZE`] bytes and for payloads that do not shrink.
pub fn encode_raw(payload: &[u8]) -> Vec<u8> {
    let mut out = Vec::with_capacity(1 + payload.len());
    encode_raw_into(payload, &mut out);
    out
}

/// [`encode_raw`] appending to `out`; returns the number of bytes appended (`1 + payload.len()`).
pub fn encode_raw_into(payload: &[u8], out: &mut Vec<u8>) -> usize {
    out.reserve(1 + payload.len());
    out.push(HEADER_RAW);
    out.extend_from_slice(payload);
    1 + payload.len()
}

/// Why a frame could not be decoded. The relay answers every kind with `ServerError{BAD_FRAME}`; the kinds match the
/// Go codec's sentinel errors.
#[derive(Debug, Clone, Copy, PartialEq, Eq, Hash, thiserror::Error)]
pub enum CodecError {
    /// The frame has no header byte.
    #[error("codec: empty frame")]
    Empty,
    /// The codec nibble is neither raw (0) nor zstd+dictionary (1).
    #[error("codec: unknown codec flag")]
    UnknownCodec,
    /// A raw frame with a non-zero version nibble, or a zstd frame naming an unregistered dictionary.
    #[error("codec: unknown dictionary version")]
    UnknownDict,
    /// The zstd body is truncated, corrupt, carries a dictionary id, has trailing bytes or disagrees with its declared
    /// content size.
    #[error("codec: malformed zstd frame")]
    Malformed,
    /// The frame declares or produces more than the decompressed-size limit, or announces a larger window.
    #[error("codec: decoded payload exceeds limit")]
    TooLarge,
}

/// The compression level is outside [`MIN_LEVEL`]`..=`[`MAX_LEVEL`].
#[derive(Debug, Clone, Copy, PartialEq, Eq, thiserror::Error)]
#[error("codec: compression level {0} is outside 1..=22")]
pub struct InvalidLevel(pub i32);

/// Tuning knobs of a [`Codec`]. None of them changes the wire format.
#[derive(Debug, Clone, Copy, PartialEq, Eq)]
pub struct CodecOptions {
    /// Bound on the decompressed size of a compressed frame (default [`DEFAULT_MAX_DECODED`], the Go and Android
    /// limit). Raw frames are not subject to it, as in Go: their size is bounded by the transport's frame limit.
    pub max_decoded: usize,
    /// zstd level for outgoing frames, [`MIN_LEVEL`]`..=`[`MAX_LEVEL`] (default [`DEFAULT_LEVEL`]). Higher levels
    /// trade CPU for a few percent of bandwidth; see the crate documentation for measurements.
    pub level: i32,
    /// Idle compressors, and separately idle decompressors, kept for reuse (default [`DEFAULT_POOL_CAPACITY`]).
    /// Contexts are only created when that many calls run at once; extra ones are dropped after use.
    pub pool_capacity: usize,
    /// A compressor that compressed a payload larger than this, or a decompressor that decoded a frame whose window
    /// exceeds it, is dropped instead of pooled, so large frames do not pin their grown tables in memory
    /// (default [`DEFAULT_RETAIN_LIMIT`]).
    pub retain_limit: usize,
}

impl Default for CodecOptions {
    fn default() -> Self {
        CodecOptions {
            max_decoded: DEFAULT_MAX_DECODED,
            level: DEFAULT_LEVEL,
            pool_capacity: DEFAULT_POOL_CAPACITY,
            retain_limit: DEFAULT_RETAIN_LIMIT,
        }
    }
}

/// Idle contexts currently held by a codec's pools.
#[derive(Debug, Clone, Copy, PartialEq, Eq)]
pub struct PoolStats {
    /// Idle compressors.
    pub idle_encoders: usize,
    /// Idle decompressors.
    pub idle_decoders: usize,
}

/// Encodes and decodes codec frames. Safe for concurrent use (`Send + Sync`); build one and share it.
pub struct Codec {
    encoder_dict: EncoderDictionary,
    decoder_dict: DecoderDictionary,
    config: CompressionConfig,
    max_decoded: usize,
    retain_limit: usize,
    encoders: Pool<EncoderState>,
    decoders: Pool<Decompressor>,
}

/// A pooled compressor with the scratch buffer [`Codec::encode`] compresses into.
struct EncoderState {
    compressor: Compressor,
    body: Vec<u8>,
}

/// Bytes sampled by [`looks_incompressible`].
const ENTROPY_SAMPLE: usize = 1024;

/// Whether `payload` is (almost) uniformly random — what an end-to-end encrypted relay frame mostly is — so zstd
/// cannot shrink it and should not be run (it costs 5–20 µs per frame for nothing). The test compares the number of
/// distinct byte values in a sample with the number uniformly random bytes of that length would show
/// (`256·(1−(255/256)ⁿ)`): structured or text payloads use markedly fewer. Only a frame that looks at least 90 %
/// as diverse as random skips compression, so anything with real redundancy is still compressed. One pass over at
/// most 1 KiB; a false "compressible" only costs the attempt it would have cost anyway.
pub fn looks_incompressible(payload: &[u8]) -> bool {
    let sample = &payload[..payload.len().min(ENTROPY_SAMPLE)];
    let mut seen = [0u64; 4];
    for &b in sample {
        seen[usize::from(b >> 6)] |= 1 << (b & 63);
    }
    let distinct: u32 = seen.iter().map(|w| w.count_ones()).sum();
    let n = sample.len() as i32;
    let expected = 256.0 * (1.0 - (255.0f64 / 256.0).powi(n));
    f64::from(distinct) >= 0.9 * expected
}

/// The body of a frame whose header byte was accepted.
enum Body<'a> {
    Raw(&'a [u8]),
    Zstd(&'a [u8]),
}

impl Codec {
    /// A codec compressing with `chat_v1` at [`DEFAULT_LEVEL`] and decoding up to [`DEFAULT_MAX_DECODED`] bytes.
    pub fn new() -> Codec {
        Codec::build(CodecOptions::default())
    }

    /// [`Codec::new`] with a custom decompressed-size limit.
    pub fn with_limit(max_decoded: usize) -> Codec {
        Codec::build(CodecOptions { max_decoded, ..CodecOptions::default() })
    }

    /// A codec with explicit [`CodecOptions`].
    pub fn with_options(options: CodecOptions) -> Result<Codec, InvalidLevel> {
        if !(MIN_LEVEL..=MAX_LEVEL).contains(&options.level) {
            return Err(InvalidLevel(options.level));
        }
        Ok(Codec::build(options))
    }

    /// A process-wide codec with the default options, built on first use.
    pub fn shared() -> &'static Codec {
        static SHARED: OnceLock<Codec> = OnceLock::new();
        SHARED.get_or_init(Codec::new)
    }

    /// `options.level` must already be within `MIN_LEVEL..=MAX_LEVEL`.
    fn build(options: CodecOptions) -> Codec {
        // Local invariants: CHAT_V1 is a compile-time constant that the `embedded_dictionary_*` tests parse at the
        // default and at every accepted level, and the level was range-checked by the caller, so these cannot fail.
        let dict = Dictionary::new(CHAT_V1, DictionaryFormat::Zstd).expect("embedded chat_v1 dictionary parses");
        let encoder_dict = EncoderDictionary::new(&dict, options.level).expect("chat_v1 prepares for a valid level");
        let decoder_dict = DecoderDictionary::new(dict).expect("chat_v1 decoding tables build");
        Codec {
            encoder_dict,
            decoder_dict,
            config: CompressionConfig {
                level: options.level,
                window_log: ENCODER_WINDOW_LOG,
                checksum: false,
                content_size: true,
                dict_id: false,
                format: FrameFormat::Magicless,
            },
            max_decoded: options.max_decoded,
            retain_limit: options.retain_limit,
            encoders: Pool::new(options.pool_capacity),
            decoders: Pool::new(options.pool_capacity),
        }
    }

    /// The decompressed-size limit applied to compressed frames.
    pub fn max_decoded(&self) -> usize {
        self.max_decoded
    }

    /// The zstd level used for outgoing frames.
    pub fn level(&self) -> i32 {
        self.config.level
    }

    /// Idle contexts held for reuse.
    pub fn pool_stats(&self) -> PoolStats {
        PoolStats { idle_encoders: self.encoders.idle(), idle_decoders: self.decoders.idle() }
    }

    /// Frames `payload`: `0x11` + magicless zstd body when the payload is larger than [`MIN_COMPRESS_SIZE`] and the
    /// body is strictly shorter than the payload, otherwise `0x00` + payload. The returned vector is allocated once,
    /// at its exact size.
    pub fn encode(&self, payload: &[u8]) -> Vec<u8> {
        if payload.len() > MIN_COMPRESS_SIZE && !looks_incompressible(payload) {
            let compressed = self.with_encoder(payload.len(), |state| {
                state.body.clear();
                compress_body(&mut state.compressor, &self.encoder_dict, payload, &mut state.body).then(|| {
                    let mut frame = Vec::with_capacity(1 + state.body.len());
                    frame.push(HEADER_ZSTD_CHAT_V1);
                    frame.extend_from_slice(&state.body);
                    frame
                })
            });
            if let Some(Some(frame)) = compressed {
                return frame;
            }
        }
        encode_raw(payload)
    }

    /// [`Codec::encode`] appending the frame to `out` (whose existing contents, e.g. a length prefix, are kept);
    /// returns the number of bytes appended. The body is compressed straight into `out`.
    pub fn encode_into(&self, payload: &[u8], out: &mut Vec<u8>) -> usize {
        let start = out.len();
        if payload.len() > MIN_COMPRESS_SIZE && !looks_incompressible(payload) {
            out.push(HEADER_ZSTD_CHAT_V1);
            let shrank = self
                .with_encoder(payload.len(), |state| {
                    compress_body(&mut state.compressor, &self.encoder_dict, payload, out)
                })
                .unwrap_or(false);
            if shrank {
                return out.len() - start;
            }
            out.truncate(start);
        }
        encode_raw_into(payload, out)
    }

    /// Reverses [`Codec::encode`] for frames from any conforming peer (Go gateway, Android client, this crate).
    pub fn decode(&self, frame: &[u8]) -> Result<Vec<u8>, CodecError> {
        let mut out = Vec::new();
        self.decode_into(frame, &mut out)?;
        Ok(out)
    }

    /// [`Codec::decode`] appending the payload to `out`; returns the number of bytes appended. On error `out` is left
    /// as it was.
    pub fn decode_into(&self, frame: &[u8], out: &mut Vec<u8>) -> Result<usize, CodecError> {
        match split(frame)? {
            Body::Raw(payload) => {
                out.extend_from_slice(payload);
                Ok(payload.len())
            }
            Body::Zstd(body) => self.decompress_into(body, out),
        }
    }

    /// [`Codec::decode`] without copying raw frames: their payload is borrowed from `frame`. Compressed frames are
    /// decoded into a new vector.
    pub fn decode_cow<'a>(&self, frame: &'a [u8]) -> Result<Cow<'a, [u8]>, CodecError> {
        match split(frame)? {
            Body::Raw(payload) => Ok(Cow::Borrowed(payload)),
            Body::Zstd(body) => {
                let mut out = Vec::new();
                self.decompress_into(body, &mut out)?;
                Ok(Cow::Owned(out))
            }
        }
    }

    /// Runs `f` with a pooled (or, when all are busy, fresh) compressor. `None` only if no compressor could be built,
    /// which the validated configuration rules out; callers then frame the payload raw.
    fn with_encoder<R>(&self, input_len: usize, f: impl FnOnce(&mut EncoderState) -> R) -> Option<R> {
        let mut state = match self.encoders.take() {
            Some(state) => state,
            None => Box::new(EncoderState { compressor: Compressor::new(self.config).ok()?, body: Vec::new() }),
        };
        let result = f(&mut state);
        if input_len <= self.retain_limit {
            self.encoders.give(state);
        }
        Some(result)
    }

    fn decompress_into(&self, body: &[u8], out: &mut Vec<u8>) -> Result<usize, CodecError> {
        let header = inspect(body, self.max_decoded)?;
        // With a declared content size the output may not exceed it (overrunning it is malformation, as in Go); the
        // size is at most `max_decoded` here, so reserving it up front is bounded and makes one exact allocation.
        let (limit, overrun) = match header.content_size.map(usize::try_from) {
            Some(Ok(size)) => {
                out.reserve(size + DECODE_SLACK);
                (size, CodecError::Malformed)
            }
            Some(Err(_)) => return Err(CodecError::TooLarge),
            None => (self.max_decoded, CodecError::TooLarge),
        };
        let start = out.len();
        let mut decoder = self.decoders.take().unwrap_or_else(|| Box::new(Decompressor::new()));
        let result = decoder.decompress_format(FrameFormat::Magicless, body, Some(&self.decoder_dict), limit, out);
        // Literal buffers grow up to min(window, 128 KiB): only keep decoders that stayed small.
        if header.window_size <= self.retain_limit as u64 {
            self.decoders.give(decoder);
        }
        result.map_err(|e| {
            out.truncate(start);
            match e {
                zstd_rs::Error::OutputLimit => overrun,
                zstd_rs::Error::WindowTooLarge => CodecError::TooLarge,
                _ => CodecError::Malformed,
            }
        })
    }
}

impl Default for Codec {
    fn default() -> Self {
        Codec::new()
    }
}

impl fmt::Debug for Codec {
    fn fmt(&self, f: &mut fmt::Formatter<'_>) -> fmt::Result {
        f.debug_struct("Codec")
            .field("dictionary", &DICT_CHAT_V1)
            .field("level", &self.config.level)
            .field("max_decoded", &self.max_decoded)
            .field("retain_limit", &self.retain_limit)
            .field("pool", &self.pool_stats())
            .finish()
    }
}

/// Checks the header byte (Go `Codec.Decode`'s switch) and returns the body.
fn split(frame: &[u8]) -> Result<Body<'_>, CodecError> {
    let (&header, body) = frame.split_first().ok_or(CodecError::Empty)?;
    let version = header & 0x0F;
    match header >> 4 {
        CODEC_RAW if version == 0 => Ok(Body::Raw(body)),
        CODEC_ZSTD_DICT if version == DICT_CHAT_V1 => Ok(Body::Zstd(body)),
        CODEC_RAW | CODEC_ZSTD_DICT => Err(CodecError::UnknownDict),
        _ => Err(CodecError::UnknownCodec),
    }
}

/// Compresses `payload` into `out` (appending); true when it succeeded and the body is strictly shorter.
fn compress_body(compressor: &mut Compressor, dict: &EncoderDictionary, payload: &[u8], out: &mut Vec<u8>) -> bool {
    let start = out.len();
    compressor.compress(payload, Some(dict), out).is_ok() && out.len() - start < payload.len()
}

/// Validates a magicless body before any decoding work or allocation, in the order the Go codec reports errors:
/// dictionary id present or bad header → `Malformed`; declared size or window above the limit → `TooLarge`;
/// truncated blocks or trailing bytes → `Malformed`.
fn inspect(body: &[u8], max_decoded: usize) -> Result<FrameHeader, CodecError> {
    let &fhd = body.first().ok_or(CodecError::Malformed)?;
    if fhd & FHD_DICT_ID_MASK != 0 {
        // Aether frames never carry a dictionary id; the version nibble names the dictionary.
        return Err(CodecError::Malformed);
    }
    let header = FrameHeader::parse_format(body, FrameFormat::Magicless).map_err(|_| CodecError::Malformed)?;
    let limit = max_decoded as u64;
    if header.content_size.is_some_and(|size| size > limit) || (!header.single_segment && header.window_size > limit) {
        return Err(CodecError::TooLarge);
    }
    if frame_end(body, &header) != Some(body.len()) {
        return Err(CodecError::Malformed);
    }
    Ok(header)
}

/// Offset just past the frame that starts `body` (blocks, then the checksum if flagged), found by walking the 3-byte
/// block headers; `None` if the frame is truncated or uses the reserved block type.
fn frame_end(body: &[u8], header: &FrameHeader) -> Option<usize> {
    let mut at = header.header_len;
    loop {
        let block = body.get(at..at.checked_add(3)?)?;
        let word = u32::from(block[0]) | (u32::from(block[1]) << 8) | (u32::from(block[2]) << 16);
        at += 3;
        let size = (word >> 3) as usize;
        at = match (word >> 1) & 3 {
            // Raw and compressed blocks carry `size` bytes; an RLE block carries the one byte it repeats.
            0 | 2 => at.checked_add(size)?,
            1 => at + 1,
            _ => return None,
        };
        if at > body.len() {
            return None;
        }
        if word & 1 == 1 {
            break;
        }
    }
    if header.checksum {
        at = at.checked_add(4).filter(|&end| end <= body.len())?;
    }
    Some(at)
}

#[cfg(test)]
mod tests {
    use super::*;

    #[test]
    fn entropy_gate_skips_random_and_keeps_structure() {
        let mut x = 0x2545_f491_4f6c_dd1du64;
        let random: Vec<u8> = (0..4096)
            .map(|_| {
                x ^= x << 13;
                x ^= x >> 7;
                x ^= x << 17;
                (x >> 24) as u8
            })
            .collect();
        for n in [49, 64, 115, 300, 1000, 4096] {
            assert!(looks_incompressible(&random[..n]), "{n} random bytes");
        }
        let text = "hey, are we still on for dinner tonight? I can bring dessert if you want 🙂 ".repeat(8);
        assert!(!looks_incompressible(text.as_bytes()));
        assert!(!looks_incompressible(&[0u8; 500]));
        // Half structure, half random still gets a compression attempt.
        let mut mixed = text.as_bytes()[..300].to_vec();
        mixed.extend_from_slice(&random[..300]);
        assert!(!looks_incompressible(&mixed));
    }

    #[test]
    fn header_constants() {
        assert_eq!(HEADER_RAW, 0x00);
        assert_eq!(HEADER_ZSTD_CHAT_V1, 0x11);
    }

    #[test]
    fn frame_end_walks_blocks_and_checksum() {
        // FHD 0x20 (single segment, 1-byte size), size 5, raw last block of 5 bytes.
        let body = [0x20, 5, 0x29, 0, 0, b'h', b'e', b'l', b'l', b'o'];
        let header = FrameHeader::parse_format(&body, FrameFormat::Magicless).expect("valid header");
        assert_eq!(frame_end(&body, &header), Some(body.len()));
        assert_eq!(frame_end(&body[..body.len() - 1], &header), None);
        // Non-last empty raw block, then an RLE last block (1 byte), then a 4-byte checksum.
        let body = [0x24, 3, 0x00, 0, 0, 0x1B, 0, 0, b'x', 1, 2, 3, 4];
        let header = FrameHeader::parse_format(&body, FrameFormat::Magicless).expect("valid header");
        assert!(header.checksum);
        assert_eq!(frame_end(&body, &header), Some(body.len()));
        assert_eq!(frame_end(&body[..body.len() - 1], &header), None);
        // Reserved block type 3.
        let body = [0x20, 1, 0x07, 0, 0];
        let header = FrameHeader::parse_format(&body, FrameFormat::Magicless).expect("valid header");
        assert_eq!(frame_end(&body, &header), None);
    }

    #[test]
    fn embedded_dictionary_prepares_at_every_level() {
        let dict = Dictionary::new(CHAT_V1, DictionaryFormat::Zstd).expect("chat_v1 parses");
        assert_eq!(dict.id(), 1);
        assert!(dict.has_entropy_tables());
        for level in MIN_LEVEL..=MAX_LEVEL {
            assert!(EncoderDictionary::new(&dict, level).is_ok(), "level {level}");
        }
        assert!(DecoderDictionary::new(dict).is_ok());
    }

    #[test]
    fn retain_limit_bounds_pooled_contexts() {
        let codec =
            Codec::with_options(CodecOptions { retain_limit: 1024, ..CodecOptions::default() }).expect("valid options");
        let small = b"hello hello hello hello hello hello hello hello hello hello".repeat(4);
        let large = b"hello hello hello hello hello hello hello hello hello hello".repeat(100);
        let frame = codec.encode(&small);
        assert_eq!(codec.pool_stats(), PoolStats { idle_encoders: 1, idle_decoders: 0 });
        assert_eq!(codec.decode(&frame).as_deref(), Ok(&small[..]));
        assert_eq!(codec.pool_stats(), PoolStats { idle_encoders: 1, idle_decoders: 1 });
        // Large payloads use the pooled context once more and then drop it.
        let frame = codec.encode(&large);
        assert_eq!(codec.pool_stats().idle_encoders, 0);
        assert_eq!(codec.decode(&frame).as_deref(), Ok(&large[..]));
        assert_eq!(codec.pool_stats().idle_decoders, 0);
    }
}
