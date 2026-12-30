<div align="center">

# Aether

**End-to-end encrypted messaging, voice and video for Android — built for congested 2G links, 320 bit/s throttled networks, and censorship blackouts.**

[![Aether CI](https://github.com/shahroodazerov-stack/video-call/actions/workflows/android.yml/badge.svg)](https://github.com/shahroodazerov-stack/video-call/actions/workflows/android.yml)
[![Rust Gateway](https://github.com/shahroodazerov-stack/video-call/actions/workflows/backend-rs.yml/badge.svg)](https://github.com/shahroodazerov-stack/video-call/actions/workflows/backend-rs.yml)
![Kotlin](https://img.shields.io/badge/Kotlin-2.1.21-7F52FF?logo=kotlin&logoColor=white)
![AGP](https://img.shields.io/badge/AGP-8.10.1-3DDC84?logo=android&logoColor=white)
![minSdk](https://img.shields.io/badge/minSdk-26-informational)
![Rust](https://img.shields.io/badge/gateway-Rust%201.90%2B-DEA584?logo=rust&logoColor=white)
![Go](https://img.shields.io/badge/reference-Go%201.26-00ADD8?logo=go&logoColor=white)
![Phases](https://img.shields.io/badge/phases-200%20%2F%20200-brightgreen)

</div>

> **Project status:** All 200 build phases shipped in `v1.0.0-rc1` ([`docs/RELEASE_v1.0.0-rc1.md`](docs/RELEASE_v1.0.0-rc1.md)), followed on `main` by the **single-binary Rust gateway** ([`backend-rs/`](backend-rs/README.md)), **320 bit/s constrained messaging & ordered records** ([`docs/320bps/`](docs/320bps/RESULTS.md)), **Iran blackout stealth & origin-hiding edge bridges**, **ultra-low-bandwidth stealth calling (`1 Mbps → 320 bit/s`) & blackout media**, **ultra-lean RAM & CPU efficiency**, **double-click Windows 11 closed-lid laptop server with a live Pure-Persian operator dashboard**, **optional passcode + display-name onboarding**, and a **100% Pure Persian RTL UI/UX («پیام‌رسان», zero English/Latin words)**.
> Every product surface is wired into one navigable Pure-Persian app: onboarding (phone, passkey, optional passcode + display name, or phone-less anonymous PoW), home and search, 1:1 and group chat, groups, communities and channels, voice and video calls (including stealth `1 Mbps → 320 bit/s` calling with Face-Mesh Talking Head and Semantic Speech), stories, stealth & bridge settings (with offline P2P AI pack sharing), widgets and deep links.
> CI enforces `:core:*` line coverage ≥ 85 % (86.0 % on `main`), automated Zero-Latin Pure Persian UI verification, API 34 & API 36 emulator instrumentation tests, live two-emulator E2E tests against the Rust gateway, static security audit (0 findings), and `cargo audit` / `govulncheck` (0 advisories). Open protocol and measurement gaps are listed honestly in **[`docs/HANDOFF.md`](docs/HANDOFF.md#5-known-gaps--risks)** and **[`SECURITY.md`](SECURITY.md#known-limitations)**.

---

## Direct Downloads

Pre-built binaries are published automatically on every push to `main` via [`.github/workflows/publish-downloads.yml`](.github/workflows/publish-downloads.yml):

| Download | What's inside | Direct Link |
|---|---|---|
| **Windows 11/10 Laptop Server** (`aether-windows-server.zip`) | Double-click `aether-server.exe` + automatic Windows 11 closed-lid Wi-Fi standby setup (`setup-laptop-server.ps1`), one-click revert (`restore-laptop-power.ps1`), starter `aether.env`, and live Pure-Persian operator dashboard (`http://127.0.0.1:9464/`) | **[Download Windows Server (.zip)](https://github.com/shahroodazerov-stack/video-call/releases/latest/download/aether-windows-server.zip)** |
| **Android App — «پیام‌رسان»** (`payamresan-android.apk`) | Universal signed Android APK (`arm64-v8a`, `armeabi-v7a`, `x86_64`), 100% Pure Persian RTL UI with bundled Vazirmatn-UI-FD font | **[Download Android App (.apk)](https://github.com/shahroodazerov-stack/video-call/releases/latest/download/payamresan-android.apk)** |
| **SHA-256 Checksums** (`SHA256SUMS.txt`) | Cryptographic hashes for both downloads | **[Download SHA256SUMS.txt](https://github.com/shahroodazerov-stack/video-call/releases/latest/download/SHA256SUMS.txt)** |

> **3-step Windows 11 laptop server setup (no terminal needed):**
> 1. Download and unzip **[`aether-windows-server.zip`](https://github.com/shahroodazerov-stack/video-call/releases/latest/download/aether-windows-server.zip)** into any folder on your Windows 11/10 laptop.
> 2. **Double-click `aether-server.exe`** — it automatically runs `setup-laptop-server.ps1` once (via UAC) so closing the laptop lid never sleeps Windows or drops Wi-Fi, activates the Win32 wake lock, and opens the **live Pure-Persian operator dashboard** at `http://127.0.0.1:9464/` (connected users, exact IPs & origins, messages, RX/TX traffic, voice/video calls, battery/power state, and one-click power-plan restore).
> 3. Browse all release artifacts and build notes on the **[Latest Release page](https://github.com/shahroodazerov-stack/video-call/releases/latest)**, or read the full Windows host guide in [`backend-rs/deploy/windows/README.md`](backend-rs/deploy/windows/README.md).

---

## Contents

1. [Direct Downloads](#direct-downloads)
2. [What Aether is](#what-aether-is)
3. [Screenshots](#screenshots)
4. [Implementation status](#implementation-status)
5. [Architecture](#architecture)
6. [Censorship resistance & blackout stealth](#censorship-resistance--blackout-stealth)
7. [Low-bandwidth results](#low-bandwidth-results)
8. [Technology](#technology)
9. [Getting started](#getting-started)
10. [Testing & quality gates](#testing--quality-gates)
11. [Push notifications](#push-notifications)
12. [Continuous integration](#continuous-integration)
13. [Repository layout](#repository-layout)
14. [Security model](#security-model)
15. [Documentation](#documentation)
16. [Hand-off & contributing](#hand-off--contributing)

---

## What Aether is

Aether (**«پیام‌رسان»** in the shipped 100% Pure Persian Android app) is a 200-phase build of a flagship Android messenger, specified in [`docs/MASTER_PROMPT.md`](docs/MASTER_PROMPT.md) and extended on `main` for ultra-low-bandwidth and heavily censored networks. It rests on four pillars:

| Pillar | What it means in code |
|---|---|
| **3D «آتلیه فیروزه و بلور» Pure-Persian RTL UI/UX at 120 Hz** | Sculpted 3D Jetpack Compose & Material 3 interface rendered 100% in Pure Persian (`fa`, zero English/Latin words, enforced in CI) with bundled Vazirmatn-UI-FD typography, five custom palettes anchored in Carved Volcanic Basalt, Nishapur Turquoise Crystal & Brushed Champagne Gold (Obsidian Velvet, AMOLED Pitch, Porcelain Studio, Botanical Dusk, Solar Warmth), gyroscope-reactive `SpatialLight` & AGSL optical-crystal/ceramic shaders, `KintsugiOrb` & `AcousticSculptureOrb` hero centerpieces, tactile 3D press physics, choreographed haptics, opt-in crystalline touch audio, 100% edge-to-edge full-screen auto-hiding video calls, and zero technical clutter on everyday screens. |
| **Signal-grade end-to-end encryption, post-quantum ready** | PQXDH (X25519 plus ML-KEM-768), Double Ratchet with header encryption, Sender Keys for groups of up to 1,024, unauthenticated sealed sender (`POST /v1/messages/sealed`, ON by default), directional-key RFC 9605 SFrame stealth calling, Argon2id passcode or phone-less anonymous PoW registration, safety numbers, SQLCipher storage keyed from the hardware Keystore, and zero-knowledge backups. |
| **Works on 2G & 320 bit/s links (ON by default)** | Compact `0x20` session framing (127 bytes for an isolated 100-char text frame), Protobuf with a trained Zstd dictionary, constant-cadence cover traffic, and ultra-low-bandwidth voice/talking-head calling enabled automatically out of the box alongside a 5-profile network quality estimator, pure-Rust GF(256) Reed-Solomon ordered records, an offline-first ULID outbox, 25-byte ThumbHash previews, sub-2 KB progressive photos & `< 1.2 KB` 1-bit document scans, immediate-playback streaming walkie notes, and a seamless 5-gear calling ladder (`1 Mbps → 320 bit/s`). |
| **Censorship-resistant & blackout-ready (ON by default)** | Stealth mode, Iran blackout profile, unauthenticated sealed sender, constant-cadence cover traffic, and push-free `StealthKeepaliveService` are enabled by default (automatically routing fail-closed over REALITY TLS 1.3 / CDN WebSocket edge bridges whenever configured while staying seamlessly compatible with direct self-hosted laptop servers), plus origin-hiding 2-hop edge bridge chaining (`AETHER_ROLE=bridge`), ephemeral drop-stale `MuxKind::CallMedia` (`0x0e`) real-time call tunneling, relay-only stealth calls, and Play-Services-free Bluetooth RFCOMM / Wi-Fi Direct DTN messaging & SHA-256 verified offline AI pack sharing. |

## Screenshots

> These images come from the automated screenshot tests (Roborazzi with Robolectric, native graphics) rendered in the shipped **3D «آتلیه فیروزه و بلور» 100% Pure Persian RTL («پیام‌رسان»)** interface with bundled **Vazirmatn-UI-FD** typography, so they show the exact shipped composables.

**Product screens (3D Pure Persian RTL): onboarding orb, home hub, conversation, spatial voice call, group spotlight, story viewer**
<p>
<img src="feature/auth/src/test/snapshots/Dark/Onboarding.png" alt="صفحه خوشامدگویی سه‌بعدی پیام‌رسان با گوی فیروزه کینتسوگی و حلقه طلایی چرخان" width="32%"/>
<img src="feature/home/src/test/snapshots/Dark/Home_Populated.png" alt="صفحه اصلی پیام‌رسان با حلقه‌های داستان، پوشه‌های هوشمند، گفتگوهای سنجاق‌شده و کارت‌های سرامیکی سه‌بعدی" width="32%"/>
<img src="feature/chat/src/test/snapshots/conversation/Dark/Timeline.png" alt="صفحه گفتگو با حباب‌های بلورین فیروزه، واکنش‌ها، نظرسنجی سه‌بعدی و نوار نوشتن شیشه‌ای شناور" width="32%"/>
</p>
<p>
<img src="feature/calls/src/test/snapshots/Rtl/VoiceLive.png" alt="تماس صوتی فضایی با تندیس آکوستیک فیروزه و طلای شامپاینی و نوار کنترل کروی شیشه‌ای" width="32%"/>
<img src="feature/calls/src/test/snapshots/Rtl/GroupSpotlight.png" alt="تماس گروهی تمام‌صفحه با نمای ویژه و نوار ابزار بلورین در چیدمان راست‌به‌چپ فارسی" width="32%"/>
<img src="feature/stories/src/test/snapshots/stories/Dark/ViewerReplying.png" alt="نمایشگر داستان تمام‌صفحه با نوار پاسخ شیشه‌ای تمام‌فارسی" width="32%"/>
</p>

**Conversation building blocks: Obsidian Velvet (default dark, 3D Pure Persian RTL)**
<img src="docs/screenshots/hero_obsidian_dark.png" alt="حباب‌های بلورین خوشه‌ای، واکنش‌های فوری، تیک‌های تحویل، ضبط صدا، پخش‌کننده صوتی با دکمه طلایی، نشانگر وضعیت شبکه و نوار ناوبری شیشه‌ای شناور" width="100%"/>

**Theme system: AMOLED Pitch, Obsidian Velvet, Porcelain Studio**
<img src="docs/screenshots/themes_light_dark_amoled.png" alt="نمایش یکسان گفتگو در سه پوسته سیاه مطلق، مخمل سنگ‌آتشفشانی و چینی روشن همراه با رنگ‌های سامانه طراحی" width="100%"/>

**Surfaces & media placeholders**
<img src="docs/screenshots/surfaces_and_media.png" alt="سطوح شیشه‌ای، گرادیان مش، نگاره‌های پروفایل گوهری با حلقه داستان، برگه پایینی، پیش‌نمایش‌های فشرده و اسکلت بارگذاری" width="100%"/>

**Settings: Theme Studio, Privacy, Security Center, Storage (Pure Persian, right-to-left)**
<img src="docs/screenshots/settings_rtl_persian.png" alt="صفحات تنظیمات سه‌بعدی در چیدمان راست‌به‌چپ تمام‌فارسی" width="100%"/>

**Accessibility: 200% font scale (Pure Persian RTL)**
<img src="docs/screenshots/settings_font_scale_200.png" alt="صفحات تنظیمات، پشتیبان‌گیری و دسترس‌پذیری با بزرگ‌نمایی ۲۰۰ درصدی قلم" width="80%"/>
<img src="docs/screenshots/bubbles_rtl_and_200pct.png" alt="حباب‌های پیام بلورین در چیدمان راست‌به‌چپ فارسی و با بزرگ‌نمایی ۲۰۰ درصدی قلم" width="80%"/>

Every module with UI keeps its goldens in `src/test/snapshots/` (328 images across the design system and the seven features, in light, dark, right-to-left Pure Persian and 200 % font variants). `./gradlew verifyRoborazziDebug` fails on any pixel change.

## Implementation status

The authoritative build record for phases 001–200 is [`PHASE_LEDGER.md`](PHASE_LEDGER.md): one row per verified phase, with the files involved, the verification command and its result, and the commit hash.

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

### Post-`v1.0.0-rc1` milestones on `main`

| Milestone | Status | Highlights |
|---|---|---|
| **Single-binary Rust gateway (`backend-rs/`) & native JNI (`native/relay-h3/`)** | ✅ Shipped | Wire-compatible Rust replacement for the Go stack with embedded `redb`, built-in STUN/TURN (`AETHER_ROLE=turn`), online encrypted backups, active/standby + witness replication, Prometheus metrics, and native Android HTTP/3 + WebSocket JNI transport (`aether-h3`). |
| **320 bit/s messaging & ordered records (`#80`)** | ✅ Shipped | Pure-Rust GF(256) Reed-Solomon erasure coding (`aether-records`, zero `unsafe`), direct-TLS and native-WS low-rate paths, and calibrated emulator harnesses documented in [`docs/320bps/`](docs/320bps/RESULTS.md). |
| **Iran blackout stealth & 320 bit/s hardening (`#81`)** | ✅ Shipped | Dual-mode REALITY TLS 1.3 + CDN WebSocket transport (`aether-stealth`), 2-hop NIN edge bridge chaining (`AETHER_ROLE=bridge`), compact `0x20` wire framing (127 B isolated text frame), unauthenticated sealed sender, relay-only stealth calls, phone-less PoW registration, push-free `StealthKeepaliveService`, Play-Services-free Bluetooth / Wi-Fi Direct DTN mesh, and live 320 bit/s E2E verification. |
| **Ultra-low-bandwidth stealth calling & blackout media** | ✅ Shipped | Ephemeral `MuxKind::CallMedia` (`0x0e`) real-time stealth channel (`EphemeralCallRouter`, `< 200 B` 1-RTT setup, directional-key RFC 9605 SFrame E2EE), 5-gear bitrate ladder (`1 Mbps → 320 bit/s`: Opus → Codec2 `1300/700C/450` & pure-Kotlin LPC-10 `1600/1280` → Persian/English Semantic Speech + offline TTS), 60 fps OpenGL ES 3.0 Face-Mesh Talking Head (`1.2–4 kbps`), Surroundings micro-video with 6-byte Tap-to-Sharpen ROI, encrypted `PortraitVault`, sub-2 KB progressive photos & `< 1.2 KB` 1-bit document scans, immediate-playback Live-Streaming Walkie Notes, and offline Bluetooth / Wi-Fi Direct P2P AI pack sharing. |
| **Ultra-lean RAM & CPU efficiency (`Android` + `backend-rs`)** | ✅ Shipped | Fixed ~128 KiB rotating-Bloom `ReplayCache`, two-tier hibernating `ResumableStore` with strict global replay byte cap (`16 MiB` standard / `256 KiB` micro), shrink-on-idle record/relay scratch buffers (`2 KiB`), zero-alloc mux/bridge framing, `AETHER_PROFILE=micro` single-thread `current_thread` preset with per-connection `rustls` buffer caps & activity-gated `malloc_trim`; on Android, 3-way `EcoMode` (`Auto / On / Off`) freezing live mesh loops and glass blur FBOs, weak-referenced `MemoryTrimRegistry` + `MemoryTrimCoordinator`, pooled native Zstd contexts, bounded SQLCipher page caches (`PRAGMA shrink_memory`), Eco-capped Coil/Thumbnail/Sticker/Mesh caches, gated Cronet install, and idle notification/engine deferral. |
| **Native Windows & closed-lid laptop standby (`backend-rs/`)** | ✅ Shipped | Full native Windows build (`aether-server.exe`) verified on `windows-latest` CI; built-in zero-dependency laptop standby supervisor (`AETHER_LAPTOP_STANDBY=auto\|on\|off`, Win32 `PowerCreateRequest`/`PowerSetRequest` & `GetSystemPowerStatus` on Windows, `systemd-inhibit`/sysfs on Linux) with low-battery/thermal graceful `redb` flush (`AETHER_MIN_BATTERY_PCT`), forced-suspend wake-jump recovery, `aether_power_*` Prometheus metrics, and a reversible Windows 10/11 closed-lid host kit ([`backend-rs/deploy/windows/`](backend-rs/deploy/windows/README.md)). |
| **Double-click Windows server, live Persian dashboard, passcode sign-up & 100% Pure Persian UI («پیام‌رسان»)** | ✅ Shipped | Zero-config double-click `aether-server.exe` launcher (auto-loads `aether.env`, elevates `setup-laptop-server.ps1` once via UAC for closed-lid Wi-Fi standby, auto-opens browser dashboard via Win32 `ShellExecuteW`); loopback-only live Pure-Persian operator dashboard (`http://127.0.0.1:9464/`) tracking connected users, exact IPs/origins (offline GeoIP + opt-in browser lookup), message counts/encrypted volume, RX/TX traffic, voice/video/stealth call stats, TURN relay stats, RAM/battery/wake-lock telemetry, and CSRF-protected controls; optional Argon2id passcode + display-name onboarding (`POST /v1/auth/passcode/register`) via a subtle bottom link; 100% Pure Persian RTL UI/UX («پیام‌رسان», bundled Vazirmatn-UI-FD, zero English/Latin words enforced by CI, zero server IP exposure in UI); and automated rolling GitHub Releases (`publish-downloads.yml`). |
| **3D «آتلیه فیروزه و بلور» UI/UX & Default-ON Stealth** | ✅ Shipped | Complete museum-grade 3D spatial redesign across `:core:designsystem`, all 7 `:feature:*` modules, and `:app`: gyroscope-driven `SpatialLight` & AGSL optical-crystal/ceramic shaders (with automatic software-Canvas & EcoMode fallbacks), `KintsugiOrb` & `AcousticSculptureOrb` hero centerpieces, tactile 3D press physics (`aetherTactile`), expanded choreographed haptics, opt-in crystalline touch audio (`AetherSoundEffects`), 3D `AetherCeramicCard`/`AetherCrystalButton`/`AetherOrbButton`/`AetherCrystalSwitch`/`AetherCrystalSlider` primitives, 100% edge-to-edge full-screen auto-hiding 1:1 & group video calls with zero bitrate clutter, and default-ON stealth, 320 b/s compact framing, sealed sender, constant-cadence cover traffic, and low-bandwidth voice/talking-head protection. |

## Architecture

The full description, with generated module graph, protocol sequence diagrams and the 2G state machines, is in **[`ARCHITECTURE.md`](ARCHITECTURE.md)**.

```mermaid
graph TD
  app[":app — Hilt root, NavHost, platform surfaces, StealthKeepaliveService"] --> F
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
  network -. "JNI (HTTP/3 · WS · records · stealth)" .- jni["native/relay-h3/ — Rust JNI (aether-h3)"]
  ds --> common[":core:common"]; database --> common; crypto --> common; proto --> common; network --> common
  bridge["backend-rs/ (AETHER_ROLE=bridge) — 1–2 hop stealth edge bridges"]
  backend_rs[["backend-rs/ — Primary single-binary Rust gateway · redb · TURN · replication"]]
  backend_go[["backend/ — Legacy Go reference stack · Postgres · Redis · MinIO · Coturn · LiveKit"]]
  network -. "REALITY TLS 1.3 · CDN WS" .-> bridge
  bridge -. "Encrypted REALITY tunnel" .-> backend_rs
  network -. "HTTP/3 · WebSocket · tus" .- backend_rs
  network -. "Wire-compatible fallback" .- backend_go
```

- **Single source of truth:** the UI observes Room/SQLCipher `Flow`s. Network results are written to the database and the UI reads from there.
- **Module boundaries** are enforced by `./gradlew verifyModuleBoundaries`. Cross-feature navigation goes through the type-safe contract in `core/common/.../navigation/AetherDestination.kt`.
- **Build logic** lives in convention plugins in `build-logic/` (`aether.android.library`, `.compose`, `.hilt`, `.feature`, `.application`, `aether.jvm.library`, `aether.quality`).

| Module | Responsibility |
|---|---|
| `:app` | Hilt root, `AetherNavHost` over every destination, core bindings, startup, `StealthKeepaliveService`, stealth relay-only call policy (`CallTransportAdapters`), notifications, widgets, share targets, shortcuts and deep links |
| `:core:common` | Dispatchers, `AppResult`, monotonic ULID, UUIDv7, `Clock`, `SafeLogger` with PII redaction, constant-time helpers, navigation contract, zero-PII crash reporter |
| `:core:proto` | `proto/aether_wire.proto` compiled to Kotlin lite (client), Rust `prost` (`backend-rs/crates/proto`), and Go (`backend/`) |
| `:core:designsystem` | Tokens, typography with bundled fonts, glass, motion, haptics, icons, mesh wallpaper, bubbles, ThumbHash decoder, waveform, sheets, avatars, adaptive panes, lightbox, theme store |
| `:core:database` | Room + SQLCipher 4, FTS5 search, paging DAOs, exported schema migrations, DataStore preferences including `StealthPreferencesRepository` |
| `:core:crypto` | Keystore/StrongBox, primitives, PQXDH, Double Ratchet, Sender Keys, safety numbers, chunked media cipher, multi-device linking, sealed sender, app lock, vault and decoy PIN, backup and restore, key transparency, discovery OPRF |
| `:core:network` | Network quality estimator and policy, Cronet/OkHttp, transport socket with fallback, Zstd + compact `0x20` wire codecs, stealth transport (`BridgePool`, `PinnedDohResolver`, `StealthConnector`, `StealthHttpClient`, `CallMediaWire` / `StealthCallChannel`), heartbeat, backoff and circuit breaker, priority scheduler, bandwidth meter, link previews, chaos simulator |
| `:core:sync` | Outbox with `StealthOutboxTransport` & `DeliveryKeyDirectory`, phone-less anonymous PoW client, delta sync, HLC/CRDT reconciliation, Sender-Key fan-out, repositories, multi-device self-sync, history transfer, WorkManager chains, push wake-up, multi-hop `DtnStore`, Play-Services-free `PlatformDtnMeshTransport`, and SHA-256 verified offline P2P AI pack sharing (`P2pPackSharingEngine`) |
| `:core:media` | ThumbHash encoder, image and video transcoders, sub-2 KB progressive photos & `< 1.2 KB` 1-bit adaptive-threshold `DocumentScanCodec`, resumable encrypted upload, encrypted Media3 DataSource, auto-download, Opus voice notes, `UltraLowVoiceEngine` (Codec2 `1300/700C/450` + pure-Kotlin LPC-10 `1600/1280`), immediate-playback `StreamingWalkieNote`, Vosk transcription, video circles, camera, editors, stickers, documents, albums, gallery picker |
| `:core:webrtc` | PeerConnection factory, Opus SDP munging with RED, SVC and simulcast, audio-first degradation FSM, 5-gear `BitrateLadderFsm` & `StealthCallSession` (`1 Mbps → 320 bit/s`, directional-key RFC 9605 SFrame E2EE), 60 fps OpenGL ES 3.0 `FaceMeshGlRenderer`, `SurroundingsRoiCodec`, encrypted `PortraitVault`, Persian/English `SemanticSpeechEngine` & `OfflineSpeechSynthesizer`, ICE/TURN (`CallPrivacyPolicy` relay-only enforcement), Telecom, CallStyle, call controller, noise suppression, LiveKit group calls, screen share, spatial audio, captions, push-to-talk, Watch-Together, call history |
| `:feature:auth` | Onboarding, phone, passkey, optional Argon2id passcode + display name, and phone-less anonymous PoW registration, pre-login Stealth & Bridges entry, profile and avatar studio, contact discovery, device linking |
| `:feature:home` | Chat list, smart folders, swipe gestures and quick peek, global search, archive |
| `:feature:chat` | Conversation, composer, reactions, replies, threads, polls, checklists, pins, edits, view-once, scheduled messages |
| `:feature:groups` | Groups, permissions and audit log, invites and join requests, communities, channels, live location, contact cards, events, export |
| `:feature:calls` | 1:1 and group call screens, `UltraLowCallOverlay` (Face-Mesh Talking Head, Surroundings Tap-to-Sharpen ROI, Semantic captions/TTS, Reality Snapshot, Walkie burst), escalation consent, PiP, captions, push-to-talk, Watch-Together, call history |
| `:feature:stories` | Story hub, viewer with progressive prefetch, creator studio |
| `:feature:settings` | Privacy, security, `StealthBridgesScreen` (Iran Blackout Mode preset, signed bridge URIs, ultra-low calling controls & offline P2P AI pack catalog, zero server IP exposure), theme studio, per-chat appearance, notifications, storage, backup, Pure Persian RTL language guard (`fa`, Vazirmatn-UI-FD), accessibility, linked devices, diagnostics |
| `:benchmark` | Baseline-profile generator, startup, scroll and idle-memory macrobenchmarks, Doze test |
| `native/relay-h3` | Rust JNI client library (`aether-h3`) for HTTP/3, native WebSocket, GF(256) ordered records, and `aether-stealth` |
| `backend-rs/` | Primary single-binary Rust gateway (`aether-server`, 15 crates) with embedded `redb`, TURN, replication, compact `0x20` relay, zero-disk `EphemeralCallRouter` (`MuxKind::CallMedia`), and `AETHER_ROLE=bridge` stealth edge nodes |
| `backend/` | Legacy Go reference backend, PostgreSQL migrations, docker-compose stack, Coturn & LiveKit config, chaos and conformance smoke clients |

## Censorship resistance & blackout stealth

Designed to stay reachable and indistinguishable from ordinary HTTPS/CDN traffic under deep packet inspection (DPI), active probing, DNS poisoning, and severe throttling (including Iran National Information Network / blackout scenarios):

- **Dual-mode stealth transport (`backend-rs/crates/stealth`, `StealthConnector`):**
  - *Direct REALITY TLS 1.3 camouflage:* `< 400 B` ClientHello and `< 700 B` cold handshake carrying a real cover SNI and standard `h2` / `http/1.1` ALPN only. Clients authenticate via a 32-byte AEAD token derived from the bridge's X25519 static public key inside `legacy_session_id`, guarded by a fixed ~128 KiB two-generation rotating Bloom `ReplayCache`. Application records are encrypted with ChaCha20-Poly1305 inside standard TLS ApplicationData records with discrete `64 / 128 / 192 / 256 / 384 / 512 B` bucket padding and shrink-on-idle scratch buffers. Unauthorized connections, active probes, and replayed ClientHellos are transparently raw-TCP spliced to the real cover site so the port behaves like the cover server itself.
  - *CDN WebSocket fronting:* Innocent HTTP/1.1 WebSocket upgrade on a configurable path (default `/api/v2/events`, browser User-Agent, zero `Aether-*` headers, 404 HTML decoy for unauthenticated hits) carrying the inner encrypted REALITY handshake behind CDNs such as Cloudflare or ArvanCloud.
- **Origin-hiding 2-hop edge bridge chaining (`AETHER_ROLE=bridge`):**
  - Traffic flows `Client → Domestic Bridge → Foreign Bridge → Hidden Origin`. The real origin IP and domain are never resolved or sent in plaintext by the client: `PinnedDohResolver` fails closed to pinned bridge IPs or DNS-over-HTTPS. `BridgePool` parses signed `aether-bridge://v1/...` descriptors and rotates across healthy bridges on failure.
  - A two-tier hot-to-hibernated 15-minute `ResumableStore` (compact `< 256 B` hibernated metadata + strict `16 MiB` standard / `256 KiB` micro global replay cap), canonical 16-byte `origin_session_id`, and transparent `/v1/relay/stream` re-attach let streams resume across transient blackouts and bridge failovers without losing in-flight messages or pinning idle tasks in RAM.
- **Ephemeral real-time stealth calling (`MuxKind::CallMedia = 0x0e`, `EphemeralCallRouter`):**
  - Real-time voice, Face-Mesh motion, Surroundings ROI video, and Semantic Speech bypass the reliable messaging replay ring over an ephemeral drop-stale `MuxKind::CallMedia` channel tunneled directly inside the existing 1- or 2-hop REALITY / CDN WS bridge connection—emitting zero WebRTC STUN/DTLS/SRTP fingerprints on the wire.
  - Binary 1-RTT call setup fits in `< 200 B`, payloads are end-to-end encrypted with directional-key RFC 9605 `SFrameCipher` (`KID=1` caller / `KID=2` callee), and the gateway's zero-disk in-memory `EphemeralCallRouter` (up to 6 participants) prioritizes control packets over a 4-frame drop-oldest media ring while absorbing optional Constant-Cadence `CoverPad` frames at the origin (`≥ 4 kbps`).
- **Metadata minimization & stealth call policy:**
  - *Unauthenticated sealed sender:* In Stealth Mode, 1:1 `UNIDENTIFIED_SENDER` envelopes are delivered over `POST /v1/messages/sealed` with **zero `Authorization` header**, authorized against per-account delivery keys (`PUT/DELETE /v1/account/delivery-key`, constant-time salted SHA-256 verification).
  - *Relay-only stealth calls:* Enabling Stealth Mode forces `CallPrivacyPolicy.relayOnly()` (`IceTransportsType.RELAY`), preventing direct peer IP exposure via host or srflx ICE candidates on open WebRTC calls.
- **Blackout onboarding, push-free keepalive & offline DTN / P2P mesh:**
  - *Phone-less anonymous registration:* `POST /v1/auth/anonymous/challenge` and `POST /v1/auth/anonymous/register` mint accounts via a 14-bit SHA-256 proof-of-work bound to the device auth key—requiring no SMS gateway and no Google Play Services. Users can configure bridges and toggle the **Iran Blackout Mode** preset before signing in from `PhoneAuthScreen`, or later under **Settings → Stealth & Bridges**.
  - *Push-free background reachability:* When FCM and UnifiedPush are blocked, `StealthKeepaliveService` (`foregroundServiceType="remoteMessaging"`) maintains the encrypted stealth connection directly.
  - *Offline multi-hop DTN mesh & P2P AI pack sharing:* `DtnStore` (`DTN_BUNDLE`, type `0x04`) exchanges store-and-forward E2EE bundles over native Android Bluetooth RFCOMM and Wi-Fi Direct (`PlatformDtnMeshTransport`, zero `com.google.android.gms` dependency) and automatically drains queued bundles once any carrier reaches WAN. Over the same Play-Services-free transport, `P2pPackSharingEngine` (frame types `0x05..0x08`) lets nearby devices share SHA-256 verified offline AI packs (Persian/English ASR, TTS, Codec2) with zero internet access.

## Low-bandwidth results

Measured results, each linked to the test that produces it, are in **[`LOW_BANDWIDTH_BENCHMARKS.md`](LOW_BANDWIDTH_BENCHMARKS.md)** and **[`docs/320bps/RESULTS.md`](docs/320bps/RESULTS.md)**. In short:

- ThumbHash placeholders of 19–24 bytes; sub-2 KB progressive photos and `< 1.2 KB` 1-bit adaptive-threshold shadow-removed document scans (`DocumentScanCodec`); media in exactly 65,536-byte encrypted chunks that resume at chunk granularity, including through a 2G link emulator; immediate-playback Live-Streaming Walkie Notes (`~250 B` first chunk).
- **Seamless 5-gear stealth calling ladder (`1 Mbps → 320 bit/s`, `BitrateLadderFsm`):**
  - `G5 (> 150 kbps)`: HD video + Opus (capped to stealth channel in stealth mode).
  - `G4 (15–150 kbps)`: 6–12 kbps Opus with FEC, DTX & RED + adaptive low-res micro-video.
  - `G3 (4–15 kbps)`: Live Codec2 `1300` (or built-in pure-Kotlin LPC-10 `1600`) + Front **GPU Face-Mesh Talking Head** (`1.2–4 kbps`, `20 B` keyframes / `5–14 B` sparse deltas, 60 fps OpenGL ES 3.0 interpolation over a cached AES-256-GCM portrait) OR Rear **Surroundings micro-video** with 6-byte Tap-to-Sharpen ROI.
  - `G2 (700 bit/s – 4 kbps)`: Live Codec2 `700C / 450` (or pure-Kotlin LPC-10 `1280`) with VAD/DTX, auto-burst walkie fallback under multi-second stalls, and optional 1–2 fps face ticks (`≥ 1.6 kbps`).
  - `G1 (320 – 700 bit/s)`: Live Persian (`fa`) & English (`en`) **Semantic Speech** (offline Vosk ASR → compressed text + prosody → scrolling captions + opt-in offline TTS + zero-byte visemes) paired with cached portrait + 1-tap reality snapshot.
- Standard v2 wire framing measures 81.4 bytes per message in a five-message burst and 160–190 bytes for one isolated frame. Compact `0x20` session-scoped framing (`CompactSession` / `CompactRelayCodec`) closes that gap at **127 bytes** (`21 B` compact header + `106 B` ciphertext) for an isolated 100-character text frame (strictly under the 140-byte target; IP/TLS framing adds transport overhead on top).
- [320 bit/s experiments](docs/320bps/RESULTS.md) have delivered two-way English and Persian texts on emulators, and the real-stack E2E suites ([`iran_stealth_320bps_e2e.rs`](backend-rs/crates/server/src/iran_stealth_320bps_e2e.rs) and [`ultra_low_calls_e2e.rs`](backend-rs/crates/server/src/ultra_low_calls_e2e.rs)) verify cold REALITY handshakes (`< 700 B`), bidirectional English and Persian (`سلام، وضعیت خوبه؟`) compact `0x20` messaging, blackout resumption, and live wall-clock throttled `MuxKind::CallMedia` sessions at `320 bit/s` (Semantic Speech), `1.5 kbps` (sub-2k voice + control priority), and `4 / 15 kbps` (Face-Mesh, Portrait chunks, Reality Snapshot, Walkie chunks, Tap-to-Sharpen ROI, and `CoverPad` absorption) across a live 2-hop NIN bridge chain.
- The phase-195 smoke flow passes 10/10 steps through a real-time 32 kbps / 800 ms RTT / 25 % loss link with blackouts.

## Technology

- **Android client:** Kotlin 2.1.21, Coroutines and Flow · Jetpack Compose (BOM 2025.06.01), Material 3 and Material 3 Adaptive · Hilt 2.56.2 with KSP · Room 2.7.2 with SQLCipher 4.9 · DataStore · WorkManager · OkHttp 5 and Cronet · Protobuf lite 3.25.5 · zstd-jni · BouncyCastle 1.80 (X25519, Ed25519, ML-KEM-768, Argon2id) · Media3 1.7 · CameraX 1.4 · Coil 3 · Haze · LiveKit Android 2.18 (prefixed libwebrtc) · Vosk · ML Kit · JUnit 5, Robolectric, Roborazzi, Turbine, MockK · Detekt and ktlint.
- **Primary backend (`backend-rs/`) & native client (`native/relay-h3/`):** Rust 1.90+ (Edition 2024, `unsafe_code = "deny"` across the server workspace) · Tokio · Hyper 1 · Quinn & `h3` (HTTP/3) · `rustls` / `rustls-graviola` · `redb` (embedded ACID store) · `prost` · `ed25519-dalek` · `aether-stealth` (X25519 + ChaCha20-Poly1305 REALITY & CDN WS) · `aether-records` (pure-Rust GF(256) Reed-Solomon) · `jni` (`aether-h3`).
- **Legacy reference backend (`backend/`):** Go 1.26 · `quic-go` (HTTP/3) · `coder/websocket` · `pgx` (PostgreSQL 16) · `go-redis` (Redis 7 Streams) · `minio-go` · `klauspost/compress` (Zstd dictionary) · LiveKit protocol · Coturn.

## Getting started

### Prerequisites
- JDK 21 (the Gradle daemon runs on 21; bytecode targets 17)
- Android SDK with platform 35 and build-tools 35. Put `sdk.dir=/path/to/sdk` in `local.properties`, which is gitignored.
- Rust 1.90+ (`rustup`) for the primary `backend-rs/` gateway, stealth edge bridges, and `native/relay-h3/`
- Go 1.26 and Docker with the compose plugin, for the legacy Go reference stack (`backend/`) and conformance smoke suite

### Build the Android app
```bash
./gradlew assembleDebug
```
The debug APK is written to `app/build/outputs/apk/debug/`. Install it with:
```bash
./gradlew :app:installDebug
```
> The gateway URL is compiled into `BuildConfig` from the `aether.apiUrl` Gradle property (`gradle.properties`; override with `-Paether.apiUrl=https://…`). To pre-seed signed stealth bridge descriptors at build time, pass `-Paether.stealthBridges="aether-bridge://v1/...,aether-bridge://v1/..."` (or set `AETHER_STEALTH_BRIDGES`). The debug build trusts user-installed CAs so it can reach local self-signed development certificates; release builds trust system CAs only.

A release build (R8 full mode, three ABIs) and the store bundle:
```bash
./gradlew :app:assembleRelease :app:bundleRelease
```
Without the signing variables the release falls back to the debug key; `-Paether.requireReleaseSigning=true` makes missing signing secrets an error (see `.github/workflows/release.yml`).

### Run the primary Rust gateway & stealth bridges (`backend-rs/`)
```bash
cd backend-rs && cargo test --workspace
cargo build --release
```
Run the single-binary origin gateway with an optional stealth listener (embedded `redb` storage, no external DB required):
```bash
AETHER_HTTP_ADDR=0.0.0.0:8443 \
AETHER_STEALTH_LISTEN=0.0.0.0:443 \
AETHER_STEALTH_SECRET="<base64-32B-x25519-seed>" \
AETHER_STEALTH_SHORT_IDS="01020304" \
AETHER_STEALTH_COVER_SNIS="cdn.jsdelivr.net" \
AETHER_STEALTH_COVER_ORIGIN="cdn.jsdelivr.net:443" \
AETHER_STEALTH_CDN_PATH="/api/v2/events" \
./target/release/aether-server
```
Run a stateless, replaceable stealth edge bridge (`AETHER_ROLE=bridge`) that hides the origin behind 1 or 2 hops:
```bash
AETHER_ROLE=bridge \
AETHER_STEALTH_LISTEN=0.0.0.0:443 \
AETHER_STEALTH_SECRET="<base64-32B-bridge-seed>" \
AETHER_STEALTH_COVER_SNIS="cdn.jsdelivr.net" \
AETHER_STEALTH_COVER_ORIGIN="cdn.jsdelivr.net:443" \
AETHER_BRIDGE_UPSTREAM_ADDR="<next-hop-or-origin-ip:port>" \
AETHER_BRIDGE_UPSTREAM_PUBKEY="<base64-32B-upstream-pubkey>" \
AETHER_BRIDGE_UPSTREAM_SHORT_ID="01020304" \
AETHER_BRIDGE_UPSTREAM_SNI="cdn.jsdelivr.net" \
./target/release/aether-server
```
See **[`backend-rs/README.md`](backend-rs/README.md)** for the ultra-lean `AETHER_PROFILE=micro` single-thread preset (2 MiB `redb` cache, 8 KiB TLS buffer caps, 256 KiB global stealth replay pool), systemd installation, TLS reload hooks, standalone TURN nodes (`AETHER_ROLE=turn`), active/standby + witness replication, online encrypted backups, and Prometheus alerts.

### Run the legacy Go reference backend (`backend/`)
```bash
cd backend && docker compose up -d && make test
```
This starts PostgreSQL 16, Redis 7, MinIO, Coturn and LiveKit. To run the Go gateway natively against them:
```bash
cd backend && make build && ./bin/gateway
```
Configuration comes from `AETHER_*` environment variables; see `backend/docker-compose.yml` and `backend/internal/config/config.go`. Set `AETHER_DEV_OTP` to enable the fixed development OTP code. Run the integration tests against the live stack with:
```bash
cd backend && make it
```

To bring up the whole Go stack, run the migrations and the end-to-end smoke test (multi-client E2EE messaging, chunked media, call signalling) in one step:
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
| Core line-coverage gate (`:core:*` ≥ 85 %) | `./gradlew koverVerifyCore koverLogCore` |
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
| Rust gateway lint, clippy & workspace tests | `cd backend-rs && cargo fmt --all --check && cargo clippy --workspace --all-targets -- -D warnings && cargo test --workspace` |
| Iran stealth & live 320 bit/s E2E suite | `cd backend-rs && cargo test -p aether-server iran_stealth_320bps_e2e` |
| Ultra-low-bandwidth stealth calling E2E (`320 bit/s` – `15 kbps`, 2-hop NIN) | `cd backend-rs && cargo test -p aether-server ultra_low_calls_e2e` |
| Rust native JNI crate (`aether-h3`) | `cd native/relay-h3 && cargo test --all-features` |
| Rust dependency advisory audit | `cd backend-rs && cargo audit` |
| Legacy Go backend | `cd backend && go vet ./... && go test -race ./...` |
| Go backend stack + smoke | `scripts/run_e2e_stack.sh` |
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

When **Stealth Mode / Iran Blackout Mode** is enabled (where both FCM and UnifiedPush distributors may be unreachable), `StealthKeepaliveService` (`foregroundServiceType="remoteMessaging"`) maintains the encrypted stealth bridge channel directly without push infrastructure.

## Continuous integration

| Workflow | What it runs |
|---|---|
| `android.yml` (every push) | Module boundaries, ktlint, detekt, unit and screenshot tests, `:core:*` Kover coverage gate (≥ 85 %), Android Lint, `assembleDebug`; **API 34 and API 36** x86_64 emulators running `connectedDebugAndroidTest` for every module (SQLCipher encryption and crash recovery, Keystore, real-codec media, `LaunchSmokeTest`, StrictMode compliance, LeakCanary memory stress); Go `vet`, `test -race` and `docker compose config`. |
| `backend-rs.yml` (every push touching backend/proto) | Rust `fmt`, `clippy --all-targets -D warnings`, full workspace tests on both `ubuntu-latest` and `windows-latest` (including `aether-stealth`, `aether-records`, compact `0x20` framing, `power`, `iran_stealth_320bps_e2e`, and `ultra_low_calls_e2e`), LiveKit room join test, and Go conformance smoke + active/standby takeover against the release Rust binary. |
| `two-phones.yml` (every push) | Two installs of the app on two emulators against the Rust gateway: sign-up, texting with ticks, calls both ways, a video call that survives a bad connection, a message and a missed call while the app is not running, and moving to a new phone with a backup. |
| `benchmark.yml` | Baseline and startup profile generation, startup / scroll / idle-memory macrobenchmarks with budget checks, Doze and battery audit (API 34 emulator). |
| `chaos.yml` | The 2G chaos suite against an in-process gateway and against the docker stack. |
| `e2e-stack.yml` | `docker compose up`, migrations and the end-to-end smoke test. |
| `compose-stability.yml` | Compose compiler reports for all features and the stability gate (0 unstable parameters). |
| `security.yml` | Static security audit, secrets-in-logs scan, `govulncheck`, `cargo audit` (Rust advisories), dependency graph and dependency review. |
| `release.yml` | R8 full-mode release with keep-rule verification, APK size budget, reproducible build check, signed release artifacts from repository secrets. |
| `publish-downloads.yml` (every push to `main`) | Builds the native Windows 11/10 double-click laptop server bundle (`aether-windows-server.zip`) and the universal 100% Pure Persian Android APK (`payamresan-android.apk`), computes `SHA256SUMS.txt`, and publishes them to the rolling `latest` GitHub Release. |
| `s320-*.yml` | 320 bit/s transport calibration, paired-emulator, offline, speech, regression, and matrix verification harnesses. |

## Repository layout

```
app/                 Application module (Hilt root, navigation host, startup, StealthKeepaliveService, platform surfaces)
benchmark/           Baseline profiles, macrobenchmarks, Doze test
build-logic/         Gradle convention plugins
core/<module>/       Core layers (see Architecture)
feature/<module>/    Feature screens (including Stealth & Bridges settings and anonymous PoW auth)
proto/               aether_wire.proto (shared Kotlin/Rust/Go schema)
native/relay-h3/     Rust JNI client (HTTP/3, native WS, ordered records, aether-stealth)
backend-rs/          Primary single-binary Rust gateway (15 crates: redb, TURN, replication, aether-stealth, aether-records, bridge role)
backend/             Legacy Go reference gateway, migrations, docker-compose, Coturn & LiveKit config, chaos and smoke clients
tools/zdict/         Deterministic Zstd dictionary trainer
scripts/             CI gates: ledger, stability, security, battery, benchmarks, release, chaos, e2e stack, two-phones
config/detekt/       Detekt rules (raw Log/println and placeholder comments are build failures)
docs/                Master spec, hand-off guide, screenshots, and 320 bit/s design & empirical results (docs/320bps/)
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
- The primary Rust gateway workspace enforces `unsafe_code = "deny"`, runs fuzz-style parser tests across network inputs, and passes `cargo audit` with zero known advisories; stealth listeners actively splice unauthorized probes and replayed TLS ClientHellos to the real cover origin.
- In Stealth Mode, 1:1 `UNIDENTIFIED_SENDER` traffic uses unauthenticated sealed sender (`POST /v1/messages/sealed` with constant-time delivery key verification and no `Authorization` header) and forces relay-only ICE/TURN calls. The full threat model, server-visible metadata, remaining limitations for non-stealth defaults, and coordinated vulnerability disclosure policy are in **[`SECURITY.md`](SECURITY.md)**.

## Documentation

| Document | Contents |
|---|---|
| [`ARCHITECTURE.md`](ARCHITECTURE.md) | Generated module graph, E2EE protocol flows, 2G adaptation state machines, sync/outbox/relay data flow, backend services |
| [`SECURITY.md`](SECURITY.md) | Threat model, server-visible metadata, known limitations, coordinated disclosure |
| [`backend-rs/README.md`](backend-rs/README.md) | Single-binary Rust gateway build, systemd install, ports, `AETHER_*` knobs, TURN scaling, backups, standby replication, Prometheus metrics, load benchmarks |
| [`docs/320bps/DESIGN.md`](docs/320bps/DESIGN.md) | 320 bit/s transport architecture, framing budgets, and ordered-record recovery |
| [`docs/320bps/RESULTS.md`](docs/320bps/RESULTS.md) | Empirical 320 bit/s emulator runs (English & Persian messaging, warm/cold handshakes, reconnect and offline recovery) |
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
