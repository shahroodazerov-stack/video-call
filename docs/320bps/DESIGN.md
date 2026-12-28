# Design and limits

The estimator preserves fractional kbit/s and separately tracks acknowledged relay payload bits per second. It ignores idle intervals and overlapping observations. Three samples totaling at least 256 bytes qualify. Samples expire with the path and throughput freshness window. A sub-kbit/s sample or RTT at least four seconds selects conservative handling. This measures useful payload including reply latency. It cannot separate uplink and downlink capacity.

On scarce reconnects one TLS WebSocket starts first. A transport failure may fall back to QUIC, while authorization failures propagate. A scarce path limits new outbox claims to one row and serializes text dispatch. Heartbeat waits are bounded between 45 and 120 seconds there. The gateway retains its connection and per-network admission limits. A tus upload over 1,024 bytes yields through the transient error path at a chunk boundary. The server requires a complete encrypted chunk on each PATCH. No new partial object format has shipped.

A check-in starts as an exact draft, including the local UTC selection time. The user reviews and sends it as ordinary encrypted text. No remote phrase catalog is required. Only an unchanged standalone direct check-in receives the local priority hint. A single SQLCipher metadata slot points to its existing idempotency key. The hint only applies to the first attempt and cannot outrank higher priority lanes. All ordinary queue rows remain intact.

Nearby discovery is user-started. Both ends compare the displayed code. The device must be registered locally, verified and unblocked. Mesh queueing preserves the normal relay row. A nearby handoff never advances a delivery tick. The recipient applies the encrypted message with the existing sync engine. Receipt reconciliation and revocation still require test coverage.

Speech packs are installed explicitly using pinned archive sizes and SHA-256. Draft recognition reads a local review file. Text-only selection discards the recording and opens the ordinary editor. Codec 2 remains debug-only. Normal voice capture and WebRTC stay available. A low-rate note uses a protected document with version byte 1, a mode byte, a big-endian PCM sample count and whole aligned frames. An old client sees a document and needs an ordinary voice note or text instead. Do not send experimental audio unless the peer supports it.

Rollback requires no protocol or database migration. Use the original branch and omit the native build property. Existing experimental documents require a compatible decoder. Do not redistribute native binaries before completing LGPL 2.1 source, attribution and relinking requirements.

## Stalled connection setup

A heartbeat timeout or an unsuccessful setup lasting at least eight seconds signals a possible stall. The hint expires after the throughput staleness window and is cleared on a route change. The preferred TLS connector for constrained paths clones the existing OkHttp stack. Its configured connect, read, write and call budgets are 90, 240, 90 and 480 seconds respectively. WebSocket upgrade behavior may supersede the call timeout. The gateway relay idle timer remains 330 seconds. The session preference is explicit, does not survive exit and cannot supply measured throughput.


## TLS setup and recovery

The TCP listener still requires a parsed ClientHello within the original setup window. A ClientHello that consumes at least one quarter of that window may receive one final-flight extension if the ordinary handshake deadline expires. The extra time is capped at seven times the normal timeout or 210 seconds, whichever is smaller. A completed handshake that exceeded the normal deadline can acquire a slot from the same pool for a header deadline of up to five times the normal timeout or 150 seconds. HTTP/1 keeps its slot through keep-alive until close or upgrade. The listener reserves no more than one such slot per 64 connections, capped at eight. There is no waiting list. Shutdown cancels outstanding handshakes. The change does not affect QUIC.

On Android 10 and later the WebSocket connector can request the kernel's thin-stream retry policy only when sending over a scarce established connection. The first healthy send clears the linear retry request. The constrained setup asks for a maximum segment size of 896 bytes before connect. It remains subject to path and peer limits for the socket lifetime. The kernel decides whether the stream qualifies. The request does not change SYN retries. Unsupported kernels keep normal TCP behavior. This hint cannot change the shaper, the gateway or the peer's retransmission schedule.

After an unanswered stored delivery reaches the relay wake deadline, the gateway drops only live typing, voice activity and online refreshes until the next inbound frame. Durable frames, offline or paused transitions, calls and revocations retain their previous paths. The Android device records a confirmed push endpoint withdrawal in account record v3. Versions 1 and 2 reconcile once. A new push registration invalidates that confirmation before starting the request.

