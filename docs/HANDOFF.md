# Aether — Engineering Hand-off

> **Audience:** the next engineer or autonomous coding agent continuing Aether.
> **Read first:** [`CLAUDE.md`](../CLAUDE.md) for the conventions, [`docs/MASTER_PROMPT.md`](MASTER_PROMPT.md) for the spec (the source of truth for scope), and [`PHASE_LEDGER.md`](../PHASE_LEDGER.md) for progress.
> **Reference docs:** [`ARCHITECTURE.md`](../ARCHITECTURE.md), [`SECURITY.md`](../SECURITY.md), [`LOW_BANDWIDTH_BENCHMARKS.md`](../LOW_BANDWIDTH_BENCHMARKS.md), [`store/DATA_SAFETY.md`](../store/DATA_SAFETY.md).

---

## 1. State at hand-off

| Item | Value |
|---|---|
| Phases complete & verified | **200 / 200**, tagged `v1.0.0-rc1`. Every phase has a ledger row with its commit hash (`scripts/ledger_backfill.sh`). Release report: [`docs/RELEASE_v1.0.0-rc1.md`](RELEASE_v1.0.0-rc1.md). |
| Phases remaining | **0**. Follow-up work is the open gaps in §5 and §6. Not ready for release: see *Before launch* in §6. |
| Last checked | `main` after pull requests up to 78. Each change passed Android CI or its stack's checks before merging, alone or in a group (see *The 27 December run* in §6). Nothing has been run on a physical phone or against live provider accounts. |
| Installable app | Yes. `:app` has the full Hilt graph and one `AetherNavHost` over every `AetherDestination`. `LaunchSmokeTest` (fresh install → onboarding) passes on the CI API 34 emulator. |
| CI | Ten workflows in `.github/workflows/`. `android.yml` builds, lints and unit-tests every module including `:app`, and runs the device tests on emulators. `two-phones.yml` runs two app installs on two emulators against the Rust gateway (texting, voice and video calls, a weak link, groups, media, backup restore, a linked device). |
| Production gateway | `backend-rs/`: the pure-Rust gateway, everything a phone talks to. Configuration, limits, metrics, backups and measured costs (container measurements, not the target box): [`backend-rs/README.md`](../backend-rs/README.md). A standby that takes over with a witness box, or that an operator promotes: [`backend-rs/docs/REPLICATION.md`](../backend-rs/docs/REPLICATION.md). |
| Go services | `backend/`: the SMS sender (`cmd/sms`), the moderation service (`cmd/moderation`), the test tools, and the reference gateway used by the Docker stack. See [`backend/README.md`](../backend/README.md). The reference gateway has no push wake-ups, sealed-sender certificates, key-transparency log, user reports or call links. |
| Post-1.0 rework | The "Quality rework" table at the end of `PHASE_LEDGER.md` (R001…): each row is one commit `rework-NNN` with its verification. It covers gateway hardening (send budgets, mailbox, media and backup quotas, disk-full handling, SMS and pre-key fetch budgets, per-network connection caps), sealed sender, key transparency, backup pruning, and CI repairs. Later rows (R090 on) wire features that existed below the UI into it: clear/delete chat with file shredding, the hidden-vault picker and content-free vault notifications, per-chat screen security, on-device voice-note transcription, live-location stop controls and map previews, QR safety-number scanning, own online/offline presence with expiry, per-chat themes on the chat screens, and call history linked to contacts (plus recent calls on the profile). R104–R116 add profile editing from Settings and end-to-end encrypted profile sharing (name, about and photo as a `ProfileCard` to 1:1 contacts and fellow group members, honouring the Privacy Center photo and about audiences, with the photo re-uploaded before the 30-day media expiry), media retention end to end (both gateways delete expired uploads hourly; the app marks media the server dropped as expired instead of retrying, and forwards or dedup never hand on an upload within 5 days of expiry), coroutine-cancellation-safe error capture, the suspend clipboard API, and a cached Robolectric runtime in CI (Maven Central 429s had failed test classes). R117–R134: adding a contact replaces a sender's placeholder name; the group test harness waits for background sender-key work and fails fast instead of hanging; CI resolves Maven Central through Google's mirror first and retries Gradle only on dependency-download failures; workflows use the Node 24 action majors; the Doze audit and macrobenchmarks answer the emulator's "isn't responding" dialog; speech features (voice-note transcription, Vosk captions) degrade to "unavailable" where the native engine cannot load — its libraries are 4 KB aligned, so 16 KB-page devices may refuse them, and no model is offered for download there; plurals for counted strings; layout-phase nav indicator offset; unboxed primitive Compose state; and allocation-free hex and integer headers in the Rust gateway's media paths. R135–R140: the Rust gateway's dependencies are audited against RustSec on every push and weekly (`time` updated past RUSTSEC-2026-0009; MSRV 1.90); a group fan-out, a delivery/read receipt and a multi-device prekey fetch each cost one store commit instead of one per recipient or device (200-member fan-out with immediate durability: 63.9 ms → 5.1 ms), with O(n log n) recipient dedup; and CI's Robolectric runtime comes from Google's Central mirror. R142–R147: Android 8.x no longer reads every cellular network as roaming (NET_CAPABILITY_NOT_ROAMING is API 28; below it the probe reads NetworkInfo); unlimited 5G plans (TEMPORARILY_NOT_METERED) count as unmetered; a call cancelled before its foreground service started no longer crashes the app (the service enters the foreground once, then stops itself); and the conversation, thread, starred and shared-media pagers map messages (Markdown parsing included) on the default dispatcher — `cachedIn(viewModelScope)` had run that work on the main thread for every page loaded while scrolling. |
| Since 1.0 (calls) | Hang-up, hold, headsets and lock-screen ringing; group call ringing, late joiners and re-keying; adding a person, call links, raised hands; video and voice recovery after a weak connection (ledger RC01–RC24). |
| Since 1.0 (messaging) | Broadcast lists, admin delete, communities, channel media, linked-device hand-over, delivery fixes (R201–R211). |
| Since 1.0 (safety and release) | Reporting a person, moderation and suspension, Android 16 target, release baseline profiles, translations of the five shipped languages (R301–R310, R160–R165, R401–R407). |
| Since 1.0 (recent) | Call waiting, missed-call notifications, ringing and busy tones; app lock; message info, search in chat, @mentions, private replies, auto-download settings; translated call screens and notifications (not yet reviewed by native speakers). |
| Branches | Verified work lands on the integration branch through `wave/*` branches, one per work package. The old `handoff/wip-*` snapshots are superseded: everything they contained has been rebuilt, tested and committed as `phase-NNN` work. Do not merge them. |

