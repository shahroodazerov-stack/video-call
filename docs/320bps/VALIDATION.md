# Running software validation

Use a checkout of the feature branch. The quick checks use Python 3.11+ and no Android environment. Only the paired workflows touch disposable rooted emulators.

```sh
bash scripts/verify_320.sh doctor
bash scripts/verify_320.sh quick
bash scripts/verify_320.sh calibrate
bash scripts/verify_320.sh voice
bash scripts/verify_320.sh score /path/to/unpacked-diagnostic "$TESTED_SHA"
bash scripts/verify_320.sh bundle /path/to/evidence /path/to/new-bundle
bash scripts/verify_320.sh verify /path/to/new-bundle/manifest.json
```

The score command audits one diagnostic. Verify checks the current Git SHA and a separate eight-run evidence bundle. Never use a successful diagnostic exit as software certification. The attempt.json artifact keeps missing latencies null and records incomplete latency as infinite. A missing log, report or binary fails verification. There is no conversion from a two-message diagnostic to a qualifying bundle.

## Boundaries

- Control job builds the recorded main revision, the real Rust gateway and Android test APKs. Ordinary paired tests do not apply S320.
- Paired diagnostic builds two API 34 emulators and a disposable gateway. Only these runners receive test trust configuration. The NFQUEUE adapter requires the Android test kernel to support netfilter queues and both IP families. Its local stream carries packet identifiers, direction, length and verdict. It never exports IP payloads. Rule cleanup runs on exit and the runner is discarded. Never run the original two-phone setup on a personal device. It clears test data.
- Each direction uses an independent aggregate FIFO. Charge transmitted bytes before random loss. A blackout drops every pending and propagating packet. Clocks start when the shaper is activated. The host calibration does not verify the kernel, bypass paths or device clock error. The adapter rejects excessive IP lengths and treats missing queues as a hard diagnostic failure.
- The controller sends generated input only to the sender. The app launches a foreground conversation, uses accessibility input and clicks Send. It observes receipt status while incoming text is compared independently by digest on the receiving surface. Both processes restart to check history. The controller verifies the prepared sender draft separately. It starts the timer before signalling the Send tap. Check-ins use the attachment sheet and validate the timestamped words before submission. Structured aggregate reporting needs the entire scored interval.
- The software matrix runs eight warm rotations, two cold pairs and one offline restart with a backlog. The cold jobs force-stop both apps after provisioning and apply S320 before restart. The workflow uses one frozen binary set for all roles. A matrix launched to diagnose a pilot failure earns no automatic qualification. On the feature branch a qualification-request JSON containing the prior head in the parent field triggers the workflow. The workflow assigns holdout seeds independently after building. Store artifacts externally before expiry. Each interrupted job must be restarted with a new attempt ID. A change to app, gateway or harness needs a new complete run.

## Evidence layout

The full matrix request uses `{"parent":"<previous SHA>","mode":"full"}`. The separate mode `backlog-diagnostic` runs only the restart companion. Both use the same immutable candidate archive. Unpack it outside the checkout and verify `binary.sha256`. Copy `freeze.json` to the evidence directory. Copy the unmodified app APK, test APK, server and queue adapter to files called `apk`, `harness`, `gateway` and `adapter` there. Use one subdirectory numbered 0 through 7 for each corresponding unpacked warm artifact. Keep the per-run `provenance.json`, observer JSON, controller observations and `s320/` files together. A successful worker compares the gateway marker against both device records and reopens each history. Missing independent records fail the bundle.

The Rust feature `aether-relay/software-observer` is off by default. On Linux the test launcher creates a private socket path under the disposable work directory. No receiver subscribes to that socket from Android. Only the local observer receives a synthetic envelope ID, which it hashes before retention. Timestamps are host-monotonic observations after mailbox storage and include local scheduling delay.

