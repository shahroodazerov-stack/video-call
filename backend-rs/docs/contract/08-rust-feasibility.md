# 08 — Pure-Rust feasibility: crate selection, measured

Status: research complete, decision-ready. Every number below was **measured** in this session with
throwaway probes (scratch: `/tmp/claude-0/s/843552072109/scratchpad/rustprobe/*`, not committed; the
load-bearing code is reproduced in this document so the scratch directory may be deleted).

Toolchain: `rustc 1.97.0 (2d8144b78 2026-07-07)`, `cargo 1.97.0`, Go `1.26` for baselines/cross-checks.
Every crate version listed as "verified" compiled and ran with this toolchain.

---

## 0. TL;DR — decisions

| # | Question | Decision | Evidence (measured) |
|---|----------|----------|---------------------|
| 1 | zstd + chat_v1 dictionary, magicless frames | **Decode: `ruzstd 0.9.1`** (prepend magic + dict id, exactly Go's `restoreFrame`). **Encode: `zstd-rs 0.1.0` level 3** (native magicless + dictionary, no dict id, no checksum). `structured-zstd 0.5.0` is an equivalent second encoder. Codec 0 (raw) stays the kill-switch fallback. | All 11 Go golden frames + the libzstd frame decode. Rust-encoded frames (400 chat bursts × 4 encoder configs) decode **byte-exact with reference libzstd 1.5.5 (magicless mode, = zstd-jni on Android)** and with the Go klauspost codec. zstd-rs L3 saves **54.5 %** vs Go's **48.4 %** at **2.1 µs/frame vs Go 48 µs/frame**. 200 k mutated frames: 0 panics in every decoder. |
| 2 | Embedded ACID storage | **`redb 5.0.1`**, cache 4 MiB, one writer task with **group commit at `Durability::Immediate`**, `set_quick_repair(true)`. `fjall 3.1.13` only if write throughput ever dominates. | 100 k mailbox records: redb RSS **5.4–8.6 MiB** (cache 1–4 MiB) vs fjall **25–99 MiB**; redb durable single-record commit **168 µs** (305 µs with quick-repair); crash reopen **0.9 ms** with quick-repair vs 46–73 ms without (fjall 239–301 ms). `Durability::None` commits are **all lost** on process abort (measured: 0 of 100 000 rows). |
| 3 | HTTP/1.1 + HTTP/2 + TLS + WebSocket | **`hyper 1.13.1` + `hyper-util 0.1.22` (auto h1/h2) + `tokio-rustls 0.26.6` + `rustls 0.23.49` with `rustls-graviola 0.4.6` (pure-Rust crypto provider) + `fastwebsockets 0.10.0`.** | ALPN h2/http1.1 verified (curl, openssl). 2000 idle `wss` clients: **14.5 KiB/conn** (Go net/http + coder/websocket: **53.7 KiB/conn**). Idle server **5.6 MiB**. Echo CPU **6.6 µs/msg vs Go 13.3 µs/msg**. |
| 4 | HTTP/3 | **Supported, pure Rust: `quinn 0.11.12` (no default features) + `h3 0.0.9` + `h3-quinn 0.0.12`** + ~210 lines of own QUIC packet/header-protection glue (Appendix B) + a vendored, 90-line-patched copy of quinn-proto's `crypto/rustls.rs`. | quic-go v0.59.1 client ↔ Rust server: `GET /healthz` over HTTP/3.0 = 200, 2000/2000 full-duplex `POST /v1/relay/stream` echoes. **74.7 KiB/conn vs quic-go 94.4 KiB/conn.** No `ring`, no `cc`. |
| 5 | Crypto | `ed25519-dalek 3.0.0`, `p256 0.14.0`, `hmac 0.13.0`, `sha2 0.11.3`, `sha1 0.11.0`, `hkdf 0.13.0`, `aes-gcm 0.11.1`, `x25519-dalek 3.0.0`, `curve25519-dalek 5.1.0`, `rsa 0.10.0` — one RustCrypto generation, **zero duplicate crates**. OPRF is **P-256**, not ristretto255. RSA is **not needed** (Go WebAuthn accepts only ES256 and EdDSA). | Go known-answer vectors reproduced: TURN password, OPRF scalar/point/tag/bucket, SPKI DER (P-256 + Ed25519), and an **EdDSA JWT byte-identical to golang-jwt v5.4.0**; Go verifies the Rust-issued JWT. |
| 6 | Protobuf without protoc | **`prost 0.14.6` + `prost-build 0.14.6` + `protox 0.10.0`** in `build.rs`. | `aether_wire.proto` (803 lines, 43 top-level + 15 nested messages) → 1734 lines of Rust; golden `ClientFrame` (72 bytes, `wire_test.go` / Kotlin `WireSchemaTest`) encodes byte-identically. |
| 7 | Runtime / allocator | `tokio` multi-thread, **2 workers**, `max_blocking_threads(4..8)`, default stacks; **glibc + `MALLOC_ARENA_MAX=2` + periodic `malloc_trim(0)`**, or a **static musl** build (lowest RSS). No pure-Rust global allocator; no mimalloc/jemalloc. | Runtime flavour changes idle RSS by < 0.4 MiB. After 3×2000-connection churn glibc keeps 42 MiB; `malloc_trim(0)` → 9.5 MiB; musl returns to **3.0 MiB** by itself. mimalloc: +8.5 MiB idle, +5 KiB/conn. |
| 8 | TURN in-process | **Hand-write an RFC 8656 subset** on top of the pure-Rust `stun-rs 0.1.11` codec (≈ 2 000–2 500 LOC + tests), or keep coturn as a sidecar. No crate is usable as-is. | `turn 0.17.4` (webrtc-rs): needs `ring`, UDP-only, **parses the whole REST username as `u64` → rejects Aether's `"<expiry>:<userId>"`**, no peer-IP deny list, no quotas. `turn-server 4.1.5`: needs `aws-lc-rs` + `mimalloc` (C), **does not check REST-credential expiry**, no peer deny list. |

**Overall:** a 100 % pure-Rust (no C compiler, no `cc` crate in the build graph — verified with
`cargo tree -e normal,build -i cc` on every probe) wire-compatible gateway is feasible today. The only
non-off-the-shelf pieces are (a) ~300 lines of QUIC crypto glue for HTTP/3 and (b) the TURN server.

---

## 1. Method and target hardware

### 1.1 Measurement host vs. deployment target

| | Measurement host (this session) | Deployment target |
|---|---|---|
| CPU | `Intel(R) Xeon(R) Processor @ 2.30GHz`, 4 vCPU (KVM) | AMD Ryzen 5 PRO 2400G (Raven Ridge, **Zen 1**, 14 nm), 4C/8T, 3.6/3.9 GHz |
| ISA extensions | AVX2, BMI2, ADX, AES-NI, PCLMULQDQ, **SHA-NI**, **AVX-512F, VAES, VPCLMULQDQ** | SSE4.2, SSE4a, AVX2 (executed as 2×128-bit), FMA3, BMI1/2, ADX, AES-NI, PCLMULQDQ, **SHA-NI: yes**, RDRAND/RDSEED. **No** AVX-512, VAES, VPCLMULQDQ, GFNI. |
| RAM | 15 GiB | 16 GB |
| Disk | virtio; `dd bs=4k oflag=dsync` = **142 µs per synchronous 4 KiB write** | consumer SATA/NVMe SSD; expect 0.3–3 ms per fsync without power-loss protection |

SHA-NI on Zen 1: confirmed (AMD shipped the SHA extensions with the first Zen generation in 2017; the
2400G exposes `sha_ni` in `/proc/cpuinfo`). `sha2`/`sha1` (RustCrypto, via `cpufeatures`) and graviola
pick SHA-NI at runtime.

Consequences:
- **RSS numbers transfer** to the target almost unchanged (same allocator, same data structures).
- **CPU numbers are indicative only.** Runtime-dispatched SIMD (graviola, RustCrypto, curve25519-dalek,
  structured-zstd) may choose AVX-512/VAES kernels on this host that the 2400G does not have; Zen 1
  also runs 256-bit AVX2 at half width. Expect crypto/codec CPU on the target to be ≈1.0–2.0× the
  numbers here.
- **fsync latency on the target will be 2–20× higher** than measured here → group commit is mandatory
  (§3.4).

### 1.2 Build flags

```toml
[profile.release]
codegen-units = 1
lto = "fat"
panic = "abort"
strip = true
```

Build with `RUSTFLAGS="-C target-cpu=x86-64-v3"` (AVX2/BMI2/FMA/MOVBE baseline; Zen 1 and Haswell+
qualify). Verified: the x86-64-v3 build compiles and runs identically (14.6 KiB/conn, §4). Do **not** use
`target-cpu=native` on a build host with AVX-512 (the binary would SIGILL on Zen 1) and avoid
`target-cpu=znver1` (enables SSE4a, which Intel CI runners lack).

Clean release build of the HTTP probe (hyper+h2+rustls+graviola+fastwebsockets, fat LTO) took **33 s**
on 4 vCPU. Stripped binary sizes: HTTP probe **3.76 MB** (musl static 3.81 MB, ring variant 4.33 MB),
HTTP/3 probe 3.82 MB. Go equivalents: 9.3 MB / 10.8 MB.

### 1.3 How RSS was measured

`/proc/<pid>/status` `VmRSS`/`VmHWM` of the server process. "Idle" = after one warm-up request.
"Per connection" = `(RSS with N live connections − idle RSS) / N` with N = 2000, each client having
completed one 64-byte round trip and then idling. Load clients: Go (coder/websocket v1.8.15,
x/net/http2, quic-go v0.59.1) on the same host. Single runs; run-to-run noise observed ±0.3 KiB/conn,
±0.3 MiB idle.

---

## 2. Item 1 — zstd with the chat_v1 dictionary

### 2.1 What the wire actually needs (from `backend/internal/codec/codec.go`)

```
frame  = header(1 byte) || body
header = (codec << 4) | dictionary version
  codec 0 (raw):       body = payload; version nibble MUST be 0
  codec 1 (zstd+dict): body = zstd frame WITHOUT the 4-byte magic, WITHOUT dictionary id, WITHOUT checksum,
                       compressed with the dictionary named by the version nibble (1 = chat_v1.zdict)
Compress only if len(payload) > MinCompressSize (48) and the result is strictly shorter than the payload.
```

Constants (verbatim): `MinCompressSize = 48`, `CodecRaw = 0x0`, `CodecZstdDict = 0x1`, `DictChatV1 = 1`,
`DefaultMaxDecoded = 4 << 20`, `zstdMagic = 0xFD2FB528`, `fhdDictIDMask = 0x03`, `fhdSingleSegment = 0x20`.

**Correction to the task premise:** `chat_v1.zdict` (32 922 bytes) is **not a raw-content dictionary**.
It is a *formatted* zstd dictionary: magic `0xEC30A437`, dictionary id **1**, with entropy tables
(`TestEmbeddedDictionaryHeader`). Every Rust library must load it in "zstd/serialized dictionary" mode.

### 2.2 Crates evaluated

| Crate | Version | Pure Rust | Dict decode | Dict **encode** | Magicless | Maturity |
|---|---|---|---|---|---|---|
| `ruzstd` | 0.9.1 | yes (deps: `twox-hash`) | yes (`Dictionary::decode_dict`, `FrameDecoder::add_dict`) | **no** (`FrameCompressor` hard-codes `dictionary_id: None`, no dictionary priming) | **no** (reader requires `MAGIC_NUM`) | 94.6 M downloads, since 2019; used by the `object` crate (std backtraces) |
| `zstd-rs` | 0.1.0 | yes, `#![no_std]` + `#![forbid(unsafe_code)]`, zero deps | yes | **yes** (levels −7..22) | **yes** (`FrameFormat::Magicless`) | **new**: single release 2026-09-28, 58.9 k downloads |
| `structured-zstd` | 0.5.0 | yes (default features pull `libc` only for its CLI; library: `default-features = false, features = ["std","hash"]`) | yes | **yes** (all levels) | **yes** (`set_magicless`) | fork of ruzstd by the same original author; first release 2026-03-25, 30+ releases since, 151 k downloads |
| `zstd` / `zstd-safe` / `zstd-sys` | — | **no** (C libzstd via `cc`) | — | — | — | excluded |

### 2.3 Verified decode (ruzstd 0.9.1)

ruzstd cannot read magicless frames, so do exactly what Go does (`restoreFrame`): prepend the magic and
set the dictionary-id flag + id. (Alternative also verified: prepend only the magic, `reset()`, then
`force_dict(1)`.)

```rust
// Verified: decodes all 11 pairs of testdata/go_frames_v1.bin and testdata/libzstd_frame.bin.
const ZSTD_MAGIC: u32 = 0xFD2FB528;

/// Go's restoreFrame. `body` = frame[1..]. Returns None for ErrMalformed cases.
fn restore_frame(body: &[u8], dict_id: u32) -> Option<Vec<u8>> {
    let fhd = *body.first()?;                       // empty body -> ErrMalformed ("truncated zstd")
    if fhd & 0x03 != 0 { return None; }             // Aether frames never carry a dict id -> ErrMalformed
    let pos = if fhd & 0x20 == 0 { 2 } else { 1 };  // window descriptor present unless single-segment
    if body.len() < pos { return None; }
    let (flag, id): (u8, Vec<u8>) = if dict_id < 1 << 8 { (1, vec![dict_id as u8]) }
        else if dict_id < 1 << 16 { (2, (dict_id as u16).to_le_bytes().to_vec()) }
        else { (3, dict_id.to_le_bytes().to_vec()) };
    let mut out = Vec::with_capacity(4 + body.len() + id.len());
    out.extend_from_slice(&ZSTD_MAGIC.to_le_bytes());
    out.push(fhd | flag);
    out.extend_from_slice(&body[1..pos]);
    out.extend_from_slice(&id);
    out.extend_from_slice(&body[pos..]);
    Some(out)
}

// Reuse ONE decoder per worker (thread_local / pool): parsing the dictionary costs ~200 µs.
let mut rd = ruzstd::decoding::FrameDecoder::new();
rd.set_max_window_size(4 << 20);
rd.add_dict(ruzstd::decoding::Dictionary::decode_dict(&chat_v1_zdict)?)?;
// per frame:
let full = restore_frame(&frame[1..], 1).ok_or(Malformed)?;
let mut src = &full[..];
rd.reset(&mut src)?;                                    // parses the frame header
if rd.content_size() > (4 << 20) { return Err(TooLarge) }  // zip-bomb guard BEFORE decoding
rd.decode_blocks(&mut src, ruzstd::decoding::BlockDecodingStrategy::UptoBytes(4 << 20))?;
let out = rd.collect().unwrap_or_default();             // + check out.len() <= max and frame fully consumed
```

Zip-bomb check verified: a 139-byte frame of a 4 MiB + 1 payload reports `content_size() = 4194305`
before any block is decoded. Frames **without** a Frame_Content_Size (legal; a hostile client can send
one) must be bounded by decoding incrementally (`UptoBytes`) and checking `can_collect()` against the
limit — or use zstd-rs, whose `decompress_format(.., max_output, ..)` enforces the cap itself.

### 2.4 Verified encode (zstd-rs 0.1.0, and structured-zstd 0.5.0)

```rust
// zstd-rs 0.1.0 — verified
let dict = zstd_rs::Dictionary::new(&chat_v1_zdict, zstd_rs::DictionaryFormat::Zstd)?;
let edict = zstd_rs::EncoderDictionary::new(&dict, 3)?;          // build once per level
let cfg = zstd_rs::CompressionConfig {
    level: 3, checksum: false, dict_id: false, format: zstd_rs::FrameFormat::Magicless,
    ..zstd_rs::CompressionConfig::DEFAULT                          // content_size: true
};
let mut comp = zstd_rs::Compressor::new(cfg)?;                     // one per worker
fn encode(payload: &[u8], comp: &mut zstd_rs::Compressor, edict: &zstd_rs::EncoderDictionary) -> Vec<u8> {
    if payload.len() > 48 {
        let mut body = Vec::new();
        if comp.compress(payload, Some(edict), &mut body).is_ok() && body.len() < payload.len() {
            let mut out = Vec::with_capacity(1 + body.len());
            out.push(0x11);               // codec 1, dictionary version 1
            out.extend_from_slice(&body);
            return out;
        }
    }
    let mut out = Vec::with_capacity(1 + payload.len());
    out.push(0x00);
    out.extend_from_slice(payload);
    out
}
// zstd-rs decode (also verified): Decompressor::new().decompress_format(FrameFormat::Magicless,
//   &frame[1..], Some(&DecoderDictionary::new(dict)?), 4 << 20 /* hard cap */, &mut out)

// structured-zstd 0.5.0 — verified equivalent
let mut c: FrameCompressor<&[u8], Vec<u8>> = FrameCompressor::new(CompressionLevel::Level(3));
c.set_dictionary_from_bytes(&chat_v1_zdict)?;
c.set_magicless(true); c.set_dictionary_id_flag(false); c.set_content_checksum(false);
c.set_source(payload); c.set_source_size_hint(payload.len() as u64); c.set_drain(Vec::new());
c.compress(); let body = c.take_drain().unwrap();
// decode: FrameDecoder::new() + set_magicless(true) + decode_all_with_dict_handle(body, &mut buf,
//   &DictionaryHandle::decode_dict(&chat_v1_zdict)?)   (force_dict() before init() fails: NotYetInitialized)
```

### 2.5 Measured (fixture `testdata/chat_bursts_v1.bin`: 400 payloads, 65 167 bytes)

| Encoder | Bytes on wire | Saved | Encode µs/frame |
|---|---|---|---|
| **Go klauspost `SpeedBetterCompression`** (current server; `TestChatBurstsRoundTripAndSave` log) | 33 620 | **48.4 %** | **48.2** (Go benchmark, same host) |
| zstd-rs L1 | 33 091 | 49.2 % | 2.0 |
| **zstd-rs L3 (recommended)** | 29 658 | **54.5 %** | **2.1** |
| zstd-rs L7 | 28 129 | 56.8 % | 7.6 |
| zstd-rs L19 | 26 995 | 58.6 % | 25.0 |
| structured-zstd L1 / L3 / L5 / L7 / L9 / L13 / L19 | 36 679 / 33 528 / 34 512 / 30 443 / 30 073 / 27 881 / 27 038 | 43.7 / 48.6 / 47.0 / 53.3 / 53.9 / 57.2 / 58.5 % | 2.7 / 2.6 / 3.9 / 6.3 / 7.1 / 12.7 / 26.2 |

(The Go test threshold is ≥ 46 %; the Android client at libzstd level 19 clears 55 %.)

| Decoder (codec-1 frames only) | µs/frame |
|---|---|
| Go klauspost `DecodeAll` | 0.78 |
| ruzstd or structured-zstd, decoder **and dictionary re-created per frame** | 204–270 (**do not do this**) |
| ruzstd, reused decoder (dict added once) + `restore_frame` | 2.94 |
| zstd-rs, reused `Decompressor` | 0.43–0.45 |
| structured-zstd, reused decoder + reused 64 KiB output buffer | 0.31 |

Interop matrix (all ✔ = byte-exact payload after decode):

| Frames \ Decoder | ruzstd 0.9.1 | structured-zstd 0.5.0 | zstd-rs 0.1.0 | Go klauspost v1.20.2 codec | **reference libzstd 1.5.5, `ZSTD_d_format = ZSTD_f_zstd1_magicless`** |
|---|---|---|---|---|---|
| `go_frames_v1.bin` (11 pairs) | ✔ | ✔ | — | ✔ (`TestGoldenInteropFrames`) | ✔ 11/11 |
| `libzstd_frame.bin` | ✔ | ✔ | — | ✔ | — |
| structured-zstd L3 / L19 (400 each) | ✔ | ✔ | — | ✔ 400/400 | ✔ 400/400 |
| zstd-rs L1/L3/L7/L19 (400 each) | ✔ | — | ✔ | ✔ 400/400 (L3, L19) | ✔ 400/400 (L3, L19) |

The libzstd check used Python `ctypes` on the system `libzstd.so.1` (1.5.5): `ZSTD_DCtx_setParameter(dctx,
1000 /*ZSTD_d_format*/, 1 /*ZSTD_f_zstd1_magicless*/)` + `ZSTD_DCtx_loadDictionary(chat_v1.zdict)` — the
same library and settings zstd-jni uses on Android.

Robustness: 200 000 mutated codec-1 frames (1–4 random bit flips, 20 % truncated, dict-id bits cleared):
**0 panics** in ruzstd (146 084 errors), zstd-rs (154 837 errors) and structured-zstd (154 837 errors).

### 2.6 Recommendation and fallback

- **Decode:** ruzstd 0.9.1 (most battle-tested on untrusted input). Keep zstd-rs as a dev-dependency
  for differential fuzzing (both must agree on every input).
- **Encode:** zstd-rs 0.1.0 at level 3 — better ratio than today's Go server at ~4 % of its CPU. Because
  zstd-rs is brand new: pin `=0.1.0`, run a startup self-test (encode the golden payloads, decode with
  ruzstd, compare), and keep a config switch that forces codec 0. `structured-zstd 0.5.0` (L3: 48.6 %,
  2.6 µs) is the drop-in second source.
- **Fallback if dictionary encoding is rejected:** codec 0 (raw) is always legal on the wire
  (`Decode` accepts header `0x00` from any peer). Cost: server→client chat frames ≈ 1.9–2.2× larger.

---

## 3. Item 2 — Embedded ACID storage: redb vs fjall

### 3.1 Benchmark shape

Mirrors `store.MailboxStore` (`Enqueue` dedupes on (device, message id); `Pending` = range scan in
arrival order; `Ack` deletes). 1 000 (user, device) pairs × 100 envelopes = **100 000 records**.

- `mbox` table: key `user(16) ‖ device(1) ‖ seq(8, big-endian)` (25 B) → value
  `msg_id(16) ‖ server_ts(8) ‖ deliver_at(8) ‖ expires_at(8) ‖ payload(256)` (296 B).
- `mbox_idx` table: key `user(16) ‖ device(1) ‖ msg_id(16)` (33 B) → `seq` (u64). Enqueue does a
  `get` on it first (dedupe), then inserts both rows.
- Drain: per device, one read transaction range-scanning the 17-byte prefix (limit 100), then one write
  transaction deleting both rows of each envelope (= `Ack`).
- Records generated on the fly (baseline RSS 3–4.6 MiB); measured separately per process.

### 3.2 Results — redb 5.0.1 (`Database::builder().set_cache_size(..)`)

| Config | Insert | µs/tx | Drain µs/rec | RSS after insert → after drain | File after insert → after drain |
|---|---|---|---|---|---|
| batch 1, `Durability::None` (+1 final Immediate), cache 16 MiB | 24.3 µs/rec | 24.3 | 3.4 | 18.1 → 24.2 MiB | 69.6 → **104.5 MB** |
| batch 1, None, cache 4 MiB | 25.7 | 25.7 | 3.0 | 11.8 → 11.8 MiB | 69.6 → 104.5 MB |
| batch 100, **Immediate**, cache 16 MiB | 42.0 | 4 203 | 4.9 | 21.4 → 20.4 MiB | 69.6 → 35.0 MB |
| batch 100, Immediate, **cache 4 MiB** | 46.1 | 4 614 | 5.8 | **8.6 → 8.6 MiB** | 69.6 → 35.0 MB |
| batch 100, Immediate, cache 1 MiB | 38.4 | 3 839 | 4.5 | **5.4 → 5.4 MiB** | 69.6 → 35.0 MB |
| batch 1, Immediate (3 000 tx) | — | **168.5** (193 on first run) | — | 5.8 MiB | — |
| batch 1, Immediate + `set_quick_repair(true)` (3 000 tx) | — | **305.4** | — | 6.0 MiB | — |

Crash behaviour (`std::process::abort()` right after the inserts, then reopen):

| Scenario | Rows after reopen | Reopen time |
|---|---|---|
| 100 k rows committed with `Durability::None` (no final Immediate) | **0** | 56 ms |
| 100 k rows committed with `Immediate` (batch 100) | 100 000 | 46–73 ms (full repair: walks the tree) |
| same, with `set_quick_repair(true)` | 100 000 | **0.9 ms** |
| clean reopen | — | 0.8 ms |

### 3.3 Results — fjall 3.1.13 (`SingleWriterTxDatabase`, `worker_threads(1)`)

| Config (cache / memtable per keyspace) | Insert µs/rec (µs/tx) | Drain µs/rec | RSS after insert → after drain | Disk |
|---|---|---|---|---|
| batch 1, no sync, 16 MiB / 64 MiB (defaults) | 5.4 | 2.3 | 68.4 → **99.2 MiB** | 65.5 MB (64 MiB journal preallocated) |
| batch 100, `PersistMode::SyncAll`, 16 / 64 | 7.0 (696) | 4.0 | 66.5 → 97.3 MiB | 65.5 MB |
| batch 100, SyncAll, 4 / 4 | 13.5 (1 346) | 6.8 | 25.5 → 32.8 MiB | ~102 MB |
| batch 1, no sync, 4 / 4 | 6.1 | 2.6 | 54.0 → 89.4 MiB | 77 MB |
| batch 1, no sync, 4 / 4, `MALLOC_ARENA_MAX=1` | 6.3 | 4.6 | 25.8 → 33.3 MiB | 103 MB |
| batch 1, SyncAll (3 000 tx) | — (71.7–91.4 per tx) | — | 6.3 MiB | — |

Crash: 100 k unsynced single-record transactions, abort, reopen → **99 995 rows** (the last journal
buffer is lost on *process* crash; everything after the last `persist` is lost on power loss); reopen
(journal replay) **239–301 ms**, RSS 13.8–18.5 MiB.

### 3.4 Decision: redb 5.0.1

- RAM is the priority: redb's RSS is ≈ its page cache (1–4 MiB is enough for this workload); fjall
  needs ≥ 25 MiB even after tuning and spawns flush/compaction threads (whose malloc arenas inflate RSS).
- Single file, copy-on-write B-tree, checksummed pages, near-instant crash recovery with quick-repair.
- fjall is 3–6× faster for small writes, but the server's durable-write budget is dominated by fsync
  anyway, which group commit amortises.

Usage rules (each was observed in the measurements):
1. **Never acknowledge anything to a client on a `Durability::None` commit** — those commits vanish on a
   process crash (0/100 000 survived). Go/Postgres semantics (durable `COMMIT` before the 2xx/ack) map to
   `Durability::Immediate`.
2. **Group commit**: one writer task owns the `Database` write side; requests (`Enqueue`, `Ack`, key
   uploads, …) arrive over an mpsc channel and are applied in one `WriteTransaction` per batch
   (e.g. ≤ 256 ops or ≤ 2 ms), then a single Immediate commit; reply to every request after `commit()`
   returns. Batch-100 Immediate costs ≈ 4 ms per commit here (≈ 40 µs/record).
3. `set_quick_repair(true)` on every write transaction (≈ +140 µs per commit, recovery 46 ms → 0.9 ms
   for 70 MB; recovery time without it grows with file size).
4. Long runs of non-durable commits defer page reuse (file grew 69.6 → 104.5 MB during drain); with
   Immediate commits the file shrinks to 35 MB of live pages. redb does **not** return space to the OS
   automatically: call `Database::compact(CompactionMode::Balanced)` (needs `&mut Database`, i.e. no
   live transactions) from a maintenance window.
5. Run commits on a dedicated OS thread or `spawn_blocking` — fsync must not run on a tokio worker.
6. redb's API and file format move fast (4.0 → 5.0 in 7 months; 5.0 changed the encoding of
   `Option<&str|String|bool|char>` incompatibly). Pin `=5.0.1`; store only `&[u8]`/fixed-width integers
   in tables (no `Option<String>`), encode values yourself. Avoid savepoints/table renames (redb 4.1.0
   changelog lists several corruption fixes in those paths).

