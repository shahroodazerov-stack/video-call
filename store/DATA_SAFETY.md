# Google Play Data Safety mapping

This file maps the Play Console **Data safety** form to what the code does. The machine-readable copy is
[`data_safety.json`](data_safety.json); keep the two in sync. Every row cites the code or migration it
comes from. Where the form's wording and the code disagree, the code wins and the form must change.

## Numbered rooms in 1.1.0

The launcher offers a numbered room and a separate path to the original account. The disclosures for
both paths apply to this release. Joining a room is optional. The room needs the following data.

| Data | What users and the service can see | Evidence |
|---|---|---|
| Name and user IDs | The room stores the chosen display name and member ID. Other members see the name and online status even after a member signs out. | `room/server/drizzle/0000_room.sql`, `room/server/worker/index.js` |
| Device IDs | The gateway stores a public key and hashes of the device and session tokens. Failed joins use a hashed network identifier for rate limiting. | `room/server/worker/index.js` |
| App interactions | The host sees join times, last activity and routing statistics. The service stores sender and recipient IDs, event types and times. | `room/server/drizzle/0001_laptop.sql`, `room/windows/host.go` |
| Messages and calls | Clients encrypt text and relayed media. Text stays on the gateway until removal. Normal polling cleans up old call signals and packets. WebRTC can disclose network addresses to the peer and STUN providers. The room has no identity verification feature. | `app/src/main/assets/room/room.js`, `app/src/main/assets/room/calls.js`, `room/server/worker/index.js` |

Signing out leaves the member record in place. The room service accepts an authenticated `remove` request
with device proof to erase the member, events and relay packets. This version has no in-app room deletion
control. Review the room deletion flow before submitting this release to Google Play.

## Original account

| Question | Answer | Evidence |
|---|---|---|
| Does the app collect or share user data? | **Yes**, a small set needed to run the service (below). Message, call, story, profile, backup and media **content is not collected**: it reaches the server only as client-side ciphertext it cannot decrypt. The one exception is a message that a user chooses to attach to a report about another user. | `backend/migrations/0001_core_schema.sql` header (privacy invariant); `TestSchemaHasNoPlaintextMessageColumns` in `backend/internal/store/postgres/migrate_test.go` |
| Is all data encrypted in transit? | **Yes.** TLS 1.3 minimum; cleartext traffic is disabled; system CAs only. | `app/src/main/res/xml/network_security_config.xml`; `backend/internal/server/tls.go` |
| Can users request deletion? | **Yes, in the app and on the web.** In the app: Settings › Security › Delete account (two-step confirmation; the primary device signs a single-use server challenge, plus the Two-Step Verification PIN when set). On the web: `https://<gateway>/account/delete` explains the in-app path and deletes after a one-time code to the number (accounts with a Two-Step PIN must use the app). The server deletes the `users` row (every per-user table cascades), the backup namespace and uploaded media, revokes tokens and live sessions; the app then erases its Keystore keys, database, preferences, caches and media. Users can also remove devices, username, passkeys, registration lock and push endpoint individually. | `backend/internal/auth/deletion.go`, `deletion_http.go`, `web/`; `backend/migrations/0009_account_deletion.sql`; `core/sync/.../account/AccountManager.kt` (`deleteAccount`), `LocalDataWiper.kt`; `feature/settings/.../security/DeleteAccount.kt` |
| Is data shared with third parties? | **No sharing** in Play's sense. Service providers process data on our behalf: the push transport (FCM, or the user's UnifiedPush distributor) and the SMS provider that delivers one-time codes (Twilio). | `core/sync/src/main/kotlin/com/aether/core/sync/push/`; `backend/internal/auth/phone.go` (`WebhookSender`); `backend/internal/sms/sms.go` |
| Independent security review | Not claimed. | |

Play's guidance treats data that is end-to-end encrypted so that only the sender and recipient can read it
as not collected. The declaration below relies on that rule for message, media, call, story, profile and
backup content. Review it against the policy text in force on the day you submit.