### What is done
| Epoch | Phases | Status |
|---|---|---|
| 1 Foundation & backend | 001–020 | ✅ |
| 2 Design system | 021–040 | ✅ |
| 3 E2EE (PQXDH + Double Ratchet) | 041–060 | ✅ |
| 4 Network, sync & chaos | 061–080 | ✅ |
| 5 Auth, home & 1:1 chat UI | 081–100 | ✅ |
| 6 Power messaging & groups | 101–120 | ✅ |
| 7 Media pipeline | 121–140 | ✅ |
| 8 Calling | 141–160 | ✅ |
| 9 Stories, multi-device, privacy & settings | 161–180 | ✅ |
| 10 Performance, security & release | 181–200 | ✅ |

---

## 2. Environment setup (copy and paste)

```bash
# Android SDK (CI installs this automatically; this is for a local machine or container)
export ANDROID_HOME=/opt/android-sdk
echo "sdk.dir=$ANDROID_HOME" > local.properties   # gitignored; every worktree needs it

# JDK 21 runs Gradle; bytecode targets 17
./gradlew --version
```

Gotchas found in the cloud sandbox:
- **Maven Central rate limiting (HTTP 429).** Add a Gradle init script, `~/.gradle/init.d/mirror.gradle.kts`, that puts `https://maven-central.storage-download.googleapis.com/maven2/` ahead of `mavenCentral()`. Also keep `gradlePluginPortal()` in the plugin repositories. This lives only on the developer machine; never commit it.
- **Memory.** `gradle.properties` sets `-Xmx5g`, `kotlin.compiler.execution.strategy=in-process`, and `org.gradle.workers.max=2`. Do not run parallel Gradle builds on a 16 GB machine.
- **LiveKit** needs the jitpack repository, for `com.github.davidliu:audioswitch`. `settings.gradle.kts` restricts jitpack to that one group. Keep it that way.
- **Protobuf** is pinned to **3.25.5** because LiveKit links against the 3.x lite runtime. Do not upgrade it to 4.x.
- **zstd-jni** is consumed as `@aar` in Android code and as the plain jar in JVM tests (see `core/network/build.gradle.kts`).
- **Gateway Docker image.** Building it inside a TLS-intercepting proxy fails at `go mod download`. Build it on CI or on a normal network. MinIO uses a chainguard image.
- **Instrumentation tests and macrobenchmarks** need a device or emulator, which the build sandbox does not have. Compile them locally (`compileDebugAndroidTestKotlin`, `:benchmark:assembleBenchmarkRelease`); the CI emulator jobs (`android.yml`, `benchmark.yml`) are the source of truth for their results.
- **Docker** is not available in the build sandbox either: the docker-stack variants of the chaos suite and the e2e smoke test run on CI (`chaos.yml`, `e2e-stack.yml`). `scripts/run_e2e_stack.sh` with `AETHER_E2E_NO_BUILD=1` builds the gateway image from a host binary when `docker build` can not reach the module proxy.

