<div align="center">

# Aether

**End-to-end encrypted messaging, voice and video for Android, built to stay usable on congested 2G links.**

[![Aether CI](https://github.com/shahroodazerov-stack/video-call/actions/workflows/android.yml/badge.svg)](https://github.com/shahroodazerov-stack/video-call/actions/workflows/android.yml)
![Kotlin](https://img.shields.io/badge/Kotlin-2.1.21-7F52FF?logo=kotlin&logoColor=white)
![AGP](https://img.shields.io/badge/AGP-8.10.1-3DDC84?logo=android&logoColor=white)
![minSdk](https://img.shields.io/badge/minSdk-26-informational)
![Go](https://img.shields.io/badge/backend-Go%201.26-00ADD8?logo=go&logoColor=white)
![Phases](https://img.shields.io/badge/phases-200%20%2F%20200-brightgreen)

</div>

> **Project status: `v1.0.0-rc1`. All 200 phases are done.** Release report: **[`docs/RELEASE_v1.0.0-rc1.md`](docs/RELEASE_v1.0.0-rc1.md)**.
> Every product surface is built and wired into one navigable app: onboarding and passkey registration, home and search, 1:1 and group chat, groups, communities and channels, voice and video calls, stories, settings, widgets and deep links. The app launches on the CI emulator, where `LaunchSmokeTest` takes a fresh install into onboarding.
> The full release regression passes (2,124 release unit tests, `:core:*` line coverage 86.9 %, security audit 0 findings). Open protocol and measurement gaps are listed honestly in **[`docs/HANDOFF.md`](docs/HANDOFF.md#5-known-gaps--risks)** and **[`SECURITY.md`](SECURITY.md#known-limitations)**.

---

## Contents

1. [What Aether is](#what-aether-is)
2. [Screenshots](#screenshots)
3. [Implementation status](#implementation-status)
4. [Architecture](#architecture)
5. [Low-bandwidth results](#low-bandwidth-results)
6. [Technology](#technology)
7. [Getting started](#getting-started)
8. [Testing & quality gates](#testing--quality-gates)
9. [Continuous integration](#continuous-integration)
10. [Repository layout](#repository-layout)
11. [Security model](#security-model)
12. [Documentation](#documentation)
13. [Hand-off & contributing](#hand-off--contributing)

---

## What Aether is

Aether is a 200-phase build of a flagship Android messenger, specified in [`docs/MASTER_PROMPT.md`](docs/MASTER_PROMPT.md). It rests on three pillars:

| Pillar | What it means in code |
|---|---|
| **Luxury UI/UX at 120 Hz** | Jetpack Compose and Material 3 with five custom palettes (Obsidian Velvet, AMOLED Pitch, Porcelain Studio, Botanical Dusk, Solar Warmth), frosted glass surfaces, spring physics, choreographed haptics, clustered bubbles and procedural mesh wallpapers. |
| **Signal-grade end-to-end encryption, post-quantum ready** | PQXDH (X25519 plus ML-KEM-768), Double Ratchet with header encryption, Sender Keys for groups of up to 1,024, sealed sender, safety numbers, SQLCipher storage keyed from the hardware Keystore, zero-knowledge backups. |
| **Works on 2G** | A network quality estimator with five profiles, Protobuf with a trained Zstd dictionary, an offline-first ULID outbox, 25-byte ThumbHash previews, resumable 64 KB encrypted media chunks, and 6 kbps Opus with FEC, RED and DTX. |

## Screenshots

> These images come from the automated screenshot tests (Roborazzi with Robolectric, native graphics), so they show the shipped composables exactly as they render.

**Product screens: home, conversation, group call (right-to-left), story viewer**
<p>
<img src="feature/home/src/test/snapshots/Dark/Home_Populated.png" alt="Home chat list with story rings, smart-folder chips, pinned chats, typing and recording indicators" width="24%"/>
<img src="feature/chat/src/test/snapshots/conversation/Dark/Timeline.png" alt="Conversation with clustered bubbles, a reaction, an unread divider, a poll with thread replies and the frosted composer dock" width="24%"/>
<img src="feature/calls/src/test/snapshots/Rtl/GroupGrid.png" alt="Group call grid in a right-to-left layout" width="24%"/>
<img src="feature/stories/src/test/snapshots/stories/Dark/ViewerText.png" alt="Story viewer showing a text story" width="24%"/>
</p>

**Conversation building blocks: Obsidian Velvet (default dark)**
<img src="docs/screenshots/hero_obsidian_dark.png" alt="Clustered message bubbles, reaction bloom overlay, delivery ticks, voice recorder, waveform scrubber, 2G telemetry pill and floating navigation pill" width="100%"/>

**Theme system: Porcelain Studio, Obsidian Velvet, AMOLED Pitch**
<img src="docs/screenshots/themes_light_dark_amoled.png" alt="The same conversation rendered in light, dark and AMOLED palettes with their semantic color tokens" width="100%"/>

**Surfaces & media placeholders**
<img src="docs/screenshots/surfaces_and_media.png" alt="Frosted glass surface, procedural mesh gradient, avatars with story rings, frosted bottom sheet, ThumbHash placeholders and shimmer skeletons" width="100%"/>

**Settings: Theme Studio, Privacy, Security Center, Storage (Arabic, right-to-left)**
<img src="docs/screenshots/settings_rtl_arabic.png" alt="Settings screens rendered in Arabic right-to-left layout" width="100%"/>

**Accessibility: 200% font scale**
<img src="docs/screenshots/settings_font_scale_200.png" alt="Settings root, backup and accessibility screens at 200 percent font scale" width="80%"/>
<img src="docs/screenshots/bubbles_rtl_and_200pct.png" alt="Message bubbles in right-to-left and at 200 percent font scale" width="80%"/>

Every module with UI keeps its goldens in `src/test/snapshots/` (326 images across the design system and the seven features, in light, dark, right-to-left and 200 % font variants). `./gradlew verifyRoborazziDebug` fails on any pixel change.

## Implementation status

The authoritative record is [`PHASE_LEDGER.md`](PHASE_LEDGER.md): one row per verified phase, with the files involved, the verification command and its result, and the commit hash.

| Epoch | Phases | Status | Highlights |
|---|---|---|---|
| 1 · Foundation & backend | 001–020 | ✅ 20/20 | Toolchain, convention plugins, 18 modules, wire schema, Zstd dictionary, Go backend, SQLCipher database, full Hilt graph and navigation host. |
| 2 · Design system | 021–040 | ✅ 20/20 | Tokens, glass, motion, haptics, bubbles, ThumbHash, adaptive panes; Roborazzi goldens. |
| 3 · Cryptography | 041–060 | ✅ 20/20 | PQXDH, Double Ratchet, Sender Keys, safety numbers, vault, backups; RFC known-answer and adversarial suites. |
| 4 · Networking & offline sync | 061–080 | ✅ 20/20 | Network quality estimator, QUIC with WebSocket fallback, outbox, delta sync, chaos delivery on simulated 2G. |
| 5 · Onboarding, home, 1:1 chat | 081–100 | ✅ 20/20 | Onboarding, phone + passkey auth, OPRF contact discovery, home hub, search, conversation screen. |
| 6 · Power messaging, groups | 101–120 | ✅ 20/20 | Edits, disappearing and view-once, threads, polls, checklists, pins; 1,024-member Sender-Key groups, communities, channels. |
| 7 · Media pipeline | 121–140 | ✅ 20/20 | Transcoders, resumable 64 KB encrypted chunks, voice notes, video circles, editors, gallery. |
| 8 · Calling | 141–160 | ✅ 20/20 | 6 kbps Opus, degradation FSM, SFrame, Telecom, group calls, captions, push-to-talk, call UI. |
| 9 · Stories, multi-device, privacy | 161–180 | ✅ 20/20 | Stories, device linking, history transfer, multi-device sync, settings, widgets, deep links. |
| 10 · Performance & release | 181–200 | ✅ 20/20 | Baseline profiles, macrobenchmarks, chaos E2E, storage fuzzing, security audit, R8, ABI splits, crash reporter, reproducible builds, docs, store listing and Data safety, account deletion, full release regression, `v1.0.0-rc1`. |

Declared test counts (from the sources): about **1,760** JVM, Robolectric and screenshot test methods (2,124 test cases run in the release regression), **34** instrumentation tests, **7** macrobenchmark and Doze tests, **146** Go test functions, and **23** Python self-tests for the CI scripts.

## Architecture

The full description, with generated module graph, protocol sequence diagrams and the 2G state machines, is in **[`ARCHITECTURE.md`](ARCHITECTURE.md)**.

```mermaid
graph TD
  app[":app — Hilt root, NavHost, platform surfaces"] --> F
  subgraph F[Feature modules — never depend on each other]
    auth[":feature:auth"]; home[":feature:home"]; chat[":feature:chat"]; groups[":feature:groups"]
    calls[":feature:calls"]; stories[":feature:stories"]; settings[":feature:settings"]
  end
  F --> ds[":core:designsystem"]
  F --> sync[":core:sync"]
  F --> media[":core:media"]
  F --> webrtc[":core:webrtc"]
  sync --> network[":core:network"]; sync --> database[":core:database"]; sync --> crypto[":core:crypto"]; sync --> proto[":core:proto"]
  media --> crypto; media --> network; media --> database; media --> ds
  webrtc --> network; webrtc --> crypto; webrtc --> proto; webrtc --> database
  network --> proto
  ds --> common[":core:common"]; database --> common; crypto --> common; proto --> common; network --> common
  backend[["backend/ — Go gateway · Postgres · Redis · MinIO · Coturn · LiveKit"]]
  network -. "HTTP/3 · WebSocket · tus" .- backend
```

- **Single source of truth:** the UI observes Room/SQLCipher `Flow`s. Network results are written to the database and the UI reads from there.
- **Module boundaries** are enforced by `./gradlew verifyModuleBoundaries`. Cross-feature navigation goes through the type-safe contract in `core/common/.../navigation/AetherDestination.kt`.
- **Build logic** lives in convention plugins in `build-logic/` (`aether.android.library`, `.compose`, `.hilt`, `.feature`, `.application`, `aether.jvm.library`, `aether.quality`).

| Module | Responsibility |
|---|---|
| `:app` | Hilt root, `AetherNavHost` over every destination, core bindings, startup, notifications, widgets, share targets, shortcuts and deep links |
| `:core:common` | Dispatchers, `AppResult`, monotonic ULID, UUIDv7, `Clock`, `SafeLogger` with PII redaction, constant-time helpers, navigation contract, zero-PII crash reporter |
| `:core:proto` | `proto/aether_wire.proto` compiled to Kotlin lite (client) and Go (server) |
| `:core:designsystem` | Tokens, typography with bundled fonts, glass, motion, haptics, icons, mesh wallpaper, bubbles, ThumbHash decoder, waveform, sheets, avatars, adaptive panes, lightbox, theme store |
| `:core:database` | Room + SQLCipher 4, FTS5 search, paging DAOs, exported schema migrations, DataStore preferences |
| `:core:crypto` | Keystore/StrongBox, primitives, PQXDH, Double Ratchet, Sender Keys, safety numbers, chunked media cipher, multi-device linking, sealed sender, app lock, vault and decoy PIN, backup and restore, key transparency, discovery OPRF |
| `:core:network` | Network quality estimator and policy, Cronet/OkHttp, transport socket with fallback, wire codec, heartbeat, backoff and circuit breaker, priority scheduler, bandwidth meter, link previews, chaos simulator |
| `:core:sync` | Outbox, delta sync, HLC/CRDT reconciliation, Sender-Key fan-out, repositories, multi-device self-sync, history transfer, WorkManager chains, push wake-up, Nearby mesh |
| `:core:media` | ThumbHash encoder, image and video transcoders, resumable encrypted upload, encrypted Media3 DataSource, auto-download, Opus voice notes, Vosk transcription, video circles, camera, editors, stickers, documents, albums, gallery picker |
| `:core:webrtc` | PeerConnection factory, Opus SDP munging with RED, SVC and simulcast, audio-first degradation FSM, ICE/TURN, SFrame E2EE, Telecom, CallStyle, call controller, noise suppression, LiveKit group calls, screen share, spatial audio, captions, push-to-talk, Watch-Together, call history |
| `:feature:auth` | Onboarding, phone and passkey registration, profile and avatar studio, contact discovery, device linking |
| `:feature:home` | Chat list, smart folders, swipe gestures and quick peek, global search, archive |
| `:feature:chat` | Conversation, composer, reactions, replies, threads, polls, checklists, pins, edits, view-once, scheduled messages |
| `:feature:groups` | Groups, permissions and audit log, invites and join requests, communities, channels, live location, contact cards, events, export |
| `:feature:calls` | 1:1 and group call screens, escalation consent, PiP, captions, push-to-talk, Watch-Together, call history |
| `:feature:stories` | Story hub, viewer with progressive prefetch, creator studio |
| `:feature:settings` | Privacy, security, theme studio, per-chat appearance, notifications, storage, backup, language (en/es/ar/hi/fr), accessibility, linked devices, diagnostics |
| `:benchmark` | Baseline-profile generator, startup, scroll and idle-memory macrobenchmarks, Doze test |

## Low-bandwidth results

Measured results, each linked to the test that produces it, are in **[`LOW_BANDWIDTH_BENCHMARKS.md`](LOW_BANDWIDTH_BENCHMARKS.md)**. In short:

- ThumbHash placeholders of 19–24 bytes; media in exactly 65,536-byte encrypted chunks that resume at chunk granularity, including through a 2G link emulator.
- 2G calls negotiate 8 kbps Opus with FEC, DTX and RED, dropping to a 6 kbps floor when the degradation FSM protects audio.
- The v2 fixture measures 81.4 bytes per message in a five-message burst and 160–190 bytes for one isolated frame. The isolated frame exceeds the 140-byte target. Full IP cost includes more than this fixture.
- [320 bit/s experiments](docs/320bps/RESULTS.md) have delivered two-way English and Persian texts on emulators. The full workload remains unverified. Do not rely on delivery deadlines or live calling at this rate.
- The phase-195 smoke flow passes 10/10 steps through a real-time 32 kbps / 800 ms RTT / 25 % loss link with blackouts.

## Technology

Kotlin 2.1.21, Coroutines and Flow · Jetpack Compose (BOM 2025.06.01), Material 3 and Material 3 Adaptive · Hilt 2.56.2 with KSP · Room 2.7.2 with SQLCipher 4.9 · DataStore · WorkManager · OkHttp 5 and Cronet · Protobuf lite 3.25.5 · zstd-jni · BouncyCastle 1.80 (X25519, Ed25519, ML-KEM-768, Argon2id) · Media3 1.7 · CameraX 1.4 · Coil 3 · Haze · LiveKit Android 2.18 (prefixed libwebrtc) · Vosk · ML Kit · JUnit 5, Robolectric, Roborazzi, Turbine, MockK · Detekt and ktlint.

Backend: Go 1.26 · quic-go (HTTP/3) · coder/websocket · pgx (PostgreSQL 16) · go-redis (Redis 7 Streams) · minio-go · klauspost/compress (Zstd dictionary) · LiveKit protocol · Coturn.

## Getting started

### Prerequisites
- JDK 21 (the Gradle daemon runs on 21; bytecode targets 17)
- Android SDK with platform 35 and build-tools 35. Put `sdk.dir=/path/to/sdk` in `local.properties`, which is gitignored.
- Go 1.26 and Docker with the compose plugin, for the backend

### Build the Android app
```bash
./gradlew assembleDebug
```
The debug APK is written to `app/build/outputs/apk/debug/`. Install it with:
```bash
./gradlew :app:installDebug
```
> The gateway URL is compiled into `BuildConfig` from the `aether.apiUrl` Gradle property (`gradle.properties`; override with `-Paether.apiUrl=https://…`). The debug build trusts user-installed CAs so it can reach the docker-compose stack's self-signed certificate; release builds trust system CAs only.

A release build (R8 full mode, three ABIs) and the store bundle:
```bash
./gradlew :app:assembleRelease :app:bundleRelease
```
Without the signing variables the release falls back to the debug key; `-Paether.requireReleaseSigning=true` makes missing signing secrets an error (see `.github/workflows/release.yml`).

### Run the backend locally
```bash
cd backend && docker compose up -d && make test
```
This starts PostgreSQL 16, Redis 7, MinIO, Coturn and LiveKit. To run the gateway natively against them:
```bash
cd backend && make build && ./bin/gateway
```
Configuration comes from `AETHER_*` environment variables; see `backend/docker-compose.yml` and `backend/internal/config/config.go`. Set `AETHER_DEV_OTP` to enable the fixed development OTP code. Run the integration tests against the live stack with:
```bash
cd backend && make it
```

To bring up the whole stack, run the migrations and the end-to-end smoke test (multi-client E2EE messaging, chunked media, call signalling) in one step:
```bash
scripts/run_e2e_stack.sh
```

### Regenerate artefacts
```bash
cd backend && make proto
```
```bash
cd tools/zdict && make
```
The first regenerates the Go protobuf bindings. The second retrains the reproducible Zstd dictionary and refreshes every bundled copy; `make check` verifies the committed copies are current.

## Testing & quality gates

| What | Command |
|---|---|
| All JVM, Robolectric and screenshot tests | `./gradlew testDebugUnitTest :core:common:test :core:proto:test` |
| Static analysis | `./gradlew detekt ktlintCheck` (run `ktlintFormat` first) |
| Android Lint | `./gradlew lintDebug` |
| Screenshot verification | `./gradlew verifyRoborazziDebug` (re-record with `recordRoborazziDebug`) |
| Module boundaries | `./gradlew verifyModuleBoundaries` |
| Instrumentation (device or emulator) | `./gradlew connectedDebugAndroidTest` |
| Compose stability gate | `./gradlew assembleRelease -Paether.composeReports=true && scripts/compose_stability_gate.py` |
| No secrets in logs | `scripts/verify_no_secrets_in_logs.sh` |
| Security audit | `python3 scripts/security_audit.py` |
| Battery audit | `python3 scripts/battery_audit.py` |
| Macrobenchmarks (device or emulator) | `./gradlew :benchmark:connectedBenchmarkReleaseAndroidTest` then `scripts/check_benchmark_budgets.py` |
| Release shrinking, size, reproducibility | `scripts/verify_release_shrinking.py`, `scripts/check_apk_size.py`, `scripts/verify_reproducible_build.sh` |
| 2G chaos suite | `scripts/run_chaos_suite.sh` |
| Backend | `cd backend && go vet ./... && go test -race ./...` |
| Backend stack + smoke | `scripts/run_e2e_stack.sh` |
| Two phones against the Rust gateway (two booted emulators) | `scripts/run_two_phones.sh emulator-5554 emulator-5556` |
| Ledger hash backfill | `scripts/ledger_backfill.sh` |

## Push notifications

Messages and calls reach a sleeping phone through Firebase Cloud Messaging, or through UnifiedPush where a distributor
is installed. Without either, the app checks for messages every 15 minutes and calls cannot ring while it sleeps.
To use Firebase:

1. Create a Firebase project and add an Android app `com.aether.messenger` (and `com.aether.messenger.debug` for debug builds).
2. Build with its four public identifiers (Project settings → Your apps): `-Paether.firebaseProjectId`,
   `-Paether.firebaseAppId`, `-Paether.firebaseApiKey` and `-Paether.firebaseSenderId`, or the variables
   `AETHER_FIREBASE_PROJECT_ID`, `AETHER_FIREBASE_APP_ID`, `AETHER_FIREBASE_API_KEY` and `AETHER_FIREBASE_SENDER_ID`.
3. Create a service-account key and give its file to the gateway as `AETHER_FCM_CREDENTIALS`. Never put it in the app or the repository.

A push carries no content: it only wakes the app, which then fetches and decrypts over its own connection.

## Continuous integration

| Workflow | What it runs |
|---|---|
| `android.yml` (every push) | Module boundaries, ktlint, detekt, Android Lint, unit and screenshot tests, `assembleDebug`; an API 34 x86_64 emulator running `connectedDebugAndroidTest` for every module (SQLCipher encryption and crash recovery, Keystore, real-codec media, `LaunchSmokeTest`, StrictMode compliance, LeakCanary memory stress); Go `vet`, `test -race` and `docker compose config`. |
| `two-phones.yml` (every push) | Two installs of the app on two emulators against the Rust gateway: sign-up, texting with ticks, calls both ways, a video call that survives a bad connection, a message and a missed call while the app is not running, and moving to a new phone with a backup. |
| `benchmark.yml` | Baseline and startup profile generation, startup / scroll / idle-memory macrobenchmarks with budget checks, Doze and battery audit (API 34 emulator). |
| `chaos.yml` | The 2G chaos suite against an in-process gateway and against the docker stack. |
| `e2e-stack.yml` | `docker compose up`, migrations and the end-to-end smoke test. |
| `compose-stability.yml` | Compose compiler reports for all features and the stability gate (0 unstable parameters). |
| `security.yml` | Static security audit, secrets-in-logs scan, `govulncheck`, dependency graph and dependency review. |
| `release.yml` | R8 full-mode release with keep-rule verification, APK size budget, reproducible build check, signed release artifacts from repository secrets. |

## Repository layout

```
app/                 Application module (Hilt root, navigation host, startup, platform surfaces)
benchmark/           Baseline profiles, macrobenchmarks, Doze test
build-logic/         Gradle convention plugins
core/<module>/       Core layers (see Architecture)
feature/<module>/    Feature screens
proto/               aether_wire.proto (shared client/server schema)
backend/             Go gateway, migrations, docker-compose, Coturn & LiveKit config, chaos and smoke clients
tools/zdict/         Deterministic Zstd dictionary trainer
scripts/             CI gates: ledger, stability, security, battery, benchmarks, release, chaos, e2e stack
config/detekt/       Detekt rules (raw Log/println and placeholder comments are build failures)
docs/                Master spec, hand-off guide, screenshots
fastlane/metadata/   Play Store listing copy, release notes and phone screenshots (fastlane supply layout)
store/               Play Data safety mapping (Markdown + machine-readable JSON)
ARCHITECTURE.md      Module graph, protocols, 2G state machines, data flow, backend
SECURITY.md          Threat model and vulnerability disclosure policy
LOW_BANDWIDTH_BENCHMARKS.md  Measured wire sizes, media and 2G results
PHASE_LEDGER.md      Per-phase record of what was built and how it was verified
CLAUDE.md            Conventions every contributor/agent must follow
```

## Security model

- Messages are encrypted on the device with PQXDH (X25519 + ML-KEM-768) and the Double Ratchet with header encryption. Groups and stories use Sender Keys, rotated whenever a member is removed or an audience shrinks. The relay stores only ciphertext; the backend schema has no plaintext message columns, and `TestSchemaHasNoPlaintextMessageColumns` enforces that.
- Local data lives in SQLCipher. Its 256-bit passphrase is wrapped by an AES-GCM key held in the Android Keystore (StrongBox when the device has it).
- Logging goes only through `SafeLogger`, which redacts phone numbers, emails, tokens and long key-like strings. Detekt fails the build on raw `android.util.Log` or `println`.
- Backups are encrypted on the device with a key derived by Argon2id from a 64-character recovery key or a passkey PRF.
- The threat model, what the server can and can not see, the known limitations (for example, sealed sender is implemented but not yet used by the default outbox) and the vulnerability disclosure policy are in **[`SECURITY.md`](SECURITY.md)**.

## Documentation

| Document | Contents |
|---|---|
| [`ARCHITECTURE.md`](ARCHITECTURE.md) | Generated module graph, E2EE protocol flows, 2G adaptation state machines, sync/outbox/relay data flow, backend services |
| [`SECURITY.md`](SECURITY.md) | Threat model, server-visible metadata, known limitations, coordinated disclosure |
| [`LOW_BANDWIDTH_BENCHMARKS.md`](LOW_BANDWIDTH_BENCHMARKS.md) | Wire sizes, compression, ThumbHash, 64 KB resume, Opus, 2G chaos results, CI-only device budgets |
| [`store/DATA_SAFETY.md`](store/DATA_SAFETY.md) | Play Data safety declaration mapped to migrations and handlers ([`data_safety.json`](store/data_safety.json)) |
| [`fastlane/metadata/android/en-US/`](fastlane/metadata/android/en-US) | Store title, descriptions, release notes; screenshots come from `scripts/capture_store_screenshots.sh` |
| [`docs/RELEASE_v1.0.0-rc1.md`](docs/RELEASE_v1.0.0-rc1.md) | Release report: build outputs, verification results, metrics, security audit, run commands |
| [`docs/HANDOFF.md`](docs/HANDOFF.md) | Current state, follow-up work, known gaps, environment notes |
| [`docs/MASTER_PROMPT.md`](docs/MASTER_PROMPT.md) | The 200-phase specification |
| [`PHASE_LEDGER.md`](PHASE_LEDGER.md) | Per-phase verification record |

## Hand-off & contributing

**[`docs/HANDOFF.md`](docs/HANDOFF.md)** is the operational guide for continuing the project: the exact state, the follow-up work after the release candidate, the known gaps with their status, and environment gotchas.

Contributors and agents must follow [`CLAUDE.md`](CLAUDE.md): one commit per phase (`phase-NNN: …`), a ledger row in the same commit, a green verification gate before moving on, no placeholders, and no raw logging. Security issues go through the private process in [`SECURITY.md`](SECURITY.md), never public issues.
