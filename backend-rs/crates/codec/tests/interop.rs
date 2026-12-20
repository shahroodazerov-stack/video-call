//! Wire interoperability with the Go gateway and the Android client: golden frames, the contract's vectors (§2, §12)
//! and the Rust counterparts of `backend/internal/codec/{codec_test.go,golden_test.go}`.

mod common;

use aether_codec::{
    CODEC_ZSTD_DICT, Codec, CodecOptions, DEFAULT_LEVEL, HEADER_RAW, HEADER_ZSTD_CHAT_V1, MAX_LEVEL, MIN_COMPRESS_SIZE,
    MIN_LEVEL, chat_v1_dictionary, encode_raw,
};
use common::{append_uvarint, bursts, fixture, fixture_path, golden_pairs, golden_payloads};
use sha2::{Digest, Sha256};

/// Framed size of all 400 chat bursts encoded by the Go gateway (`TestChatBurstsRoundTripAndSave`: "65167 -> 33620
/// bytes (48.4% saved)", klauspost/compress v1.20.2 at `SpeedBetterCompression`).
const GO_FRAMED_BURSTS: usize = 33_620;
/// Raw size of all 400 chat bursts.
const RAW_BURSTS: usize = 65_167;

fn hex(bytes: &[u8]) -> String {
    bytes.iter().map(|b| format!("{b:02x}")).collect()
}

/// `TestEmbeddedDictionaryHeader` plus the contract's size and digest (§2.3).
#[test]
fn embedded_dictionary_is_chat_v1() {
    let dict = chat_v1_dictionary();
    assert_eq!(dict.len(), 32_922);
    assert_eq!(u32::from_le_bytes([dict[0], dict[1], dict[2], dict[3]]), 0xEC30_A437, "zstd dictionary magic");
    assert_eq!(u32::from_le_bytes([dict[4], dict[5], dict[6], dict[7]]), 1, "dictionary id");
    assert_eq!(hex(&Sha256::digest(dict)), "9727139e231459ecda8f5bd89282ac1abfc484cca9d699ebe5481cfc6ba8bb47");
}

#[test]
fn fixtures_match_the_contract() {
    for (name, len, digest) in [
        ("chat_bursts_v1.bin", 65_842, "8404c0e3128afc4d59b05e680348320c31e900b6a9e8bce8237980745346e6e3"),
        ("go_frames_v1.bin", 1_938, "68e0522b74d4c51c79882444996f9ade6d6ef43dcd4c799254d3e264a162d2a4"),
        ("libzstd_frame.bin", 35, "4ffacad96f00afaf10d209af40c6ae614ead292d11d526f1c22df013b4c852ac"),
    ] {
        let bytes = fixture(name);
        assert_eq!(bytes.len(), len, "{name}");
        assert_eq!(hex(&Sha256::digest(&bytes)), digest, "{name}");
    }
    let bursts = bursts();
    assert_eq!(bursts.len(), 400);
    assert_eq!(bursts.iter().map(Vec::len).sum::<usize>(), RAW_BURSTS);
}

/// `TestGoldenInteropFrames` (Rust form): every Go golden frame decodes to its payload, compressed iff the payload is
/// above the threshold, and this codec makes the same raw/compressed decision for the same payloads.
#[test]
fn decodes_go_golden_frames() {
    let codec = Codec::new();
    let pairs = golden_pairs("go_frames_v1.bin");
    assert_eq!(pairs.len(), 11);
    let payloads = golden_payloads();
    let sizes: Vec<(usize, usize)> = pairs.iter().map(|(p, f)| (p.len(), f.len())).collect();
    assert_eq!(
        sizes,
        [
            (4, 5),
            (48, 49),
            (50, 15),
            (143, 61),
            (185, 97),
            (246, 80),
            (133, 73),
            (93, 53),
            (84, 38),
            (163, 90),
            (134, 66)
        ]
    );
    for (i, ((payload, frame), expected)) in pairs.iter().zip(&payloads).enumerate() {
        assert_eq!(payload, expected, "golden payload {i}");
        assert_eq!(codec.decode(frame).as_ref(), Ok(payload), "golden frame {i}");
        let go_compressed = frame[0] >> 4 == CODEC_ZSTD_DICT;
        assert_eq!(go_compressed, payload.len() > MIN_COMPRESS_SIZE, "golden frame {i} header {:#04x}", frame[0]);
        let ours = codec.encode(payload);
        assert_eq!(ours[0], frame[0], "same raw/compressed decision for golden payload {i}");
        if !go_compressed {
            assert_eq!(ours, *frame, "raw frames are byte-identical");
        }
    }
    // Contract §2.2 example: Go frames "ab" x 25 as `11 20 32 4d 00 00 ...`.
    assert_eq!(&pairs[2].1[..6], &[0x11, 0x20, 0x32, 0x4d, 0x00, 0x00]);
}