Memory knobs: redb — `Builder::set_cache_size(bytes)` (the only one that matters). fjall —
`cache_size`, `KeyspaceCreateOptions::max_memtable_size` (default 64 MiB per keyspace),
`max_journaling_size` (default 512 MiB), `worker_threads`, `max_write_buffer_size` (hidden/deprecated).

---

## 4. Item 3 — HTTP/1.1 + HTTP/2 over rustls with ALPN, WebSocket upgrade

### 4.1 Stack (verified)

`tokio 1.54.2`, `hyper 1.13.1`, `hyper-util 0.1.22` (`server::conn::auto::Builder` +
`serve_connection_with_upgrades`), `http-body-util 0.1.5`, `bytes 1.12.2`, `tokio-rustls 0.26.6`
(`default-features = false`), `rustls 0.23.49` (`default-features = false, features = ["std","logging"]`),
`rustls-graviola 0.4.6` / `graviola 0.4.6`, `rustls-pki-types 1.16.0`, `fastwebsockets 0.10.0`
(`features = ["upgrade"]`).

Verified behaviour: `curl --http1.1` → `[1.1 200]`; `curl --http2` → `[2 200]`;
`openssl s_client -alpn h2` → `ALPN protocol: h2`, `TLSv1.3, TLS_AES_256_GCM_SHA384`; WebSocket upgrade
`101 Switching Protocols` with correct `sec-websocket-accept` (RFC 6455 sample key →
`s3pPLMBiTxaQ9kYGzzhZRbK+xOo=`); full-duplex `POST /v1/relay/stream` over h2 echoes while the request
body is still open; graviola negotiates **X25519MLKEM768** (Go 1.26 clients), X25519, P-256, P-384.