---

## 3. Verification commands

```bash
# Whole project gate (phase 020); phase 198 runs the release variant of it:
#   ./gradlew clean ktlintCheck detekt lintRelease testReleaseUnitTest assembleRelease bundleRelease
./gradlew assembleDebug testDebugUnitTest detekt ktlintCheck lintDebug verifyModuleBoundaries
```

```bash
# Single module before each phase commit (as required by CLAUDE.md)
./gradlew :core:sync:ktlintFormat :core:sync:testDebugUnitTest :core:sync:detekt :core:sync:ktlintCheck
```

```bash
# Snapshot tests (Roborazzi): verify against the goldens / re-record after an intended UI change
./gradlew :core:designsystem:verifyRoborazziDebug
./gradlew :core:designsystem:recordRoborazziDebug
```

```bash
# Compose stability gate (phases 040 and 184)
./gradlew assembleRelease -Paether.composeReports=true && python3 scripts/compose_stability_gate.py
```

```bash
# Secrets-in-logs scan (phases 060 and 189)
scripts/verify_no_secrets_in_logs.sh
```

```bash
# Backend
cd backend && go vet ./... && go test ./...
```

```bash
# Ledger: fill commit hashes after committing phases
scripts/ledger_backfill.sh
```

---

## 4. Integration status

Every interface the core modules declare is bound in `:app` (`di/AppBindingsModule.kt`, `di/IntegrationModule.kt`, `calls/CallTransportAdapters.kt`, `net/NetworkProfileAdapters.kt`), and every `AetherDestination` is registered in `navigation/AetherNavHost.kt`. Runtime components (relay connection, outbox, prekey replenisher, story runtime, platform surfaces, and through `MessagingRuntime` the session bootstrapper, pending-media releaser, presence, background outbox flush and the scheduled-send, expiration and live-location timers) start from `startup/AppRuntime.kt`.

Endpoint configuration is read from Gradle properties into `BuildConfig`: `aether.apiUrl` (gateway), `aether.rpId` (passkey relying party and App Links host) and `aether.gifProxyUrl` (empty disables GIF search). Release pipelines pass them with `-P`. `aether.privacyPolicyUrl` (or `AETHER_PRIVACY_POLICY_URL`) is the privacy policy link in Settings; until it is set the row says "Address not set yet", and it must be set before a Play release.

---

## 5. Known gaps & risks

Status of every gap raised during the build. Closed gaps name the phase and the evidence; open gaps say what is missing.

