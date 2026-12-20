//! Compression ratio and cost of typical relay frames (`cargo run --release -p aether-codec --example ratio`).
#![allow(clippy::print_stdout, clippy::unwrap_used)]
use aether_codec::Codec;
use std::time::Instant;

fn main() {
    let c = Codec::shared();
    let mut seed = 0x9e3779b97f4a7c15u64;
    let mut rnd = |n: usize| {
        (0..n)
            .map(|_| {
                seed ^= seed << 13;
                seed ^= seed >> 7;
                seed ^= seed << 17;
                seed as u8
            })
            .collect::<Vec<u8>>()
    };
    for ct in [64usize, 256, 1024, 4096] {
        // ServerFrame{seq, deliver{id(16), sender(16), sender_device, ts, ciphertext}} shape.
        let mut p = vec![0x08, 0x2a, 0x12];
        let mut inner = vec![0x0a, 16];
        inner.extend(rnd(16));
        inner.extend([0x12, 16]);
        inner.extend(rnd(16));
        inner.extend([0x18, 1, 0x20, 0x90, 0xd0, 0x87, 0xa1, 0xb4, 0x33]);
        inner.push(0x2a);
        let mut l = ct;
        while l >= 0x80 {
            inner.push((l as u8) | 0x80);
            l >>= 7;
        }
        inner.push(l as u8);
        inner.extend(rnd(ct));
        let mut l = inner.len();
        while l >= 0x80 {
            p.push((l as u8) | 0x80);
            l >>= 7;
        }
        p.push(l as u8);
        p.extend(inner);
        let n = 20_000;
        let t = Instant::now();
        let mut size = 0;
        for _ in 0..n {
            size = c.encode(&p).len();
        }
        let per = t.elapsed() / n;
        println!(
            "payload {:5} B -> frame {:5} B ({:+} B)  {:?}/encode",
            p.len(),
            size,
            size as i64 - p.len() as i64 - 1,
            per
        );
    }
}
