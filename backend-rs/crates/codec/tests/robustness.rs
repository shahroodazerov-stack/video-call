//! Hostile input: the contract's rejection vectors (`TestRejectsBadFrames`, `TestDecodedSizeLimit`), zip bombs with
//! and without a declared size, Go-parity edge cases, and fuzz-style random/mutated frames that must never panic.

mod common;

use aether_codec::{Codec, CodecError, DEFAULT_MAX_DECODED, HEADER_ZSTD_CHAT_V1};
use common::{Rng, bursts};
use zstd_rs::{CompressionConfig, Compressor, Dictionary, DictionaryFormat, EncoderDictionary, FrameFormat};

/// Block header word: `last | type << 1 | size << 3` (type 0 raw, 1 RLE, 2 compressed).
fn block(last: bool, kind: u32, size: usize) -> [u8; 3] {
    let word = u32::from(last) | (kind << 1) | ((size as u32) << 3);
    let b = word.to_le_bytes();
    [b[0], b[1], b[2]]
}

/// `0x11` + a magicless frame with no content size and a 128 KiB window, made of `blocks` RLE blocks of 128 KiB.
fn rle_frame_without_size(blocks: usize) -> Vec<u8> {
    let mut frame = vec![HEADER_ZSTD_CHAT_V1, 0x00, (17 - 10) << 3];
    for i in 0..blocks {
        frame.extend_from_slice(&block(i + 1 == blocks, 1, 128 << 10));
        frame.push(b'z');
    }
    frame
}

/// `TestRejectsBadFrames`.
#[test]
fn rejects_bad_frames() {
    let codec = Codec::new();
    let cases: [(&str, &[u8], CodecError); 7] = [
        ("empty", &[], CodecError::Empty),
        ("unknown codec", &[0x70, 1, 2], CodecError::UnknownCodec),
        ("unknown dict", &[0x1F, 0x20, 0x00], CodecError::UnknownDict),
        ("raw with dict", &[0x01, b'a'], CodecError::UnknownDict),
        ("truncated zstd", &[0x11], CodecError::Malformed),
        ("garbage zstd", &[0x11, 0x20, 0x44, 0xFF, 0xFF, 0xFF], CodecError::Malformed),
        ("dict id present", &[0x11, 0x21, 0x01, 0x44], CodecError::Malformed),
    ];
    for (name, frame, want) in cases {
        assert_eq!(codec.decode(frame), Err(want), "{name}");
        assert_eq!(codec.decode_cow(frame).map(|p| p.len()), Err(want), "{name}");
    }
}

/// The header byte table of contract §2.1, exhaustively.
#[test]
fn header_byte_table() {
    let codec = Codec::new();
    let body = &codec.encode(&bursts()[0])[1..];
    for header in 0..=255u8 {
        let mut frame = vec![header];
        frame.extend_from_slice(body);
        let got = codec.decode(&frame).map(|_| ());
        let want = match header {
            0x00 | 0x11 => Ok(()),
            0x01..=0x1F => Err(CodecError::UnknownDict),
            _ => Err(CodecError::UnknownCodec),
        };
        assert_eq!(got, want, "header {header:#04x}");
    }
    assert_eq!(codec.decode(&[0x00]), Ok(Vec::new()), "empty raw payload");
}

/// `TestDecodedSizeLimit`: a 10 500-byte payload is rejected by a codec limited to 1 024 bytes.
#[test]
fn decoded_size_limit() {
    let frame = Codec::new().encode(&b"haha ok see you soon ".repeat(500));
    assert_eq!(frame[0], HEADER_ZSTD_CHAT_V1);
    let small = Codec::with_limit(1024);
    assert_eq!(small.decode(&frame), Err(CodecError::TooLarge));
    // Exactly at the limit is accepted.
    let at_limit = Codec::new().encode(&b"haha ok see you soon ".repeat(49)[..1024]);
    assert_eq!(small.decode(&at_limit).map(|p| p.len()), Ok(1024));
    // Raw frames are not subject to the limit (Go parity: their size is bounded by the transport).
    assert_eq!(small.decode(&aether_codec::encode_raw(&[7; 4096])).map(|p| p.len()), Ok(4096));
}

/// A 4 MiB + 1 byte bomb compresses to ~150 bytes; its declared size is rejected before any output is allocated.
#[test]
fn declared_size_bomb_fails_without_allocating() {
    let codec = Codec::new();
    let bomb = codec.encode(&vec![b'a'; DEFAULT_MAX_DECODED + 1]);
    assert_eq!(bomb[0], HEADER_ZSTD_CHAT_V1);
    assert!(bomb.len() < 1024, "{} bytes", bomb.len());
    let mut out = Vec::new();
    assert_eq!(codec.decode_into(&bomb, &mut out), Err(CodecError::TooLarge));
    assert_eq!(out.capacity(), 0, "nothing was allocated for the rejected payload");
    // A payload of exactly the limit still decodes.
    let full = codec.encode(&vec![b'a'; DEFAULT_MAX_DECODED]);
    assert_eq!(codec.decode(&full).map(|p| p.len()), Ok(DEFAULT_MAX_DECODED));
}

