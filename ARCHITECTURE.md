# Aether architecture

This document describes how Aether is built: the Gradle module graph, the end-to-end encryption protocols, the 2G
adaptation state machines, the outbox → relay → sync data flow, and the companion backend. Every class and file named
here exists in the repository; the phase numbers refer to [`docs/MASTER_PROMPT.md`](docs/MASTER_PROMPT.md) and to the
verification rows in [`PHASE_LEDGER.md`](PHASE_LEDGER.md).

Contents

1. [Module graph](#1-module-graph)
2. [Layering rules](#2-layering-rules)
3. [End-to-end encryption](#3-end-to-end-encryption)
4. [2G adaptation](#4-2g-adaptation)
5. [Sync, outbox and relay data flow](#5-sync-outbox-and-relay-data-flow)
6. [Media pipeline](#6-media-pipeline)
7. [Calling](#7-calling)
8. [Backend services](#8-backend-services)
9. [Local storage](#9-local-storage)
10. [Build, startup and release](#10-build-startup-and-release)

---

## 1. Module graph

The graph below is generated, not drawn by hand: `python3 scripts/module_graph.py` reads the `include(...)` lines of
`settings.gradle.kts` and the `implementation(projects.…)` / `api(projects.…)` lines of every module's
`build.gradle.kts`. It adds the two modules that the `aether.android.feature` convention plugin gives every feature
(`:core:common` and `:core:designsystem`, see `build-logic/convention/src/main/kotlin/AndroidFeatureConventionPlugin.kt`).
Test-only dependencies are left out. Dashed edges are the baseline-profile producer/consumer relationship.

```mermaid
graph TD
  subgraph Application
    app[":app"]
    benchmark[":benchmark"]
  end
  subgraph Features
    feature_auth[":feature:auth"]
    feature_home[":feature:home"]
    feature_chat[":feature:chat"]
    feature_groups[":feature:groups"]
    feature_calls[":feature:calls"]
    feature_stories[":feature:stories"]
    feature_settings[":feature:settings"]
  end
  subgraph Core
    core_common[":core:common"]
    core_proto[":core:proto"]
    core_designsystem[":core:designsystem"]
    core_database[":core:database"]
    core_crypto[":core:crypto"]
    core_network[":core:network"]
    core_sync[":core:sync"]
    core_media[":core:media"]
    core_webrtc[":core:webrtc"]
  end
  app --> core_common
  app --> core_crypto
  app --> core_database
  app --> core_designsystem
  app --> core_media
  app --> core_network
  app --> core_proto
  app --> core_sync
  app --> core_webrtc
  app --> feature_auth
  app --> feature_calls
  app --> feature_chat
  app --> feature_groups
  app --> feature_home
  app --> feature_settings
  app --> feature_stories
  core_proto --> core_common
  core_designsystem --> core_common
  core_database --> core_common
  core_crypto --> core_common
  core_network --> core_common
  core_network --> core_proto
  core_sync --> core_common
  core_sync --> core_crypto
  core_sync --> core_database
  core_sync --> core_network
  core_sync --> core_proto
  core_media --> core_common
  core_media --> core_crypto
  core_media --> core_database
  core_media --> core_designsystem
  core_media --> core_network
  core_webrtc --> core_common
  core_webrtc --> core_crypto
  core_webrtc --> core_database
  core_webrtc --> core_network
  core_webrtc --> core_proto
  feature_auth --> core_common
  feature_auth --> core_crypto
  feature_auth --> core_database
  feature_auth --> core_designsystem
  feature_auth --> core_media
  feature_auth --> core_network
  feature_auth --> core_sync
  feature_home --> core_common
  feature_home --> core_crypto
  feature_home --> core_database
  feature_home --> core_designsystem
  feature_home --> core_sync
  feature_chat --> core_common
  feature_chat --> core_crypto
  feature_chat --> core_database
  feature_chat --> core_designsystem
  feature_chat --> core_media
  feature_chat --> core_network
  feature_chat --> core_sync
  feature_groups --> core_common
  feature_groups --> core_database
  feature_groups --> core_designsystem
  feature_groups --> core_sync
  feature_calls --> core_common
  feature_calls --> core_database
  feature_calls --> core_designsystem
  feature_calls --> core_network
  feature_calls --> core_webrtc
  feature_stories --> core_common
  feature_stories --> core_database
  feature_stories --> core_designsystem
  feature_stories --> core_media
  feature_stories --> core_network
  feature_stories --> core_sync
  feature_settings --> core_common
  feature_settings --> core_crypto
  feature_settings --> core_database
  feature_settings --> core_designsystem
  feature_settings --> core_sync
  app -. baseline profile .-> benchmark
  benchmark -. measures .-> app
```

18 modules: `:app`, `:benchmark`, 7 features and 9 core modules. `:core:common` and `:core:proto` are plain JVM
libraries (`aether.jvm.library`); everything else is an Android library or application.

| Module | Responsibility |
|---|---|
| `:app` | Hilt root (`AetherApplication`), `MainActivity`, `AetherNavHost` + `AppNavigator` over every `AetherDestination`, bindings for every core interface (`di/AppBindingsModule`, `di/IntegrationModule`), startup (`startup/AppInitializer`, `DeferredInitializer`, `AppRuntime`), notifications, Glance widgets, share targets, shortcuts and deep links (`platform/`). |
| `:benchmark` | Macrobenchmarks (`StartupBenchmark`, `ScrollBenchmark`, `IdleMemoryBenchmark`, `DozeBatteryTest`) and the `BaselineProfileGenerator`. |
| `:feature:auth` | Onboarding, phone + passkey registration, profile and avatar studio, contact discovery, device linking. |
| `:feature:home` | Chat list, smart folders, swipe actions, quick peek, global search, archive. |
| `:feature:chat` | Conversation screen, composer, reactions, threads, polls, checklists, pins, edits, view-once, scheduling. |
| `:feature:groups` | Groups (up to 1,024 members), permissions and audit log, invites, communities, channels, location, contact cards, events, export. |
| `:feature:calls` | 1:1 and group call screens, PiP, captions, push-to-talk, Watch-Together, call history. |
| `:feature:stories` | Story hub, viewer with progressive prefetch, creator studio. |
| `:feature:settings` | Privacy, security, theme and appearance studios, notifications, storage, backup, language, accessibility, linked devices, diagnostics. |
| `:core:common` | Dispatchers, `AppResult`, ULID/UUIDv7, HLC-friendly `Clock`, `SafeLogger` + redaction, `ConstantTime`, navigation contract (`AetherDestination`, `AetherLinks`), zero-PII crash reporter. |
| `:core:proto` | `proto/aether_wire.proto` compiled to Kotlin lite; the Go bindings live in `backend/internal/wire`. |
| `:core:designsystem` | Tokens, typography, the soap-bubble renderer, touch physics, motion, haptics, icons, film wallpapers, bubbles, ThumbHash decoder, waveform, sheets, avatars, adaptive panes, lightbox, theme store. |
| `:core:database` | Room on SQLCipher 4, FTS5 search, paging DAOs, DataStore preference stores, schema migrations (exported JSON). |
| `:core:crypto` | Keystore/StrongBox, primitives, identity and prekeys, PQXDH, Double Ratchet, Sender Keys, sealed sender, safety numbers, media chunk cipher, device linking, app lock and vault, backup, key-transparency verifier, OPRF for discovery. |
| `:core:network` | Network quality estimator and policies, Cronet/OkHttp with pinning, QUIC → WebSocket transport, wire codec (Protobuf + Zstd dictionary), heartbeat, backoff and circuit breaker, 4-lane scheduler, bandwidth meter, link previews, chaos simulator (debug). |
| `:core:sync` | Outbox, delta sync, HLC/CRDT reconciliation, Sender-Key fan-out, repositories (chats, messages, groups, stories, accounts), multi-device self-sync, history transfer, WorkManager chains, push wake-up, Nearby mesh. |
| `:core:media` | ThumbHash encoder, image/video transcoders, resumable encrypted tus upload, encrypted Media3 data source, auto-download, voice notes, transcription, video circles, camera, editors, stickers, documents, albums, gallery picker. |
| `:core:webrtc` | libwebrtc (LiveKit's prefixed build) engine, SDP munging, degradation FSM, ICE/TURN, SFrame, Telecom, CallStyle notifications, call controller, noise suppression, group calls, screen share, spatial audio, captions, push-to-talk, Watch-Together, call history. |

## 2. Layering rules

- **Features never depend on features.** `./gradlew verifyModuleBoundaries` (root `build.gradle.kts`) fails the build
  if a `:feature:*` module depends on another `:feature:*` module or on `:app`, or if a `:core:*` module has any edge
  outside its allow-list (`allowedCore`: for example `:core:network` may use only `:core:common` and `:core:proto`). Cross-feature navigation uses the type-safe `AetherDestination` contract in
  `core/common/src/main/kotlin/com/aether/core/common/navigation/`; `:app` registers each feature's graph in
  `AetherNavHost`.
- **Single source of truth.** Screens observe Room `Flow`s. Network results, inbound messages and user actions are
  written to the database first (in the same transaction as their outbox row); the UI never holds state that is not
  in the database.
- **Interfaces in core, implementations in `:app`.** Core modules declare ports (`NetworkConfig`, `DeviceCredentials`,
  `MediaTransferApi`, `CallSignalingTransport`, `CallKeyDistributor`, `GroupCallTokenProvider`, `BackupBlobStore`, …);
  `:app` binds them with Hilt.
- **Threading.** Disk, crypto and decoding run on injected `AetherDispatchers`, never on `Dispatchers.Main`. Debug
  builds enforce it with StrictMode (`app/src/debug/.../StrictModePolicies.kt`, phase 190).
- **Logging.** Only `SafeLogger`; Detekt forbids `android.util.Log` and `println`. `scripts/verify_no_secrets_in_logs.sh`
  scans for secrets passed to the logger.

## 3. End-to-end encryption

All message, media, story, call-key and multi-device payloads are encrypted on the device. The relay forwards opaque
`EncryptedMessage` envelopes. The cryptography lives in `:core:crypto` (BouncyCastle 1.80 for X25519, Ed25519,
ML-KEM-768 and Argon2id; AES-256-GCM and HKDF-SHA256/512 on top).

### 3.1 Identity, prekeys and PQXDH (phases 043–047)

Each account has an Ed25519 identity key with an X25519 agreement half, signed by the identity key and published next
to it (`identity_keys.agreement_key`, migration `0004`). Each device publishes a signed X25519 prekey, a pool of
one-time X25519 prekeys and signed ML-KEM-768 prekeys (including one last-resort key); `PreKeyReplenisher` refills the
pools from a WorkManager job.

```mermaid
sequenceDiagram
  autonumber
  participant A as Alice (initiator)
  participant G as Gateway
  participant B as Bob (offline)
  A->>G: GET prekey bundle(Bob, device)
  G-->>A: IK_B, SPK_B + sig, OPK_B (consumed), PQPK_B + sig
  Note over A: verify both signatures with IK_B<br/>DH1=DH(IK_A,SPK_B) DH2=DH(EK_A,IK_B)<br/>DH3=DH(EK_A,SPK_B) DH4=DH(EK_A,OPK_B)<br/>(CT,SS)=ML-KEM-768.Encaps(PQPK_B)<br/>SK=HKDF(0xFF*32 ‖ DH1..DH4 ‖ SS)
  A->>G: PREKEY envelope: IK_A, EK_A, prekey ids, CT + first ratchet message
  G->>G: store in Bob's mailbox
  B->>G: connect, drain mailbox
  G-->>B: PREKEY envelope
  Note over B: same DH/KEM steps → SK,<br/>seed Double Ratchet (header encryption),<br/>delete OPK_B
```

`Pqxdh.kt` implements Signal's PQXDH (revision 3). `SessionManager` holds one ratchet per (user, device) behind a
per-address lock; `PersistentSessionStore` keeps the records in the hardware-sealed blob store.

### 3.2 Double Ratchet with header encryption (phase 045)

`DoubleRatchet.kt` follows the Signal specification with the header-encryption variant. The body is AES-256-GCM
with key and nonce derived from the chain's message key; the header (ratchet key and varint counters, 34 bytes) is
encrypted with AES-256-CTR under a key derived from the header key, using the body's GCM tag as a synthetic IV, and
authenticated with an 8-byte HMAC that also selects the header key. Version 1 messages (a 68-byte AES-GCM-sealed
header with a random nonce) are still accepted. Skipped keys are bounded. The exact on-the-wire cost (60 bytes of
ratchet overhead per message, 87 in v1) is measured in
[`LOW_BANDWIDTH_BENCHMARKS.md`](LOW_BANDWIDTH_BENCHMARKS.md#1-text-messages).

### 3.3 Sender Keys for groups and stories (phases 048, 110, 161)

```mermaid
sequenceDiagram
  autonumber
  participant S as Sender device
  participant G as Relay
  participant M as Member devices (N)
  Note over S: SenderKeyDistributor: which target devices<br/>lack the current chain? (SenderKeyShareLedger)
  S->>G: SENDER_KEY_DISTRIBUTION, one pairwise<br/>Double-Ratchet envelope per device lacking the chain
  G-->>S: ServerReceipt (all SKDMs stored first)
  Note over S: GroupCipher: one AES-256-GCM encryption,<br/>Ed25519-signed with the chain's signing key
  S->>G: ONE SENDER_KEY envelope + fanout_recipients
  G->>M: copies the same ciphertext to every member device mailbox
  Note over S,M: member removed or audience shrinks → epoch grows →<br/>chain rotated and redistributed to remaining devices only
```

- Chains: message-key seed `HMAC(CK, 0x01)`, next chain key `HMAC(CK, 0x02)` (`GroupCipher.kt`).
- One encryption and one upload per send, whatever the group size; `SenderKeyFanOutTest` and `GroupProtocolSuiteTest`
  cover 1,024 members and rotation on removal.
- **Stories** reuse the same machinery with the story audience as the distribution id
  (`core/sync/.../stories/StorySenderKeyPolicy.kt`): close-friends and "except" lists are separate distributions, a
  shrinking audience rotates the chain, and the envelope carries `expires_at` so the relay drops it after 24 hours.

### 3.4 Multi-device: linking, self-sync and history transfer (phases 051, 164–166)

```mermaid
sequenceDiagram
  autonumber
  participant N as New companion
  participant P as Primary phone
  participant G as Gateway
  N->>N: show QR (ephemeral X25519 key)
  P->>N: scan QR (camera)
  P->>G: POST /v1/devices/link-code (single-use code)
  P->>G: PUT /v1/provisioning/{id}: ProvisionMessage sealed to the QR key
  Note over P,N: both show the same 6-digit verification code;<br/>the user confirms "The codes match"
  N->>G: GET /v1/provisioning/{id} (taken exactly once)
  N->>G: POST /v1/devices/link (registers device 2..6)
  P-->>N: history transfer (see below)
```

- **Linking** (`DeviceLinking.kt`, `AccountDeviceKeys.kt`, backend `internal/auth/linking.go`): the provisioning
  envelope is X25519 + AES-GCM sealed to the companion's QR key; the gateway stores it for minutes and can not open it.
  Every device that appears without being approved on this phone raises a high-priority alert
  (`DeviceLinkNotifications`).
- **Self-sync** (`core/sync/.../selfsync/AccountStateSync.kt`, `SelfSyncApplier.kt`): read positions, chat state
  (pin, mute, archive, unread), stars, drafts, folders and delete-for-me are written to Room and to a `SELF_SYNC`
  outbox row in one transaction, then sent pairwise-encrypted to the account's other devices only. Receivers apply
  them last-writer-wins by HLC and only when the authenticated sender is the same account; vault chats never sync.
- **History transfer** (`core/sync/.../history/`): the primary exports the last 90 days (vault, view-once, revoked,
  disappearing and scheduled messages excluded) as 500-message batches, `JSON → Deflate → AES-256-GCM` under a key
  only the account's devices can derive, salted by the transfer id, with `transfer ‖ index` as associated data.
  Companions on the same Wi-Fi pull chunks over a LAN TCP socket; otherwise the primary uploads them to
  `/v1/history/{transfer}/{index}` (1 MiB per chunk, 24 h TTL, account-scoped) and the companion downloads and deletes
  them. Import is idempotent, one transaction per batch.

### 3.5 Other protocol components

| Component | Where | Notes |
|---|---|---|
| Safety numbers and QR verification | `fingerprint/SafetyNumber.kt` | 60-digit numbers (12 groups of 5) and QR payloads over both identity keys. |
| Media chunk cipher | `media/ChunkedMediaCipher.kt` | Per chunk `key‖nonce = HKDF(mediaKey, "Aether_Media_Chunk" ‖ i)`; AD binds the chunk index and count, so chunks can not be reordered or truncated. |
| Call media | `core/webrtc/.../e2ee/` | SFrame (`SFrameCipher`, `HkdfSha512`) over DTLS-SRTP; per-call keys travel as `Content.call_key` inside the pairwise ratchet (`SignalCallKeyDistributor` in `:app`). |
| Sealed sender | `sealed/SealedSender.kt` | Implemented and tested in `:core:crypto`; the relay strips the sender for `UNIDENTIFIED_SENDER` envelopes. The default 1:1 outbox sealer does **not** use it yet (see [SECURITY.md](SECURITY.md#known-limitations)). |
| Key transparency | `transparency/KeyTransparency.kt`, `AuditLog.kt` | Client-side verifier for RFC 9162 inclusion/consistency proofs plus a local hash-chained, MACed audit log of key changes. The backend does not operate a transparency log yet. |
| Contact discovery | `discovery/DiscoveryOprf.kt`, backend `internal/directory/` | Numbers are blinded before they leave the device (OPRF); the server stores a 16-bit bucket and an OPRF tag per account. |
| Backups | `backup/` | Content-defined chunks sealed under a key derived with Argon2id from a 64-character recovery key or a passkey PRF; the server stores opaque objects. |

## 4. 2G adaptation

### 4.1 Network quality estimator → policies

```mermaid
flowchart LR
  CM["ConnectivityMonitor<br/>(NetworkCapabilities)"] --> NQE
  RTT["ActiveRttProber +<br/>passive RTT samples"] --> NQE
  TX["recordTransfer<br/>(EWMA throughput)"] --> NQE
  LOSS["recordOutcome<br/>(loss window)"] --> NQE
  NQE["NetworkQualityEstimator<br/>ProfileClassifier + hysteresis"] -->|"profile: StateFlow"| POL["NetworkPolicy<br/>messaging · media · Opus · sync"]
  NQE -->|"EstimatorCallNetworkSignals (:app)"| CALL["CallNetworkProfile"]
  POL --> SCHED["PriorityFrameScheduler<br/>(coalescing, receipts, typing)"]
  POL --> MEDIA["auto-download matrix,<br/>transcode presets"]
  POL --> HB["HeartbeatController"]
```

`NetworkQualityEstimator` (phase 061) fuses the platform's capabilities, RTT samples (EWMA α = 0.25), throughput of
real transfers ≥ 16 KB (EWMA α = 0.3) and a loss window into one of five profiles:

| Profile | Classification (`NetworkProfile.kt`) | Messaging consequences (`NetworkPolicy.kt`) |
|---|---|---|
| `OFFLINE` | no validated network | queue only; Nearby mesh offered; transfers held |
| `SURVIVAL_2G` | < 50 kbps, or RTT > 600 ms, or loss > 15 % | 250 ms send coalescing, typing suppressed, batched receipts, link previews on tap, audio-only calls |
| `CONSTRAINED_3G` | 50–300 kbps, or RTT 250–600 ms, or loss 5–15 % | throttled typing, compact previews |
| `STANDARD_4G` | 300 kbps – 5 Mbps, loss < 5 % | real-time presence |
| `UNLIMITED_WIFI` | unmetered and > 5 Mbps | HD media, background backup |

Hysteresis: a worse profile must persist 3 s before it is published, a better one 10 s under thresholds tightened by
20 %; losing the network is immediate, and every handover resets the measurements.

### 4.2 Call degradation state machine

```mermaid
stateDiagram-v2
  [*] --> VIDEO
  VIDEO --> DEGRADING: effective uplink < 80 kbps
  DEGRADING --> VIDEO: sample ≥ 80 kbps
  DEGRADING --> AUDIO_FIRST: below 80 kbps for 3 s
  AUDIO_FIRST --> RECOVERING: uplink > 150 kbps
  RECOVERING --> AUDIO_FIRST: sample ≤ 150 kbps
  RECOVERING --> VIDEO: above 150 kbps for 5 s
  note right of AUDIO_FIRST
    video paused, Opus pinned to 6 kbps
    (OpusProfiles.SURVIVAL_FLOOR)
    pill: "Weak signal · Voice prioritized"
  end note
```

`AudioFirstDegradationFsm` (phase 144) is fed one `LinkMetrics` per second by `DegradationMonitor`
(`RtcStatsParser` → `LinkMetricsTracker`; effective uplink = bandwidth estimate × (1 − loss)). Time comes only from the
samples, so recorded traces replay deterministically. Two inputs override the measurements and force `AUDIO_FIRST`
immediately: a call profile that forbids video (`SURVIVAL_2G`, `OFFLINE`) and the user's "Audio-only saver".

The FSM output drives the Opus policy (`OpusProfiles` in `sdp/OpusParameters.kt`):

| Situation | Opus target | ptime | Other |
|---|---|---|---|
| Degraded (`protectAudio`) | 6 kbps SILK, 8 kHz max playback | 60 ms (max 120) | in-band FEC, DTX, VBR, RED preferred |
| `SURVIVAL_2G` / `OFFLINE` | 8 kbps | 60 ms (max 120) | FEC, DTX, RED |
| `CONSTRAINED_3G` | 16 kbps | 20 ms | FEC, DTX, RED |
| `STANDARD_4G` | 32 kbps | 20 ms | FEC, DTX, RED |
| `UNLIMITED_WIFI` | 64 kbps | 20 ms | FEC, DTX, RED |

`SdpMunger` writes these into the `a=fmtp` line, sets `a=ptime`/`a=maxptime`, moves RFC 2198 `audio/red` to the
front of the `m=audio` line and caps video with `b=AS`/`b=TIAS`; `AudioSenderTuning` caps the sender encoding.
`Epoch8GateTest` replays a 2G / 25 %-loss trace through the whole chain and checks the munged libwebrtc offer.

## 5. Sync, outbox and relay data flow

```mermaid
flowchart LR
  subgraph Phone A
    UI["Compose UI"] -->|"user action"| REPO["Repository<br/>(MessageRepository …)"]
    REPO -->|"one transaction"| DB[("SQLCipher<br/>messages + outbox")]
    DB -->|"Flow"| UI
    OUT["OutboxProcessor"] -->|"drain by lane, ULID"| DB
    OUT --> SEAL["OutboundEnvelopeSealer<br/>Zstd dict, then ratchet or Sender Key"]
    SEAL --> SCH["PriorityFrameScheduler<br/>P0 signal · P1 send · P2 receipts · P3 bulk"]
    SCH --> RC["RelayClient<br/>AetherTransportSocket (QUIC → WSS)"]
  end
  RC -->|"ClientFrame.send<br/>(WireFrameCodec)"| GW
  subgraph Backend
    GW["relay (internal/relay)"] --> MB[("Postgres mailbox_queues")]
    GW <--> BUS["Redis Streams bus<br/>(per device)"]
  end
  GW -->|"ServerReceipt"| RC
  BUS --> GWB["relay replica"]
  GWB -->|"ServerFrame.deliver"| RCB
  subgraph Phone B
    RCB["RelayClient"] --> ENG["SyncEngine<br/>batches of envelopes"]
    ENG --> OPEN["SessionEnvelopeOpener<br/>decrypt + Zstd"] --> APPLY["ContentApplier<br/>(HLC / LWW)"] --> DBB[("SQLCipher")]
    ENG -->|"SERVER_DELIVERY ack<br/>after commit"| RCB
  end
```

1. **Write first.** A send writes the message row and its outbox row in one transaction with a monotonic ULID
   (`OutboxProcessor.enqueueMessage`, phase 068). The UI shows it immediately from the database.
2. **Seal at send time.** `SessionEnvelopeSealer` compresses the serialized `Content` with the chat_v1 dictionary
   (when it is larger than 48 bytes) and encrypts it per recipient device; `SenderKeyFanOutSealer` handles groups and
   stories. When several messages to the same recipients are queued (an offline backlog) they are sealed as one
   `EnvelopeBurst` (phase 079).
3. **Schedule.** `PriorityFrameScheduler` (phase 067) has four lanes: P0 call signalling bypasses queues; P1 sends
   coalesce in a 250 ms window on 2G; P2 receipts merge into one `AckBatch` per chat and sender; P3 bulk work waits
   while a call is active.
4. **Transport.** `AetherTransportSocket` (phase 063) tries QUIC/HTTP3 via Cronet first and starts the TLS WebSocket
   if QUIC has not connected within 1.5 s; whichever connects first wins. Frames use `WireFrameCodec`: a 1-byte
   codec/dictionary header, Zstd with the trained dictionary above 48 bytes, and a 4-byte big-endian length prefix on
   streams.
5. **Relay.** The gateway stamps the authenticated sender (unless sealed sender), stores the envelope in
   `mailbox_queues` keyed by `(user, device, message id)` so retries are idempotent, acknowledges with `ServerReceipt`
   and pushes it to connected devices through the Redis Streams bus. Rows are deleted on acknowledgement and expire
   after at most 30 days.
6. **Receive.** `SyncEngine` (phase 069) opens deliveries in batches, each in one short transaction, and acknowledges
   them only after the batch committed; redeliveries are deduplicated by ULID. Each plaintext is stashed in the same
   crypto-store write that advances its ratchet or Sender-Key chain (`Redelivery`, rework 031) and dropped after the
   commit, so an envelope redelivered after a crash between "chain advanced" and "message stored" still opens; a
   ciphertext replayed under another envelope id is still a duplicate. Conflicts (edits, pins, reactions,
   self-sync) are resolved with a hybrid logical clock, last-writer-wins (phase 070).
7. **Wake-up and migration.** `HeartbeatController` adapts keep-alives (≥ 100 s while dozing or on 2G); Wi-Fi ↔ cellular
   handovers re-attach the session and resume the outbox (`ReattachCoordinator`, phase 071). Push tokens (FCM or
   UnifiedPush) are registered with the gateway (phase 073).

## 6. Media pipeline

`OutgoingMediaPipeline` (`:core:media`) produces a ThumbHash placeholder (phase 121); `ImageTranscoder` produces
AVIF/WebP (phase 122) and `VideoTranscoder` re-encodes with MediaCodec at a size the device encoder supports
(`EncoderSizePolicy`, phase 140). The result is encrypted with
`ChunkedMediaCipher` and uploads with `ResumableMediaUploader`: tus PATCHes of exactly 65,536 ciphertext bytes
(65,520 plaintext + 16-byte tag), resumed from the server's `HEAD` offset (phase 124). The attachment pointer (media
id, key, digest, ThumbHash, dimensions) travels inside the E2EE `Content`. Downloads stream through
`EncryptedChunkDataSource` (`transfer/download/`) into Media3, decrypting only the chunks a seek needs (phase 125).

## 7. Calling

`CallManager` / `CallSessionController` (phase 149) run 1:1 calls over libwebrtc with Telecom integration
(`AetherConnectionService`), CallStyle notifications and a foreground service. Signalling (`CallSignal`: offer,
answer, ICE, hangup, TURN credential requests) rides the relay's P0 lane. Group calls (≤ 64) use LiveKit as an SFU
with room tokens from the gateway (`internal/calls/rooms.go`); media is SFrame-encrypted end to end, so the SFU
forwards ciphertext. `CallPrivacyPolicy` forces relay-only ICE when the user enables "Protect IP address in calls".

## 8. Backend services

```mermaid
flowchart TB
  C["Android clients"] -->|"HTTPS / HTTP3 (quic-go)<br/>WebSocket relay · REST · tus"| GW
  subgraph compose["backend/docker-compose.yml"]
    GW["gateway (Go)<br/>cmd/gateway"]
    PG[("PostgreSQL 16")]
    RD[("Redis 7")]
    MN[("MinIO (S3)")]
    TURN["Coturn 4.6<br/>TURN over UDP/TCP/TLS"]
    LK["LiveKit server 1.8<br/>SFU"]
  end
  GW --> PG
  GW --> RD
  GW --> MN
  GW -. "HMAC TURN credentials" .- TURN
  GW -. "room tokens" .- LK
  C -->|"media (SFrame + DTLS-SRTP)"| TURN
  C -->|"group call media"| LK
```

| Package (`backend/internal/`) | Role |
|---|---|
| `server` | TLS 1.3 (minimum) HTTPS and HTTP/3 (quic-go) listeners with `Alt-Svc`, health/readiness, `/.well-known/assetlinks.json`, request timeouts. |
| `auth` | Phone OTP (hash of the code stored, webhook SMS sender, per-number rate limit), passkeys (WebAuthn), Ed25519 device challenge-response and access tokens, registration lock, device linking, history-transfer chunks, push endpoint registration. |
| `relay` | WebSocket/QUIC relay: mailbox enqueue and drain, Sender-Key fan-out, receipts, presence relay, sync cursors; Redis Streams bus for multi-replica delivery. |
| `media` | tus server for 64 KB encrypted chunks (SHA-256 per chunk, ranged download) on MinIO/S3. |
| `calls` | TURN REST credentials for Coturn's `use-auth-secret`, 1:1 call signal routing, LiveKit room-token broker. |
| `directory` | Usernames and OPRF contact discovery. |
| `backup` | Opaque per-account backup object store. |
| `linkpreview` | Privacy link-preview proxy: fetches Open Graph data server-side, strips client headers, returns ≤ 15 KB with a ThumbHash. |
| `codec`, `wire` | The Zstd dictionary codec (same `chat_v1.zdict`) and the generated protobuf bindings. |
| `store` | Postgres (pgx) and in-memory stores behind one interface, with a shared conformance suite (`storetest`). |
| `chaos`, `smoke` | The userspace 2G link emulator and the end-to-end smoke client (phases 187 and 195). |

Schema: `backend/migrations/0001`–`0008`. The privacy invariant is stated at the top of `0001_core_schema.sql`:
message, story and group payloads are opaque client ciphertext; phone numbers are stored only as keyed hashes;
profiles and device names only as client ciphertext. The tables and their columns are in
[`backend/migrations/`](backend/migrations); a table-by-table account of what each one holds and for how long is in
[`store/DATA_SAFETY.md`](store/DATA_SAFETY.md#what-the-server-stores-complete-table-list).

## 9. Local storage

- **SQLCipher 4** through Room (`:core:database`). The 256-bit passphrase is generated on first run and wrapped by an
  AES-GCM key in the Android Keystore (StrongBox when available, `DatabasePassphraseProvider`). FTS5 tables index
  message text for search inside the encrypted database.
- **Hardware-sealed blob store** (`SecureBlobStore`) for identity keys, prekeys, sessions and sender keys.
- **DataStore** for preferences; `noBackupFilesDir` for crash reports; `data_extraction_rules.xml` excludes the
  database and keys from cloud backup and device transfer.

## 10. Build, startup and release

- Convention plugins in `build-logic/` (`aether.android.library`, `.compose`, `.hilt`, `.feature`, `.application`,
  `aether.jvm.library`, `aether.quality`); all versions in `gradle/libs.versions.toml`.
- Startup: `AppInitializer` does the critical work synchronously; everything else runs in `DeferredInitializer` after
  the first frame. Baseline and startup profiles are generated by `:benchmark` on CI (`benchmark.yml`).
- Release: R8 full mode with keep rules in `app/proguard-rules.pro` (phase 191), three shipped ABIs with an AAB and
  optional per-ABI APKs (phase 192), reproducible archives and environment-driven signing (phase 194).