An independent due-receipt lookup skips an occupied page of text claims. The durable send timer uses the larger of measured reply latency and estimated frame service time, with room for three such windows up to 270 seconds. It retains the normal 90-second baseline when observations are absent. Estimates use the protobuf size before framing and do not claim an IP byte count. There is no renewal during a send.

Uploads require the returned PATCH offset to equal the prior offset plus the ciphertext length. A conflict invokes HEAD reconciliation. Only an exact chunk boundary or the end of the object can mark a chunk complete. Repeated session loss and non-progress are bounded. Partial encrypted ranges within a chunk remain unsupported.

On a scarce reattachment, the outbox still expedites immediately. The client waits for the first decrease in pending rows or a maximum of 30 seconds before requesting an explicit cursor page. An empty queue proceeds immediately. The server's live mailbox drain and the Android delivery reader remain active throughout. An unavailable queue count falls back to normal paging.

When the initial TCP handshake input consumes at least a quarter of the configured setup window, the server caps new TLS 1.3 tickets at one for that connection. Disabled tickets stay disabled. Normal TCP and QUIC settings stay unchanged. A slow client can retain one ticket for a future connection. A second concurrent connection may need a full handshake.

A check-in selection opens a confirmation with the destination and exact outgoing text. A later contact includes the UTC instant one hour after selection. Confirming inserts an editable draft. The normal send action remains separate. Catalog IDs are local. No code is substituted for user text.

A scarce device may post a sequence-zero SERVER_DELIVERY after persistence. Only successful cleanup of its own mailbox omits the empty response. A failure still follows the normal error path, and an envelope still in the mailbox is acknowledged again on redelivery. Peer-facing DELIVERED and READ requests remain sequenced. This mechanism provides no sender delivery evidence by itself.

After a recorded TIMEOUT the next claim of the same outbox row allows twice the normal reply wait on attempt two and three times on later attempts, capped at 270 s for the default configuration. I/O errors and gateway retry hints do not activate that extension. It does not alter delivery deadlines, acknowledge a row or reuse a recipient receipt as a relay confirmation.

A completed relay setup taking at least eight seconds signals scarcity and sets a floor for the next reply budget based on its elapsed time, capped at 270 s. The signal expires with the observation window, on route change or after three quick acknowledgements. It is not used as a payload throughput estimate. With a scarce path, the existing heartbeat may wait through a final interval only after fresh decoded inbound traffic in each of the two preceding waits. The total scheduled probe wait is bounded at 330 s. There is no second ping.

The initial TCP connector observes sockets still connecting four seconds into setup. If the same socket is connected and open at the initial budget boundary, TLS and HTTP upgrade can finish under the extended limits. Otherwise the normal connect plus read budget bounds setup. An experiment on ef63fa2 also requests an initial 536-byte TCP segment on Android 10 or later for the interactive WebSocket. The constrained retry retains its 896-byte request. These are hints subject to kernel and peer limits.

## Diagnostic packet attribution v2

The disposable queue adapter assigns local ordinals to IPv4 gateway TCP connections by client port. For data it also labels the same sequence start and payload length in the same direction with the same ordinal while resident in a bounded 256-slot table. No ports, sequence numbers, addresses or payloads are exported. Reused ports can alias, collisions can evict records, and partial or resegmented repeats may be missed. Compare offered bytes of repeated spans as a diagnostic only. The original trace checker continues to charge every packet individually. This addition leaves the queue schedule and loss draws unchanged. Run the Linux header fixture with the quick checks.

The Linux software-observer build additionally records decoded ClientFrame protobuf lengths and ServerFrame lengths before codec and transport framing. The class, disposable session ordinal, direction at the gateway and observer clock time appear in frames.jsonl. Both endpoints contribute. A server write attempt is not proof of successful receipt. The nonblocking diagnostic channel can lose events. Only the separate queue trace measures charged IP traffic. Normal gateway builds omit the frame observation code.