/// Without a declared size the limit is enforced while decoding: output never grows past it.
#[test]
fn undeclared_size_bomb_is_bounded_while_decoding() {
    let codec = Codec::new();
    // 32 x 128 KiB = exactly 4 MiB: accepted, like Go.
    let full = rle_frame_without_size(32);
    assert_eq!(codec.decode(&full).map(|p| p.len()), Ok(DEFAULT_MAX_DECODED));
    // A 33rd block crosses the limit; decoding stops there.
    let bomb = rle_frame_without_size(33);
    let mut out = Vec::new();
    assert_eq!(codec.decode_into(&bomb, &mut out), Err(CodecError::TooLarge));
    assert!(out.is_empty());
    assert!(out.capacity() <= DEFAULT_MAX_DECODED + (256 << 10), "capacity {}", out.capacity());
    // 4 097 blocks would expand a 16 KiB frame to 512 MiB; a 256 KiB-limited codec stops at its third block.
    let huge = rle_frame_without_size(4097);
    let small = Codec::with_limit(256 << 10);
    let mut out = Vec::new();
    assert_eq!(small.decode_into(&huge, &mut out), Err(CodecError::TooLarge));
    assert!(out.capacity() <= 512 << 10, "capacity {}", out.capacity());
}

/// Go (klauspost) rejects windows above its decoded-size limit as too large, whatever the content.
#[test]
fn window_above_limit_is_too_large() {
    let codec = Codec::new();
    for (window_log, want) in [(22u8, Ok(10)), (23, Err(CodecError::TooLarge)), (30, Err(CodecError::TooLarge))] {
        let mut frame = vec![HEADER_ZSTD_CHAT_V1, 0x00, (window_log - 10) << 3];
        frame.extend_from_slice(&block(true, 1, 10));
        frame.push(b'w');
        assert_eq!(codec.decode(&frame).map(|p| p.len()), want, "window 2^{window_log}");
    }
    let small = Codec::with_limit(1 << 20);
    let mut frame = vec![HEADER_ZSTD_CHAT_V1, 0x00, (21 - 10) << 3];
    frame.extend_from_slice(&block(true, 0, 3));
    frame.extend_from_slice(b"abc");
    assert_eq!(small.decode(&frame), Err(CodecError::TooLarge));
}

#[test]
fn content_size_must_match() {
    let codec = Codec::new();
    // Declares 5 bytes, carries 10 (stops at the declared size: malformed, not "too large").
    let mut over = vec![HEADER_ZSTD_CHAT_V1, 0x20, 5];
    over.extend_from_slice(&block(true, 0, 10));
    over.extend_from_slice(b"0123456789");
    assert_eq!(codec.decode(&over), Err(CodecError::Malformed));
    // Declares 10 bytes, carries 5.
    let mut under = vec![HEADER_ZSTD_CHAT_V1, 0x20, 10];
    under.extend_from_slice(&block(true, 0, 5));
    under.extend_from_slice(b"01234");
    assert_eq!(codec.decode(&under), Err(CodecError::Malformed));
    // Declares and carries 0 bytes: a valid empty payload.
    let mut empty = vec![HEADER_ZSTD_CHAT_V1, 0x20, 0];
    empty.extend_from_slice(&block(true, 0, 0));
    assert_eq!(codec.decode(&empty), Ok(Vec::new()));
}

#[test]
fn trailing_bytes_and_truncation_are_malformed() {
    let codec = Codec::new();
    let payload = bursts()[5].clone();
    let frame = codec.encode(&payload);
    assert_eq!(frame[0], HEADER_ZSTD_CHAT_V1);
    for cut in 1..frame.len() {
        assert_eq!(codec.decode(&frame[..cut]), Err(CodecError::Malformed), "truncated to {cut} bytes");
    }
    let mut trailing = frame.clone();
    trailing.push(0);
    assert_eq!(codec.decode(&trailing), Err(CodecError::Malformed));
    // A second, valid magicless frame after the first is trailing data too.
    let mut doubled = frame.clone();
    doubled.extend_from_slice(&frame[1..]);
    assert_eq!(codec.decode(&doubled), Err(CodecError::Malformed));
    // Reserved Frame_Header_Descriptor bit.
    let mut reserved = frame.clone();
    reserved[1] |= 0x08;
    assert_eq!(codec.decode(&reserved), Err(CodecError::Malformed));
}

/// Frames with a content checksum (which Go and libzstd verify) are accepted when the checksum matches.
#[test]
fn content_checksum_is_verified() {
    let dict = Dictionary::new(aether_codec::chat_v1_dictionary(), DictionaryFormat::Zstd).expect("dictionary");
    let prepared = EncoderDictionary::new(&dict, 3).expect("prepared");
    let config = CompressionConfig {
        checksum: true,
        dict_id: false,
        content_size: true,
        format: FrameFormat::Magicless,
        ..CompressionConfig::DEFAULT
    };
    let payload = bursts()[7].clone();
    let mut frame = vec![HEADER_ZSTD_CHAT_V1];
    Compressor::new(config).expect("compressor").compress(&payload, Some(&prepared), &mut frame).expect("compress");
    assert_eq!(frame[1] & 0x04, 0x04);
    let codec = Codec::new();
    assert_eq!(codec.decode(&frame), Ok(payload));
    let last = frame.len() - 1;
    frame[last] ^= 0x01;
    assert_eq!(codec.decode(&frame), Err(CodecError::Malformed));
}