| ID | Gap | Status |
|---|---|---|
| G1 | Server bundles lacked the X25519 identity-agreement key. | **Closed** in phase 019 (migration `0004`, proto; `ServerBundleSessionTest`). |
| G2 | No push-token registration endpoint. | **Closed** in phase 019 (`account_test.go`). See G12 for sending pushes. |
| G3 | Relay framing used a uvarint length. | **Closed**: 4-byte big-endian prefix on both sides (`TestStreamFramingIsFourByteBigEndian`, `WireFrameCodecTest`). |
| G4 | Group sends fanned out per device instead of one Sender-Key ciphertext. | **Closed** in phase 110 (`SenderKeyFanOutTest`, `GroupProtocolSuiteTest`). |
| G5 | Pins had no HLC on the wire. | **Closed** in phase 109 (`Content.pin` carries `hlc`, last-writer-wins). |
| G6 | Removing a reaction left no tombstone. | **Closed** in phase 094 (reaction and pin tombstones, Room `MIGRATION_1_2`; `SocialDaoTest`, `AetherMigrationTest`). |
| G7 | FTS relevance search too slow on the emulator (p95 828 ms against a 15 ms budget). | **Closed** in phase 088: BM25 ranks only the newest 256 matches. JVM: p50 2.6 ms / p95 9.2 ms (phase 100). `SqlCipherStressTest` passes on the CI API 34 emulator (`android.yml`, all 11 `:core:database` device tests green). Not yet run on a physical device. |
| G8 | The ≥ 55 % compression and < 140 B targets do not hold for one isolated message. | **Open, accepted deviation, narrowed.** Measured by `TextFrameWireSizeTest`: an isolated 100-character message was 186–217 B (phase 196) and is 160–190 B since the compact ratchet header of rework R008 (60 B ratchet overhead instead of 87); in an offline burst it is 81.4 B per message. The remaining 92 B of fixed overhead (ratchet plus the envelope and recipient ULIDs the gateways route and de-duplicate on) leaves 48 B for 100 characters, which a static dictionary cannot reach. See `LOW_BANDWIDTH_BENCHMARKS.md` §1. |
| G9 | Instrumentation tests ran with `:app` excluded. | **Closed** in phase 020: every module's device tests run on the CI emulator. |
| G10 | Data-saver transcode size on the emulator encoder (384 vs 480). | **Closed** in phase 140 (`EncoderSizePolicy` over `MediaCodecInfo.VideoCapabilities`); `DeviceMediaPipelineTest` passes on the CI emulator. |
| G11 | Sealed sender is implemented (`SealedSender.kt`, relay `UNIDENTIFIED_SENDER`) but the default outbox sealer does not use it, so the relay learns the sender. | **Closed** in rework R006 for 1:1 envelopes: `backend-rs` issues sender certificates (`GET /v1/certificate/sender`), `SessionEnvelopeSealer` seals with them and `SessionEnvelopeOpener` opens them. Submission is still authenticated (see `SECURITY.md` §residual risks); the Go gateway issues no certificates. |
| G12 | The backend stores push endpoints but never sends a wake-up push. | **Closed in `backend-rs`** (`crates/push`: FCM HTTP v1 and UnifiedPush, per-device coalescing, gone endpoints cleared). The Go gateway still sends none. |
| G21 | Push in the app: Firebase was never initialised, nobody asked for the notification permission, and a push opened a second connection for 3 s. | **Closed** in rework R155: Firebase settings come from Gradle properties (README, "Push notifications"), and a push or the periodic check drives the app's one connection (`BackgroundCatchUp`) for up to 18 s, which replaces phase 073's short-lived socket so that calls ring and receipts count. **Needs the operator's Firebase project**; delivery to a sleeping phone is not covered by CI. |
| G22 | Backups could be made but not restored. | **Closed** in rework R156 (`DatabaseRestoreSink`, the restore step after sign-up). |
| G13 | Key transparency: the client verifier exists, but the backend serves no log heads or proofs. | **Closed** in rework R007 for the Rust gateway: identities go into an append-only Merkle log (`crates/store/src/kt.rs`), `GET /v1/kt/{user}` serves signed heads with inclusion and consistency proofs, and `KeyTransparencyMonitor` checks peers on session setup and writes the verdict to the audit log. Rework R012 adds head gossip: 1:1 messages carry the sender's trusted head (`Content.kt_head`), and receivers check it against their own through `GET /v1/kt/consistency`, so a split view is caught (`SECURITY.md` residual risk 2). |
| G14 | Certificate pinning is implemented but `IntegrationModule.provideNetworkConfig` passes no pins. | **Open**: needs the operator's real gateway keys (live + backup). |
| G15 | Call signalling (`CallSignal`) is TLS-protected but not end-to-end encrypted; the server sees SDP and ICE candidates. | **Closed** in rework R005: `CallSignalCipher` seals offers, answers, ICE restarts and candidates per callee device with the pairwise ratchet; both gateways route the sealed variants. |
| G16 | Device budgets (cold-start TTID < 350 ms, scroll P95 < 8.33 ms, Doze drain < 1.5 %/12 h) are measured only on the CI emulator, where they are reported but not enforced. Idle PSS < 120 MB is asserted in `benchmark.yml`. | **Open**: needs a physical mid-range device run with `--enforce always`. |
| G17 | What a call costs on the air and how it survives a slow link. | **Measured on a bench** (`tools/weaklink`, LOW_BANDWIDTH_BENCHMARKS.md §4): 14.5 kbps for voice, 46 kbps with video; calls of 20 minutes at 16 and 50 kbps stay connected with at most 0.7 % of the voice made up. Group video is steady from 46 kbps with two people and 62 kbps with three. Connected calls no longer end by themselves. **Open**: a running LiveKit has to be restarted with the new `backend/livekit/livekit.yaml`; two real phones on a real slow network. |
| G18 | No account-deletion path: the backend has no route that deletes a `users` row (or backup objects), so only devices, username, passkeys, registration lock and push endpoint can be removed. Google Play requires in-app and web account deletion. | **Closed.** `DELETE /v1/account` (device-signed single-use challenge plus the registration-lock token when set), web page `/account/delete` (OTP bound to the deletion purpose), media and backup purge, relay session revoke, `account_deletions` tombstone (migration 0009); app: Settings › Security › Delete account with local wipe (`AndroidLocalDataWiper`). See `backend/internal/auth/deletion.go` and `store/DATA_SAFETY.md`. |
| G19 | Store screenshots (phase 197). | **Closed.** `store-screenshots.yml` runs `scripts/capture_store_screenshots.sh` on the CI API 34 emulator; all seven captures (01 onboarding, 02 home, 03 voice call, 04 group call, 05 story, 06 settings, 07 conversation) are committed under `fastlane/metadata/android/en-US/images/phoneScreenshots/`. 01 and 07 come from the passing run of 6f3b5ee (R011). Each capture waits for a drawn window, is retried while the screen is blank, and fails instead of writing a blank image. |
| G20 | The Vosk native libraries were 4 KB aligned, so a 16 KB-page device might refuse to load them. | **Closed** in R312: `vosk-android` 0.3.75 (with JNA 5.18.1) is 16 KB aligned on arm64-v8a and x86_64. Speech recognition not yet run on a device. |
| G26 | Crash reports stay on the phone unless the user shares them, so field failures go unseen. | **Open**. |
| G27 | Failover has not been run on separate machines and can lose the last moment of messages. Automatic takeover needs a third witness box; without one an operator promotes the standby (`backend-rs/docs/REPLICATION.md`). The drill runs in CI on one machine. | **Open**. |

