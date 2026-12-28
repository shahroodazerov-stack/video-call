# Experimental Android HTTP/3 relay

The AOSP platform run [52275168012](https://github.com/shahroodazerov-stack/video-call/actions/runs/52275168012) negotiated h2 on both ends and observed only TCP. The first display took 25.121 s. The second message reached the gateway in 366 ms and then missed its display deadline. That test cannot measure QUIC.

This optional client uses the existing Rust gateway and authenticated POST path. It offers h3 only and keeps Aether's ordered frame codec, outbox and end-to-end encryption. It does not replace normal HTTP, media, calls or credential refresh. Android selects the route only if the build explicitly includes the native library and the loader succeeds. The ordinary connector race and the existing single TLS-first scarce setup policy still apply. Remove the Gradle property to roll back.

The Rust client uses rustls TLS 1.3 with the AWS-LC provider and ring QUIC suites and verifies the server's name and chain using Android-supplied accepted issuers. Android then checks the chain with the configured host trust manager and applies Aether's live OkHttp pins before releasing a bearer header. There is no alternate verifier, cleartext mode, credential on an early flight or persistent credential cache here. The first DNS result is used. The engine has no cross-session resumption or migration across local interfaces. Compare the actual negotiated protocol and UDP traffic. Do not count TCP fallback as an HTTP/3 result.

Only one connection is intended per active session. Native registration is bounded to four entries, an eight-frame send queue per entry and one connection-scoped cancellation signal. On overflow the session closes and the ordinary durable sender retains unconfirmed rows. Setup is capped at 90 s. No synthetic ping is added. The current implementation requires review of native dependencies, supported ABIs, device costs and lifecycle tests before broad rollout.

## Reproduce

From this directory run `cargo test --locked`. The fixture covers full duplex, rejection by hostname and refusal by the platform callback. On Linux with JDK 21, OpenSSL, Python and aioquic 1.3.0, run `bash tests-jni/check.sh`. It creates a short-lived loopback-only endpoint and checks the exported Java bridge, authorization callback, data and close behavior. These are host controls.

For an Android emulator use the paired workflow at 17bca7a. Build with `bash native/relay-h3/build-android.sh "$RUNNER_TEMP/quinn" x86_64` from the repository root and pass `-Paether.h3NativeDir="$RUNNER_TEMP/quinn"` to the Android build. No native artifacts or trust material are checked in. Only a verified Android run can demonstrate the impaired path.

## Loss recovery screening

Run `cargo run --locked --example contact` for a fast, virtual-clock experiment with two Quinn protocol engines. It uses a warm bidirectional stream, fixed-size alternating writes, synthetic 150-byte return traffic, IPv4 lengths, independent pseudorandom directions, a 40 byte/s serializer, 2.5 s propagation and 45/15 s contact cycles. A probe in this table is Quinn's transport PING after a receive gap. It carries no message or receipt. The endpoints use fresh local TLS material. Quinn can also vary packet numbering across repetitions.

This is a design comparison only. The simplified queue, loss generator, handshake, traffic mix, MTU discovery settings and client/server logic differ from the real paired runs. The program stops a sequence on its first missed 600 s deadline. **Quantiles include completed writes only** and are especially misleading for an early abort. Total offered IP bytes per completed write include failed traffic. There is no app, HTTP, durable storage, receipt check or rendering in this model.

One development run produced the following output. Short intervals add substantial idle cost and could keep the radio awake. Even bilateral probing failed on larger writes. Do not promote these settings to general use from this data.

```
bytes=720 keep=[0, 0] full=0/16 n=28 completed_median_ms=22200 completed_p95_ms=158477 offered/completed=4095
bytes=720 keep=[5, 0] full=3/16 n=261 completed_median_ms=78491 completed_p95_ms=409666 offered/completed=6147
bytes=720 keep=[10, 10] full=14/16 n=473 completed_median_ms=66121 completed_p95_ms=293975 offered/completed=4187
bytes=720 keep=[5, 5] full=16/16 n=512 completed_median_ms=59000 completed_p95_ms=188425 offered/completed=4860
bytes=720 keep=[4, 4] full=16/16 n=512 completed_median_ms=57400 completed_p95_ms=183635 offered/completed=5342
bytes=820 keep=[0, 0] full=0/16 n=40 completed_median_ms=25223 completed_p95_ms=526334 offered/completed=4864
bytes=820 keep=[5, 0] full=0/16 n=166 completed_median_ms=98835 completed_p95_ms=408150 offered/completed=7285
bytes=820 keep=[10, 10] full=12/16 n=453 completed_median_ms=74825 completed_p95_ms=301950 offered/completed=4708
bytes=820 keep=[5, 5] full=12/16 n=456 completed_median_ms=77450 completed_p95_ms=277600 offered/completed=5770
bytes=820 keep=[4, 4] full=11/16 n=454 completed_median_ms=67875 completed_p95_ms=244239 offered/completed=6238
```

### Dedicated listener comparison

Set `AETHER_H3_CONTACT_PROBES=true` both when invoking build-android.sh and on the private server process to compare five-second Quinn keep-alives. The Android switch compiles the contact-probes feature into the optional library. Both defaults stay off. Rebuild without the flag and restart the gateway with it unset to revert. This uses standard encrypted QUIC PINGs, with no changes to relay framing or client credentials.

The server switch affects **every** HTTP/3 session on this listener. Use a dedicated gateway. Existing header and connection limits still apply. A separate stream-activity check closes a peer after a full idle sampling interval without inbound STREAM frames, even if it answers PINGs. This can take up to two intervals from the last frame. Frame activity includes retransmissions, conveys no delivery status and cannot renew an outbox deadline. This version can spend bandwidth on idle sessions and healthy peers. It is unsuitable for general deployment pending traffic, battery and resource measurements.

### Android CPU compatibility

Both processes in 52279652695 crashed in s1_text before activation. No crash contents were uploaded. The previous graviola dependency requires x86_64 features including AVX2, ADX and BMI2, which the Android ABI alone does not guarantee. The cause of that run is unconfirmed. Use rustls's AWS-LC provider with the prefer-post-quantum feature on the client and keep ring QUIC suites, full Android verification, TLS 1.3 and the server unchanged. Rust handshake and Java loopback tests passed locally. Verify guest CPU capabilities and the app with the packaged native binary on the exact target. Never upload raw crash dumps or logcat in these trials.

## Retiring a previous dedicated connection

In [52284089584](https://github.com/shahroodazerov-stack/video-call/actions/runs/52284089584) both active clients reported WebSocket. The gateway emitted the same peer receipt on sessions 3 and 4 at 83.952 s. The impaired path carried repeated 63-byte downlink UDP packets at five-second intervals, 91-byte return traffic and a 730-byte UDP transmission at 123 s. This is consistent with an orphaned QUIC connection after process exit. Packet lengths alone do not identify an encrypted frame.

The experimental client uses a separate QUIC connection for just the relay. Its encrypted request sets `aether-relay-mode: dedicated-v1`, consenting to replacement. This discloses support to the authenticated gateway without adding a device identifier. Never set this on a pooled connection. The gateway attaches a local close handle only on HTTP/3 for this exact value and route. A newer session on any transport must authenticate, subscribe, reauthenticate and handle its first client frame before retiring older opted-in connections for the same user and device. Connection identity is local to Quinn. Calls to close run outside the bus lock. No device revocation, deletion, receipt or content change is implied. Stale or simultaneous clients can reconnect. This does not prevent overlap before the first frame.

Earlier servers ignore the optional header. Other devices, ordinary multiplexed requests and clients that never opted in keep their original subscriptions. Removing the header rolls back the feature for new sessions. The unit test covers legacy fan-out, account and device separation, connection ordering, shared handles and WebSocket replacement.

## Opt-in TLS WebSocket comparison

With `native_ws: true` in a quinn restart diagnostic, compare a second TLS 1.3 WebSocket implementation for direct, constrained connections. The production default remains OkHttp. No change to the QUIC provider, server policy, trust roots, authorization or encrypted envelope. The experiment uses rustls's conventional ring provider for parity with the Android 14 WebSocket group set. It offers P-384 first, the group already negotiated after a retry on the platform. Rustls marks this provider deprecated because it lacks post-quantum groups. Keep this isolated from general deployment and qualification. Do not enable it as a replacement for hybrid TLS. Remove the option to revert. The first-party server feature set stays unchanged.

The on-wire protocol is the existing aether.relay.v1 WebSocket, one binary message per codec frame. tokio-tungstenite handles masking, the upgrade and WebSocket controls. Reject unexpected subprotocols, non-binary application traffic, payloads over 256 KiB, unauthorized sessions and failed Android validation. The native socket is for direct routes. Configured proxies use OkHttp. No saved tickets or credentials. A host fixture uses the gateway TLS provider to check identity failure, platform refusal, handshake kind and the returned bytes. Run `cargo test --locked --all-features` on a supported host. The server provider is a dev dependency only.
