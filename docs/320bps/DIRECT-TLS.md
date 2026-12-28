# Direct relay TLS experiment

The debug WebSocket diagnostics lost repeat upgrade segments after completing TLS. In the d13782b role A trace, two TLS handshakes reached negotiation at 150 and 512 seconds without completing headers. Compare a smaller connection preface under the same impairment.

The application TCP listener can offer ALPN `aether-relay/1` when `AETHER_DIRECT_TLS=true`. Default off. The diagnostic matrix sets it only for builds requested with native_ws. No production deployment. Unchanged HTTP/1.1 and HTTP/2 remain available to existing clients. The debug native transport offers this protocol and HTTP/1.1 together. A server selecting HTTP/1.1 receives the normal authenticated WebSocket upgrade. TLS trust, hostname validation, platform certificate policy and pins precede credentials. No early data. No second authentication request on direct refusal. A failure or unknown ALPN closes the connection. This is a conventional TLS 1.3 comparison, not a replacement for the hybrid QUIC client.

## Wire contract

All fields travel inside TLS. Client sends one unsigned 16-bit big-endian byte length followed by the unmodified HTTP authorization value beginning with `Bearer `. Values outside 8–4096 bytes and invalid header values are rejected. The gateway supplies its own peer address and forwards the fixed stream route to the existing handler. Subscription and principal checks remain there. The server returns a two-byte big-endian HTTP status. Only 200 starts the existing duplex relay stream. A 401 triggers the standard authorization failure. No changes to application encryption, mailbox, deduplication, device routing or receipt semantics.

For a synthetic fixture the preface is `00 0e` followed by ASCII `Bearer fixture`. Success is `00 c8`, refusal is `01 91`. A three-byte codec frame is `00 00 00 03 01 02 03`. The existing stream limits frames to 256 KiB. The adapter admits one buffered input chunk of at most 8192 bytes plus one read in progress. The existing relay bounds its response queue. Listener admission, header deadlines, per-network limits and shutdown apply. A write has a 120 second timeout. The new preface changes observable encrypted lengths and ALPN is visible in the TLS offer. Never put identities or message content in that offer. No recipient capability is needed because the relay codec and encrypted envelopes remain unchanged.

## Validation and rollback

Run `cargo test --workspace --locked` in backend-rs and `cargo test --locked --all-features` in native/relay-h3. Tests cover the preface, denial, invalid lengths, malformed input, legacy negotiation and verification errors. Confirm actual use with a direct_tls observation and matched IDs in the emulator artifact. Disable the listener flag to return to WebSocket on the next negotiation. Omit native_ws to remove the debug path entirely. Never pool this comparison with another configuration.

## Startup comparisons

The static native TCP comparison uses a fresh TLS verifier and asks for zero session tickets (RFC 9149). A slow-path listener can honor this because the next process cannot reuse these tickets. Linux thin linear retries are requested on the client only with a positive measured TCP RTT of at least one second and an RTO at least as large. The 896-byte requested MSS is an upper bound for comparing one-segment interactive writes. Neither setting controls the emulator's TCP proxy.

For the adaptive comparison the same debug APK contains both paths. Ordinary startup uses the existing QUIC preference. Passive gateway activity or a slow origin connection can select the constrained connector. Existing proxy policy, token handling and certificate checks still apply. The choice has no input from the workload, device role, schedule or seed. Use the adaptive_tls request flag for restart, backlog or recovery diagnostics. Omitting it restores the previous selection. The conventional TLS connector remains disabled for release. Do not infer a pass from results on different APKs.

The adaptive build can retain a slow TCP connection instead of closing a timed connect and sending a second SYN. An initial fast connect or refusal ends before any application bytes and allows the QUIC attempt. Slow TCP keeps the connected socket for the verified TLS handshake. A rejected credential cannot request a change of transport. The local JNI selector /v1/relay/auto is never transmitted. The only HTTP upgrade route remains /v1/relay/ws. Proxied routes stay with the platform connector.