---

## 6. Follow-up work

### The 27 December run

**Merged** (pull requests 47 and 49–78; the *Quality rework* table of `PHASE_LEDGER.md` has one row per change):

- **Server:** idle and stalled connections are dropped, history transfers are capped per account, the expiry sweep drains its backlog, certificates reload without a restart, the URL guard is stricter.
- **Accounts and safety:** change phone number; sign-up without a registration lock removes added passkeys; blocking covers linked devices, group adds and read receipts; removed group members need approval to rejoin by link.
- **Calls:** reconnecting on bad networks, ringing when the call service is refused, speaker, Bluetooth and camera flip (also in group calls), rejoining a dropped group call, no call keys for someone removed mid-call.
- **Messaging and media:** notifications, stuck sends, deleted or edited unsent messages, status races, large-chat speed, search, linked-device history, backup restore, and storage cleanup that no longer destroys media.

**Finished but not merged.** The patches are in the Claude project's shared files (`patches/`), not in this repository. Each was tested by its author on the base named there, not on `main` as it is now, and none ran on a phone. Apply with `git am`, then open a pull request.

| Patch | What it does |
|---|---|
| `signup-forgotten-pin-reset` | SMS code alone re-registers a locked account idle for 7 days (owner approved). |
| `linked-devices-erase-on-logout` | A linked device logged out from the primary erases itself (owner approved). |
| `contacts-presence-audience` | "My contacts" for online and last seen shows them to contacts instead of hiding from everyone. |
| `conversation-read-only-on-screen` | A chat left open in the background is no longer marked read. |
| `ringing-decline-stops-other-devices` | Declining on one device stops the others ringing (also branch `claude/project-thread-l1seek-decline`). |
| `CS03-group-call-pip` | Picture-in-picture for group video calls. |
| `media-save-to-phone` | Save received photos, videos and files to the phone. |
| `status-ST02` | Shows unsent statuses as unsent; a muted contact no longer auto-plays. |
| `notifications-N02-refused-reply` | A refused quick reply keeps its notification. |
| `group-GRP02-invite-link-handover` | A newly promoted admin receives the invite link. |
| `AP02-file-picker-crash` | No crash when a phone has no file or tone picker. |