Server skeleton (the parts that matter for compatibility and memory):

```rust
let mut tls = rustls::ServerConfig::builder_with_provider(Arc::new(rustls_graviola::default_provider()))
    .with_protocol_versions(&[&rustls::version::TLS13])?        // Go: MinVersion TLS 1.3
    .with_no_client_auth()
    .with_single_cert(certs, key)?;
tls.alpn_protocols = vec![b"h2".to_vec(), b"http/1.1".to_vec()]; // Go: NextProtos {"h2","http/1.1"}
let acceptor = tokio_rustls::TlsAcceptor::from(Arc::new(tls));

let mut b = hyper_util::server::conn::auto::Builder::new(hyper_util::rt::TokioExecutor::new());
b.http1().timer(TokioTimer::new()).header_read_timeout(Duration::from_secs(10)).keep_alive(true);
b.http2().timer(TokioTimer::new())
    .keep_alive_interval(Some(Duration::from_secs(20))).keep_alive_timeout(Duration::from_secs(20))
    .max_concurrent_streams(256)
    .initial_stream_window_size(64 * 1024).initial_connection_window_size(256 * 1024);
// per accepted socket:
let tls_stream = tokio::time::timeout(Duration::from_secs(10), acceptor.accept(sock)).await??;
b.serve_connection_with_upgrades(TokioIo::new(tls_stream), service_fn(handle)).await;

// WebSocket route (GET /v1/relay/ws):
let (resp, fut) = fastwebsockets::upgrade::upgrade(&mut req)?;  // checks Sec-WebSocket-Key, Version == "13"
// + echo the subprotocol (see gotcha G-WS-1) before returning resp
tokio::spawn(async move {
    let mut ws = fastwebsockets::FragmentCollector::new(fut.await?);
    ws.set_max_message_size(256 << 10);                          // Go: ws.SetReadLimit(MaxFrameSize = 256<<10)
    loop { let f = ws.read_frame().await?; /* ... */ }
});
```

### 4.2 Measured: 2000 idle connections

