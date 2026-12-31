# Low-bandwidth benchmarks

Aether is designed to stay usable on a congested 2G link: about 32 kbps, 800 ms round-trip time and 25 % packet
loss. This page lists the measured results that back that claim. Every number links to the test or script that
produces it, and states where it was measured. A number that is enforced on CI but has not been measured in a local
run says so, and names the workflow that measures it.

Targets come from the definition-of-done matrix in [`docs/MASTER_PROMPT.md`](docs/MASTER_PROMPT.md) §7.

| Area | Target | Result | Status |
|---|---|---|---|
| 100-character encrypted text frame | < 140 B | **160–190 B** as an isolated v2 frame; **81.4 B per message** inside an offline burst of 5 | Target missed for isolated frames (gap G8). Met for bursts |
| Zstd dictionary savings | ≥ 55 % | **56.9 %** on 400 held-out chat bursts; **85.2 %** for a 50-message offline backlog over chaotic 2G | Met for bursts. Not met for a single message (gap G8) |
| Media placeholder | ~25 B ThumbHash | **19, 23 and 24 B** for the three reference images; ≤ 25 B asserted | Met |
| Resume granularity | exact 64 KB byte ranges | **65,536 B** ciphertext per chunk; a 2G chaos run resumed at **65,536 B** | Met |
| 2G voice calling | Opus 6–8 kbps with FEC, RED and DTX | **14.5 kbps on the wire** at 6 kbps Opus with 120 ms packets, all headers included; no gaps on a 16 kbps link, **2.4 %** concealed at 25 % loss and 800 ms RTT with RED | Met on the bench (see §4). Not measured on phones |
| 2G end-to-end suite | everything works through the link | **11/11** smoke steps against the Rust server at 32, 16 and 9.6 kbps, each with 25 % loss and 15 s outages | Met (see §5) |

---

The [S320 experiments](docs/320bps/RESULTS.md) use a separate profile with 320 bit/s per direction at the impaired emulator's IP boundary, 5 seconds of base RTT, 25% independent packet loss and a 15-second outage every minute. These are paired Android and Rust diagnostics on synthetic messages. No live speech or reliability claim follows from them.