/// `TestDecodesLibzstdFrame`: a frame produced by reference libzstd (level 19, magicless, no dict id, no checksum),
/// the library and settings zstd-jni uses on Android.
#[test]
fn decodes_libzstd_frame() {
    let frame = fixture("libzstd_frame.bin");
    assert_eq!(&frame[..4], &[0x11, 0x20, 0x44, 0xed]);
    let payload = Codec::new().decode(&frame).expect("libzstd frame decodes");
    assert_eq!(payload.len(), 68);
    assert_eq!(
        String::from_utf8(payload).expect("utf-8"),
        "hey! running a bit late, be there in 10 min. sorry 😅 see you soon"
    );
}

/// Rust golden frames for the Go golden payloads. They were checked at commit time to decode with reference libzstd
/// 1.5.5 in magicless mode (as zstd-jni does on Android) and with the Go codec (klauspost/compress v1.20.2); the
/// byte-equality check flags any encoder drift (e.g. a zstd-rs upgrade) so that cross-check is redone. Regenerate
/// with `AETHER_UPDATE_GOLDEN=1 cargo test -p aether-codec --test interop rust_golden_frames`.
#[test]
fn rust_golden_frames_are_stable() {
    let codec = Codec::new();
    let mut got = Vec::new();
    for payload in golden_payloads() {
        append_uvarint(&mut got, payload.len() as u64);
        got.extend_from_slice(&payload);
        let frame = codec.encode(&payload);
        append_uvarint(&mut got, frame.len() as u64);
        got.extend_from_slice(&frame);
    }
    if std::env::var("AETHER_UPDATE_GOLDEN").as_deref() == Ok("1") {
        std::fs::write(fixture_path("rust_frames_v1.bin"), &got).expect("write golden file");
    }
    assert!(got == fixture("rust_frames_v1.bin"), "Rust encoder output drifted from testdata/rust_frames_v1.bin");
    for (i, (payload, frame)) in golden_pairs("rust_frames_v1.bin").iter().enumerate() {
        assert_eq!(codec.decode(frame).as_ref(), Ok(payload), "rust golden frame {i}");
        assert_eq!(frame[0] == HEADER_ZSTD_CHAT_V1, payload.len() > MIN_COMPRESS_SIZE, "rust golden frame {i}");
    }
}

/// `TestSmallPayloadsAreRaw`.
#[test]
fn small_payloads_are_raw() {
    let codec = Codec::new();
    for n in [0, 1, 47, 48] {
        let payload = vec![b'a'; n];
        let frame = codec.encode(&payload);
        assert_eq!(frame[0], HEADER_RAW, "{n} bytes");
        assert_eq!(&frame[1..], &payload[..]);
        assert_eq!(frame, encode_raw(&payload));
        assert_eq!(codec.decode(&frame), Ok(payload));
    }
    // The fast path never touches the compressor pool.
    assert_eq!(codec.pool_stats().idle_encoders, 0);
    assert_eq!(codec.encode(&[b'a'; 49])[0], HEADER_ZSTD_CHAT_V1);
    assert_eq!(codec.pool_stats().idle_encoders, 1);
}

/// `TestIncompressiblePayloadFallsBackToRaw`: 300 high-entropy (LCG) bytes are framed raw.
#[test]
fn incompressible_payload_falls_back_to_raw() {
    let mut x: u32 = 1;
    let payload: Vec<u8> = (0..300)
        .map(|_| {
            x = x.wrapping_mul(1_664_525).wrapping_add(1_013_904_223);
            (x >> 24) as u8
        })
        .collect();
    let codec = Codec::new();
    let frame = codec.encode(&payload);
    assert_eq!(frame[0], HEADER_RAW);
    assert_eq!(&frame[1..], &payload[..]);
    let mut out = vec![9, 9];
    assert_eq!(codec.encode_into(&payload, &mut out), 301);
    assert_eq!(&out[..2], &[9, 9]);
    assert_eq!(&out[2..], &frame[..]);
}