/// Decode results through every entry point agree, and failed `decode_into` calls leave the buffer untouched.
fn check_decode(codec: &Codec, frame: &[u8]) -> Result<usize, CodecError> {
    let mut out = vec![0xA5; 3];
    let appended = codec.decode_into(frame, &mut out);
    match appended {
        Ok(n) => {
            assert_eq!(out.len(), 3 + n);
            assert_eq!(codec.decode(frame).as_deref(), Ok(&out[3..]));
            assert_eq!(codec.decode_cow(frame).as_deref(), Ok(&out[3..]));
            if frame.first().is_some_and(|&h| h == HEADER_ZSTD_CHAT_V1) {
                assert!(n <= codec.max_decoded());
            }
        }
        Err(e) => {
            assert_eq!(out, [0xA5; 3]);
            assert_eq!(codec.decode(frame), Err(e));
            assert_eq!(codec.decode_cow(frame).map(|p| p.len()), Err(e));
        }
    }
    appended
}

/// Fuzz-style: random bytes and mutated valid frames never panic, never exceed the limit, and the entry points agree.
#[test]
fn random_and_mutated_frames_never_panic() {
    let codecs = [Codec::new(), Codec::with_limit(1024)];
    let mut rng = Rng::new(0x5EED_C0DE_CAFE_F00D);
    let frames: Vec<Vec<u8>> = bursts().iter().map(|b| codecs[0].encode(b)).filter(|f| f[0] == 0x11).collect();
    let mut accepted = 0;
    for i in 0..40_000 {
        let frame = match i % 4 {
            // Pure noise behind a zstd header.
            0 => {
                let len = rng.below(400);
                let mut f = rng.bytes(len);
                f.insert(0, HEADER_ZSTD_CHAT_V1);
                f
            }
            // Noise with a plausible single-segment descriptor and size.
            1 => {
                let mut f = vec![HEADER_ZSTD_CHAT_V1, 0x20 | (rng.next_u64() as u8 & 0xC4), rng.next_u64() as u8];
                let len = rng.below(300);
                f.extend(rng.bytes(len));
                f
            }
            // Bit flips, byte overwrites and truncation of a valid frame.
            2 => {
                let mut f = frames[rng.below(frames.len())].clone();
                for _ in 0..1 + rng.below(4) {
                    let at = 1 + rng.below(f.len() - 1);
                    if rng.below(2) == 0 {
                        f[at] ^= 1 << rng.below(8);
                    } else {
                        f[at] = rng.next_u64() as u8;
                    }
                }
                if rng.below(4) == 0 {
                    f.truncate(1 + rng.below(f.len() - 1));
                }
                f
            }
            // Splices of two valid frames, byte insertion and deletion.
            _ => {
                let a = &frames[rng.below(frames.len())];
                let b = &frames[rng.below(frames.len())];
                let cut = 1 + rng.below(a.len() - 1);
                let mut f = a[..cut].to_vec();
                f.extend_from_slice(&b[1 + rng.below(b.len() - 1)..]);
                let at = 1 + rng.below(f.len());
                if rng.below(2) == 0 {
                    f.insert(at.min(f.len()), rng.next_u64() as u8);
                } else if at < f.len() {
                    f.remove(at);
                }
                f
            }
        };
        for codec in &codecs {
            if check_decode(codec, &frame).is_ok() {
                accepted += 1;
            }
        }
    }
    // Mutations mostly break frames, but some (e.g. flips inside literals) still decode; both paths were exercised.
    assert!(accepted > 0 && accepted < 80_000, "accepted {accepted}");
    // Arbitrary header bytes and lengths, including empty frames.
    for _ in 0..20_000 {
        let len = rng.below(64);
        let frame = rng.bytes(len);
        for codec in &codecs {
            let _ = check_decode(codec, &frame);
        }
    }
}

/// Fuzz-style encoder round trips over random, low-entropy and text-like payloads.
#[test]
fn random_payloads_round_trip() {
    let codec = Codec::new();
    let mut rng = Rng::new(42);
    let text = bursts().concat();
    for i in 0..3_000 {
        let len = rng.below(2048);
        let payload = match i % 3 {
            0 => rng.bytes(len),
            1 => (0..len).map(|_| b"ab \n"[rng.below(4)]).collect(),
            _ => {
                let start = rng.below(text.len() - len);
                text[start..start + len].to_vec()
            }
        };
        let frame = codec.encode(&payload);
        assert!(frame.len() <= payload.len() + 1);
        assert_eq!(codec.decode(&frame), Ok(payload));
    }
}
