# Experimental Android HTTP/3 relay

The AOSP platform run [52275168012](https://github.com/shahroodazerov-stack/video-call/actions/runs/52275168012) negotiated h2 on both ends and observed only TCP. The first display took 25.121 s. The second message reached the gateway in 366 ms and then missed its display deadline. That test cannot measure QUIC.

This optional client uses the existing Rust gateway and authenticated POST path. It offers h3 only and keeps Aether's ordered frame codec, outbox and end-to-end encryption. It does not replace normal HTTP, media, calls or credential refresh. Android selects the route only if the build explicitly includes the native library and the loader succeeds. The ordinary connector race and the existing single TLS-first scarce setup policy still apply. Remove the Gradle property to roll back.

The Rust client uses the same TLS 1.3 provider combination as the gateway and verifies the server's name and chain using Android-supplied accepted issuers. Android then checks the chain with the configured host trust manager and applies Aether's live OkHttp pins before releasing a bearer header. There is no alternate verifier, cleartext mode, credential on an early flight or persistent credential cache here. The first DNS result is used. The engine has no cross-session resumption or migration across local interfaces. Compare the actual negotiated protocol and UDP traffic. Do not count TCP fallback as an HTTP/3 result.

Only one connection is intended per active session. Native registration is bounded to four entries, an eight-frame send queue per entry and one connection-scoped cancellation signal. On overflow the session closes and the ordinary durable sender retains unconfirmed rows. Setup is capped at 90 s. No synthetic ping is added. The current implementation requires review of native dependencies, supported ABIs, device costs and lifecycle tests before broad rollout.

## Reproduce

From this directory run `cargo test --locked`. The fixture covers full duplex, rejection by hostname and refusal by the platform callback. On Linux with JDK 21, OpenSSL, Python and aioquic 1.3.0, run `bash tests-jni/check.sh`. It creates a short-lived loopback-only endpoint and checks the exported Java bridge, authorization callback, data and close behavior. These are host controls.

For an Android emulator use the paired workflow at 17bca7a. Build with `bash native/relay-h3/build-android.sh "$RUNNER_TEMP/quinn" x86_64` from the repository root and pass `-Paether.h3NativeDir="$RUNNER_TEMP/quinn"` to the Android build. No native artifacts or trust material are checked in. Only a verified Android run can demonstrate the impaired path.