/// `TestChatBurstsRoundTripAndSave` plus the ratio comparison with the Go encoder: at least 46 % saved (the contract
/// bar), and no more bytes than Go puts on the wire for the same 400 payloads.
#[test]
fn chat_bursts_round_trip_and_save() {
    let codec = Codec::new();
    assert_eq!(codec.level(), DEFAULT_LEVEL);
    let mut framed = 0;
    for burst in bursts() {
        let frame = codec.encode(&burst);
        assert_eq!(codec.decode(&frame), Ok(burst));
        framed += frame.len();
    }
    let saved_permille = 1000 - framed * 1000 / RAW_BURSTS;
    assert!(saved_permille >= 460, "{RAW_BURSTS} -> {framed} bytes ({saved_permille}‰ saved) is below 46 %");
    assert!(framed <= GO_FRAMED_BURSTS, "{framed} framed bytes; the Go gateway needs {GO_FRAMED_BURSTS}");
}

/// Every accepted level round-trips the corpus and clears the 46 % bar.
#[test]
fn every_level_round_trips_and_saves() {
    let bursts = bursts();
    for level in MIN_LEVEL..=MAX_LEVEL {
        let codec = Codec::with_options(CodecOptions { level, ..CodecOptions::default() }).expect("valid level");
        let mut framed = 0;
        for burst in &bursts {
            let frame = codec.encode(burst);
            assert_eq!(codec.decode(&frame).as_ref(), Ok(burst), "level {level}");
            framed += frame.len();
        }
        assert!(framed * 100 <= RAW_BURSTS * 54, "level {level}: {RAW_BURSTS} -> {framed} bytes");
    }
}

/// `TestFrameLayoutIsMagiclessWithoutDictID`, plus what the Android decoder requires: Frame_Content_Size present and
/// equal to the payload length (1-byte form below 256 bytes, 2-byte `size - 256` form above, both single-segment).
#[test]
fn frame_layout_is_magicless_without_dict_id_with_content_size() {
    let codec = Codec::new();
    let first = &bursts()[0];
    let frame = codec.encode(first);
    assert_eq!(frame[0], HEADER_ZSTD_CHAT_V1);
    assert_eq!(frame[1] & 0x03, 0, "dictionary id flag");
    assert_eq!(frame[1] & 0x04, 0, "checksum flag");
    assert_ne!(u32::from_le_bytes([frame[1], frame[2], frame[3], frame[4]]), 0xFD2F_B528, "zstd magic");
    for burst in bursts() {
        let frame = codec.encode(&burst);
        if frame[0] != HEADER_ZSTD_CHAT_V1 {
            continue;
        }
        let fhd = frame[1];
        if burst.len() < 256 {
            assert_eq!(fhd, 0x20);
            assert_eq!(usize::from(frame[2]), burst.len());
        } else {
            assert_eq!(fhd, 0x60);
            assert_eq!(usize::from(u16::from_le_bytes([frame[2], frame[3]])) + 256, burst.len());
        }
    }
    // The contract's 50-byte example starts `11 20 32` (single segment, content size 50) here too.
    assert_eq!(&codec.encode(&b"ab".repeat(25))[..3], &[0x11, 0x20, 0x32]);
}

