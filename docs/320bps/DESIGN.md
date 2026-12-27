# Design and limits

The estimator preserves fractional kbit/s and separately tracks acknowledged relay payload bits per second. It ignores idle intervals and overlapping observations. Three samples totaling at least 256 bytes qualify. Samples expire with the path and throughput freshness window. A sub-kbit/s sample or RTT at least four seconds selects conservative handling. This measures useful payload including reply latency. It cannot separate uplink and downlink capacity.

On scarce reconnects one TLS WebSocket starts first. A transport failure may fall back to QUIC, while authorization failures propagate. A scarce path limits new outbox claims to one row and serializes text dispatch. Heartbeat waits are bounded between 45 and 120 seconds there. The gateway keeps its existing resource limits. A tus upload over 1,024 bytes yields through the transient error path at a chunk boundary. The server requires a complete encrypted chunk on each PATCH. No new partial object format has shipped.

A check-in starts as an exact draft, including the local UTC selection time. The user reviews and sends it as ordinary encrypted text. No remote phrase catalog is required. Only an unchanged standalone direct check-in receives the local priority hint. A single SQLCipher metadata slot points to its existing idempotency key. The hint only applies to the first attempt and cannot outrank higher priority lanes. All ordinary queue rows remain intact.

Nearby discovery is user-started. Both ends compare the displayed code. The device must be registered locally, verified and unblocked. Mesh queueing preserves the normal relay row. A nearby handoff never advances a delivery tick. The recipient applies the encrypted message with the existing sync engine. Receipt reconciliation and revocation still require test coverage.

Speech packs are installed explicitly using pinned archive sizes and SHA-256. Draft recognition reads a local review file. Text-only selection discards the recording and opens the ordinary editor. Codec 2 remains debug-only. Normal voice capture and WebRTC stay available. A low-rate note uses a protected document with version byte 1, a mode byte, a big-endian PCM sample count and whole aligned frames. An old client sees a document and needs an ordinary voice note or text instead. Do not send experimental audio unless the peer supports it.

Rollback requires no protocol or database migration. Use the original branch and omit the native build property. Existing experimental documents require a compatible decoder. Do not redistribute native binaries before completing LGPL 2.1 source, attribution and relinking requirements.

## Stalled connection setup

A heartbeat timeout or an unsuccessful setup lasting at least eight seconds signals a possible stall. The hint expires after the throughput staleness window and is cleared on a route change. The preferred TLS connector for constrained paths clones the existing OkHttp stack. Its configured connect, read, write and call budgets are 90, 180, 90 and 240 seconds respectively. WebSocket upgrade behavior may supersede the call timeout. No gateway liveness timer was relaxed. The session preference is explicit, does not survive exit and cannot supply measured throughput.
