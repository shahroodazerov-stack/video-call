# Ordered recovery on the dedicated QUIC relay

This is a warm diagnostic only. The Android build feature `records` requires the native transport. It offers TLS ALPN `aether-relay-rs/2` followed by `h3`. The gateway offers the former only with both direct TLS and contact probes enabled. Normal configurations retain HTTP/3. No fallback on failed authentication. No 0-RTT.

The first bidirectional stream uses the same length-prefixed bearer and two-byte response status as [direct TLS](DIRECT-TLS.md). Certificate validation, pins and the application authorization callback run before sending the bearer. Only a 200 response enables data. The gateway uses the existing authenticated relay handler and device replacement rules. The application sees the existing length-prefixed wire bytes in order.

## Wire rules

Each direction starts at logical byte offset zero after the status exchange. A stream write advances the offset by its byte count. On high RTT paths the sender may substitute a record for 1 through 1,200 consecutive bytes. A record can span frame boundaries. No later bytes can be sent until transport confirmation. No offset or fragment state survives the connection.

All datagrams use standard QUIC protection and congestion control. Integers are unsigned big endian.

* A symbol contains the 8-byte starting offset, 2-byte original length, 1-byte symbol index and fixed-width symbol. Split into ceil(length / 120) equal parts, padding the last with zeros to ceil(length / parts). Use the built-in zero-unsafe systematic GF(256) Cauchy Reed-Solomon implementation in `aether-records` with 48 repair parts. Transmit in index order and cycle if necessary. With 360 bytes the offset-zero header for the first symbol is `0000000000000000 0168 00`.
* A confirmation consists of the exclusive end offset alone, e.g. `0000000000000168`. It releases sender credit only. Recipient durability and the displayed delivery state still require the existing application receipts.
* Accept one pending range. Count distinct indices only. Wait for the ordered prefix, reconstruct, remove padding and forward once. A repeated completed range repeats its confirmation. Inconsistent pending ranges, impossible lengths and offset overflow fail closed. Any failure returns to normal durable application recovery.

One paced sender per connection direction limits the queue. An outstanding record has a 420 second cutoff. QUIC keepalive traffic cannot extend it. A 4 KiB datagram buffer, 8 KiB duplex buffer and at most 58 symbols bound storage. Version 1 left short controls on the stream. In run 52395451915 an earlier 314-byte packet repeatedly missed delivery while later record symbols arrived. Version 2 permits coding short writes too. After the initial trial stalled at four messages in rotation 4, the sender again uses the stream for isolated writes under 320 bytes. Up to 600 ms of aggregation on a delayed link can collect adjacent short replies. This can add an extra acknowledgment wait before the next message. A version mismatch negotiates the shared h3 alternative before authorization. Neither side interprets an older record as version 2. The high RTT threshold can mistake a high-latency broadband path for a scarce path. The current conservative pacing and visible fragment train can increase latency, energy use and traffic analysis exposure. Review those costs before broader use. No phrase or transcript identifier is added.

## Congestion control

The opt-in records listener and native build use Quinn's BBR controller. This is connection-wide, including HTTP/3 on that listener. Default listeners and builds keep their existing controller. An exploratory virtual-time comparison on 36 independent loss streams, 32 alternating 710-byte records and 260-byte synthetic returns produced 36 complete sequences with BBR, 32 with Cubic and 23 with NewReno at the same symbol spacing. Offered IP bytes per completed write averaged 6528, 6589 and 6812 respectively. This simulation omits real application work, uses idealized parity and does not establish mobile timings or fairness with competing traffic.

## Evidence and limitations

Virtual-time screening used synthetic records and ideal recovery after enough distinct symbols. It helped select a prototype. It cannot establish timing on Android. Run `cargo test --locked -p aether-records` from backend-rs and `cargo test --locked --lib --features records` from native/relay-h3. The loopback test verifies the stream prefix, duplicate suppression, lost confirmation handling and final bytes before EOF. Report warm runs separately. No cold, backlog, or release claim follows from this experiment.

A wall-clock loopback check with 1.25 s downstream delay discards the first data symbol and verifies the complete 360-byte body before sending a short reply. Run `cargo test --locked --lib --features records sparse_record_repair -- --ignored`. This isolates repair and has no IP rate limit or blackouts.

The follow-up uses a seven-second transport probe on endpoints offering records and a paced interval of 34 ms per symbol byte including an estimated 61 bytes of transport overhead. This leaves room for reverse acknowledgements. It is an experimental pacing estimate. A 24-seed synthetic screen with 690 or 820 byte writes and 260 reverse bytes completed 32 writes on every sequence at this setting. Completed-write p95 was 161.723 and 175.305 seconds respectively. The model does not exercise application ordering, real receipt traffic or the Android UI. It grants no acceptance credit.

## Stale connection after process death

In 52370885980 the first 300 seconds of cold rotation 0 contained 59 incoming gateway UDP packets and 28 outgoing packets classified as other, alongside the new TCP connection. Rotation 4 had 58 and 26. The previously fast session continued emitting periodic packets until its idle timeout. These packets are charged even after process death.

On the opt-in records listener the gateway now avoids periodic probes unless the authenticated records connection has shown at least one second of smoothed RTT. After seven seconds of bidirectional silence and with no queued datagrams it can send an offset-zero transport ACK. The value cannot advance the sender's cumulative offset or confirm an application frame. Normal QUIC recovery remains active. The mobile endpoint's configured transport interval stays unchanged. Keep assessing both cold residual traffic and warm repair performance. H3 clients on the same listener do not receive server keepalives. Dedicated H3-only probe listeners retain theirs.