| Build and scope | English display | Persian display | Corresponding sender confirmations | Reopened histories |
|---|---:|---:|---:|---|
| [0f22d3c, two texts](https://github.com/shahroodazerov-stack/video-call/actions/runs/52187606049) | 28.803 s | 98.307 s | 38.423 s, 270.007 s | Both matched |
| [548597a, two texts with mailbox observer](https://github.com/shahroodazerov-stack/video-call/actions/runs/52187846715) | 29.662 s | 90.161 s | 39.518 s, 192.703 s | Both matched |

Both pilots used seed 32001 with the same impaired role. They cannot establish a p95 for the full workload. The [earlier eight-run matrix](docs/320bps/matrix-70f0c10.json) failed. Ten of 256 assigned items displayed before the controllers stopped. Missing items count as infinite latency.

## 1. Text messages

### 1.1 A 100-character message on the wire

**Test:** [`TextFrameWireSizeTest`](core/sync/src/test/kotlin/com/aether/core/sync/integration/TextFrameWireSizeTest.kt)
(`:core:sync`, Robolectric). Run it with:

```bash
./gradlew :core:sync:testDebugUnitTest --tests '*TextFrameWireSizeTest*' -i | grep wire-size
```

It seals five realistic 100-character chat lines exactly the way `SessionEnvelopeSealer` does on an established 1:1
session: `Content{text}` → chat_v1 dictionary codec → Double Ratchet with header encryption → `EncryptedMessage` →
`ClientFrame` → `WireFrameCodec`. Results with the compact (v2) ratchet header of rework R008; the phase 196 run
with the v1 header is in brackets:

| Message | `Content` | After dictionary codec | Ratchet ciphertext | `ClientFrame` on the wire |
|---|---|---|---|---|
| 1 | 102 B | 66 B | 126 B (153) | 174 B (202) |
| 2 | 102 B | 52 B | 112 B (139) | 160 B (186) |
| 3 | 102 B | 66 B | 126 B (153) | 174 B (202) |
| 4 | 102 B | 66 B | 126 B (153) | 174 B (202) |
| 5 | 102 B | 81 B | 141 B (168) | 190 B (217) |

**Minimum 160 B, median 174 B, maximum 190 B** (13.5 % less than v1). Stream transports add a 4-byte length prefix.
Where the bytes go:

| Layer | Bytes | Source |
|---|---|---|
| Dictionary-compressed `Content` | 52–81 | `ZstdDictionaryCompressor` (1-byte codec header included) |
| Ratchet overhead | **60** (v1: 87) | 1 B message type, 1 B version, 34 B encrypted header (32 B ratchet key + varint counters, AES-CTR under the body tag as synthetic IV), 8 B header MAC, 16 B body tag (`DoubleRatchet.kt`) |
| `EncryptedMessage` fields | 43 | 16 B envelope ULID, 16 B recipient ULID, device, type, length prefixes |
| `ClientFrame` + codec header | 6 | `seq`, oneof tag and length, 1-byte codec header (ciphertext does not compress, so the frame goes raw) |

**Verdict: an isolated 100-character message does not meet the < 140 B target.** The ratchet overhead and the two
16-byte identifiers still use 92 bytes before any text is counted, leaving 48 B for 100 characters (3.8 bits per
character, beyond a static dictionary on short text). Getting there would need a new relay frame without the
envelope and recipient identifiers, which both gateways use for de-duplication and routing. The test pins the
measured upper bound (190 B), so any growth fails the build. This is gap **G8** in
[`docs/HANDOFF.md`](docs/HANDOFF.md#5-known-gaps--risks).

### 1.2 The same messages in an offline burst

When several messages to the same recipients are queued, for example while the phone is offline, the outbox seals
them as one `EnvelopeBurst`. The test's second case measures the five messages above as one burst:

| Burst plaintext | After dictionary codec | Ratchet ciphertext | `ClientFrame` | Per message |
|---|---|---|---|---|
| 614 B | 298 B (51.5 % saved) | 358 B (v1: 385) | 407 B (v1: 434) | **81.4 B** (v1: 86.8) |

The test asserts the per-message cost stays below 140 B.

### 1.3 Dictionary compression

| Measurement | Result | Produced by |
|---|---|---|
| 400 held-out chat bursts, raw Protobuf vs dictionary frames | **56.9 %** saved (≥ 55 % asserted) | [`ZstdDictionaryCompressorTest`](core/network/src/test/kotlin/com/aether/core/network/codec/ZstdDictionaryCompressorTest.kt) `short chat bursts save at least 55 percent versus raw protobuf`; figure recorded in phase 006 |
| 50 realistic messages typed offline, then sent over chaotic 2G, vs naive per-message frames | **85.2 %** saved (≥ 55 % asserted) | [`ChaosDeliveryTest`](core/sync/src/test/kotlin/com/aether/core/sync/integration/ChaosDeliveryTest.kt) `fiftyOfflineMessagesArriveOnceInOrderOverLossy2g`; figure recorded in phase 079 |
| A single 100-character `Content` | 102 B → 52–81 B (20–49 % saved) | [`TextFrameWireSizeTest`](core/sync/src/test/kotlin/com/aether/core/sync/integration/TextFrameWireSizeTest.kt) |
| Payloads of 48 B or less | sent raw with a 1-byte header | `ZstdDictionaryCompressorTest` `payloads of 48 bytes or less are sent raw with a one byte header` |

The dictionary (`chat_v1.zdict`) is trained reproducibly by [`tools/zdict`](tools/zdict); `make check` verifies that
the bundled copies (Android assets and the Go relay) are current. The Kotlin and Go codecs decode each other's frames
([`WireFrameCodecTest`](core/network/src/test/kotlin/com/aether/core/network/codec/WireFrameCodecTest.kt),
`backend/internal/codec/golden_test.go`).

**Gap G8.** The ≥ 55 % compression target holds for bursts, but not for one isolated message. The measured fixed
cost is the encryption envelope, not the text. Options are a larger dictionary trained in `tools/zdict` (helps only
the 52–81 B text part) or a shorter envelope (for example, dropping the redundant envelope ULID for 1:1 messages).
Neither is implemented.

## 2. Media

### 2.1 ThumbHash placeholders

| Measurement | Result | Produced by |
|---|---|---|
| Reference images 100×60, 50×90 (alpha), 64×64 | **19 B, 23 B, 24 B**, byte-identical to the reference JavaScript encoder | [`ThumbHashEncoderTest`](core/media/src/test/kotlin/com/aether/core/media/thumbhash/ThumbHashEncoderTest.kt) `matches reference JS hashes byte for byte` |
| Size bound | ≤ 25 B asserted | `ThumbHashEncoderTest` `round trips through the designsystem decoder` |
| Encode / decode time, 100×75 image | < 5 ms / < 2 ms asserted (JVM) | [`MediaPipelineBoundsTest`](core/media/src/test/kotlin/com/aether/core/media/suite/MediaPipelineBoundsTest.kt) `thumbHashEncodeAndDecodeAreFastEnoughForScrolling` |
| Link-preview image reduced to a ThumbHash, whole response | 15–30 B hash asserted; response < 15 KB | [`linkpreview_test.go`](backend/internal/linkpreview/linkpreview_test.go) |

### 2.2 64 KB resumable chunks

| Measurement | Result | Produced by |
|---|---|---|
| Chunk geometry | 65,520 B plaintext + 16 B GCM tag = exactly **65,536 B** per tus PATCH; checked for 8 sizes from 0 B up to the 2 GiB limit, including the chunk boundaries | `MediaPipelineBoundsTest` `chunkGeometryMapsEveryPlaintextSizeToWholeWireChunks` |
| Abort mid-upload, then resume | resumes from the exact last acknowledged chunk; a stored chunk whose acknowledgement was lost is not resent | [`ResumableMediaUploaderTest`](core/media/src/test/kotlin/com/aether/core/media/transfer/ResumableMediaUploaderTest.kt) |
| Server side | `chunk_size = 65536` is a schema constraint; resumable upload and ranged download | `backend/migrations/0001_core_schema.sql`, [`media_test.go`](backend/internal/media/media_test.go) `TestResumableUploadAndRangedDownload` |
| Through the 2G link emulator | upload **resumed at 65,536 B**, completed in 112 s | [`suite_test.go`](backend/internal/chaos/suite_test.go) `TestSmokeSurvivesTheTwoGProfile` (phase 187, see §5) |
| Against the docker stack | 2.5-chunk upload resumed from the server's `HEAD` offset, ranged download across a chunk boundary | [`smoke.go`](backend/internal/smoke/smoke.go) via `scripts/run_e2e_stack.sh` (phase 195) |

### 2.3 Voice notes

On 2G, voice notes are recorded with Opus at 8 kbps (`VoiceBitratePolicy`, 6–24 kbps range), so 60 seconds stay
under 60 KB. Asserted in `MediaPipelineBoundsTest` (the voice-bitrate test checks `8,000 bps × 60 s / 8 ≤ 60,000 B`).

## 3. Network adaptation

| Behaviour | Produced by |
|---|---|
| Five-profile classification with 3 s downgrade and 10 s upgrade hysteresis | [`NetworkQualityEstimatorTest`](core/network/src/test/kotlin/com/aether/core/network/nqe/NetworkQualityEstimatorTest.kt) |
| 250 ms send coalescing, receipts merged per chat and flushed every 5 s, typing suppressed on 2G; bulk work yields during calls | [`PriorityFrameSchedulerTest`](core/network/src/test/kotlin/com/aether/core/network/scheduler/PriorityFrameSchedulerTest.kt) |
| 50 offline messages delivered exactly once, in order, over 32 kbps / 800 ms / 25 % loss with resets and an airplane-mode flap | `ChaosDeliveryTest` (phase 079) |

## 4. Calls on slow links

Measured with [`tools/weaklink`](tools/weaklink/README.md): two desktop Chrome 125 peers (the libwebrtc release that the app
ships) through a UDP shaper, someone talking without a pause, IP and UDP headers included. A bench, not phones on a mobile
network.

Before, the "8 kbps" 2G setting sent 55–59 kbps: 60 ms packets still cost their headers, RED was counted into the Opus bitrate
and doubled it, and probing filled the rest. It needed a link of about 40 kbps; at 24 kbps a quarter of the packets were lost.

| One direction of a 1:1 call | Link | Sent | Voice made up | Picture |
|---|---|---|---|---|
| Voice floor (6 kbps, 120 ms) | 16 kbps | 14.5 kbps | 0 % | |
| Voice floor | 12 kbps | 14.5 kbps | 9.6 % | |
| Voice floor with RED | 32 kbps, 25 % loss, 800 ms RTT | 20.9 kbps | 2.4 % | |
| Voice lean (12 kbps, 60 ms) | 48 kbps | 32 kbps | 0 % | |
| Voice clear (24 kbps, 40 ms) | 64 kbps | 45.6 kbps | 0 % | |
| Voice floor and video | 50 kbps | 46 kbps | 0 % | 144p, 6.5 fps |
| Voice floor and video | 100 kbps | 91.5 kbps | 0 % | 180p, 9.7 fps |

| Group voice call, LiveKit 1.8.4 (without the bytes of frame encryption) | Before | Now, at the floor |
|---|---|---|
| Per talker, each direction | 108–113 kbps | about 10.5 kbps |
| Slowest link without gaps | not measured | 16 kbps, one talker |
| 10 % loss | not measured | 1 % made up |

### Long calls at the limit

`tools/weaklink/long.js` and `group.js`: here the app's own classes decide every second how to send. The 1:1 calls lasted 20
minutes each and the group calls 13. "Made up" is the part of the voice that a phone did not get in time and filled in, the
worse of the two sides, after the first 20 seconds.

| Call | Link | Lost connection | Made up | First 20 s | Seconds with a gap that is heard | Picture |
|---|---|---|---|---|---|---|
| Voice | 16 kbps | never | 0.04 % | 2 % | 3 of 1180 | |
| Voice | 16 kbps, 600 ms RTT, 100 ms jitter | never | 0.06 % | 1.6 % | 4 | |
| Voice | 16 kbps, 2 % loss | never | 0.5 % | 2.7 % | 36 | |
| Voice, 2G | 16 kbps, 15 s without a connection | reconnected | 0.01 % | 1.2 % | 1 | |
| Video | 50 kbps | never | 0.2 % | 1.9 % | 10 | 144p, 6.4 fps, never paused |
| Video | 50 kbps, 600 ms RTT, 100 ms jitter | never | 0.5 % | 2.4 % | 29 | 5.5 fps, never paused |
| Video | 50 kbps, 2 % loss | never | 0.7 % | 3.7 % | 47 | 6.2 fps, never paused, once still for 2 s |
| Video | 50 kbps, 15 s without a connection | reconnected | 0.3 % | 1.9 % | 16 | 6 fps, paused once |
| Group voice | 16 kbps | never | 0 % | 0 % | | |
| Group voice | 16 kbps, 2 % loss | never | 0.6 % | 2.4 % | | |
| Group voice, 3 talkers | 50 kbps, 2 % loss | never | 0.5 % | 1.8 % | | |

Before, the first 20 seconds had 11–38 % made up, and video switched off and on 4–7 times in 2.5 minutes. What changed it:

- A call starts with the smallest voice and picture and one small probe; a fast link has a sharp picture after 3 seconds.
- An estimate that swings at the limit no longer pauses the video while packets still arrive in time.
- Lost packets of voice are sent again, and played a little later where that is needed (2 % loss: from about 2 % made up to 0.5 %).
- Trying for a better voice is rare on a link that never got better, because a try that fails is heard.
- Group voice is sent without RED, which needed 16 kbps by itself, and with long packets from its first moment.

### Group video

`tools/weaklink/group.js` with `video.adjusts`: one phone on the slow link, the others on fast ones, LiveKit 1.8.4 with the settings of
[`backend/livekit/livekit.yaml`](backend/livekit/livekit.yaml). "Steady" means that voice and the pictures named stay for the whole call.

| People | Slowest link that is steady | What the slow phone sees | What the others see of it |
|---|---|---|---|
| 2 | 46 kbps | the other one | 180p, 7 fps |
| 3 | 62 kbps, one picture; 105 kbps, both (calculated) | the one who speaks | the same |
| 4 | 100 kbps, one picture; 150 kbps, all three | the one who speaks | the same |
| 2 | 40 kbps | nobody: only the voice | the same |
| 2 | 16 kbps | nobody: only the voice | nothing: the camera waits |

A voice takes about 12 kbps of the slow phone's downlink and a small picture about 34, whoever is shown.

Calls of ten minutes; "made up" is the worse direction, first second included:

| People | Link | Dropped | Made up | Picture seen by the slow phone | Its own picture |
|---|---|---|---|---|---|
| 2 | 50 kbps | never | 0.2 % | 6.8 fps, never paused | 6.9 fps |
| 2 | 50 kbps, 2 % loss | never | 1.0 % | 4.1 fps, never paused | 6.8 fps |
| 3 | 70 kbps | never | 0.2 % | 5.8 fps, never paused | 6.9 fps |

The runs at 62, 46 and 40 kbps lasted one to three minutes, with 0.2 to 0.6 % made up. At 2 % loss a lost packet of the picture holds
it for as long as it takes to send that again, hence 4 pictures a second.

What it took:

- **`LinkScout`**: two small packets to another member, sent back to back, arrive further apart the slower the link is. That tells both
  directions within a second (50 kbps is read as 45 to 52), where a probe of WebRTC blocks such a link for three.
- **`VideoBudget`** asks the server only for pictures that fit, and **`PictureOffer`** sends only the small one until the uplink is known.
- **The server.** With its defaults LiveKit took a small picture that paused for half a second for gone and sent the large one,
  asked for complete pictures several times a second, and tested the link of a slow phone with 200 kbps. A server that runs already has to
  be restarted with the new `livekit.yaml`.

### What stays, and why

- **A stutter of about a third of a second in the third second of a 1:1 voice call at 16 kbps.** The encrypted handshake, the first look
  at the link and the first voice share a line that carries 2 kB a second. The delay jumps by half a second once and the player stretches
  the sound to match. With a first look of one packet instead of five it halves (1.8 % to 0.8 % of the first 20 s), but a fast link then
  stays at 144p for more than 12 seconds instead of 3, so the five stay.
- **Short gaps at 2 % loss, about 0.5 % of the voice at 16 kbps.** A packet holds 120 ms of voice. Asking for a lost one again and getting
  it takes at least 400 ms on this line, so the player has to be half a second behind; that is learned from the first losses, and a second
  copy can get lost too. Sending everything twice needs about 21 kbps, which 16 kbps does not carry.

What picks the level, and what keeps a call open:

| Behaviour | Produced by |
|---|---|
| Voice level from the estimate, delay and loss; RED only between two phones, for more than 5 % loss without queueing | [`VoiceTunerTest`](core/webrtc/src/test/kotlin/com/aether/core/webrtc/sdp/VoiceTunerTest.kt), [`Epoch8GateTest`](core/webrtc/src/test/kotlin/com/aether/core/webrtc/gate/Epoch8GateTest.kt) |
| Picture size from 144p to 720p | [`VideoLadderTest`](core/webrtc/src/test/kotlin/com/aether/core/webrtc/video/VideoLadderTest.kt) |
| Video pauses under an estimate of 33 kbps for 3 s while packets are late or lost, and comes back above 60 kbps for 5 s or in a trial | [`AudioFirstDegradationFsmTest`](core/webrtc/src/test/kotlin/com/aether/core/webrtc/degradation/AudioFirstDegradationFsmTest.kt) |
| Which pictures of a group are asked for and sent | [`VideoBudgetTest`](core/webrtc/src/test/kotlin/com/aether/core/webrtc/group/VideoBudgetTest.kt), [`LinkScoutTest`](core/webrtc/src/test/kotlin/com/aether/core/webrtc/group/LinkScoutTest.kt), [`PictureOfferTest`](core/webrtc/src/test/kotlin/com/aether/core/webrtc/group/PictureOfferTest.kt) |
| In a group, everybody's voice suits the slowest listener | [`GroupVoiceTest`](core/webrtc/src/test/kotlin/com/aether/core/webrtc/group/GroupVoiceTest.kt) |
| A connected call never ends by itself, however long the connection is gone | `CallSessionControllerTest`, `GroupCallManagerTest`; on two emulators, 90 s without internet: `s2_outage` in `TwoPhonesTest` |

**Not measured:** real phones on a real slow network, and what the change of level sounds like there.

## 5. 2G chaos end-to-end suite (phase 187)

The Go link emulator in [`backend/internal/chaos/proxy.go`](backend/internal/chaos/proxy.go) sits between the smoke
client and the gateway. Per direction it applies 32 kbps serialization, 400 ms one-way delay (800 ms RTT), 25 %
per-segment loss modelled as RTO-doubling retransmission with head-of-line blocking, and a 15 s blackout every 60 s.
The suite ([`suite.go`](backend/internal/chaos/suite.go)) runs the phase-195 smoke flow through it and fails unless
losses and blackouts actually hit the run.

| Run | Result | Where |
|---|---|---|
| Compressed profile, race detector (`go test -race ./internal/chaos/`) | **10/10** smoke steps, 51 lost segments, 14 blackout waits | local run, phase 187 |
| Real-time 2G profile, in-process gateway (`AETHER_CHAOS_FULL=1 go test -run TwoGProfile ./internal/chaos/`) | **10/10** steps (registration, device auth, prekeys, relay WebSocket, E2EE message delivery, resumable media upload, TURN, call signalling, SFU grant); 51 lost segments retransmitted; 3 blackout waits; 3 min 10 s total; media upload resumed at 65,536 B after 112 s | local run, phase 187 |
| Real-time 2G profile against the docker stack | not run locally (no docker daemon in the build sandbox) | CI: [`.github/workflows/chaos.yml`](.github/workflows/chaos.yml) job "2G profile (docker stack)" |
| Real-time profile against the Rust server, at 32, 16 and 9.6 kbps (`cmd/chaos -rate`) | **11/11** steps each; a message took 1.9, 6.6 and 22 s; three chunks of media 119, 182 and 256 s. At 4.8 kbps messages and media (480 s) arrive too; the smoke client, which sends no heartbeats, is then disconnected as idle | local run |

At 9.6 kbps the Rust server used to cut every upload off: it closed the connection when the answer to its HTTP/2 PING had
waited 20 s behind the chunk being uploaded. It now waits 240 s, and the app waits longer for the answer to a chunk
(`PatientUploads`).

The suite found one real defect: the gateway's 10 s `ReadHeaderTimeout` dropped requests after a 15 s blackout; it
is now 30 s (`backend/internal/server/timeouts.go`). Run it with `scripts/run_chaos_suite.sh`.

## 6. Device budgets enforced on CI, not measured locally

These budgets need a device or emulator, which the build sandbox does not have. They are measured only by the
workflows named below. On the CI emulator (software rendering, 60 Hz, synthetic power profile) startup, frame and
battery numbers are reported but not enforced (`--enforce auto`); a physical-device run with `--enforce always` gives
the real verdict. No number from those runs is quoted here.

| Budget | Measured by | Workflow / job |
|---|---|---|
| Cold-start TTID median < 350 ms, TTFD < 550 ms | [`StartupBenchmark`](benchmark/src/main/kotlin/com/aether/benchmark/StartupBenchmark.kt) + `scripts/check_benchmark_budgets.py` | `benchmark.yml` → "Macrobenchmarks (API 34)" (reported on the emulator) |
| Scroll P95 frame CPU time < 8.33 ms, 0 frozen frames (chat list and a 10,000-message chat) | [`ScrollBenchmark`](benchmark/src/main/kotlin/com/aether/benchmark/ScrollBenchmark.kt) | `benchmark.yml` → "Macrobenchmarks (API 34)" (reported on the emulator) |
| Idle PSS median < 120 MB on the benchmark (release-like) build | [`IdleMemoryBenchmark`](benchmark/src/main/kotlin/com/aether/benchmark/IdleMemoryBenchmark.kt) | `benchmark.yml` → "Macrobenchmarks (API 34)" (asserted: the job fails over budget) |
| No wake lock held after 10 min of forced deep Doze; drain < 1.5 % per 12 h | [`DozeBatteryTest`](benchmark/src/main/kotlin/com/aether/benchmark/DozeBatteryTest.kt) + `scripts/battery_report.py` | `benchmark.yml` → "Battery & Doze audit (API 34)" (stuck wake lock enforced, drain reported) |

The static battery audit does run locally: `python3 scripts/battery_audit.py` reports 0 findings (phase 186).

## 7. Binary size (measured locally, phase 192)

| Artifact | Size | Produced by |
|---|---|---|
| Release APK, `arm64-v8a` (R8 full mode, compressed native libraries) | **17.9 MB** (budget < 25 MB) | `./gradlew :app:assembleRelease` + [`scripts/check_apk_size.py`](scripts/check_apk_size.py) |
| Per-ABI split APKs (`-Paether.abiSplits=true`) | arm64-v8a 18.8 MB, armeabi-v7a 16.9 MB, x86_64 19.4 MB | same |

CI re-checks the budget in [`.github/workflows/release.yml`](.github/workflows/release.yml).
