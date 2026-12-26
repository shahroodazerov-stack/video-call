# Security policy and threat model

Aether is an end-to-end encrypted messenger. This document explains what it protects, against whom, where the
limits are, and how to report a vulnerability. The protocol details are in [ARCHITECTURE.md](ARCHITECTURE.md#3-end-to-end-encryption).

## Reporting a vulnerability

Please report vulnerabilities **privately** through GitHub private vulnerability reporting:

> Repository → **Security** tab → **Report a vulnerability**
> (`https://github.com/OWNER/REPOSITORY/security/advisories/new`, where `OWNER/REPOSITORY` is this repository)

Do not open a public issue, pull request or discussion for a suspected vulnerability.

A useful report includes:

- the affected component (Android module, backend package or protocol) and the commit or release;
- the impact: what an attacker gains, and which position they need (network, server, malicious contact, physical
  access to an unlocked or locked device);
- steps to reproduce, or a proof of concept. Use test accounts and your own devices only;
- whether you believe the issue is already being exploited.

### Coordinated disclosure

| Step | Target |
|---|---|
| Acknowledge the report | within 3 business days |
| Initial assessment and severity | within 10 business days |
| Fix for critical and high severity issues | within 90 days of the report |
| Public advisory | after a fix is released, or at 90 days, whichever comes first, unless both sides agree otherwise |

We credit reporters in the advisory unless they ask not to be named. We will not take legal action against good-faith
research that follows this policy: it avoids privacy violations, data destruction and service disruption, uses only
accounts and devices the researcher controls, and gives us reasonable time to fix the issue before disclosure.

### Scope

In scope: the Android app (`app/`, `core/`, `feature/`), the Rust gateway (`backend-rs/`), the Go services (`backend/`), the wire protocol
(`proto/aether_wire.proto`), and the build and release scripts (`scripts/`, `.github/workflows/`).

Out of scope: third-party services and libraries themselves (report those upstream; tell us if Aether's use of them
is the problem), denial of service by volumetric flooding, social engineering, and findings that need a rooted or
already compromised device unless they bypass a protection Aether claims below (app lock, vault, screen security).

### Supported versions

Only the latest release and the default branch receive security fixes.

---

## Threat model

### Assets

1. Message content: text, media, voice notes, documents, locations, contact cards, polls, stories, reactions and edits.
2. Call media (audio, video, screen share).
3. Long-term keys: identity keys, prekeys, ratchet and sender-key state, backup keys, the database passphrase.
4. Metadata: who talks to whom, when, from which IP address, group membership, contact lists, presence.
5. The account itself: phone number, usernames, linked devices.

### Adversaries and what Aether claims

| Adversary | Claim | Mechanism |
|---|---|---|
| **Network attacker** (passive or active, including a hostile Wi-Fi or mobile operator) | Can not read or modify any traffic. Sees that the device talks to the gateway, TURN and the SFU, and traffic sizes and timing. | TLS 1.3 only on the gateway (`backend-rs/crates/server/src/tls.rs`); cleartext disabled and system trust anchors only (`app/src/main/res/xml/network_security_config.xml`); E2EE inside TLS for all content; SFrame over DTLS-SRTP for call media. |
| **Compromised or curious server operator** | Can not read message, media, story, profile, backup or history-transfer content (except what a user chooses to report, below), and can not forge messages from a user. Can see the metadata listed below. | PQXDH + Double Ratchet (header encryption) for pairwise traffic; Sender Keys with Ed25519-signed messages for groups and stories; per-chunk AES-256-GCM media; Argon2id-derived backup keys; safety numbers to detect key substitution. The schema stores only ciphertext for content (`backend/migrations/0001_core_schema.sql`). |
| **Malicious contact or group member** | Can only read what was sent while they were a member; can not keep reading after removal; can not impersonate another member. | Sender-Key rotation on removal and on audience shrink (`SenderKeyFanOutTest`); per-sender chains keyed by (device, distribution); signatures verified before decryption. |
| **Future quantum adversary recording traffic today** | Initial key agreement resists "harvest now, decrypt later". | PQXDH combines X25519 with ML-KEM-768 (`core/crypto/.../pqxdh/Pqxdh.kt`). The Double Ratchet's ongoing DH steps are classical X25519. |
| **Thief with a locked device** | Can not read the local database or keys. | SQLCipher 4 with a 256-bit passphrase wrapped by a Keystore AES-GCM key (StrongBox when present); keys in the hardware-sealed blob store; app lock with biometric or PIN; `allowBackup=false`, and Auto Backup and device transfer exclude all app data (`data_extraction_rules.xml`, `backup_rules.xml`). |
| **Person with brief access to an unlocked device** | Locked chats stay hidden; a decoy PIN opens an empty vault; screenshots and recordings are blocked on sensitive screens. | Vault and decoy PIN (phase 054), `SecureWindowController` with `FLAG_SECURE` on secure chats, view-once media and the backup recovery key (phase 180). |
| **Someone who obtains logs or crash reports** | Finds no message text, keys, tokens or phone numbers. | `SafeLogger` with redaction; Detekt forbids raw logging; `scripts/verify_no_secrets_in_logs.sh`; the opt-in crash reporter keeps only exception class names and scrubbed stack frames, stores reports on the device, and never uploads them (phase 193). |

### What the server can see

The relay must route envelopes, so it necessarily handles some metadata. Being explicit about it:

- **Routing metadata:** the recipient of every envelope, envelope sizes and timestamps, and for groups and stories
  the list of recipient accounts (`fanout_recipients`). One-to-one envelopes to other accounts are sealed-sender
  (`UNIDENTIFIED_SENDER`) whenever the device holds a sender certificate, so stored mailbox rows and delivered
  envelopes name no sender, and group Sender-Key copies are stored without one (`SENDER_HIDDEN`); the relay still
  sees which authenticated device submitted each envelope at the moment it accepts it (see below). Mailbox rows are
  deleted when the recipient device acknowledges them and expire after at most 30 days.
- **Call signalling:** the relay routes `CallSignal` envelopes, so it sees who calls whom, when, from which device,
  the signal kind (offer, answer, ICE, ringing, hangup and its reason) and ciphertext sizes. SDP offers and answers,
  ICE restarts and ICE candidates are end-to-end sealed per callee device with the pairwise Double Ratchet session
  (`CallSignalCipher`); the client drops content-bearing signals that arrive unsealed or whose inner call id or kind
  differs from the envelope. TURN servers still see the IP addresses of the devices that use them. Call media and the
  SFrame keys are end-to-end encrypted.
- **Presence:** online state and last-seen times pass through the relay (not stored in Postgres).
- **Account data:** an HMAC of the phone number (the number itself is seen transiently to send the OTP), device public
  keys and registration ids, linked-device count and last-seen time, push tokens, passkey public keys, an optional
  public username, a contact-discovery bucket and OPRF tag. Profiles and device names are client ciphertext.
- **IP addresses:** visible to the gateway, Coturn and LiveKit while connected, as for any network service. The
  gateway writes no per-request access log.
- **Link previews:** when previews are enabled, the URL is sent to the gateway's preview proxy so the linked site
  never sees the user's IP address. The proxy keeps an in-memory cache for up to one hour.

The Rust gateway's stored fields are defined in `backend-rs/crates/store`, the Go reference gateway's in
[backend/migrations/](backend/migrations). [`store/DATA_SAFETY.md`](store/DATA_SAFETY.md) maps them to the Play Data
safety form, with retention.

- **User reports leave end-to-end encryption by choice.** A report carries up to five messages in plaintext that the
  reporter chose to share, plus an optional note. The gateway queues it, hands it to the moderation service with an
  HMAC signature and deletes its copy. The moderation service keeps it on disk until a moderator decides, then for
  the retention period (90 days by default; child safety reports are never deleted automatically). Whoever can read
  that directory can read those messages. The message texts are the reporter's claim, not proof. The same shared
  secret lets the moderation service suspend and reinstate accounts
  ([contract 09](backend-rs/docs/contract/09-reports-call-links-moderation.md)).
- **Call links.** The media key derives from the part of the link after `#`, which the app never sends to the gateway.
  Anyone who holds the whole link can join and decrypt.
- **Standby.** `AETHER_REPLICATION_SECRET` opens the whole database to whoever holds it.
- **Server backups.** The database and secrets in a gateway backup are encrypted only when `AETHER_BACKUP_KEY` is set.
- **SMS provider.** With `cmd/sms`, Twilio receives each phone number and one-time code.

- **Account deletion:** Settings › Security › Delete account, or the web page at `/account/delete`. A bearer token
  alone never deletes an account. In the app, the primary device signs a single-use, two-minute server challenge
  (purpose `account-delete`, bound to the account and device) with its Ed25519 device key over `AETHER-DELETE-V1 ||
  nonce || account || device`. If a registration lock is set, the request must also carry the lock token derived
  from the Two-Step PIN; wrong tokens are limited to one try per account every 30 s. On the web, a fresh one-time
  code to the number must be entered, and the code hash is bound to the deletion purpose so a registration code
  cannot be reused. PIN-protected accounts are sent to the app. The server first erases the account's media and
  backup namespace (if that fails, nothing is deleted). It then deletes the `users` row, and every per-user table
  cascades: devices and push endpoints, keys, mailbox, passkeys, username, discovery entry and tokens. Live relay
  sessions on every replica are closed. An `account_deletions` row (random account id, channel, time) makes retries
  idempotent, and the audit log line carries only a hashed account reference, never the number. The phone number
  can register again as a new account. The app then deletes its Keystore keys and all app storage and restarts into
  onboarding. See `backend-rs/crates/auth` and `backend/internal/auth/deletion.go`.

### Out of scope for the threat model

- A compromised Android OS, a rooted device with an active attacker, or malware with accessibility or screen-capture
  rights on an unlocked device.
- Endpoint compromise of the other party, and the other party forwarding or photographing content.
- Traffic analysis by a global passive adversary.
- Availability against a well-resourced denial-of-service attacker.

### Known limitations

These are tracked in [docs/HANDOFF.md](docs/HANDOFF.md#5-known-gaps--risks) and stated here so nobody relies on a
protection that does not exist yet:

1. **Sealed sender hides the sender from storage, not from the live connection.** `SessionEnvelopeSealer` seals
   envelopes to other accounts with a gateway-issued sender certificate (`GET /v1/certificate/sender`, Rust backend;
   trust root pinned on first use), so mailbox rows and the recipient's envelope carry no sender. Envelopes are still
   submitted over an authenticated connection, so a gateway that logs submissions can link sender and recipient;
   Signal-style unauthenticated delivery with access keys is not implemented. Against the Go gateway, which issues no
   certificates, messages go out identified. Copies to the sender's own devices are identified. Sender-Key group and
   channel fan-out is flagged `SENDER_HIDDEN`: both gateways store and deliver those copies without a sender, and
   members attribute each message to the device whose chain id it names and whose Ed25519 key verifies it
   (`GroupCipher.decryptUnidentified`); the submitting connection is still authenticated, as above. Story fan-out
   keeps the stamped sender, since a story's viewers have no member list to attribute it against.
2. **Key transparency is monitored and gossiped pairwise.** The Rust gateway appends every account's identity (signing
   and agreement key) to an append-only Merkle log (`backend-rs/crates/store/src/kt.rs`) and serves signed heads with
   inclusion and consistency proofs at `GET /v1/kt/{user}`. Clients pin the log key on first use, check each peer's
   identity on session setup and keep the newest verified head, so a substituted key or a forked log is recorded in
   the security audit log. Each device also sends its trusted head inside 1:1 messages (`Content.kt_head`, at most
   once a day per contact and only when it changed) and checks the heads it receives: the same tree size with a
   different root is a signed equivocation, and otherwise `GET /v1/kt/consistency?from=A&to=B` must prove that one head
   extends the other against both signed roots (`KeyTransparencyMonitor`). A split view is therefore caught as soon as
   two contacts on different views exchange a message. What remains: contacts who never message each other 1:1
   (Sender-Key group traffic carries no head) compare nothing; a gateway that gave a client a different log *key* from
   the start makes that client ignore every gossiped head, because a head under an unknown key is indistinguishable
   from one a contact forged, so that case is caught only by safety numbers; and the Go gateway serves no log.
3. **No certificate pins are configured.** Pinning with backup pins and expiry is implemented in `:core:network`
   (`CertificatePins.kt`, `CertificatePinningPolicy`), but `IntegrationModule.provideNetworkConfig` passes no pins, so
   the app relies on system WebPKI validation over TLS 1.3. Operators should add pins for their gateway.
4. **The Go gateway sends no push wake-ups.** Devices register FCM or UnifiedPush endpoints; the Rust backend
   (`backend-rs/crates/push`) sends content-free wake-ups to devices without a live connection, the Go gateway does
   not, so with it delivery relies on the relay connection and the mailbox drain on reconnect.

## Security verification

| Check | How | Where it runs |
|---|---|---|
| Crypto known-answer vectors, adversarial and property-based tests | `./gradlew :core:crypto:testDebugUnitTest` | every push (`android.yml`) |
| No plaintext columns in the backend schema | `TestSchemaHasNoPlaintextMessageColumns` in `backend/internal/store/postgres/migrate_test.go` (payload columns must be `bytea`; free text only for an allow-list of non-content names) | every push (`android.yml` → Go backend tests) |
| Raw SQLCipher inspection: no plaintext in the database or WAL, no SQLite header, wrong key fails | `SqlCipherEncryptionTest` (instrumentation) | CI emulator job (`android.yml`) |
| Manifest hardening, exported components, network config, backup rules, insecure TLS/crypto/WebView patterns, committed keys or tokens, lint security issues | `scripts/security_audit.py` (0 findings in phase 189) | `security.yml` |
| Secrets in logs | `scripts/verify_no_secrets_in_logs.sh` | `security.yml` |
| Go dependency vulnerabilities | `govulncheck` | `security.yml` |
| Dependency review and Gradle dependency graph | GitHub dependency review | `security.yml` |
| Release shrinking keeps protobuf, SQLCipher, Tink, LiveKit and JNI classes | `scripts/verify_release_shrinking.py` | `release.yml` |
| Reproducible release artifacts | `scripts/verify_reproducible_build.sh` | `release.yml` |

Release signing keys are never committed: `release.yml` decodes the keystore from a repository secret into the runner's
temporary directory and removes it after signing.