(`rework-GC02-removed-member-call-keys.patch` is already merged.)

### Before launch

1. **Privacy policy:** fill in the blanks in `store/PRIVACY_POLICY.md` (a signed release is refused while it has any), publish it and set `aether.privacyPolicyUrl`.
2. **Operator accounts and settings**, none of them exercised live: a Firebase project (push), Twilio (SMS), a domain with a certificate, a LiveKit server (group calls and call links), a release signing key, certificate pins (G14).
3. **Real phones, untested:** push to a sleeping phone, ringing on a locked phone (tested on emulators only), Bluetooth headsets, call waiting, app lock, battery drain, call quality on a poor network (G16, G17).

The repository is public and has no licence file: the owner decides both.

### Other work

| Item | What | Notes |
|---|---|---|
| G14 | Certificate pins | Needs the operator's live and backup gateway keys in `IntegrationModule.provideNetworkConfig`. |
| G16 / G17 | Physical-device measurements | `benchmark.yml` budgets with `--enforce always` on a mid-range phone; a two-device call through a shaper for on-air Opus bitrate. |
| EliteDesk | On-box measurements | Re-run `loadgen` (see `backend-rs/README.md`, *Measured cost*) on the target box to replace the container extrapolation, and size `AETHER_MAX_CONNECTIONS`, `AETHER_H3_MAX_CONNECTIONS` and the systemd memory ceiling from it. |
| G8 | Isolated-message wire size | A relay frame without the envelope and recipient ULIDs (needs gateway support) to get an isolated 100-character frame under 140 B. |

Verification before any change: the phase-198 command in §3 (`clean ktlintCheck detekt lintRelease testReleaseUnitTest assembleRelease bundleRelease` with `-Paether.releaseApiUrl`/`-Paether.releaseRpId`), `./gradlew koverVerifyCore`, `cd backend && go test -race ./...` and, for the Rust gateway, `cd backend-rs && cargo clippy --workspace --all-targets --locked -- -D warnings && cargo test --workspace`. The Gradle daemon needs the 5 GB heap set in `gradle.properties`.

---

## 7. Definition of done (project)

- All 200 ledger rows are `DONE` with commit hashes (`scripts/ledger_backfill.sh` leaves 0 pending).
- `./gradlew assembleRelease` produces a signed and shrunk APK. It installs on the CI emulator, and `LaunchSmokeTest` passes there.
- CI is green on the release branch across `android.yml`, `security.yml`, `release.yml` and `e2e-stack.yml`.
- `docker compose up` in `backend/` plus the smoke script (phase 195) passes.
- Every gap in §5 is closed or explicitly documented as an accepted deviation (this document and `SECURITY.md`).