## Data types declared as collected

| Play data type | Collected | Shared | Optional | Purpose | What the server keeps | Evidence |
|---|---|---|---|---|---|---|
| Personal info → **Phone number** | Yes | No (sent to the SMS gateway as a service provider) | Yes (passkey-only accounts have none) | Account management, fraud prevention | `users.phone_hash` = HMAC-SHA256(server pepper, E.164). The plaintext number is used in memory to send the code and is not stored. `verification_sessions` keeps `code_hash` and `phone_hash` until the session expires. | `backend/migrations/0001_core_schema.sql`, `0002_auth_state.sql`; `backend/internal/auth/phone.go` (`PhoneHasher`, `WebhookSender`, 30 s per-number limit) |
| Messages → **Other in-app messages** | Yes, only in a user report | No | Yes (the user files the report and picks the messages) | Fraud prevention, security, and compliance | Reason, note, up to 5 disclosed message texts, both account ids. Deleted 90 days after the report is closed (`AETHER_MODERATION_RETENTION`); child safety reports are kept until a person deletes them. | `backend/internal/moderation/moderation.go`; `backend-rs/docs/contract/09-reports-call-links-moderation.md` |
| Personal info → **User IDs** (username) | Yes | No | Yes | App functionality (find me by username) | `usernames` row until the user deletes it | `backend/migrations/0005_usernames.sql`; `PUT`/`DELETE /v1/account/username` |
| Device or other IDs | Yes | No (push provider as service provider) | Yes (no push = polling only) | App functionality (wake-up push) | `devices.push_kind`, `devices.push_address` (FCM token or UnifiedPush URL); device `auth_key` (public key), `registration_id`, `last_seen_at`. The production gateway sends the wake-up pushes; they carry no message content. | `backend/migrations/0001_core_schema.sql`, `0004_identity_agreement_push.sql`; `PUT /v1/devices/self/push` |

The phone number, user ID and device ID are processed ephemerally where possible, are never used for advertising or analytics, and are
not sold.

## Data types declared as not collected

| Data | Why it is not collected | Evidence |
|---|---|---|
| Messages (text, voice notes, stickers, reactions, polls), photos, videos, files | End-to-end encrypted (PQXDH + Double Ratchet, Sender Keys for groups). The server stores opaque envelopes in `mailbox_queues` (deleted on acknowledgement, hard limit 30 days) and opaque media blobs (30-day retention). | `mailbox_queues.envelope`, `media_objects`; `backend/internal/relay/relay.go` (`mailboxRetention`), `backend/internal/media/tus.go` (`Retention`) |
| Calls (audio, video, screen share) | Media is SFrame-encrypted end to end; the SFU forwards frames it cannot decrypt. Call signalling metadata is not end-to-end encrypted (gap G15). | `core/webrtc/`; `ARCHITECTURE.md` §5 |
| Profile name, avatar, about | Encrypted client-side with the profile key (`users.encrypted_profile`); device names likewise (`devices.encrypted_name`). | `backend/migrations/0001_core_schema.sql` |
| Contacts | Contact discovery uses an OPRF: for each number the client sends only a public 16-bit bucket and a blinded point. Numbers and unkeyed hashes never leave the device. `discovery_entries` holds the registered user's own OPRF tag only. | `core/crypto/src/main/kotlin/com/aether/core/crypto/discovery/DiscoveryOprf.kt`; `backend/internal/directory/oprf.go`; `0006_contact_discovery.sql` |
| Precise / approximate location | Location sharing is sent as an end-to-end encrypted message; the server never sees coordinates. | Same as messages |
| Backups | Client-encrypted chunks and sealed manifests in a per-account object namespace; the server holds no key. | `backend/internal/backup/` package doc |
| Device linking / history transfer | `provisioning_envelopes` and `history_chunks` are ciphertext with short expiry (24 h for history chunks), deleted on retrieval or expiry. | `0007_device_provisioning.sql`, `0008_history_transfer.sql` |
| Crash logs, diagnostics | The crash reporter is **opt-in and local**: it stores exception class names and scrubbed stack frames in `noBackupFilesDir`. Nothing is uploaded; a report leaves the device only if the user shares it through the system share sheet. | `core/common/src/main/kotlin/com/aether/core/common/diagnostics/CrashReporter.kt`, `CrashReportStore.kt` |
| App activity, web history, search history | Not recorded. The gateway has no per-request access log; presence and typing are relayed and not stored. | `backend/internal/server/`, `backend/internal/relay/` |
| Analytics, advertising ID | No analytics or advertising SDK is linked. The only Google library with network access is `firebase-messaging` for push. | `gradle/libs.versions.toml` |
| Financial info, health, emails, calendar | Not accessed. | Manifest permissions |