| Server / config | Idle RSS | RSS @ 2000 | **Per conn** | Threads | CPU for 2000 handshakes |
|---|---|---|---|---|---|
| Rust, plain `ws://`, mt (4 workers) | 4.2 MiB | 16.0 MiB | **5.9 KiB** | 5 | 8 ticks |
| Rust, `wss://` graviola, mt 4 workers | 5.6–5.8 MiB | 34.5–35.0 MiB | **14.5 KiB** | 5 | 35 ticks (≈175 µs/handshake incl. ML-KEM hybrid) |
| Rust, wss, current_thread | 5.5 MiB | 33.6 MiB | 14.0 KiB | 1 | 26 ticks |
| Rust, wss, mt 1 / 2 / 8 workers | 5.7 / 5.7 / 5.9 MiB | 34.7 / 34.5 / 35.5 MiB | 14.5 / 14.4 / 14.8 KiB | 2 / 3 / 9 | 27 / 32 / 31 |
| Rust, wss, `MALLOC_ARENA_MAX=1` / `=2` | 5.8 MiB | 34.6 / 34.7 MiB | 14.4 KiB | 5 | — |
| Rust, wss, `thread_stack_size(256 KiB)` | 5.9 MiB | 34.9 MiB | 14.5 KiB | 5 | — |
| Rust, wss, `-C target-cpu=x86-64-v3` | 5.9 MiB | 35.1 MiB | 14.6 KiB | 5 | 27 ticks |
| Rust, wss, **ring** provider (C/asm) | 5.2 MiB | 32.8 MiB | 13.8 KiB | 5 | 128 ticks (X25519 only) |
| Rust, wss, graviola + **mimalloc** (C) | **14.1 MiB** | 53.2 MiB | 19.5 KiB | 5 | 28 ticks |
| Rust, wss, **static musl** (mallocng) | **3.0–3.2 MiB** | 35.0–35.5 MiB | 16.0 KiB | 1–5 | 27 (ct) / 55 (mt) |
| Rust, wss, **tokio-tungstenite 0.30 default config** | 5.8 MiB | **302 MiB** | **148.1 KiB** | 5 | 52 |
| Rust, wss, tokio-tungstenite `read_buffer_size(4096)`, `write_buffer_size(0)` | 5.8 MiB | 46.2 MiB | 20.2 KiB | 5 | 35 |
| Rust, h2 full-duplex `POST /v1/relay/stream`, 1 h2 connection per client, mt | 5.9 MiB | 69.7 MiB | **31.9 KiB** | 5 | 35 |
| Rust, same, current_thread | 5.6 MiB | 68.2 MiB | 31.3 KiB | 1 | 28 |
| **Go** net/http + coder/websocket v1.8.15, wss | 9.1 MiB | 116.6 MiB | **53.7 KiB** | 8 | 88 ticks |
| Go, wss, `GOGC=50 GOMEMLIMIT=32MiB` | 8.9 MiB | 85.1 MiB | 38.1 KiB | 8 | **345** ticks |
| Go, plain ws | 8.1 MiB | 57.0 MiB | 24.5 KiB | 8 | 20 ticks |

(1 tick = 10 ms of user+system CPU.)

Per-connection breakdown (Rust): ≈ 5.9 KiB hyper + task + fastwebsockets + socket; ≈ 8.6 KiB rustls
TLS 1.3 state and buffers. At 2000 devices the whole WebSocket fleet costs ≈ 29 MiB.

### 4.3 Measured: CPU per message

2000 `wss` connections × 100 round trips × 200-byte binary messages (client on the same host):

| Server | Server CPU / echoed message | RSS at end |
|---|---|---|
| Rust fastwebsockets, mt 4 workers | **6.6 µs** | 41.5 MiB |
| Rust, mt 2 workers | 7.2 µs | 41.0 MiB |
| Rust, current_thread | 9.1 µs | 40.2 MiB |
| Go coder/websocket | 13.3 µs | 140.4 MiB |

### 4.4 Recommendation

hyper-util auto (h1+h2) + tokio-rustls + rustls-graviola + fastwebsockets. Do **not** use
tokio-tungstenite with its default config (148 KiB/conn: it allocates a 128 KiB read buffer per
connection). Advertise HTTP/3 on every TCP response exactly like quic-go's `SetQUICHeaders`:
`Alt-Svc: h3=":<udp port>"; ma=2592000` (format string `%s=":%d"; ma=2592000` in
`quic-go@v0.59.1/http3/server.go`).

---

## 5. Item 4 — HTTP/3: quinn + h3 + h3-quinn

### 5.1 The pure-Rust obstacle and how it was solved

- `quinn`'s `rustls` feature is an alias for `rustls-ring` (C/asm); `quinn-proto`'s `crypto::rustls`
  module is `#[cfg(any(feature = "rustls-aws-lc-rs", feature = "rustls-ring"))]`, and its `HmacKey` /
  `HandshakeTokenKey` impls exist only for ring / aws-lc types.
- `rustls-graviola 0.4.6` sets `quic: None` on all its suites (no QUIC support).
- `rustls-rustcrypto 0.1.0-pre.0`'s `quic.rs` is `todo!()` (unusable).

Solution (verified, ~300 lines total):
1. `quinn = { version = "=0.11.12", default-features = false, features = ["runtime-tokio", "log"] }`
   and `quinn-proto = { version = "=0.11.19", default-features = false, features = ["log"] }` — no
   ring anywhere (`cargo tree -i ring` empty).
2. **Appendix B** — own `rustls::quic::Algorithm` for AES-128-GCM and AES-256-GCM (packet protection
   with RustCrypto `aes-gcm 0.11.1`; header protection = AES-ECB of the 16-byte sample per RFC 9001
   §5.4.3), a provider = graviola's provider with those two TLS 1.3 suites re-wrapped with `quic: Some(..)`
   (AES-128-GCM first: Initial packets always use it), and RustCrypto `HmacKey` (stateless reset,
   HMAC-SHA256) + `HandshakeTokenKey` (HKDF-SHA256 → AES-256-GCM, zero nonce) for quinn.
3. Vendor `quinn-proto-0.11.19/src/crypto/rustls.rs` (656 lines, MIT/Apache-2.0) into the crate with
   these edits (90 changed lines): `crate::` → `quinn_proto::`; drop the `ring::aead` imports; the two
   Retry-integrity-tag uses (`is_valid_retry`, `retry_tag`) use `aes_gcm::Aes128Gcm`
   `{en,de}crypt_in_place_detached` with the RFC 9001 fixed key/nonce; `configured_provider()` returns the
   provider from step 2; orphan-rule fixes: replace `impl From<Side> for rustls::Side` with a function
   and wrap `Box<dyn rustls::quic::HeaderProtectionKey>` / `Box<dyn rustls::quic::PacketKey>` in local
   newtypes `Hpk` / `Pk` that implement `quinn_proto::crypto::{HeaderKey, PacketKey}`;
   `TransportError::PROTOCOL_VIOLATION(..)` (crate-private) → `TransportError { code:
   TransportErrorCode::PROTOCOL_VIOLATION, frame: None, reason }`.

Endpoint wiring (verified):

```rust
let mut tls = rustls::ServerConfig::builder_with_provider(Arc::new(quic_alg::quic_provider()))
    .with_protocol_versions(&[&rustls::version::TLS13])?.with_no_client_auth().with_single_cert(certs, key)?;
tls.alpn_protocols = vec![b"h3".to_vec()];
tls.max_early_data_size = 0;                                     // Go: Allow0RTT: false
let crypto = quic_rustls::QuicServerConfig::try_from(tls)?;      // vendored
let mut sc = quinn::ServerConfig::new(Arc::new(crypto), Arc::new(quic_alg::TokenKey(random_32)));
let mut t = quinn::TransportConfig::default();
t.max_idle_timeout(Some(Duration::from_secs(60).try_into()?))   // Go: MaxIdleTimeout 60s
 .keep_alive_interval(Some(Duration::from_secs(20)))             // Go: KeepAlivePeriod 20s
 .max_concurrent_bidi_streams(256u32.into())                     // Go: MaxIncomingStreams 256
 .receive_window((256u32 * 1024).into()).stream_receive_window((64u32 * 1024).into()).send_window(256 * 1024);
sc.transport_config(Arc::new(t));
let ep = quinn::Endpoint::new(quinn::EndpointConfig::new(Arc::new(quic_alg::ResetKey(random_64))),
                              Some(sc), std::net::UdpSocket::bind(addr)?, Arc::new(quinn::TokioRuntime))?;
while let Some(incoming) = ep.accept().await {
    tokio::spawn(async move {
        let conn = incoming.await?;
        let mut h3c = h3::server::Connection::<_, bytes::Bytes>::new(h3_quinn::Connection::new(conn)).await?;
        while let Ok(Some(resolver)) = h3c.accept().await {
            tokio::spawn(async move {
                let (req, stream) = resolver.resolve_request().await?;
                let (mut send, mut recv) = stream.split();               // full duplex
                send.send_response(http::Response::builder()
                    .header("content-type", "application/vnd.aether.frames")
                    .header("cache-control", "no-store").body(())?).await?;
                while let Some(mut chunk) = recv.recv_data().await? {
                    send.send_data(chunk.copy_to_bytes(chunk.remaining())).await?;
                }
                send.finish().await
            });
        }
    });
}
```

### 5.2 Measured