Each run also needs `reports/<gate>.json` for the independently measured gates listed in `contract.json`. The current workflows do not produce all those reports. Never fill missing reports from assertions, copy results between candidates or infer route isolation from queue statistics. A missing duration or rejected kernel verdict invalidates the trace. Keep raw service logs and signing material out of the repository.

## Speech

Run the speech controls workflow for the pinned native source and model checks. For a local opt-in Android debug build on Linux with a clean Codec 2 checkout at `06d4c11e699b0351765f10398abb4f663a984f36` and ANDROID_NDK_HOME set, use

```sh
bash tools/320bps/codec/build.sh "$CODEC2_CHECKOUT" "$NEW_OUTPUT_DIRECTORY"
./gradlew -Paether.codec2Dir="$NEW_OUTPUT_DIRECTORY/jniLibs" :app:assembleDebug
```

Use Attach → Data use and offline speech packs while on a fast link. Lock a recording then stop it to enter review. Choosing text discards the local recording only after explicit confirmation. Review and send through the composer. Test English and Persian with network access disabled after installation. The experimental voice document requires native support on both ends.

The same panel offers a session-only text preference. It applies to all chats and clears on process exit. Return to automatic in the same panel. Leave it off during qualification.

The speech controls workflow checks Android catalog hashes before unpacking the two archives. It runs the Vosk host recognizer as an unprivileged process in a dedicated network namespace with synthetic eSpeak NG input. Word edit counts are separate from network errors.

## Test limits

The independent verifier expects SHA-256-addressed artifacts beside the manifest. The diagnostic job alone does not generate all required logs. See tools/320bps/verify.py for the required observation arrays, companion reports, timestamps in milliseconds and IP verdicts in nanoseconds. Host voice tests use FFmpeg with flite, libcodec2 and libopus. Durations include process startup. The file host-clock.json contains the standalone calibration and no app traffic.

## Independent bundle

Run `bash scripts/verify_320.sh bundle INPUT EMPTY_NEW_DIRECTORY`, then `bash scripts/verify_320.sh verify EMPTY_NEW_DIRECTORY/manifest.json`. Keep the directory restricted to the operator because the binary evidence is included. The assembler only publishes a manifest after verification. A failed attempt may leave a partial digest directory.

INPUT contains apk, gateway and harness files and freeze.json with base, candidate, contract, freeze_ms and binaries. Each binary entry is an object with sha256. Subdirectories 0 through 7 each contain the unmodified warm controller artifacts, provenance.json with candidate, contract, binaries, id, profile, seed, draw_ms and endpoints, independent sender.json, recipient.json, gateway_log.json and reopened_log.json, and reports/GATE.json for each gate in contract.json. Each observation log has candidate, run_id and 32 ordered items using LOG_FIELDS in verify.py. Use a common elapsed clock in milliseconds. Controller receipt times are durations while sender log receipt times are absolute offsets on that clock. Do not copy controller values to fabricate independent logs.

The numeric gateway diagnostic suppresses system resolver replies and cannot qualify. The regular matrix retains DNS and does not use the diagnostic setting. The separate backlog job includes a five-minute outage, 20 ordinary messages, an attachment, a check-in, process death and recovery. The matrix by itself still lacks independent gateway observations, full route proofs and all companion reports.

## Independent kernel counters, paired harness revision 3

[Calibration 52283042690](https://github.com/shahroodazerov-stack/video-call/actions/runs/52283042690) saw exactly two packets and 1,600 IP bytes in the kernel in each direction. Both the 400-byte and the 1,200-byte packet completed in each direction. The paired controller now saves only rule counts, packet counts and IP lengths by queue, table family and hook to boundary.json. The score, bundle and independent reader require the complete normal rule set and exact agreement with every logged packet including losses and cancellations. Prior diagnostics without this file remain historical only.

The final snapshot follows pump shutdown and precedes rule removal. An arrival during that gap can cause conservative rejection. A discrepancy needs investigation and a fresh run. Never subtract extra packets. These counters cannot detect packets that miss every match condition or nearby radios, so separate route-isolation evidence remains mandatory.
