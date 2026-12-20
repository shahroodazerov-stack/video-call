# aether-server (Rust) — engineering conventions

The Rust gateway is a drop-in, wire-compatible replacement for the Go gateway in `../backend`, built to run a whole
Aether deployment on one small machine: an HP EliteDesk 705 G4 SFF (AMD Ryzen 5 PRO 2400G, Zen 1, 4 cores / 8 threads,
4 MiB L3, 16 GB DDR4). The wire contract it must honour is `docs/contract/*.md` (extracted from the Go code); the
Android client must work against it unchanged.

## Resource posture (the point of this server)
- One process, one small tokio runtime (default 2 worker threads), one storage writer thread. No Redis, no
  PostgreSQL, no MinIO, no coturn: storage is embedded, the bus is in-process, blobs live on the local filesystem and
  the TURN relay is built in.
- No task or buffer per *idle* thing. Idle connections must cost only their socket + TLS state. Prefer `bytes::Bytes`
  for payloads (zero-copy fan-out), small bounded channels, and reusing buffers.
- No global lock on a hot path. Hot maps are sharded; counters are atomics.
- Storage writes go through the group-commit writer (`aether-store`); reads are synchronous and cheap.
- Never spawn unbounded work from client input: every queue, map and fan-out has a limit taken from the contract.

## Code laws (mirror the Android project's)
1. No placeholders: no `todo!`, `unimplemented!`, `TODO`/`FIXME`/`HACK` comments, no fake data in production paths.
2. No `unsafe` (workspace lint denies it).
3. No panics on input: no `unwrap`/`expect` outside tests unless the invariant is local and commented. Malformed
   client input is a 4xx, never a crash.
4. Logging only through `tracing` macros. Never log tokens, keys, OTP codes, phone numbers, push tokens or ciphertext.
5. Secret comparisons use `subtle::ConstantTimeEq`; key material is zeroized where it is held long-term.
6. Time comes from `aether_core::Clock` so tests can pin it.
7. Every Go test named in the contract's "Go tests → Rust tests" section has a Rust counterpart.

## Layout
| Crate | Role |
|---|---|
| `aether-core` | ULIDs, base64, JSON error envelope, Go-mux-compatible router, EdDSA access tokens, clock |
| `aether-proto` | `proto/aether_wire.proto` compiled by protox + prost at build time |
| `aether-codec` | the 1-byte-header zstd-dictionary frame codec shared with the client |
| `aether-store` | embedded ACID storage (accounts, keys, mailbox, media metadata, directory) with group commit |
| `aether-auth`, `aether-relay`, `aether-media`, `aether-calls`, `aether-directory`, `aether-preview` | HTTP/WebSocket services |
| `aether-turn` | built-in STUN/TURN relay (replaces coturn) |
| `aether-push` | wake-up pushes (FCM HTTP v1, UnifiedPush) for offline devices |
| `aether-server` | the binary: config, TLS, listeners, wiring, health, metrics |

## Before committing
```bash
cargo fmt --all
cargo clippy --workspace --all-targets -- -D warnings
cargo test --workspace
```