#[test]
fn round_trips_sizes_and_shapes() {
    let codec = Codec::new();
    let text = bursts().concat();
    let mut sizes: Vec<usize> = (0..=600).collect();
    sizes.extend([1023, 1024, 4096, 65_535, 65_536, 65_791, 65_792, 200 << 10, 1 << 20]);
    for n in sizes {
        let payload: Vec<u8> = text.iter().copied().cycle().take(n).collect();
        let frame = codec.encode(&payload);
        assert!(frame.len() <= payload.len() + 1);
        assert_eq!(frame[0] == HEADER_ZSTD_CHAT_V1, frame.len() < payload.len() + 1, "{n} bytes");
        let decoded = codec.decode(&frame).expect("round trip");
        assert_eq!(decoded, payload, "{n} bytes");
        // One exact allocation for decoded compressed frames (content size + a small decoder slack).
        assert!(decoded.capacity() <= decoded.len() + 64, "{n} bytes: capacity {}", decoded.capacity());
        let mut appended = b"prefix".to_vec();
        assert_eq!(codec.encode_into(&payload, &mut appended), frame.len());
        assert_eq!(&appended[6..], &frame[..], "encode_into matches encode for {n} bytes");
        let mut out = b"xy".to_vec();
        assert_eq!(codec.decode_into(&frame, &mut out), Ok(n));
        assert_eq!(&out[2..], &payload[..]);
    }
    // Constant runs compress to a handful of bytes.
    let zeros = vec![0u8; 100_000];
    let frame = codec.encode(&zeros);
    assert!(frame.len() < 64, "{} bytes", frame.len());
    assert_eq!(codec.decode(&frame), Ok(zeros));
}

#[test]
fn decode_cow_borrows_raw_payloads() {
    let codec = Codec::new();
    let raw = encode_raw(b"short payload");
    match codec.decode_cow(&raw) {
        Ok(std::borrow::Cow::Borrowed(payload)) => assert_eq!(payload, b"short payload"),
        other => panic!("raw frame should be borrowed: {other:?}"),
    }
    let payload = bursts()[1].clone();
    let frame = codec.encode(&payload);
    assert_eq!(frame[0], HEADER_ZSTD_CHAT_V1);
    match codec.decode_cow(&frame) {
        Ok(std::borrow::Cow::Owned(decoded)) => assert_eq!(decoded, payload),
        other => panic!("compressed frame should be owned: {other:?}"),
    }
}

/// Frames from the Go codec, libzstd and this crate decode identically through the process-wide codec.
#[test]
fn shared_codec_decodes_every_source() {
    let codec = Codec::shared();
    assert!(std::ptr::eq(codec, Codec::shared()));
    for name in ["go_frames_v1.bin", "rust_frames_v1.bin"] {
        for (payload, frame) in golden_pairs(name) {
            assert_eq!(codec.decode(&frame), Ok(payload));
        }
    }
    assert_eq!(codec.decode(&fixture("libzstd_frame.bin")).map(|p| p.len()), Ok(68));
}

/// `TestConcurrentUse`: 8 threads round-trip all bursts through one codec; the pools stay within their capacity.
#[test]
fn concurrent_use() {
    fn assert_send_sync<T: Send + Sync>() {}
    assert_send_sync::<Codec>();
    let codec = Codec::new();
    let bursts = bursts();
    std::thread::scope(|scope| {
        for worker in 0..8 {
            let (codec, bursts) = (&codec, &bursts);
            scope.spawn(move || {
                for burst in bursts.iter().skip(worker).step_by(8) {
                    let frame = codec.encode(burst);
                    assert_eq!(codec.decode(&frame).as_ref(), Ok(burst));
                }
            });
        }
    });
    let stats = codec.pool_stats();
    assert!(stats.idle_encoders <= aether_codec::DEFAULT_POOL_CAPACITY && stats.idle_encoders >= 1, "{stats:?}");
    assert!(stats.idle_decoders <= aether_codec::DEFAULT_POOL_CAPACITY && stats.idle_decoders >= 1, "{stats:?}");
}

#[test]
fn options_are_validated() {
    for level in [0, -1, 23, i32::MIN, i32::MAX] {
        assert_eq!(
            Codec::with_options(CodecOptions { level, ..CodecOptions::default() }).map(|c| c.level()),
            Err(aether_codec::InvalidLevel(level))
        );
    }
    let codec = Codec::with_limit(1234);
    assert_eq!((codec.max_decoded(), codec.level()), (1234, DEFAULT_LEVEL));
    let codec = Codec::with_options(CodecOptions { pool_capacity: 0, ..CodecOptions::default() }).expect("valid");
    let payload = &bursts()[3];
    assert_eq!(codec.decode(&codec.encode(payload)).as_ref(), Ok(payload));
    assert_eq!(codec.pool_stats(), aether_codec::PoolStats { idle_encoders: 0, idle_decoders: 0 });
    assert_eq!(Codec::default().max_decoded(), aether_codec::DEFAULT_MAX_DECODED);
    assert!(format!("{codec:?}").contains("level: 3"));
}
