//! Fixture helpers shared by the integration tests.

#![allow(dead_code)]

use std::path::PathBuf;

/// Path of a file in `testdata/`.
pub fn fixture_path(name: &str) -> PathBuf {
    PathBuf::from(env!("CARGO_MANIFEST_DIR")).join("testdata").join(name)
}

/// Contents of a file in `testdata/`.
pub fn fixture(name: &str) -> Vec<u8> {
    let path = fixture_path(name);
    std::fs::read(&path).unwrap_or_else(|e| panic!("read {}: {e}", path.display()))
}

/// Go's `binary.Uvarint`.
pub fn uvarint(b: &[u8]) -> (usize, usize) {
    let mut value = 0u64;
    for (i, &byte) in b.iter().enumerate().take(10) {
        value |= u64::from(byte & 0x7F) << (7 * i);
        if byte < 0x80 {
            return (usize::try_from(value).expect("fixture length fits usize"), i + 1);
        }
    }
    panic!("bad uvarint in fixture")
}

/// Go's `binary.AppendUvarint`.
pub fn append_uvarint(out: &mut Vec<u8>, mut value: u64) {
    while value >= 0x80 {
        out.push((value as u8) | 0x80);
        value >>= 7;
    }
    out.push(value as u8);
}

/// Splits a concatenation of `uvarint(len) ‖ bytes` records.
pub fn records(mut raw: &[u8]) -> Vec<Vec<u8>> {
    let mut out = Vec::new();
    while !raw.is_empty() {
        let (n, k) = uvarint(raw);
        out.push(raw[k..k + n].to_vec());
        raw = &raw[k + n..];
    }
    out
}

/// The 400 chat payloads of `chat_bursts_v1.bin` (47..393 bytes, 65 167 bytes in total).
pub fn bursts() -> Vec<Vec<u8>> {
    records(&fixture("chat_bursts_v1.bin"))
}

/// `(payload, frame)` pairs of a golden file (`go_frames_v1.bin`, `rust_frames_v1.bin`).
pub fn golden_pairs(name: &str) -> Vec<(Vec<u8>, Vec<u8>)> {
    let mut items = records(&fixture(name)).into_iter();
    let mut pairs = Vec::new();
    while let (Some(payload), Some(frame)) = (items.next(), items.next()) {
        pairs.push((payload, frame));
    }
    pairs
}

/// The payloads of Go's `TestGoldenInteropFrames`: "ping", 48 × 0x2a, "ab" × 25, then the first 8 chat bursts.
pub fn golden_payloads() -> Vec<Vec<u8>> {
    let mut payloads = vec![b"ping".to_vec(), vec![0x2a; 48], b"ab".repeat(25)];
    payloads.extend(bursts().into_iter().take(8));
    payloads
}

/// Deterministic xorshift64* generator for fuzz-style tests.
pub struct Rng(u64);

impl Rng {
    pub fn new(seed: u64) -> Rng {
        Rng(seed | 1)
    }

    pub fn next_u64(&mut self) -> u64 {
        self.0 ^= self.0 >> 12;
        self.0 ^= self.0 << 25;
        self.0 ^= self.0 >> 27;
        self.0.wrapping_mul(0x2545_F491_4F6C_DD1D)
    }

    /// Uniform-ish value in `0..bound` (`bound > 0`).
    pub fn below(&mut self, bound: usize) -> usize {
        (self.next_u64() % bound as u64) as usize
    }

    pub fn bytes(&mut self, n: usize) -> Vec<u8> {
        (0..n).map(|_| self.next_u64() as u8).collect()
    }
}