## Transient processing (not stored, still worth disclosing in the privacy policy)

| Data | Where | Retention |
|---|---|---|
| IP address | Gateway, TURN (Coturn), SFU (LiveKit) see it while connected | Not logged by the gateway; TURN and SFU logs depend on deployment configuration |
| URLs for link previews | Sent to `GET /v1/preview` only if link previews are enabled | Fetched result cached in memory for 1 h (`cacheTTL`, max 4096 entries), never written to disk |
| GIF search terms | Sent to the configured GIF proxy | The proxy URL is empty by default, so the feature is off unless an operator configures one |
| Speech-to-text models | Downloaded from `alphacephei.com` when the user enables on-device transcription; audio never leaves the device | n/a |

## What the server stores (complete table list)

From `backend/migrations/0001`–`0009` and the Postgres store in `backend/internal/store/postgres/`:

| Table | Content | Plaintext personal data? | Lifetime |
|---|---|---|---|
| `users` | ULID, phone HMAC, passkey public key, encrypted profile, 32-byte registration-lock value | No | Until account deletion (`DELETE /v1/account` or the web page) |
| `devices` | Public auth key, registration id, encrypted name, last-seen time, push endpoint | Push token / URL | Until the device is removed or the account re-registers |
| `identity_keys`, `signed_prekeys`, `one_time_prekeys`, `pq_prekeys` | Public keys | No | Prekeys consumed on use; cascade with device |
| `mailbox_queues` | Opaque envelope, server timestamp, sequence | No | Deleted on ack; at most 30 days |
| `media_objects`, `media_chunks` | Opaque encrypted blobs and upload offsets | No | 30 days, or until the uploader's account is deleted |
| `verification_sessions`, `auth_challenges` | Code hash, phone HMAC, nonces | No | Minutes; deleted on use |
| `account_passkeys` | WebAuthn credential id and public key | No | Until removed |
| `usernames` | Chosen username | Username | Until removed |
| `discovery_entries` | 16-bit bucket and OPRF tag of the user's own number | No | Until the number changes |
| `provisioning_envelopes`, `history_chunks` | Ciphertext | No | Short expiry, deleted on retrieval |
| `groups`, `group_members`, `channels`, `channel_subscribers`, `stories` | Schema only; no handler writes them (group state travels inside encrypted messages) | No | n/a |
| Moderation service files (not a table) | User reports with the disclosed message texts; decisions with the moderator's name | Yes, what the reporter disclosed | 90 days after closing; child safety reports until deleted by hand. Not removed when an account is deleted, so that deleting it cannot hide abuse |
| `account_deletions` | Random account id, channel (app or web) and time of a deletion | No | Kept as the deletion audit record and so retried requests are answered correctly |
| Object store (MinIO/S3) | Encrypted backup chunks and manifests; encrypted media chunks | No | Backups until the account is deleted (the whole `backup/<account>/` namespace is erased); media 30 days or until the uploader's account is deleted |