| Server | Idle RSS | RSS @ 2000 QUIC connections (1 open duplex stream each) | **Per conn** | CPU for 2000 handshakes |
|---|---|---|---|---|
| Rust quinn 0.11.12 + h3 0.0.9, mt 4 workers | 5.4 MiB | 154.8 MiB | **74.7 KiB** | 90 ticks |
| Rust, current_thread | 5.3 MiB | 153.6 MiB | 74.2 KiB | 66 ticks |
| Rust, mt, `MALLOC_ARENA_MAX=2` | 5.4 MiB | 154.2 MiB | 74.4 KiB | 94 ticks |
| **Go quic-go v0.59.1 http3** (gateway's QUIC config) | 8.8 MiB | 197.6 MiB | **94.4 KiB** | 156 ticks |

Interop: quic-go v0.59.1 client (the library the Go gateway and its tests use) → `GET /healthz` =
`HTTP/3.0 200 "ok"`; 2000/2000 `POST /v1/relay/stream` duplex echoes (also re-verified after moving the
glue to `aes-gcm 0.11.1`/`hmac 0.13.0`).

### 5.3 Maturity and verdict

- `quinn` is mature (512 M downloads); `h3`/`h3-quinn` are `0.0.x` (7 M / 6.3 M downloads) with
  breaking changes between minors — pin `=0.0.9` / `=0.0.12`.
- The Android client enables QUIC in Cronet (`enableQuic(true)`, `addQuicHint(host, quicPort,
  quicPort)`, connection migration on) and falls back to TCP; HTTP/3 is therefore an optimisation the
  client will use when offered, not a hard requirement. Supporting it is **reasonable**: +3.8 MB binary,
  ≈ 75 KiB per connected QUIC device (2000 devices ≈ 146 MiB — 5× the WebSocket cost; budget for it).
- Risk is concentrated in the ~300 lines of QUIC crypto glue: cover it with RFC 9001 Appendix A test
  vectors (client Initial keys/header protection) as unit tests, plus a quic-go interop test in CI.

---

## 6. Item 5 — Crypto

All in one crate graph, **no duplicate crates** (`cargo tree -d` empty), no `cc`. Versions:
`ed25519-dalek 3.0.0` (features `pkcs8`, `alloc`, `rand_core`; defaults `fast`, `zeroize`),
`curve25519-dalek 5.1.0`, `x25519-dalek 3.0.0` (`static_secrets` only if needed),
`p256 0.14.0` (`ecdsa`, `ecdh`, `arithmetic`, `pkcs8`, `sha256`), `elliptic-curve 0.14.3`,
`signature 3.0.0`, `hmac 0.13.0`, `sha2 0.11.3`, `sha1 0.11.0`, `hkdf 0.13.0`, `rsa 0.10.0`,
`base64 0.23.1`, `getrandom 0.4.4`, `hex 0.4.3`.

### 6.1 Known-answer results (all pass)

| What (Go source) | Vector | Rust |
|---|---|---|
| TURN REST password (`calls/turn.go` `TURNPassword`; `calls_test.go` `TestTURNCredentialsMatchCoturnRESTScheme`) | secret `aether-turn-secret`, username `1800086400:01J9ZQ4V6K3M8N2P5R7T9W1X3Y` → `5UOcveF92H7kWtj1And+75JNYes=` | `Hmac<Sha1>` + `base64::STANDARD` (padded) ✔ |
| OPRF key (`directory/oprf.go` `NewOPRFKey`; `discovery_test.go` `TestCrossLanguageVectors`) | pepper `test-pepper` → scalar `8d49956a6e383415dda119965c7bb7d111825fdde4b75bc52a75f3f035de7c10` | ✔ |
| `HashToCurve("+447400123456")` | `04dede15bc12541459f1bdab57753d8a6c00a4af6e31d1f8eb8c059484d6ccd9e907870aac22e293a9e6d7c13d32a79a0529a5fc5d695a04c9eaf3bdc056ddeaf0` | ✔ |
| `Tag(x(k·P))` | `f0d599473a011ed50405da73553dbbe19c5d8bdda78ba9db65b6147d0ed9a2e7` | ✔ |
| `Bucket` | `30166` | ✔ |
| Blinded round trip (client `B = r·P` compressed, server `x(k·B)`, client lifts x with even y and multiplies by `r⁻¹`) | tag equals stored tag | ✔ |
| EdDSA JWT (`auth/token.go`, golang-jwt v5.4.0), seed `00 01 .. 1f`, claims below | token string | **byte-identical** ✔; Go `jwt.ParseWithClaims` accepts the Rust token ✔ |
| `x509.MarshalPKIXPublicKey(ed25519 pub)` | `302a300506032b657003210003a107bff3ce10be1d70dd18e74bc09967e4d6309ba50d5f1ddc8664125531b8` | `ed25519_dalek::pkcs8::EncodePublicKey::to_public_key_der` ✔ |
| `x509.MarshalPKIXPublicKey(P-256 pub of the OPRF scalar)` | `3059301306072a8648ce3d020106082a8648ce3d030107034200047075646964d6d2494ef47d98fd28335aa87fedf79015e45867a8895c2c534e11d8c7eadd7ce7fbe268fe4b5085a369c7e14274c2034f8e49738915aa83b2c4e9` | `p256::pkcs8::EncodePublicKey` ✔; `ecdsa::VerifyingKey::from_public_key_der` + `DerSignature` verify ✔ |

JWT used for the byte-identity check (Go claim order: embedded `RegisteredClaims` iss, sub, aud
(omitted), exp, nbf, iat, jti, then `dev`, `dkf`; header `{"alg":"EdDSA","typ":"JWT"}`; segments
base64url **without padding**):

```
header : {"alg":"EdDSA","typ":"JWT"}
claims : {"iss":"aether","sub":"01J9ZQ4V6K3M8N2P5R7T9W1X3Y","exp":1800003600,"nbf":1799999970,"iat":1800000000,"jti":"01J9ZQ4V6K3M8N2P5R7T9W1X40","dev":3,"dkf":"abcdefghijklmnop"}
token  : eyJhbGciOiJFZERTQSIsInR5cCI6IkpXVCJ9.eyJpc3MiOiJhZXRoZXIiLCJzdWIiOiIwMUo5WlE0VjZLM004TjJQNVI3VDlXMVgzWSIsImV4cCI6MTgwMDAwMzYwMCwibmJmIjoxNzk5OTk5OTcwLCJpYXQiOjE4MDAwMDAwMDAsImp0aSI6IjAxSjlaUTRWNkszTThOMlA1UjdUOVcxWDQwIiwiZGV2IjozLCJka2YiOiJhYmNkZWZnaGlqa2xtbm9wIn0.3JM7agFX_Ga6po2X4KGB5_dWiajMd_2XxZ5AIRnhZwRmZSgt9oCLLLJSjZSM47y-wO-1zk_iX8jKeqrhk-mJDw
```

### 6.2 OPRF in Rust (verified code)

```rust
use p256::{AffinePoint, FieldBytes, PublicKey, SecretKey, elliptic_curve::point::DecompressPoint,
           elliptic_curve::sec1::ToSec1Point};
const P: [u8; 32] = hex!("ffffffff00000001000000000000000000000000ffffffffffffffffffffffff");
fn reduce(mut x: [u8; 32]) -> [u8; 32] {           // x mod p; 2^256 < 2p so one subtraction suffices
    if x >= P { let mut b = 0i16; for i in (0..32).rev() { let d = x[i] as i16 - P[i] as i16 - b;
        b = (d < 0) as i16; x[i] = (d + 256 * b) as u8; } }
    x
}
fn new_key(secret: &[u8]) -> SecretKey {           // HMAC-SHA256(secret, "Aether_Discovery_OPRF_Key_v1" || ctr_be32)
    for ctr in 0u32..256 { let mut m = <Hmac<Sha256> as KeyInit>::new_from_slice(secret).unwrap();
        m.update(b"Aether_Discovery_OPRF_Key_v1"); m.update(&ctr.to_be_bytes());
        if let Ok(k) = SecretKey::from_bytes(&FieldBytes::from(<[u8;32]>::from(m.finalize().into_bytes()))) { return k; } }
    panic!()                                      // same acceptance as Go ecdh.P256().NewPrivateKey: 0 < k < n
}
fn hash_to_curve(e164: &str) -> [u8; 65] {       // SHA-256("Aether_Discovery_H2C_v1" || ctr(1 byte) || e164) mod p, even y
    for ctr in 0u8..=255 { let x = reduce(Sha256::new().chain_update(b"Aether_Discovery_H2C_v1")
            .chain_update([ctr]).chain_update(e164.as_bytes()).finalize().into());
        let p = AffinePoint::decompress(&FieldBytes::from(x), 0u8.into());   // y_is_odd = false
        if bool::from(p.is_some()) { return p.unwrap().to_encoded_point(false).as_bytes().try_into().unwrap(); } }
    panic!()
}
fn evaluate(k: &SecretKey, q: &[u8]) -> Option<[u8; 32]> {   // x(k·Q); only 65-byte 0x04 or 33-byte 0x02/0x03
    if !((q.len() == 65 && q[0] == 4) || (q.len() == 33 && (q[0] == 2 || q[0] == 3))) { return None; }
    let q = PublicKey::from_sec1_bytes(q).ok()?;               // validates on-curve, rejects identity
    Some(p256::ecdh::diffie_hellman(k.to_nonzero_scalar(), q.as_affine()).raw_secret_bytes().as_slice().try_into().unwrap())
}
```

### 6.3 Other primitives

- **WebAuthn** (`auth/webauthn.go`): only COSE `kty=2,alg=-7,crv=1` (ES256, P-256) and
  `kty=1,alg=-8,crv=6` (EdDSA). Stored key = PKIX/SPKI DER. ES256 assertion signature = ASN.1 DER
  (`ecdsa.VerifyASN1` over `SHA-256(authenticatorData ‖ SHA-256(clientDataJSON))`) → `p256::ecdsa::DerSignature`.
  **`rsa` is not needed**; it compiles (`rsa 0.10.0`, default features `encoding`, `getrandom`, `std`;
  PKCS#1 v1.5 needs feature `pkcs1v15`) but adds `crypto-primes`/`crypto-bigint` — leave it out.
- **Ed25519 verification semantics**: Go `crypto/ed25519.Verify` is cofactorless, rejects
  non-canonical S (≥ L), compares the recomputed R *encoding*, accepts small-order and non-canonical A.
  `ed25519_dalek::VerifyingKey::verify` (the `Verifier` trait, non-strict) has the same acceptance set;
  **`verify_strict` rejects some signatures Go accepts — do not use it** where Go compatibility matters.
  Seeds: `SigningKey::from_bytes(&seed32)` == Go `ed25519.NewKeyFromSeed(seed)`.
- **KeyFingerprint**: `base64url-nopad(SHA-256(authKey)[:12])` (16 chars).
- **LiveKit tokens** (`calls/rooms.go`, livekit/protocol/auth): JWT HS256 → `Hmac<Sha256>`; hand-roll it
  like the EdDSA JWT (no `jsonwebtoken` dependency; `jsonwebtoken 12.0.0` is only pure Rust with
  feature `rust_crypto`, default backend is `aws-lc-rs`).
- **Constant-time compares**: `subtle 2.6.1` (`ConstantTimeEq`), replacing `crypto/subtle`.
- **TLS dev certificate** (`server/tls.go` `SelfSigned`: ECDSA P-256, 90 days, CN `aether-dev`, O
  `Aether development`, KeyUsage DigitalSignature, EKU ServerAuth): `rcgen 0.14.12` defaults to `ring`
  (its other backend is `aws_lc_rs`); with `default-features = false, features = ["pem"]` it has no
  built-in key generation, so either sign with a `p256` key through rcgen's remote/external signing-key
  interface or ship operator-provided certs only. (Not prototyped.)
- AES-GCM/HKDF/X25519 appear only in `internal/smoke` (test client), not in server paths.

---

## 7. Item 6 — Protobuf without protoc

`build.rs` (verified; no `protoc` binary, no C):

```rust
fn main() {
    let proto = "../proto/aether_wire.proto";   // repo: /home/user/video-call/proto/aether_wire.proto
    let fds = protox::compile([proto], ["../proto"]).expect("protox");
    prost_build::Config::new()
        .bytes(["."])                            // bytes fields as bytes::Bytes (zero-copy from the frame buffer)
        .compile_fds(fds)
        .expect("prost-build");
    println!("cargo:rerun-if-changed={proto}");
}
// src: pub mod wire { include!(concat!(env!("OUT_DIR"), "/aether.wire.v1.rs")); }
```

Result: 1 734 generated lines; package `aether.wire.v1` → file `aether.wire.v1.rs`; oneofs become
`client_frame::Body`, `server_frame::Body`, `self_sync::Op`, …; enums `encrypted_message::Type::Ciphertext`,
`encrypted_message::Flag::Silent`, …; the `type` field is `r#type`.

Golden check (`backend/internal/wire/wire_test.go` `TestGoldenEncodingMatchesKotlin`): `ClientFrame{seq:42,
send: EncryptedMessage{id: 01..10, sender_user: 20..2f, sender_device:1, recipient: 40..4f,
type: CIPHERTEXT, ciphertext:"sealed", flags: SILENT}}` encodes to
`082a12440a100102030405060708090a0b0c0d0e0f101210202122232425262728292a2b2c2d2e2f18012210404142434445464748494a4b4c4d4e4f30013a067365616c65644801`
(72 bytes) byte-identically, and decodes back equal.

---

## 8. Item 7 — Runtime and allocator knobs

Findings (numbers in §4.2 and below):

| Knob | Effect measured | Recommendation |
|---|---|---|
| `current_thread` vs `multi_thread(1/2/4/8)` | idle RSS 5.5–5.9 MiB (±0.4); per-conn identical; mt uses less CPU per message (6.6 vs 9.1 µs) | `multi_thread`, `worker_threads(2)` (leaves cores for fsync, TURN relaying, LiveKit); 4 if CPU-bound |
| `thread_stack_size(256 KiB)` vs default 2 MiB | none (stacks are virtual until touched) | leave default |
| `max_blocking_threads` | default 512 | 4–8 (redb commits / file I/O only) |
| glibc arenas (`MALLOC_ARENA_MAX=1/2`) | no effect at steady state for the HTTP server; fjall with flush thread: 54 → 26 MiB | set `MALLOC_ARENA_MAX=2` in the systemd unit (glibc default is 8 × cores = 64 arenas) |
| glibc retention after churn (3 × 2000 connect/disconnect) | RSS stays at 42.0 MiB (mt) / 39.6 MiB (ct); `M_TRIM_THRESHOLD_=128K` no help | call `libc::malloc_trim(0)` from a timer (e.g. every 60 s when the connection count fell) → **9.5 MiB** (mt) / 6.5 MiB (ct). `libc 0.2.192` is FFI declarations only, no C build. Guard with `#[cfg(target_env = "gnu")]`. |
| static musl (`x86_64-unknown-linux-musl`, mallocng) | idle **3.0 MiB**, 16.0 KiB/conn, returns to 3.0 MiB after churn without trimming; +57 % CPU in an allocation-heavy mt handshake burst (55 vs 35 ticks), equal in ct | best for minimum RSS and a single static binary; prefer glibc if CPU matters more |
| mimalloc 0.1.52 (C) | idle 14.1 MiB, 19.5 KiB/conn | no |
| tikv-jemallocator 0.8.0 (C) | not measured | no (C; same class as mimalloc) |
| pure-Rust global allocator | not advisable: the available ones (`talc`, `rlsf`, buddy allocators) target `no_std`/wasm, use one global lock and/or a fixed arena; no thread caches, no OS return policy | no |

Proposed runtime builder:

```rust
tokio::runtime::Builder::new_multi_thread()
    .worker_threads(2)
    .max_blocking_threads(8)
    .enable_all()
    .build()?
```

---

## 9. Item 8 — TURN server

What coturn does today (`backend/coturn/turnserver.conf`, verbatim settings): `listening-port=3478`
(UDP+TCP), `tls-listening-port=443`, `min-port=49160`, `max-port=49200`, `use-auth-secret`,
`realm=aether.local`, `fingerprint`, `stale-nonce=600`, TLS ≥ 1.2 with
`ECDHE-ECDSA-AES128-GCM-SHA256:ECDHE-RSA-AES128-GCM-SHA256:ECDHE-ECDSA-CHACHA20-POLY1305:ECDHE-RSA-CHACHA20-POLY1305`,
`user-quota=12`, `total-quota=1200`, `max-bps=3000000`, `no-multicast-peers`, `denied-peer-ip` for
`0.0.0.0-0.255.255.255`, `127.0.0.0-127.255.255.255`, `169.254.0.0-169.254.255.255`, `::1`,
`no-software-attribute`. Credentials: username `"<expiry-unix>:<userId>"`, password
`base64(HMAC-SHA1(secret, username))`; coturn rejects expired usernames. Clients receive URIs such as
`turns:turn.aether.local:443?transport=tcp`.

| Candidate | Pure Rust? | REST (use-auth-secret) | TCP / TLS listener | Peer deny list, quotas | Verdict |
|---|---|---|---|---|---|
| `turn 0.17.4` (webrtc-rs, port of pion/turn) | **no** — `ring` via `stun 0.17.4` and `turn::server::integrity` | `LongTermAuthHandler` does `username.parse::<u64>()` on the **whole** username → **rejects `"1800086400:01J9…"`**; a custom `AuthHandler` (≈ 20 lines) would fix it | UDP `Conn` only; no TCP/TLS framing | none | not usable as-is |
| `turn-server 4.1.5` (mycrl/turn-rs; binary-first, 13 k downloads) | **no** — `aws-lc-rs` (prebuilt-nasm), `mimalloc` | `static-auth-secret` computes the coturn password, but **"the timestamp is not verified"** (source comment) → credentials never expire | UDP, TCP, TLS (aws-lc rustls), RFC 6062 | no peer-address filtering found | not acceptable without patches |
| `turn-rs 1.2.2` | older library of the same author, 5.6 k downloads | — | — | — | no |
| `stun-rs 0.1.11` | **yes** (`hmac-sha1`, `hmac-sha256`, `md5`, `crc`, `precis-*`) | codec only (STUN + TURN attributes, MESSAGE-INTEGRITY(-SHA256), FINGERPRINT, OpaqueString) | n/a | n/a | **use as the codec** |

**Recommendation:** hand-write the RFC 8656 subset coturn is configured for, in-process, on `stun-rs`:
- Listeners: UDP 3478, TCP 3478 (RFC 8656 §5 framing: STUN messages and 4-byte-aligned ChannelData on the
  stream), TLS on 443 via the same rustls/graviola acceptor (TLS 1.3; coturn also allowed 1.2 — check the
  Android WebRTC stack still negotiates 1.3 before dropping 1.2).
- Methods: Binding; Allocate (REQUESTED-TRANSPORT = UDP only), Refresh (LIFETIME, 0 = delete), CreatePermission,
  ChannelBind (0x4000–0x4FFF, 10 min), Send/Data indications, ChannelData.
- Long-term credentials: 401 with REALM `aether.local` + NONCE; key = `MD5(username ":" realm ":" password)`
  with password = `base64(HMAC-SHA1(secret, username))`; reject when the integer before the first `:` is
  < now; 438 Stale Nonce after 600 s; FINGERPRINT (`CRC-32 ^ 0x5354554E`) on every response; no SOFTWARE.
- Policy: relay ports 49160–49200, allocations per username ≤ 12, total ≤ 1200, 3 Mbit/s per allocation,
  deny peers in 0.0.0.0/8, 127.0.0.0/8, 169.254.0.0/16, ::1, multicast — and in practice also RFC 1918,
  100.64/10 and fc00::/7 unless the deployment needs LAN relaying.
- Estimate: ≈ 2 000–2 500 lines of Rust + tests (allocation table and timers ≈ 600, auth/nonce ≈ 250,
  UDP/TCP/TLS I/O and ChannelData ≈ 600, policy/quotas/rate ≈ 300, tests ≈ 600+), 1–2 weeks including
  interop testing with libwebrtc (the Android client) and `turnutils_uclient`.
- Interim option: keep coturn as a separate process (it is C, but it is not part of the Rust binary; the
  gateway only mints credentials, which is already pure Rust — §6.1).

---

## 10. Pure-Rust audit

`cargo tree -e normal,build --target x86_64-unknown-linux-gnu -i cc` returned nothing for every probe
built with the recommended crates (HTTP, HTTP/3, crypto, protobuf, storage, zstd). With the `ring`
feature enabled it shows `cc v1.15.0 ← ring v0.17.14 [build-dependencies]`.

| Crate | Contains C / asm? | Build needs |
|---|---|---|
| tokio, hyper, hyper-util, h2, http, bytes, fastwebsockets, h3, h3-quinn, quinn, quinn-proto, quinn-udp | Rust (quinn-udp/socket2/redb/tokio call libc through `libc` FFI declarations) | rustc |
| rustls, tokio-rustls, rustls-pki-types, rustls-webpki | Rust | rustc |
| graviola / rustls-graviola | Rust + inline `asm!` (formally verified s2n-bignum routines translated to Rust asm) | rustc only — "no C compiler, assembler or other tooling". Requires x86_64 `aes, ssse3, avx, avx2, adx, bmi2, pclmulqdq` (Zen 1: all present) |
| RustCrypto (`aes-gcm`, `sha2`, `sha1`, `hmac`, `hkdf`, `p256`, `rsa`) | Rust + `core::arch` intrinsics, runtime-detected (`cpufeatures`) | rustc |
| dalek (`ed25519-dalek`, `curve25519-dalek`, `x25519-dalek`) | Rust + AVX2 intrinsics backend | rustc |
| redb, fjall (+ lsm-tree, lz4_flex) | Rust | rustc |
| ruzstd, zstd-rs, structured-zstd | Rust | rustc |
| prost, prost-build, protox | Rust (no protoc) | rustc |
| **ring** | C + perlasm assembly | `cc` + C compiler |
| **aws-lc-rs / aws-lc-sys** | C (+ optional NASM) | cmake/cc |
| **mimalloc, tikv-jemallocator, zstd-sys, libsqlite3-sys** | C | cc |

---

## 11. Recommended dependency list (exact, all verified on rustc 1.97.0)

```toml
[dependencies]
# runtime + HTTP/1.1 + HTTP/2
tokio            = { version = "=1.54.2", features = ["rt", "rt-multi-thread", "net", "time", "sync", "macros", "signal", "io-util", "fs"] }
hyper            = { version = "=1.13.1", features = ["server", "http1", "http2"] }
hyper-util       = { version = "=0.1.22", features = ["server-auto", "tokio", "http1", "http2"] }
http             = "=1.6.0"
http-body-util   = "=0.1.5"
bytes            = "=1.12.2"
futures-util     = { version = "=0.3.34", default-features = false }
fastwebsockets   = { version = "=0.10.0", features = ["upgrade"] }
# TLS (pure-Rust crypto provider)
rustls           = { version = "=0.23.49", default-features = false, features = ["std", "logging"] }
tokio-rustls     = { version = "=0.26.6", default-features = false }
rustls-graviola  = "=0.4.6"            # pulls graviola =0.4.6
rustls-pki-types = { version = "=1.16.0", features = ["std"] }
# HTTP/3
quinn            = { version = "=0.11.12", default-features = false, features = ["runtime-tokio", "log"] }
quinn-proto      = { version = "=0.11.19", default-features = false, features = ["log"] }
h3               = "=0.0.9"
h3-quinn         = "=0.0.12"
# crypto (single RustCrypto generation: digest 0.11 / aead 0.6)
aes-gcm          = "=0.11.1"
hmac             = "=0.13.0"
hkdf             = "=0.13.0"
sha2             = "=0.11.3"
sha1             = "=0.11.0"
ed25519-dalek    = { version = "=3.0.0", features = ["pkcs8", "alloc"] }
p256             = { version = "=0.14.0", features = ["ecdsa", "ecdh", "arithmetic", "pkcs8", "sha256"] }
subtle           = "=2.6.1"
getrandom        = "=0.4.4"
base64           = "=0.23.1"
# protobuf
prost            = "=0.14.6"
# storage
redb             = "=5.0.1"
# zstd (chat_v1 dictionary)
ruzstd           = "=0.9.1"            # decode
zstd-rs          = "=0.1.0"            # encode (magicless + dictionary); alt: structured-zstd =0.5.0 (default-features=false, ["std","hash"])
# allocator control (glibc builds)
libc             = "=0.2.192"          # malloc_trim(0); FFI declarations only

[build-dependencies]
prost-build      = "=0.14.6"
protox           = "=0.10.0"

[dev-dependencies]
zstd-rs          = "=0.1.0"            # differential decode fuzzing against ruzstd
```

Optional / only if needed: `x25519-dalek = "=3.0.0"`, `curve25519-dalek = "=5.1.0"` (nothing in the server
uses them), `fjall = "=3.1.13"`, `stun-rs = "=0.1.11"` (TURN codec, §9), `structured-zstd = "=0.5.0"`.
Not recommended: `tokio-tungstenite` (memory), `ring`/`aws-lc-rs` (C), `mimalloc`/`tikv-jemallocator` (C,
RSS), `rsa` (unused), `jsonwebtoken` (hand-roll for byte identity), `turn`/`turn-server` (§9).

---

## 12. Gotchas (things that will silently break wire compatibility or the RAM budget)

- **G-ZSTD-1** The dictionary is a *formatted* zstd dictionary (magic `0xEC30A437`, id 1), not raw
  content. Load with `DictionaryFormat::Zstd` / `Dictionary::decode_dict`.
- **G-ZSTD-2** Rust encoders cannot reproduce Go's bytes. `TestGoldenInteropFrames` asserts the *Go
  encoder's* output is byte-identical to `testdata/go_frames_v1.bin`; the Android copy
  (`core/network/src/test/resources/zdict/go_frames_v1.bin`, `WireFrameCodecTest`) only *decodes* those
  frames. The Rust test must decode every golden pair, check `header>>4 == 1` exactly for payloads > 48,
  and round-trip its own encoding — **not** compare re-encoded bytes. Do not regenerate the golden file
  from Rust.
- **G-ZSTD-3** Reject frames whose descriptor has dict-id bits set (`fhd & 0x03 != 0` → `ErrMalformed`)
  *before* decoding: structured-zstd/zstd-rs would happily decode them. Header nibble rules: codec 0 with
  version ≠ 0 → `ErrUnknownDict`; codec 1 with version ≠ 1 → `ErrUnknownDict`; codec ≥ 2 → `ErrUnknownCodec`;
  empty → `ErrEmpty`; `{0x11}` → `ErrMalformed`.
- **G-ZSTD-4** The 4 MiB limit must hold for frames *without* Frame_Content_Size too (hostile peers):
  bound incremental decoding, don't trust the header alone. Go additionally maps window-size overflow to
  `ErrTooLarge` (`WithDecoderMaxMemory(4 MiB)`): set `set_max_window_size(4 << 20)` in ruzstd.
- **G-ZSTD-5** Re-creating a decoder/dictionary per frame costs 200–270 µs (70–100× the reused path).
- **G-STORE-1** redb `Durability::None` commits are lost on *any* crash (0/100 000 after `abort()`), and
  delay page reuse (file +50 %). Only Immediate commits may back an acknowledgement.
- **G-STORE-2** redb 5.0 changed the on-disk encoding of `Option<&str>`/`Option<String>`/`Option<bool>`/
  `Option<char>`; keep table types to `&[u8]` and integers.
- **G-STORE-3** fjall preallocates a 64 MiB journal file and keeps 64 MiB memtables per keyspace by
  default (RSS ~100 MiB for this workload).
- **G-WS-1** The Go server accepts `Subprotocols: []string{"aether.relay.v1"}` and the Android client
  sends `Sec-WebSocket-Protocol: aether.relay.v1` (`OkHttpWebSocketConnector`). `fastwebsockets::upgrade`
  does **not** negotiate subprotocols — add `Sec-WebSocket-Protocol: aether.relay.v1` to the 101 response
  when the client offered it. Also: permessage-deflate must stay off (Go: `CompressionDisabled`), and set
  `set_max_message_size(256 << 10)` (Go `ws.SetReadLimit(MaxFrameSize)`, `MaxFrameSize = 256 << 10`;
  fastwebsockets' default is `64 << 20`). fastwebsockets auto-pongs and auto-closes by default (keep).
- **G-WS-2** tokio-tungstenite's default config costs 148 KiB per connection.
- **G-H3-1** QUIC needs a provider whose TLS 1.3 suites carry `quic: Some(..)`; graviola's don't. Put
  `TLS13_AES_128_GCM_SHA256` first (`initial_suite_from_provider` looks it up; Initial packets always use it).
- **G-H3-2** `max_early_data_size = 0` (Go `Allow0RTT: false`); keep-alive 20 s, idle timeout 60 s,
  256 bidi streams — the Android Cronet side uses `QUIC_IDLE_TIMEOUT_S = 300` and migrates idle
  connections; the server's 60 s idle timeout + 20 s keep-alive is what keeps them alive.
- **G-H3-3** Send `Alt-Svc: h3=":<port>"; ma=2592000` on HTTP/1.1 and HTTP/2 responses (not on HTTP/3).
- **G-TLS-1** `rustls` with `default-features = false` has **no** provider; every `ServerConfig` must be
  built with `builder_with_provider(Arc::new(rustls_graviola::default_provider()))` (or install it as the
  process default). graviola negotiates X25519MLKEM768 first; ring (if ever swapped in) does not.
- **G-CRYPTO-1** Use ed25519-dalek's non-strict `verify` to match Go's acceptance rules; `verify_strict`
  is stricter.
- **G-CRYPTO-2** OPRF hash-to-curve reduces SHA-256 output **mod p** before the square-root test
  (outputs ≥ p happen with probability ≈ 2⁻³²; untested by the vectors, so unit-test `reduce` directly)
  and always takes the **even** y. Accept only 33-byte (`02`/`03`) or 65-byte (`04`) points.
- **G-CRYPTO-3** JWT claim order and `{"alg":"EdDSA","typ":"JWT"}` header must be emitted exactly as
  golang-jwt does if byte-identical tokens are wanted (verified possible); verification must accept any
  JSON order (tokens issued by the Go server before cut-over stay valid until `exp`).
- **G-PB-1** prost drops unknown fields on decode; Go's protobuf preserves and re-emits them. If the Rust
  relay decodes and re-encodes a client message (rather than forwarding the original bytes), fields
  added by newer clients are lost. Forward original byte slices where the Go code forwards messages.
- **G-RT-1** glibc never returns the post-churn heap (42 MiB after 3×2000 connections) without
  `malloc_trim(0)`.
- **G-CPU-1** Don't build with `target-cpu=native` on an AVX-512 host for the Zen 1 box.

---

## 13. Test assets the Rust implementation must reuse

| Asset | Used for | Verified here |
|---|---|---|
| `backend/internal/codec/chat_v1.zdict` | dictionary (embed with `include_bytes!`) | ✔ |
| `backend/internal/codec/testdata/go_frames_v1.bin` (11 × (uvarint len, payload, uvarint len, frame)) | decode vectors | ✔ ruzstd, structured-zstd, libzstd |
| `backend/internal/codec/testdata/chat_bursts_v1.bin` (400 × (uvarint len, payload)) | ratio (≥ 46 %), round trip | ✔ |
| `backend/internal/codec/testdata/libzstd_frame.bin` (35 bytes → `"hey! running a bit late, be there in 10 min. sorry 😅 see you soon"`) | libzstd-produced frame | ✔ |
| OPRF vectors in `directory/discovery_test.go` `TestCrossLanguageVectors` | §6.1 | ✔ |
| TURN vector in `calls/calls_test.go` | §6.1 | ✔ |
| golden `ClientFrame` hex in `wire/wire_test.go` | §7 | ✔ |

Go tests whose behaviour the Rust codec/crypto/proto tests should pin (one line each):
`TestSmallPayloadsAreRaw` (0/1/47/48-byte payloads → header 0x00, round trip),
`TestIncompressiblePayloadFallsBackToRaw` (300 LCG bytes → raw),
`TestChatBurstsRoundTripAndSave` (all bursts round-trip, savings ≥ 46 %),
`TestDecodesLibzstdFrame` (libzstd level-19 magicless frame decodes to the known string),
`TestFrameLayoutIsMagiclessWithoutDictID` (first burst → header 0x11, `f[1]&0x03 == 0`, `f[1]&0x04 == 0`,
no magic at `f[1..5]`),
`TestRejectsBadFrames` (empty/`70 01 02`/`1F 20 00`/`01 61`/`11`/`11 20 44 FF FF FF`/`11 21 01 44` →
Empty/UnknownCodec/UnknownDict/UnknownDict/Malformed/Malformed/Malformed),
`TestDecodedSizeLimit` (limit 1024, 10 500-byte payload → TooLarge or Malformed),
`TestConcurrentUse` (8 workers round-trip all bursts),
`TestEmbeddedDictionaryHeader` (magic `0xEC30A437`, id 1),
`TestGoldenInteropFrames` (Rust variant: decode-only, see G-ZSTD-2),
`TestTURNCredentialsMatchCoturnRESTScheme`, `TestHashToCurveIsDeterministicAndOnCurve` (even y, on curve,
deterministic), `TestCrossLanguageVectors`, `TestBlindedEvaluationMatchesTheStoredTag`,
`TestGoldenEncodingMatchesKotlin`, `TestAckBatchIsCompact` (ack of 50 ids ≤ 16·50 + 12 bytes).

---

## 14. Open questions

1. Is zstd-rs 0.1.0 (single release, 3 months old) acceptable as the production encoder, given the
   interop/fuzz evidence, or should the server encode with structured-zstd (older lineage) — or send raw
   until a second release of either appears?
2. Is coturn allowed to stay as a sidecar for v1 of the Rust gateway, or must TURN be in-process from
   day one (≈ 2 000–2 500 LOC)?
3. TLS 1.2: the Go gateway is TLS 1.3-only, coturn allows 1.2. Is any client path (Android WebRTC TURN
   over TLS) known to need 1.2?
4. Should HTTP/3 ship in the first Rust release (≈ 75 KiB per QUIC device, custom crypto glue to audit)
   or follow once the WebSocket/h2 paths are conformance-tested?
5. fsync latency of the real EliteDesk SSD is unknown; measure `dd bs=4k oflag=dsync` there to size the
   group-commit window (target: commit p99 < 10 ms).

---

## Appendix A — probe inventory (scratch, not committed)

`/tmp/claude-0/s/843552072109/scratchpad/rustprobe/`: `zstdprobe` (codec), `zfuzz` (mutation fuzz),
`libzstd_check.py` (reference libzstd via ctypes), `gocodec` (Go codec copy + cross-decode test),
`kvbench` (redb/fjall), `httpws` (hyper/h2/TLS/WS server), `goclient` (WS/h2 load client),
`goserver` (Go baseline), `h3probe` (pure-Rust HTTP/3), `goh3client`, `goh3server`, `cryptoprobe`,
`gocrypto` (Go vectors), `protoprobe`, `turnprobe`, `turnprobe2`, `measure.sh`, `cpubench.sh`.

## Appendix B — pure-Rust QUIC packet/header protection for rustls (verified against quic-go v0.59.1)

```rust
#![allow(deprecated)] // aead 0.6 keeps AeadInPlace as a deprecated blanket over AeadInOut
use aes_gcm::{aead::{array::Array as GenericArray, AeadInPlace, KeyInit},
              aes::{cipher::BlockCipherEncrypt, Aes128, Aes256}, Aes128Gcm, Aes256Gcm, Tag};
use rustls::{crypto::cipher::{AeadKey, Iv, Nonce}, quic, Error};

pub struct AesGcmQuic(pub usize); // key length 16 or 32
pub static AES128_QUIC: AesGcmQuic = AesGcmQuic(16);
pub static AES256_QUIC: AesGcmQuic = AesGcmQuic(32);
enum Gcm { A128(Aes128Gcm), A256(Aes256Gcm) }
enum Hp { A128(Aes128), A256(Aes256) }
struct PacketKey { gcm: Gcm, iv: Iv }
struct HeaderKey(Hp);

impl quic::Algorithm for AesGcmQuic {
    fn packet_key(&self, key: AeadKey, iv: Iv) -> Box<dyn quic::PacketKey> {
        let k = key.as_ref();
        Box::new(PacketKey { iv, gcm: match self.0 { 16 => Gcm::A128(Aes128Gcm::new_from_slice(k).unwrap()),
                                                     _ => Gcm::A256(Aes256Gcm::new_from_slice(k).unwrap()) } })
    }
    fn header_protection_key(&self, key: AeadKey) -> Box<dyn quic::HeaderProtectionKey> {
        let k = key.as_ref();
        Box::new(HeaderKey(match self.0 { 16 => Hp::A128(Aes128::new_from_slice(k).unwrap()),
                                          _ => Hp::A256(Aes256::new_from_slice(k).unwrap()) }))
    }
    fn aead_key_len(&self) -> usize { self.0 }
}

impl quic::PacketKey for PacketKey {
    fn encrypt_in_place(&self, pn: u64, header: &[u8], payload: &mut [u8]) -> Result<quic::Tag, Error> {
        let nonce = Nonce::new(&self.iv, pn).0;                 // iv XOR packet number (RFC 9001 §5.3)
        let n = GenericArray::from_slice(&nonce[..]);
        let tag = match &self.gcm { Gcm::A128(c) => c.encrypt_in_place_detached(n, header, payload),
                                    Gcm::A256(c) => c.encrypt_in_place_detached(n, header, payload) }
            .map_err(|_| Error::EncryptError)?;
        Ok(quic::Tag::from(tag.as_slice()))
    }
    fn decrypt_in_place<'a>(&self, pn: u64, header: &[u8], payload: &'a mut [u8]) -> Result<&'a [u8], Error> {
        if payload.len() < 16 { return Err(Error::DecryptError); }
        let split = payload.len() - 16;
        let (msg, tag) = payload.split_at_mut(split);
        let nonce = Nonce::new(&self.iv, pn).0;
        let n = GenericArray::from_slice(&nonce[..]);
        let tag = Tag::from_slice(tag);
        match &self.gcm { Gcm::A128(c) => c.decrypt_in_place_detached(n, header, msg, tag),
                          Gcm::A256(c) => c.decrypt_in_place_detached(n, header, msg, tag) }
            .map_err(|_| Error::DecryptError)?;
        Ok(&payload[..split])
    }
    fn tag_len(&self) -> usize { 16 }
    fn confidentiality_limit(&self) -> u64 { 1 << 23 } // RFC 9001 §6.6 (AES-GCM)
    fn integrity_limit(&self) -> u64 { 1 << 52 }
}

impl HeaderKey {
    // RFC 9001 §5.4.1, same semantics as rustls' ring implementation.
    fn xor(&self, sample: &[u8], first: &mut u8, pn: &mut [u8], unmasking: bool) -> Result<(), Error> {
        if sample.len() != 16 { return Err(Error::General("sample of invalid length".into())); }
        let mut block = GenericArray::try_from(sample).unwrap();
        match &self.0 { Hp::A128(c) => c.encrypt_block(&mut block), Hp::A256(c) => c.encrypt_block(&mut block) }
        let (first_mask, pn_mask) = block.split_first().unwrap();
        if pn.len() > pn_mask.len() { return Err(Error::General("packet number too long".into())); }
        let bits = if *first & 0x80 == 0x80 { 0x0f } else { 0x1f };   // long header: 4 bits, short: 5
        let first_plain = if unmasking { *first ^ (first_mask & bits) } else { *first };
        let pn_len = (first_plain & 0x03) as usize + 1;
        *first ^= first_mask & bits;
        for (d, m) in pn.iter_mut().zip(pn_mask).take(pn_len) { *d ^= m; }
        Ok(())
    }
}
impl quic::HeaderProtectionKey for HeaderKey {
    fn encrypt_in_place(&self, s: &[u8], f: &mut u8, pn: &mut [u8]) -> Result<(), Error> { self.xor(s, f, pn, false) }
    fn decrypt_in_place(&self, s: &[u8], f: &mut u8, pn: &mut [u8]) -> Result<(), Error> { self.xor(s, f, pn, true) }
    fn sample_len(&self) -> usize { 16 }
}

/// graviola's provider, AES-GCM TLS 1.3 suites re-wrapped with QUIC support, AES-128-GCM first.
pub fn quic_provider() -> rustls::crypto::CryptoProvider {
    use rustls::{CipherSuite, SupportedCipherSuite, Tls13CipherSuite};
    let mut p = rustls_graviola::default_provider();
    p.cipher_suites = p.cipher_suites.iter().filter_map(|cs| match cs {
        SupportedCipherSuite::Tls13(s) => {
            let quic: &'static dyn quic::Algorithm = match s.common.suite {
                CipherSuite::TLS13_AES_128_GCM_SHA256 => &AES128_QUIC,
                CipherSuite::TLS13_AES_256_GCM_SHA384 => &AES256_QUIC,
                _ => return None,
            };
            Some(SupportedCipherSuite::Tls13(Box::leak(Box::new(Tls13CipherSuite {
                common: rustls::crypto::CipherSuiteCommon { suite: s.common.suite,
                    hash_provider: s.common.hash_provider, confidentiality_limit: s.common.confidentiality_limit },
                hkdf_provider: s.hkdf_provider, aead_alg: s.aead_alg, quic: Some(quic) }))))
        }
        _ => None,
    }).collect();
    p.cipher_suites.sort_by_key(|cs| cs.suite() != CipherSuite::TLS13_AES_128_GCM_SHA256);
    p
}

/// quinn stateless-reset key (HMAC-SHA256) and retry/NEW_TOKEN key (HKDF-SHA256 -> AES-256-GCM, zero nonce),
/// replacing quinn-proto's ring-only impls.
pub struct ResetKey(pub [u8; 64]);
impl quinn_proto::crypto::HmacKey for ResetKey {
    fn sign(&self, data: &[u8], out: &mut [u8]) {
        use hmac::Mac;
        let mut m = <hmac::Hmac<sha2::Sha256> as hmac::KeyInit>::new_from_slice(&self.0).unwrap();
        m.update(data); out.copy_from_slice(&m.finalize().into_bytes());
    }
    fn signature_len(&self) -> usize { 32 }
    fn verify(&self, data: &[u8], sig: &[u8]) -> Result<(), quinn_proto::crypto::CryptoError> {
        use hmac::Mac;
        let mut m = <hmac::Hmac<sha2::Sha256> as hmac::KeyInit>::new_from_slice(&self.0).unwrap();
        m.update(data); m.verify_slice(sig).map_err(|_| quinn_proto::crypto::CryptoError)
    }
}
pub struct TokenKey(pub [u8; 32]);
struct TokenAead(Aes256Gcm);
impl quinn_proto::crypto::HandshakeTokenKey for TokenKey {
    fn aead_from_hkdf(&self, random_bytes: &[u8]) -> Box<dyn quinn_proto::crypto::AeadKey> {
        let mut k = [0u8; 32];
        hkdf::Hkdf::<sha2::Sha256>::from_prk(&self.0).unwrap().expand(random_bytes, &mut k).unwrap();
        Box::new(TokenAead(Aes256Gcm::new_from_slice(&k).unwrap()))
    }
}
impl quinn_proto::crypto::AeadKey for TokenAead {
    fn seal(&self, data: &mut Vec<u8>, aad: &[u8]) -> Result<(), quinn_proto::crypto::CryptoError> {
        self.0.encrypt_in_place(GenericArray::from_slice(&[0u8; 12]), aad, data).map_err(|_| quinn_proto::crypto::CryptoError)
    }
    fn open<'a>(&self, data: &'a mut [u8], aad: &[u8]) -> Result<&'a mut [u8], quinn_proto::crypto::CryptoError> {
        if data.len() < 16 { return Err(quinn_proto::crypto::CryptoError); }
        let split = data.len() - 16;
        let (msg, tag) = data.split_at_mut(split);
        let tag = *Tag::from_slice(tag);
        self.0.decrypt_in_place_detached(GenericArray::from_slice(&[0u8; 12]), aad, msg, &tag)
            .map_err(|_| quinn_proto::crypto::CryptoError)?;
        Ok(msg)
    }
}
```
