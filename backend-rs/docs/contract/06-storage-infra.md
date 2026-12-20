# 06 — Persistence semantics and server infrastructure

Implementation-grade contract for the Rust port of the Aether gateway: the storage layer (logical semantics, the
PostgreSQL schema and migrator, expiry/GC, the conformance suite), ULIDs, the `httpx` helpers (JSON error envelope,
base64 flavours, strict JSON decoding, `RejectDotSegments`), the `server` package (health/readiness, TLS, HTTP/3 and
`Alt-Svc`, Digital Asset Links, timeouts, process lifecycle) and `config` (every `AETHER_*` variable).

Sources (all read in full; paths relative to `/home/user/video-call/backend`):

| Area | Files |
|---|---|
| Store interfaces | `internal/store/store.go` |
| In-memory store | `internal/store/memory/memory.go`, `memory_test.go` |
| PostgreSQL store | `internal/store/postgres/{accounts,directory,keys,mailbox,media,migrate}.go`, `it_test.go`, `migrate_test.go` |
| Schema | `migrations/0001_core_schema.sql` … `0009_account_deletion.sql`, `migrations/embed.go` |
| Conformance suite | `internal/store/storetest/storetest.go` |
| ULID | `internal/ulid/ulid.go`, `ulid_test.go` |
| HTTP helpers | `internal/httpx/httpx.go`, `httpx_test.go` |
| Server infra | `internal/server/{health,tls,http3,assetlinks,timeouts}.go`, `server_test.go`, `assetlinks_test.go` |
| Config | `internal/config/config.go`, `config_test.go` |
| Wiring (context) | `cmd/gateway/main.go`, `internal/app/app.go`, `internal/app/app_test.go`, `internal/app/deletion_test.go` |
| Callers (context for TTLs) | `internal/relay/relay.go`, `internal/auth/{service,linking,history}.go`, `internal/media/tus.go` |

Library versions that determine byte-level behaviour (from `go.mod`): Go `1.26.0` (toolchain 1.26.x),
`github.com/jackc/pgx/v5 v5.13.0`, `github.com/quic-go/quic-go v0.59.1`, `github.com/redis/go-redis/v9 v9.23.0`,
`github.com/minio/minio-go/v7 v7.0.98`, `google.golang.org/protobuf v1.36.12`.

Conventions in this document:
- "PG" = the PostgreSQL implementation (`store/postgres`), the production path. "MEM" = `store/memory`.
- "Canonical" = the behaviour the Rust storage engine must implement. Unless stated otherwise canonical = PG.
- Go `nil` slice vs empty slice is not observable on the wire for store values; in Rust use `Option<Vec<u8>>` where
  the Go code distinguishes `nil` (absent) from present (see §5.3 `Register`).
- Times: PG `timestamptz` has **microsecond** precision; MEM keeps Go nanoseconds. The conformance suite truncates to
  milliseconds wherever it compares stored times for equality, so the Rust engine must keep at least ms precision
  (µs recommended, matching PG).

---

## 1. Error model

### 1.1 Store sentinel errors (verbatim, `internal/store/store.go`)

```go
var (
	ErrNotFound     = errors.New("store: not found")
	ErrConflict     = errors.New("store: conflict")
	ErrDeviceLimit  = errors.New("store: companion device limit reached")
	ErrIdentityKey  = errors.New("store: identity key mismatch")
	ErrInvalidInput = errors.New("store: invalid input")
)
```

`ErrIdentityKey` is declared but **never returned by any store method** (the auth layer has its own
`ErrIdentityMatch`). Callers test with `errors.Is`, so PG may return wrapped errors (see 1.2).

Rust: an enum `StoreError { NotFound, Conflict, DeviceLimit, IdentityKey, InvalidInput(Option<String>), Backend(..) }`.
Any error that is not one of the sentinels is an opaque backend error (callers turn it into HTTP 500 / relay
`INTERNAL`).

### 1.2 PG error mapping (`mapErr`, verbatim semantics)

| Condition | Result |
|---|---|
| `pgx.ErrNoRows` | `ErrNotFound` |
| SQLSTATE `23505` unique_violation | `ErrConflict` |
| SQLSTATE `23503` foreign_key_violation, `23514` check_violation | `errors.Join(ErrInvalidInput, err)` (is-`ErrInvalidInput`, message carries the PG error) |
| anything else | returned unchanged (opaque) |

`mapErr` is **not** applied everywhere: `Enqueue`, `Ack`, `PreKeyCounts`, `RemoveDevice`, `TouchDevice`,
`DeleteVerification`, `DeleteMedia`, `Chunks`, `MediaOwnedBy`, `ListDevices`, `ListPasskeys`, `DeleteAccount` (inner
statements) and the non-`ErrNoRows` paths of `TakeBundle` return raw driver errors. Notably an integer out of range
(SQLSTATE `22003`, or a pgx client-side encode error such as a `key_id` > 2^31−1 into an `integer` column) is an opaque
error, not `ErrInvalidInput`.

---

## 2. Constants and domain types (verbatim)

```go
// MaxDevices is the primary device plus five companions.
const MaxDevices = 6

// PrimaryDevice is the device id of the registering (primary) device.
const PrimaryDevice uint8 = 1

const (
	PushFCM         PushKind = "fcm"
	PushUnifiedPush PushKind = "unifiedpush"
)

const (
	PurposeDevice  ChallengePurpose = "device"
	PurposePasskey ChallengePurpose = "passkey"
	// PurposePasskeyAdd is a creation challenge for adding a passkey to the authenticated account (UserID).
	PurposePasskeyAdd ChallengePurpose = "passkey-add"
	// PurposeLink is a one-time device-link code minted by the primary (UserID) for one companion (Phase 164).
	PurposeLink ChallengePurpose = "link"
	// PurposeAccountDelete is a single-use challenge the primary device (UserID/DeviceID) signs to delete the account.
	PurposeAccountDelete ChallengePurpose = "account-delete"
)

const (
	// DeletedInApp: the primary device signed a fresh deletion challenge.
	DeletedInApp DeletionChannel = 1
	// DeletedOnWeb: the phone number was re-verified with a one-time code on the web deletion page.
	DeletedOnWeb DeletionChannel = 2
)
```

### 2.1 Entity fields (store layer; Go type → Rust type → PG column)

| Entity | Field | Go type | Notes / limits (PG CHECK unless noted) |
|---|---|---|---|
| `User` | `ID` | `ulid.ID` ([16]byte) | `users.id` 16 bytes |
| | `PhoneHash` | `[]byte` | nil for passkey-only accounts; 32 bytes (HMAC-SHA256 of E.164 with pepper) |
| | `PasskeyCredentialID` | `[]byte` | registration passkey credential id; UNIQUE |
| | `PasskeyPublicKey` | `[]byte` | PKIX DER |
| | `PasskeySignCount` | `uint32` | stored `bigint` |
| | `RegistrationLock` | `[]byte` | SHA-256 of client 2SV token; nil = no lock; 32 bytes |
| | `CreatedAt` | `time.Time` | PG `DEFAULT now()` |
| `AccountPasskey` | `UserID, CredentialID, PublicKey, SignCount uint32, CreatedAt, LastUsedAt *time.Time` | | credential_id 1..1023 bytes, PRIMARY KEY (globally unique) |
| `Device` | `UserID, DeviceID uint8, AuthKey []byte, RegistrationID uint32, EncryptedName []byte, CreatedAt, LastSeenAt, Push *PushEndpoint` | | device_id 1..6; auth_key 32 bytes (Ed25519); registration_id `integer` > 0 |
| `PushEndpoint` | `Kind PushKind, Address string` | | kind ∈ {`fcm`,`unifiedpush`}; address ≤ 2048 octets; both or neither |
| `VerificationSession` | `ID, PhoneHash, CodeHash, Attempts int, ExpiresAt, DiscoveryBucket int, DiscoveryTag []byte` | | phone_hash 32, code_hash 32, attempts `smallint`; tag nil when discovery disabled |
| `Challenge` | `Nonce []byte (32), Purpose, UserID ulid.ID, DeviceID uint8, ExpiresAt` | | nonce exactly 32; zero UserID ⇒ SQL NULL; DeviceID 0 ⇒ SQL NULL |
| `IdentityAgreement` | `Key []byte (32), Signature []byte (64)` | | bound by `Signature = Ed25519(identity, 0x05 || Key)` (verified by auth, not store) |
| `Registration` | `User, IdentityKey []byte (32), IdentityAgreement *IdentityAgreement, Primary Device` | | |
| `AccountDeletion` | `UserID, Channel DeletionChannel (1|2), DeletedAt` | | |
| `SignedPreKey` | `KeyID uint32, PublicKey (32), Signature (64)` | | key_id `integer` |
| `OneTimePreKey` | `KeyID uint32, PublicKey (32)` | | |
| `PQPreKey` | `KeyID uint32, PublicKey (1184), Signature (64), LastResort bool` | | ML-KEM-768 |
| `PreKeyUpload` | `SignedPreKey *SignedPreKey, OneTimePreKey []OneTimePreKey, PQPreKeys []PQPreKey, LastResortPQ *PQPreKey` | | |
| `Bundle` | `UserID, DeviceID, RegistrationID, IdentityKey, IdentityAgreement *, SignedPreKey, OneTimePreKey *, PQPreKey *` | | OTK nil when exhausted; PQ = one-time else last-resort |
| `PreKeyCounts` | `OneTime int, PQ int` | | PQ excludes the last-resort key |
| `Envelope` | `UserID, DeviceID, MessageID ulid.ID, Seq int64, Payload []byte, ServerTS, DeliverAt, ExpiresAt` | | zero DeliverAt = immediately; zero ExpiresAt = 30-day default |
| `MediaObject` | `ID, OwnerID, TotalSize int64, ChunkSize int, ChunkCount int, Received int64, CompletedAt, CreatedAt, ExpiresAt` | | total_size > 0; chunk_size = 65536; chunk_count > 0 |
| `MediaChunk` | `MediaID, Index int, Size int, SHA256 []byte (32), ObjectKey string` | | chunk_index ≥ 0; size 1..65536 |
| `DiscoveryEntry` | `UserID, Bucket int, Tag []byte (32)` | | bucket 0..65535; tag UNIQUE |

Interfaces: `AccountStore`, `KeyStore`, `MailboxStore`, `MediaStore`, `DirectoryStore`. Both implementations implement
all five on one object; the suite's `storetest.Full` is the union. The gateway passes the same object for every role
(`app.OpenStores`), and cross-interface consistency (e.g. `RemoveDevice` dropping keys and mailbox, `DeleteAccount`
dropping everything) relies on that.

---

## 3. Data model and PostgreSQL schema

### 3.1 Final schema after migrations 0001–0009 (consolidated)

Every identifier column is raw `bytea` (16-byte ULID binary), never text. Columns marked *(unused)* exist in the
schema but are never read or written by Go code. "Mig" = migration that introduced the column/constraint.

**users**

| Column | Type | Null | Default | Constraint | Mig |
|---|---|---|---|---|---|
| id | bytea | PK | | `CHECK (octet_length(id) = 16)` | 0001 |
| phone_hash | bytea | yes | | `UNIQUE`, `CHECK (phone_hash IS NULL OR octet_length(phone_hash) = 32)` | 0001 |
| passkey_credential_id | bytea | yes | | `UNIQUE` | 0001 |
| passkey_public_key | bytea | yes | | | 0001 |
| passkey_sign_count | bigint | no | 0 | | 0001 |
| encrypted_profile | bytea | yes | | *(unused)* | 0001 |
| created_at | timestamptz | no | now() | | 0001 |
| registration_lock | bytea | yes | | `CHECK (registration_lock IS NULL OR octet_length(registration_lock) = 32)` | 0004 |
| (table) | | | | `CHECK (phone_hash IS NOT NULL OR passkey_credential_id IS NOT NULL)` | 0001 |

**devices** — PK `(user_id, device_id)`; `user_id REFERENCES users (id) ON DELETE CASCADE`

| Column | Type | Null | Default | Constraint | Mig |
|---|---|---|---|---|---|
| user_id | bytea | no | | FK users cascade | 0001 |
| device_id | smallint | no | | `CHECK (device_id BETWEEN 1 AND 6)` | 0001 |
| auth_key | bytea | no | | `CHECK (octet_length(auth_key) = 32)` | 0001 |
| registration_id | integer | no | | `CHECK (registration_id > 0)` | 0001 |
| encrypted_name | bytea | yes | | | 0001 |
| created_at | timestamptz | no | now() | | 0001 |
| last_seen_at | timestamptz | no | now() | | 0001 |
| push_kind | text | yes | | `CHECK (push_kind IS NULL OR push_kind IN ('fcm', 'unifiedpush'))` | 0004 |
| push_address | text | yes | | `CHECK (push_address IS NULL OR octet_length(push_address) <= 2048)` | 0004 |
| (table) | | | | `devices_push_pair CHECK ((push_kind IS NULL) = (push_address IS NULL))` | 0004 |

**identity_keys** — PK `user_id REFERENCES users (id) ON DELETE CASCADE`

| Column | Type | Null | Default | Constraint | Mig |
|---|---|---|---|---|---|
| public_key | bytea | no | | `CHECK (octet_length(public_key) = 32)` | 0001 |
| updated_at | timestamptz | no | now() | set to `now()` on every upsert/agreement change | 0001 |
| agreement_key | bytea | yes | | `CHECK (agreement_key IS NULL OR octet_length(agreement_key) = 32)` | 0004 |
| agreement_signature | bytea | yes | | `CHECK (agreement_signature IS NULL OR octet_length(agreement_signature) = 64)` | 0004 |
| (table) | | | | `identity_keys_agreement_pair CHECK ((agreement_key IS NULL) = (agreement_signature IS NULL))` | 0004 |

**signed_prekeys** — PK `(user_id, device_id, key_id)`; `FOREIGN KEY (user_id, device_id) REFERENCES devices ON DELETE CASCADE`;
columns `key_id integer`, `public_key bytea CHECK octet_length = 32`, `signature bytea CHECK octet_length = 64`,
`created_at timestamptz NOT NULL DEFAULT now()`. Index `signed_prekeys_latest ON (user_id, device_id, created_at DESC)`.

**one_time_prekeys** — PK `(user_id, device_id, key_id)`; FK devices cascade; `key_id integer`,
`public_key bytea CHECK octet_length = 32`.

**pq_prekeys** — PK `(user_id, device_id, key_id)`; FK devices cascade; `key_id integer`,
`public_key bytea CHECK (octet_length(public_key) = 1184)`, `signature bytea CHECK = 64`,
`last_resort boolean NOT NULL DEFAULT false`, `created_at timestamptz NOT NULL DEFAULT now()`.
Unique partial index `pq_prekeys_one_last_resort ON pq_prekeys (user_id, device_id) WHERE last_resort` (≤ 1 last-resort key per device).

**mailbox_queues** — PK `(user_id, device_id, message_id)`; FK devices cascade

| Column | Type | Null | Default | Constraint | Mig |
|---|---|---|---|---|---|
| message_id | bytea | no | | `CHECK (octet_length(message_id) = 16)` | 0001 |
| envelope | bytea | no | | serialized `ServerFrame` (opaque) | 0001 |
| server_ts | timestamptz | no | now() | | 0001 |
| deliver_at | timestamptz | yes | | NULL = immediately | 0001 |
| expires_at | timestamptz | no | `now() + interval '30 days'` | | 0001 |
| seq | bigint | no | `GENERATED ALWAYS AS IDENTITY` | | 0003 |

Indexes: `mailbox_queues_expiry ON (expires_at)` (0001), `UNIQUE mailbox_queues_device_seq ON (user_id, device_id, seq)` (0003).

**media_objects** — `id bytea PK CHECK = 16`, `owner_id bytea NOT NULL REFERENCES users (id) ON DELETE CASCADE`,
`total_size bigint NOT NULL CHECK (total_size > 0)`, `chunk_size integer NOT NULL DEFAULT 65536 CHECK (chunk_size = 65536)`,
`chunk_count integer NOT NULL CHECK (chunk_count > 0)`, `received bigint NOT NULL DEFAULT 0`, `completed_at timestamptz` (NULL = incomplete),
`created_at timestamptz NOT NULL DEFAULT now()`, `expires_at timestamptz NOT NULL DEFAULT now() + interval '30 days'`.

**media_chunks** — PK `(media_id, chunk_index)`; `media_id REFERENCES media_objects (id) ON DELETE CASCADE`;
`chunk_index integer CHECK (chunk_index >= 0)`, `size integer CHECK (size BETWEEN 1 AND 65536)`,
`sha256 bytea CHECK (octet_length(sha256) = 32)`, `object_key text NOT NULL`, `created_at timestamptz NOT NULL DEFAULT now()`.

**verification_sessions** (0002, 0006) — `id bytea PK CHECK = 16`, `phone_hash bytea NOT NULL CHECK = 32`,
`code_hash bytea NOT NULL CHECK = 32`, `attempts smallint NOT NULL DEFAULT 0`, `verified boolean NOT NULL DEFAULT false` *(unused)*,
`created_at timestamptz NOT NULL DEFAULT now()` *(never read)*, `expires_at timestamptz NOT NULL`,
`discovery_bucket integer NOT NULL DEFAULT 0` (0006), `discovery_tag bytea` (0006, nullable, no length check).
Index `verification_sessions_expiry ON (expires_at)`. No foreign keys (not removed by account deletion).

**auth_challenges** (0002, 0007, 0009) — `nonce bytea PK CHECK (octet_length(nonce) = 32)`, `purpose text NOT NULL`,
`user_id bytea` (nullable, **no FK**), `device_id smallint` (nullable), `expires_at timestamptz NOT NULL`.
Constraint `auth_challenges_purpose_check CHECK (purpose IN ('device', 'passkey', 'passkey-add', 'link', 'account-delete'))`
(0009 final form; 0002 allowed `('device','passkey')`, 0007 added `'passkey-add','link'`). Index `auth_challenges_expiry ON (expires_at)`.

**account_passkeys** (0004) — `credential_id bytea PK CHECK (octet_length(credential_id) BETWEEN 1 AND 1023)`,
`user_id bytea NOT NULL REFERENCES users (id) ON DELETE CASCADE`, `public_key bytea NOT NULL`,
`sign_count bigint NOT NULL DEFAULT 0`, `created_at timestamptz NOT NULL DEFAULT now()`, `last_used_at timestamptz`.
Index `account_passkeys_user ON (user_id, created_at)`.

**usernames** (0005) — `user_id bytea PK REFERENCES users (id) ON DELETE CASCADE`,
`username text NOT NULL UNIQUE CHECK (username ~ '^[a-z][a-z0-9_]{2,31}$')`, `claimed_at timestamptz NOT NULL DEFAULT now()`.

**discovery_entries** (0006) — `user_id bytea PK REFERENCES users (id) ON DELETE CASCADE`,
`bucket integer NOT NULL CHECK (bucket BETWEEN 0 AND 65535)`, `tag bytea NOT NULL UNIQUE CHECK (length(tag) = 32)`.
Index `discovery_entries_bucket ON (bucket)`.

**provisioning_envelopes** (0007) — `id bytea PK CHECK (length(id) = 16)`, `envelope bytea NOT NULL CHECK (length(envelope) <= 16384)`,
`expires_at timestamptz NOT NULL`. Index `provisioning_envelopes_expiry ON (expires_at)`. No user reference.

**history_chunks** (0008) — PK `(user_id, transfer_id, idx)`; `user_id bytea NOT NULL REFERENCES users (id) ON DELETE CASCADE`,
`transfer_id bytea NOT NULL CHECK (length(transfer_id) = 16)`, `idx integer NOT NULL CHECK (idx BETWEEN -1 AND 4095)`,
`data bytea NOT NULL CHECK (length(data) <= 1048576)`, `expires_at timestamptz NOT NULL`. Index `history_chunks_expiry ON (expires_at)`.

**account_deletions** (0009) — `user_id bytea PK CHECK (octet_length(user_id) = 16)` (no FK: survives the user),
`channel smallint NOT NULL CHECK (channel IN (1, 2))`, `deleted_at timestamptz NOT NULL`.

**Schema-only tables (no Go code reads/writes them)** — required to exist by `TestEmbeddedMigrationsLoadInOrder` and
`TestIntegrationMigrationsApplyOnceAndCreateSchema`:
- `groups (id bytea PK CHECK=16, created_by bytea NULL REFERENCES users(id) ON DELETE SET NULL [0009; was NOT NULL no-cascade in 0001], epoch integer NOT NULL DEFAULT 0, encrypted_metadata bytea, max_members integer NOT NULL DEFAULT 1024 CHECK (max_members BETWEEN 2 AND 1024), created_at timestamptz NOT NULL DEFAULT now())`
- `group_members (group_id → groups ON DELETE CASCADE, user_id → users ON DELETE CASCADE, role smallint NOT NULL DEFAULT 1 CHECK (role BETWEEN 1 AND 3), joined_at, PK (group_id, user_id))`, index `group_members_by_user (user_id)`
- `channels (id PK CHECK=16, owner_id → users ON DELETE CASCADE, encrypted_metadata, created_at)`
- `channel_subscribers (channel_id → channels CASCADE, user_id → users CASCADE, subscribed_at, PK (channel_id, user_id))`
- `stories (id PK CHECK=16, author_id → users CASCADE, audience smallint NOT NULL, frame bytea NOT NULL, created_at, expires_at NOT NULL)`, indexes `stories_by_author (author_id, created_at DESC)`, `stories_expiry (expires_at)`

### 3.2 Indexes and the query patterns they imply

| Index | Used by | Query |
|---|---|---|
| `users_phone_hash_key` (UNIQUE) | `UserByPhoneHash`, `Register` | equality lookup |
| `users_passkey_credential_id_key` (UNIQUE) | `UserByPasskey`, `Register`, `AddPasskey` | equality lookup |
| PK `devices (user_id, device_id)` | `ListDevices` (`ORDER BY device_id`), `AddDevice` gap search | prefix scan |
| `signed_prekeys_latest (user_id, device_id, created_at DESC)` | `TakeBundle`, signed-key retention | newest-first |
| PK `one_time_prekeys` / `pq_prekeys` | `TakeBundle` | lowest `key_id` first per device |
| `pq_prekeys_one_last_resort` | invariant | ≤ 1 last-resort per device |
| `mailbox_queues_device_seq (user_id, device_id, seq)` | `Pending` | `seq > $after ORDER BY seq LIMIT n` |
| `mailbox_queues_expiry (expires_at)` | **nothing** (intended sweeper never written) | — |
| `account_passkeys_user (user_id, created_at)` | `ListPasskeys` | `ORDER BY created_at, credential_id` |
| `discovery_entries_bucket (bucket)` | `DiscoveryEntries` | `bucket = ANY($1) ORDER BY user_id` |
| `usernames_username_key` (UNIQUE) | `UserByUsername`, claim conflicts | equality |
| `discovery_entries_tag_key` (UNIQUE) | `SetDiscovery` "number moved" delete | equality |
| `provisioning_envelopes_expiry`, `history_chunks_expiry` | opportunistic purge on put | `expires_at <= now()` |
| `verification_sessions_expiry`, `auth_challenges_expiry`, `stories_expiry` | **nothing** | — |

### 3.3 Privacy invariant on the schema (pinned by `TestSchemaHasNoPlaintextMessageColumns`)

Applied to the concatenated migration SQL (only lines indented with exactly-4-leading-whitespace column definitions are
inspected): regex `` (?m)^\s{4}([a-z_]+)\s+(text|varchar|character varying|bytea|jsonb|json)\b ``.
- Column names matching `^(body|plaintext|content|message|message_text|caption|phone|phone_number|title|description|text)$` are forbidden.
- Any matched column whose type is not `bytea` must be in the allowlist `{"object_key", "purpose", "name", "username"}`.
- No migration may contain a line matching `` (?m)^\s{4}name\s `` (`name` is reserved for `schema_migrations`, created by the migrator).
- Note: `ALTER TABLE ... ADD COLUMN push_kind text` lines start with `ADD` (upper case) and so are not matched; a Rust
  port reusing these SQL files unchanged stays compliant.

---

## 4. Migration runner (`store/postgres/migrate.go`)

Required if the Rust server is to be a drop-in against an existing Aether database (it must recognise
`schema_migrations` at version 9 and apply nothing).

| Item | Value (verbatim) |
|---|---|
| File name regex | `` ^(\d{4})_([a-z0-9_]+)\.sql$ `` |
| Non-matching `*.sql` file | error `migration %q does not match NNNN_name.sql` (non-`.sql` files are ignored; directories ignored) |
| Ordering | sort by numeric version |
| Contiguity | versions must be exactly 1..N: else `migration versions must be contiguous from 1: found %04d at position %d` |
| Empty set | `no migrations found` |
| Lock | session advisory lock `SELECT pg_advisory_lock($1)` with `migrationLockKey = 0x4165746865720008 // "Aether" + phase 8` = **4712300576840482824** (int64); released with `pg_advisory_unlock` (using a non-cancelled context) |
| Bookkeeping DDL | `CREATE TABLE IF NOT EXISTS schema_migrations (version integer PRIMARY KEY, name text NOT NULL, applied_at timestamptz NOT NULL DEFAULT now())` |
| Current version | `SELECT COALESCE(max(version), 0) FROM schema_migrations` |
| Newer DB | if current > len(migrations): error `database schema version %d is newer than this binary (%d)` |
| Apply | for each migration after `current` (slice `migrations[current:]`, i.e. assumes versions 1..current are applied): one transaction per file: execute the whole file with **no parameters** (simple query protocol ⇒ multiple statements per file allowed), then `INSERT INTO schema_migrations (version, name) VALUES ($1, $2)`; on error: `migration %04d_%s: %w`, earlier migrations stay applied |
| Return | list of versions applied by this call (empty on re-run) |
| Startup | `app.OpenStores` runs `Open` (pgxpool `ParseConfig` + `NewWithConfig` + `Ping`), then `LoadMigrations(migrations.FS)` and `Migrate` on every start, before serving. `gateway migrate` does the same and exits 0 |

Embedded names (the `name` column values): `core_schema`, `auth_state`, `mailbox_sequence`,
`identity_agreement_push`, `usernames`, `contact_discovery`, `device_provisioning`, `history_transfer`,
`account_deletion`.

Connection string: anything `pgxpool.ParseConfig` accepts — `postgres://` / `postgresql://` URLs or libpq
`key=value` DSNs; libpq environment variables (`PGHOST`, `PGPORT`, `PGUSER`, `PGPASSWORD`, `PGDATABASE`, `PGSSLMODE`, …)
fill unspecified fields; pgx-specific URL parameters `pool_max_conns`, `pool_min_conns`, `pool_max_conn_lifetime`,
`pool_max_conn_idle_time`, `pool_health_check_period` are honoured (default max conns = max(4, NumCPU)). Compose uses
`postgres://aether:aether-dev@postgres:5432/aether?sslmode=disable`.

---

## 5. Store method contracts

For every method: preconditions, effects, atomicity, errors. "Canonical" notes resolve MEM/PG divergences (full list in §8).
`now` parameters come from the Go caller's clock (`cfg.Now()`); PG `now()` is the **database** clock at transaction
start — the two are mixed in a few places (called out).

### 5.1 Verification sessions

| Method | Contract |
|---|---|
| `CreateVerification(v)` | Insert. Duplicate `ID` → `ErrConflict`. PG: lengths (phone_hash 32, code_hash 32) enforced → `ErrInvalidInput`. Stores `Attempts` as given (callers pass 0), `DiscoveryBucket` (0 when unused), `DiscoveryTag` (nil allowed). |
| `GetVerification(id)` | Returns the row **even if expired** (expiry is checked by the caller: expired iff `!now.Before(ExpiresAt)`). Missing → `ErrNotFound`. |
| `BumpVerificationAttempts(id)` | Atomically `attempts = attempts + 1` and return the new value (PG `UPDATE … RETURNING attempts`). Missing → `ErrNotFound`. First call on a fresh session returns 1. |
| `DeleteVerification(id)` | Delete; **never** errors for a missing row (idempotent). |

Caller context (`auth/service.go`): `otpTTL = 10 * time.Minute`, `otpMaxAttempts = 5` — the 6th attempt deletes the
session and fails; a successful check deletes it (single use). No sweeper deletes abandoned sessions (§6).

### 5.2 Challenges (single-use nonces)

| Method | Contract |
|---|---|
| `PutChallenge(c)` | Insert keyed by `Nonce`. Duplicate → `ErrConflict`. PG: nonce must be 32 bytes, purpose must be one of the five values → else `ErrInvalidInput`. Zero `UserID` stored as NULL, `DeviceID == 0` stored as NULL. |
| `TakeChallenge(nonce, now)` | **Atomically remove** the row and return it (PG `DELETE FROM auth_challenges WHERE nonce = $1 RETURNING purpose, user_id, device_id, expires_at`). Missing → `ErrNotFound`. If `!now.Before(ExpiresAt)` (i.e. `now >= ExpiresAt`) the row is **still consumed** and `ErrNotFound` is returned. Returned `Nonce` = the argument; NULL user → zero `ulid.ID`; NULL device → 0. The store does **not** check `Purpose` — callers must. |

Concurrent `TakeChallenge` of the same nonce: exactly one caller gets the challenge (the delete is the linearisation
point). Caller TTLs: `challengeTTL = 2 * time.Minute` (device auth, passkey, passkey-add, account-delete),
`linkTTL = 10 * time.Minute` (link codes).

### 5.3 Users and registration

**`Register(r Registration) (User, error)`** — one transaction (PG `pgx.BeginFunc`):

1. If `r.User.PhoneHash == nil && r.User.PasskeyCredentialID == nil` → `ErrInvalidInput` (checked before any I/O; `nil`
   test, not length — in Rust use `Option`).
2. Find an existing user, locking it:
   ```sql
   SELECT id, phone_hash, passkey_credential_id, passkey_public_key, passkey_sign_count, registration_lock, created_at FROM users
   WHERE ($1::bytea IS NOT NULL AND phone_hash = $1) OR ($2::bytea IS NOT NULL AND passkey_credential_id = $2)
   FOR UPDATE
   ```
3. `u := r.User; u.RegistrationLock = nil` (the caller cannot set a lock through `Register`).
4. **Existing user found** (re-registration):
   - keep `u.ID = existing.ID`, `u.CreatedAt = existing.CreatedAt`, `u.RegistrationLock = existing.RegistrationLock`;
   - if `u.PhoneHash == nil` → keep `existing.PhoneHash`;
   - if `u.PasskeyCredentialID == nil` → keep existing `(PasskeyCredentialID, PasskeyPublicKey, PasskeySignCount)`;
     otherwise the input triple (incl. its sign count) replaces it;
   - `DELETE FROM devices WHERE user_id = $1` (cascades to all prekeys and mailbox rows of every device; push endpoints
     live on the device rows and disappear too);
   - `UPDATE users SET phone_hash, passkey_credential_id, passkey_public_key, passkey_sign_count WHERE id` (lock column untouched);
   - NOT touched: `account_passkeys`, `usernames`, `discovery_entries`, `history_chunks`, `media_objects`, `encrypted_profile`,
     `auth_challenges`, `account_deletions`.
5. **No existing user**: `INSERT INTO users (id, phone_hash, passkey_credential_id, passkey_public_key, passkey_sign_count) … RETURNING created_at`.
   A taken `id` (or a concurrent insert of the same phone) → unique violation → `ErrConflict`.
6. Identity upsert (both paths):
   ```sql
   INSERT INTO identity_keys (user_id, public_key, agreement_key, agreement_signature) VALUES ($1, $2, $3, $4)
   ON CONFLICT (user_id) DO UPDATE SET public_key = EXCLUDED.public_key, agreement_key = EXCLUDED.agreement_key,
   agreement_signature = EXCLUDED.agreement_signature, updated_at = now()
   ```
   ⇒ re-registration **replaces** the identity key and **replaces or clears** the agreement key (NULL when
   `r.IdentityAgreement == nil`).
7. Insert the primary: `INSERT INTO devices (user_id, device_id, auth_key, registration_id, encrypted_name) VALUES ($1, 1, …)`
   (`DeviceID` in `r.Primary` is ignored; always 1). `created_at`/`last_seen_at` = DB `now()`.
8. Return `u` (ID = existing id on re-registration; `RegistrationLock` = preserved lock; `CreatedAt` = DB value).

Edge: phone matches user A while passkey credential matches user B → PG picks an arbitrary row, the `UPDATE` hits the
other row's unique value → `ErrConflict`, whole transaction rolled back (canonical). MEM silently merges (divergence).

| Other user methods | Contract |
|---|---|
| `UserByPhoneHash(h)` | exact match on `phone_hash`; `nil` → `ErrNotFound`; returns `RegistrationLock`. |
| `UserByPasskey(cred)` | exact match on `users.passkey_credential_id` only (NOT `account_passkeys`). |
| `UpdatePasskeySignCount(id, n)` | `UPDATE users SET passkey_sign_count`; 0 rows → `ErrNotFound`. |
| `GetUser(id)` | `ErrNotFound` when absent. |
| `SetRegistrationLock(id, h)` | set (32 bytes, PG CHECK) or clear with `nil`; 0 rows → `ErrNotFound`. |

### 5.4 Account passkeys

| Method | Contract |
|---|---|
| `AddPasskey(p)` | Order: (1) `len(CredentialID)==0 \|\| len(PublicKey)==0` → `ErrInvalidInput`; (2) transaction, lock user row (`SELECT EXISTS (SELECT 1 FROM users WHERE id = $1 FOR UPDATE)`), absent → `ErrNotFound`; (3) credential equal to **any** user's registration passkey (`users.passkey_credential_id`) → `ErrConflict`; (4) insert; credential already in `account_passkeys` (any user) → unique violation → `ErrConflict`. Zero `CreatedAt` → **app clock** `time.Now()`. PG: credential 1..1023 bytes. `SignCount` stored, `LastUsedAt` NULL. |
| `ListPasskeys(user)` | Account's added passkeys ordered **`created_at ASC, credential_id ASC`** (bytewise). Unknown user → empty, no error. Does not include the registration passkey on `users`. |
| `PasskeyByCredential(cred)` | lookup in `account_passkeys` only; `ErrNotFound`. |
| `TouchPasskey(user, cred, n, at)` | `UPDATE … SET sign_count = n, last_used_at = at WHERE user_id = user AND credential_id = cred`; no row (incl. a credential of another account) → `ErrNotFound`. |
| `RemovePasskey(user, cred)` | delete where both match; else `ErrNotFound`. |

Not enforced by the store: `Register` with a `PasskeyCredentialID` that already exists in `account_passkeys` succeeds
(the uniqueness is only checked in the `AddPasskey` direction).

### 5.5 Identity keys

| Method | Contract |
|---|---|
| `IdentityKey(user)` | the 32-byte Ed25519 identity; `ErrNotFound` when no identity row. |
| `SetIdentityAgreement(user, a)` | `UPDATE identity_keys SET agreement_key, agreement_signature, updated_at = now()`; no identity row → `ErrNotFound`. Overwrites unconditionally. |

### 5.6 Devices and push endpoints

| Method | Contract |
|---|---|
| `GetDevice(user, dev)` | `ErrNotFound`. Returns `Push` only when both `push_kind` and `push_address` are non-NULL. |
| `ListDevices(user)` | ordered by `device_id` ascending; unknown user → empty, no error. |
| `AddDevice(d)` | Transaction: lock the user row (`SELECT 1 FROM users WHERE id = $1 FOR UPDATE`; absent → `ErrNotFound`); pick the **lowest free id in 2..6** (`SELECT min(g)::smallint FROM generate_series(2, $2::int) g WHERE NOT EXISTS (SELECT 1 FROM devices WHERE user_id = $1 AND device_id = g)` with `$2 = MaxDevices`); none free → `ErrDeviceLimit`; insert and return the full stored row (DB timestamps). Input `d.DeviceID` is ignored. Id 1 is never assigned even if the primary row is missing. Must be race-free: 8 concurrent calls on a fresh account ⇒ exactly 5 succeed (ids 2..6) and 3 get `ErrDeviceLimit`. |
| `RemoveDevice(user, dev)` | delete (any id, including 1); 0 rows → `ErrNotFound`. Cascades: signed/one-time/PQ prekeys and **all mailbox rows** of that device. A later `AddDevice` that reuses the id starts with an empty mailbox and no keys. |
| `TouchDevice(user, dev, at)` | `last_seen_at = at`; `ErrNotFound`. |
| `SetPushEndpoint(user, dev, e)` | set `(push_kind, push_address)` or clear both with `nil`; `ErrNotFound`. PG: kind ∈ {fcm, unifiedpush}, address ≤ 2048 octets → else `ErrInvalidInput`. |

### 5.7 Provisioning envelopes (device linking, Phase 164)

| Method | Contract |
|---|---|
| `PutProvisioning(id, envelope, expiresAt)` | PG: **first** `DELETE FROM provisioning_envelopes WHERE expires_at <= now()` (global purge, DB clock, separate statement, not in a transaction with the insert), **then** `INSERT`. An id still present → `ErrConflict`. Because of the purge, re-putting an id whose previous envelope has expired succeeds (canonical; MEM returns `ErrConflict` here). PG: id 16 bytes, envelope ≤ 16384 bytes → `ErrInvalidInput`. |
| `TakeProvisioning(id, now)` | atomic `DELETE … RETURNING envelope, expires_at`; missing → `ErrNotFound`; expired (`now >= expires_at`) → row consumed, `ErrNotFound`. Single use. |

Caller: `provisioningIDBytes = 16`, `maxEnvelopeBytes = 16 * 1024`, envelope must be non-empty, TTL `linkTTL = 10 * time.Minute`.
Not tied to a user (no FK) ⇒ untouched by account deletion.

### 5.8 History-transfer chunks (Phase 165)

| Method | Contract |
|---|---|
| `PutHistoryChunk(user, transfer, index, data, expiresAt)` | PG: first `DELETE FROM history_chunks WHERE expires_at <= now()` (global purge, DB clock, separate statement); then upsert `ON CONFLICT (user_id, transfer_id, idx) DO UPDATE SET data = EXCLUDED.data, expires_at = EXCLUDED.expires_at` (re-put replaces data **and** extends expiry). PG: user must exist (FK → `ErrInvalidInput`), transfer 16 bytes, idx −1..4095, data ≤ 1048576 bytes. Index −1 is the transfer manifest. |
| `GetHistoryChunk(user, transfer, index, now)` | returns data iff present and `expires_at > now`; else `ErrNotFound`. Not consumed by reading. |
| `DeleteHistory(user, transfer)` | delete every chunk of the transfer; no error when none. |

Caller: `historyTTL = 24 * time.Hour`, `historyIDBytes = 16`, `maxHistoryChunk = 1 << 20`, `maxHistoryChunks = 4096`.

### 5.9 Account deletion (G18)

**`DeleteAccount(d AccountDeletion)`** — one transaction:
```sql
DELETE FROM users WHERE id = $1                 -- 0 rows ⇒ ErrNotFound (nothing else happens, no audit row)
DELETE FROM auth_challenges WHERE user_id = $1  -- challenges have no FK
INSERT INTO account_deletions (user_id, channel, deleted_at) VALUES ($1, $2, $3) ON CONFLICT (user_id) DO NOTHING
```
Removed by cascade from `users`: devices (→ signed/one-time/PQ prekeys, mailbox rows, push endpoints), identity_keys,
account_passkeys, usernames, discovery_entries, history_chunks, media_objects (→ media_chunks), group_members,
channels (→ channel_subscribers), channel_subscribers, stories. `groups.created_by` → NULL (group survives).
NOT removed: verification_sessions (keyed by phone hash), provisioning_envelopes, mailbox rows **sent by** the user
to others (rows are keyed by recipient), media/backup **blobs** in object storage (the auth deletion flow runs the
`AccountPurger`s — media `PurgeAccount` and backup `PurgeAccount` — before calling the store).

Every challenge with that `user_id` is deleted regardless of purpose (including a passkey-registration challenge
whose `UserID` is the pre-allocated id).

**`AccountDeletion(user)`** → `{UserID, Channel, DeletedAt}` or `ErrNotFound` when never deleted. A second
`DeleteAccount` for the same id returns `ErrNotFound` (the users row is gone) and leaves the first audit entry intact.
Re-registering the deleted phone creates a **new** account (new id); the audit row is not consulted by `Register`.

### 5.10 KeyStore

**`PutPreKeys(user, dev, up)`** — one transaction:
1. Lock the device row (`SELECT 1 FROM devices WHERE user_id = $1 AND device_id = $2 FOR UPDATE`); absent → `ErrNotFound`.
2. If `up.SignedPreKey != nil`: upsert by `(user, dev, key_id)` setting `public_key`, `signature`, `created_at = now()`;
   then retain only the newest two:
   ```sql
   DELETE FROM signed_prekeys WHERE user_id = $1 AND device_id = $2 AND key_id NOT IN (
     SELECT key_id FROM signed_prekeys WHERE user_id = $1 AND device_id = $2 ORDER BY created_at DESC, key_id DESC LIMIT 2)
   ```
   ("Keep the current key plus one predecessor for in-flight PQXDH initiations.")
3. Batch (same transaction, in this order): each one-time key → `INSERT … ON CONFLICT (user_id, device_id, key_id) DO UPDATE SET public_key`;
   each PQ key → upsert with `last_resort = false`; if `LastResortPQ != nil` → `DELETE … WHERE last_resort` then upsert
   with `last_resort = true`.
4. Empty upload (nothing set) → no-op success (after the device check).

Key-id semantics: per device and per table, `key_id` is the identity; re-uploading an id replaces the key. PG columns
are `integer`, so ids > 2147483647 fail with an opaque error (the auth layer does not bound key ids; MEM accepts the
full `uint32`). PQ one-time keys and the last-resort key share one table/PK: uploading a one-time PQ key whose id
equals the current last-resort id turns that row into a one-time key (the device then has no last-resort key), and
uploading a last-resort key whose id equals a pending one-time PQ key converts that key. MEM keeps them in separate
slots. Canonical: avoid relying on either; the Android client uses disjoint id ranges (suite uses 500..502 vs 1000).

**`TakeBundle(user, dev)`** — one transaction:
1. `SELECT d.registration_id, i.public_key, i.agreement_key, i.agreement_signature FROM devices d JOIN identity_keys i ON i.user_id = d.user_id WHERE d.user_id = $1 AND d.device_id = $2`
   → no row → `ErrNotFound`. `IdentityAgreement` set iff `agreement_key` non-empty.
2. Current signed prekey: `ORDER BY created_at DESC, key_id DESC LIMIT 1` → none → `ErrNotFound`.
3. Consume the lowest-id one-time prekey:
   ```sql
   DELETE FROM one_time_prekeys WHERE (user_id, device_id, key_id) = (
     SELECT user_id, device_id, key_id FROM one_time_prekeys WHERE user_id = $1 AND device_id = $2
     ORDER BY key_id LIMIT 1 FOR UPDATE SKIP LOCKED)
   RETURNING key_id, public_key
   ```
   none → `OneTimePreKey = nil` (not an error).
4. Consume the lowest-id one-time PQ key the same way (`AND NOT last_resort`); none → read (not consume) the
   last-resort key with `LastResort = true`; none at all → `PQPreKey = nil`.
5. Return the bundle. Guarantee pinned by the suite: under 20 concurrent fetches every one-time key (classical and
   PQ) is handed out **at most once**; the last-resort key may be handed out any number of times.

**`PreKeyCounts(user, dev)`** → `{OneTime: count(one_time_prekeys), PQ: count(pq_prekeys WHERE NOT last_resort)}`;
unknown device → `{0, 0}` and **no error**.

### 5.11 MailboxStore (offline queue)

**`Enqueue(envs)`**
- Per envelope: if the target device `(UserID, DeviceID)` does not exist → **silently skipped**; if a row with the
  same `(UserID, DeviceID, MessageID)` exists → **silently ignored** (the original row, payload and seq are kept).
- `ServerTS` zero → app clock `time.Now()`; `DeliverAt` zero → NULL; `ExpiresAt` zero → `now() + interval '30 days'`
  (DB clock) — "A NULL expiry keeps the column default (30 days); stories pass their own 24-hour deadline."
- PG statement (one per envelope, all in one pgx batch ⇒ **one implicit transaction**: either all rows of the call are
  inserted or none on error):
  ```sql
  INSERT INTO mailbox_queues (user_id, device_id, message_id, envelope, server_ts, deliver_at, expires_at)
  SELECT $1, $2, $3, $4, $5, $6, COALESCE($7, now() + interval '30 days')
  WHERE EXISTS (SELECT 1 FROM devices WHERE user_id = $1 AND device_id = $2)
  ON CONFLICT (user_id, device_id, message_id) DO NOTHING
  ```
- Empty slice → no-op. Errors are returned raw (not `mapErr`ed).

**Seq semantics**
- `seq` is server-assigned at insert, `bigint`, **one global counter for the whole mailbox** (not per device), strictly
  increasing in insertion order; within one `Enqueue` call envelopes get increasing seqs in slice order (the suite
  relies on this: a scheduled envelope enqueued after five immediate ones sorts after them).
- Gaps are allowed (PG identity values consumed by conflicting/rolled-back inserts; MEM has no gaps). Seq values are
  never reused and survive across restarts (PG). Clients see seq as `SyncCursor.stream_pos` (decimal string).
- Canonical requirement for Rust: assign seq and make the row visible atomically (under one lock / one transaction
  with serialised seq allocation), so a reader that has seen seq N can never later observe a newly committed row with
  seq < N for the same device. (PG only approximates this; cursor paging with `seq > after` assumes it.)

**`Pending(user, dev, afterSeq, now, limit)`**
- Returns rows with `seq > afterSeq AND (deliver_at IS NULL OR deliver_at <= now) AND expires_at > now`,
  `ORDER BY seq LIMIT limit`. Rows not yet deliverable are skipped but **do not block** later rows (a cursor can move
  past a scheduled envelope's seq; the relay's reconnect drain starts from 0 and so still picks it up later).
- Returned fields: `UserID, DeviceID, MessageID, Payload, ServerTS, DeliverAt (zero when NULL), Seq`. PG does **not**
  return `ExpiresAt` (zero in results).
- Read-only in PG (expired rows are filtered, not deleted). MEM deletes every expired envelope it encounters (of all
  users) as a side effect — unobservable through the interface.
- `limit == 0` → empty. A negative limit is invalid (PG: `LIMIT must not be negative` error; MEM: slice panic); the
  relay never passes one.

**`Ack(user, dev, messageIDs)`**
- Deletes the rows of that device whose `message_id` is in the list; returns the number of rows deleted. Unknown ids
  ignored, duplicates counted once, empty list → `0` without I/O. Ack of another device's/user's message deletes
  nothing. Expired-but-not-yet-deleted rows are deleted and counted.

Caller context (`relay/relay.go`, verbatim):
```go
const (
	drainPage         = 100
	maxSyncLimit      = 500
	maxCiphertext     = 192 << 10
	dedupeWindow      = 4096
	scheduleHorizon   = 24 * time.Hour
	maxAckIDsPerBatch = 1000
	// maxFanout bounds one Sender-Key fan-out: a full 1,024-member group (Phase 110).
	maxFanout = 1024
	// mailboxRetention is the mailbox default (migration 0001); a client-set expires_at may only shorten it.
	mailboxRetention = 30 * 24 * time.Hour
)
```
`expiryOf`: client `EncryptedMessage.expires_at` (Unix ms) 0 → store zero (30-day default); `<= now` → rejected
(`BAD_FRAME "envelope already expired"`); later than `now + mailboxRetention` → capped to `now + 30*24h`. On connect
the relay drains with `after = 0` and `limit = maxSyncLimit*1000`; a `SyncCursor` request drains from its
`stream_pos` with `limit` clamped to `1..500` (≤0 or >500 ⇒ 500), pages of `drainPage = 100`.

### 5.12 MediaStore (resumable uploads; bytes live in the BlobStore)

| Method | Contract |
|---|---|
| `CreateMedia(m)` | Insert with the given `CreatedAt`/`ExpiresAt` (explicitly passed, DB defaults unused), `received = 0`, `completed_at = NULL`. Duplicate id → `ErrConflict`. PG: owner must exist (FK → `ErrInvalidInput`), `total_size > 0`, `chunk_size = 65536`, `chunk_count > 0`. |
| `GetMedia(id)` | `ErrNotFound`. Returns expired objects too (caller checks `now.After(ExpiresAt)`). `CompletedAt` zero when NULL. |
| `PutChunk(c, now)` | Transaction with the media row locked `FOR UPDATE` (serialises chunk writes per object). Missing media → `ErrNotFound`. `c.Index < 0 \|\| c.Index >= ChunkCount` → `ErrInvalidInput`. `INSERT … ON CONFLICT (media_id, chunk_index) DO NOTHING`: if the index already exists → same SHA-256 ⇒ return the object **unchanged** (idempotent, `received` not double-counted); different SHA-256 ⇒ `ErrConflict`. New chunk ⇒ `received += c.Size`; `completed_at = now` iff it was NULL and the chunk count now equals `chunk_count`. Returns the updated object. PG: size 1..65536, sha256 32 bytes. Completion is "all indexes present", independent of `received == total_size`. |
| `Chunks(id)` | `ErrNotFound` when the media row is absent; else chunks ordered by index (possibly empty). |
| `DeleteMedia(id)` | delete row + chunk rows (cascade); missing → `ErrNotFound`. Blob bytes are not touched. |
| `MediaOwnedBy(owner)` | ids of every media object of `owner`, ordered by id bytes ascending; none → empty. |

Caller: `ChunkSize = 64 << 10`, `MaxUploadSize = 2 << 30`, `Retention = 30 * 24 * time.Hour` (ExpiresAt =
creation + 30 d). Object keys look like `media/<ULID>/<index>`.

### 5.13 DirectoryStore

| Method | Contract |
|---|---|
| `SetUsername(user, name)` | Transaction. Unknown user → `ErrNotFound`. `""` → delete the user's username (no error if none). Else upsert `ON CONFLICT (user_id) DO UPDATE SET username, claimed_at = now()`; another account holds `name` → `ErrConflict` and the caller's previous username is kept. Re-claiming one's own name succeeds. The old name is released immediately (claimable by others). PG CHECK `^[a-z][a-z0-9_]{2,31}$` → `ErrInvalidInput` (callers normalise and validate first). |
| `Username(user)` | `""` when none; unknown user → `ErrNotFound` (PG: `SELECT COALESCE(n.username, '') FROM users u LEFT JOIN usernames n …`). |
| `UserByUsername(name)` | exact match on the normalised name; `ErrNotFound`. |
| `SetDiscovery(user, bucket, tag)` | Transaction. Unknown user → `ErrNotFound`. `DELETE FROM discovery_entries WHERE tag = $1 AND user_id <> $2` ("the number moved"), then upsert the user's own `(bucket, tag)` (replacing any previous entry). PG: bucket 0..65535, tag 32 bytes. |
| `DiscoveryEntries(buckets)` | all entries whose bucket ∈ `buckets`, ordered by `user_id` bytes ascending; `nil`/empty → empty without I/O. |

---

## 6. Expiry, retention and garbage collection

**There is no background sweeper anywhere in the Go gateway.** Nothing runs on a timer to delete expired rows or blobs.
Expiry is enforced by read-time filters; physical deletion happens only as listed.

| Data | Expiry set by | Read-time rule | What physically deletes rows |
|---|---|---|---|
| verification_sessions | `otpTTL` 10 min | caller: expired iff `now >= ExpiresAt` | successful verify; 6th attempt; failed SMS send. Abandoned sessions **never** |
| auth_challenges | `challengeTTL` 2 min / `linkTTL` 10 min | `TakeChallenge`: expired iff `now >= ExpiresAt` | `TakeChallenge` (even when expired); `DeleteAccount`. Never-taken challenges **never** |
| mailbox_queues | default `now() + 30 days` (DB), or client expiry ≤ 30 d | `Pending`: live iff `expires_at > now` and deliverable iff `deliver_at <= now` | `Ack`; device removal / re-registration / account deletion (cascade). Expired unacked rows **never** in PG (MEM: lazily in `Pending`) |
| media_objects / media_chunks | `Retention` 30 d from creation | caller: expired iff `now.After(ExpiresAt)` (strict >) | `DeleteMedia` (tus DELETE, account purge), owner deletion cascade. Expired uploads and their blobs **never** |
| provisioning_envelopes | `linkTTL` 10 min | `TakeProvisioning`: expired iff `now >= expires_at` | `TakeProvisioning`; **every** `PutProvisioning` first purges all rows with `expires_at <= now()` |
| history_chunks | `historyTTL` 24 h | `GetHistoryChunk`: live iff `expires_at > now` | `DeleteHistory`; account deletion; **every** `PutHistoryChunk` first purges all rows with `expires_at <= now()` |
| signed_prekeys | none | newest wins | rotation keeps newest 2 |
| one_time / PQ prekeys | none | — | consumption by `TakeBundle`; device removal |

Boundary conventions differ by entity (`>=` vs `>`); reproduce them exactly as tabulated.

Rust may add a sweeper (recommended for disk hygiene) **only if no observable behaviour changes**:
- safe: verification sessions, challenges, mailbox rows, provisioning envelopes and history chunks past their expiry
  (every read path already treats them as absent; `Ack` counts are ignored by the relay);
- **not** transparent for media: the tus handlers answer **410 `expired`** for an expired-but-present upload owned by the
  caller, but **404 `not_found`** once the row is gone. A media sweeper must keep rows (or tombstones) or accept that
  change; deleting the blob bytes but keeping the row is invisible (downloads of expired media already return 404).

Retention constant summary: mailbox 30 days (`interval '30 days'` in PG ≙ 720 h when the session TimeZone is UTC; Go
uses exactly `30 * 24 * time.Hour`), media 30 days, history 24 h, link/provisioning 10 min, OTP 10 min, challenges 2 min.

---

## 7. Atomicity and concurrency requirements (what the Rust engine must guarantee)

1. `TakeChallenge`, `TakeProvisioning`: remove-and-return is atomic; concurrent takers ⇒ exactly one winner.
2. `TakeBundle`: each one-time prekey and each one-time PQ prekey is returned to at most one caller (20 concurrent
   fetches in the suite). Last-resort keys are never consumed.
3. `AddDevice`: lowest free id 2..6 under concurrency; never two devices with the same id; `ErrDeviceLimit` once 6 exist.
4. `Register`: re-registration (device wipe, user update, identity replace, primary insert) is all-or-nothing.
5. `PutPreKeys`: whole upload all-or-nothing; serialised per device.
6. `Enqueue`: per call all-or-nothing (PG implicit batch transaction); dedupe on `(user, device, message_id)`;
   seq monotonic and visibility-ordered (§5.11).
7. `PutChunk`: serialised per media object; concurrent distinct chunks all land exactly once and the object ends with
   `received == Σ sizes` and `completed_at` set (8 concurrent writers in the suite).
8. `AddPasskey`, `SetUsername`, `SetDiscovery`, `DeleteAccount`: single transaction each.
9. `BumpVerificationAttempts`: atomic increment-and-return.
10. MEM achieves all of this with one global `sync.Mutex`; that is an acceptable Rust strategy for an embedded engine.

---

## 8. MEM vs PG divergences (canonical = PG unless stated)

| # | Topic | PG | MEM | Canonical |
|---|---|---|---|---|
| 1 | Mailbox zero `ExpiresAt` | `now() + 30 days` | never expires | PG (30 d) |
| 2 | `Pending` side effects | none | deletes expired rows (all users) | either (unobservable) |
| 3 | `Pending` returns `ExpiresAt` | zero | stored value | PG (field not needed) |
| 4 | Zero `ServerTS` on enqueue | `time.Now()` | stays zero | PG |
| 5 | Enqueue atomicity | all-or-nothing | never fails | PG |
| 6 | Seq gaps | possible | none | gaps allowed; monotonic required |
| 7 | Signed-prekey retention | newest 2 | newest 1 | PG (invisible via API) |
| 8 | PQ one-time vs last-resort id collision | same row, kind flips | separate slots | undefined; avoid |
| 9 | `key_id` > 2^31−1 | opaque error | accepted | PG range (`i32` non-negative), or reject with InvalidInput |
| 10 | Length/format CHECKs | `ErrInvalidInput` | accepted | PG (enforce) |
| 11 | FK: `PutHistoryChunk` / `CreateMedia` for unknown user | `ErrInvalidInput` | accepted | PG |
| 12 | `PutProvisioning` over an expired id | succeeds (purge first) | `ErrConflict` | PG |
| 13 | `PutHistoryChunk` | purges all expired chunks first | no purge | PG (or sweeper) |
| 14 | DB-defaulted timestamps (`users.created_at`, `devices.created_at/last_seen_at`) | DB `now()` | input (zero) | PG |
| 15 | Concurrent first registration of one phone | 2nd → `ErrConflict` | 2nd becomes re-registration | PG |
| 16 | Phone matches A, passkey matches B | `ErrConflict` | merges into one | PG |
| 17 | `SetUsername` format | CHECK regex | any string | PG |
| 18 | Timestamp precision | µs | ns | ≥ µs |
| 19 | Clock for TTL defaults/purges | DB clock | n/a | single clock in Rust (app clock) is fine |

---

## 9. The conformance suite (`internal/store/storetest/storetest.go`) — every case and assertion

Helpers: `randBytes(n)` = `n` bytes from `crypto/rand`. `register(t, s)` = `Register{User{ID: ulid.New(), PhoneHash: randBytes(32)}, IdentityKey: randBytes(32), Primary: Device{AuthKey: randBytes(32), RegistrationID: 4242}}`, must succeed.
Entry points (each is run against MEM in `memory_test.go` and against PG in `it_test.go`, each PG run on a fresh
schema): `Accounts(t, s)`, `Keys(t, accounts, keys)`, `PushEndpoints(t, accounts)`, `Mailbox(t, accounts, mb)`,
`Media(t, accounts, ms)`, `AccountSecurity(t, s)`, `Directory(t, accounts, s)`, `AccountDeletion(t, s Full)`.
Assertions below are in execution order; "→" means the call must return exactly that.

### 9.1 `Accounts` (`now := time.Now()`)

**"verification lifecycle"**
1. `CreateVerification{ID: new, PhoneHash: 32B, CodeHash: 32B, ExpiresAt: now+1m, DiscoveryBucket: 4242, DiscoveryTag: 32B}` → nil.
2. `GetVerification(ID)` → nil error, `CodeHash` equal.
3. `DiscoveryBucket == 4242` and `DiscoveryTag` equal.
4. `BumpVerificationAttempts` three times → returns 1, 2, 3 (no error).
5. `DeleteVerification` (error ignored); `GetVerification` → `ErrNotFound`.

**"challenges are single use and expire"**
1. `u := register`; `PutChallenge{Nonce: 32B, Purpose: device, UserID: u.ID, DeviceID: 1, ExpiresAt: now+1m}` → nil.
2. `TakeChallenge(nonce, now)` → nil, `UserID == u.ID`, `DeviceID == 1`, `Purpose == "device"`.
3. `TakeChallenge` again → `ErrNotFound` (single use).
4. `PutChallenge{Nonce: 32B, Purpose: passkey, no user, ExpiresAt: now-1s}` (error ignored); `TakeChallenge(…, now)` → `ErrNotFound` (expired).

**"register and re-register"**
1. `first := Register{ID: new, PhoneHash: P, identity, primary RegistrationID 1}` → nil.
2. `AddDevice{UserID: first.ID, RegistrationID: 2}` → nil.
3. `again := Register{ID: another new ULID, PhoneHash: P, IdentityKey: newIdentity, primary RegistrationID 3}` → nil, `again.ID == first.ID`.
4. `ListDevices(first.ID)` → exactly one device, `DeviceID == 1`, `RegistrationID == 3`.
5. `IdentityKey(first.ID)` == `newIdentity`.
6. `UserByPhoneHash(P)` → nil, `ID == first.ID`.

**"passkey accounts"**
1. `Register{PasskeyCredentialID: 24B, PasskeyPublicKey: 91B, RegistrationID: 9}` → nil.
2. `UpdatePasskeySignCount(u, 7)` → nil.
3. `UserByPasskey(cred)` → nil, same ID, `PasskeySignCount == 7`.
4. `Register{User{ID: new}}` (no phone, no passkey) → **any** error (both impls: `ErrInvalidInput`).

**"companion device limit and removal"**
1. `u := register`; 8 concurrent `AddDevice{UserID: u, RegistrationID: 5}` → exactly 5 × nil and 3 × `ErrDeviceLimit` (any other error fails).
2. `ListDevices(u)` → 6 devices.
3. `RemoveDevice(u, 3)` → nil; `AddDevice` → nil with `DeviceID == 3`.
4. `RemoveDevice(u, 3)` → nil; `GetDevice(u, 3)` → `ErrNotFound`.
5. `TouchDevice(u, 1, now)` → nil.
6. `AddDevice{UserID: random new}` → `ErrNotFound`.

### 9.2 `Keys`
1. `u := register` (RegistrationID 4242). `TakeBundle(u, 1)` → `ErrNotFound` (no signed prekey yet).
2. Upload `{SignedPreKey{1, 32B, 64B}, LastResortPQ{1000, 1184B, 64B}, OneTime ids 100..119 (32B), PQ ids 500..502 (1184B, 64B)}` → nil.
3. `PreKeyCounts` → `{OneTime: 20, PQ: 3}`.
4. 20 concurrent `TakeBundle(u, 1)`: each nil error; `OneTimePreKey` non-nil and never seen twice; `PQPreKey` non-nil; `RegistrationID == 4242`; `len(IdentityKey) == 32`; `SignedPreKey.KeyID == 1`.
5. PQ ids 500, 501, 502 each handed out exactly once; id 1000 (last resort) exactly 17 times.
6. 21st `TakeBundle` → nil error, `OneTimePreKey == nil`, `PQPreKey != nil && PQPreKey.LastResort`.
7. `PreKeyCounts` → `{0, 0}`.
8. Upload `{SignedPreKey{2, …}}` only (error ignored); `TakeBundle` → `SignedPreKey.KeyID == 2`.
9. `PutPreKeys(u, 6, up)` → `ErrNotFound` (device 6 absent).
10. The bundle from step 6 has `IdentityAgreement == nil`.
11. `SetIdentityAgreement(u, a{32B, 64B})` → nil; for a random unknown user → `ErrNotFound`.
12. `TakeBundle(u, 1)` → agreement key and signature equal to `a`.
13. `Register{…, IdentityAgreement: &a, RegistrationID 7}` → nil; upload signed prekey only; `TakeBundle` → agreement present, key equal.
(The comment promises "cleared by a re-registration that does not carry one" but no assertion covers it — add one in Rust.)

### 9.3 `PushEndpoints`
1. `u := register`; `SetPushEndpoint(u, 1, {unifiedpush, "https://up.example/endpoint"})` → nil.
2. `GetDevice(u, 1)` → `Push` equal (kind and address).
3. `ListDevices(u)` → 1 device with `Push != nil`.
4. `SetPushEndpoint(u, 1, nil)` → nil; `GetDevice` → `Push == nil`.
5. `SetPushEndpoint(u, 5, e)` → `ErrNotFound`.

### 9.4 `Mailbox` (`now := time.Now()`)
1. `u, other := register, register`. Five envelopes to `(u,1)` with ids `ids[0..4]`, payload `[]byte{i}`, `ServerTS: now`; plus `scheduled` to `(u,1)` payload `"later"`, `DeliverAt: now+1h`; one to `(u,5)` (no such device) payload `"nobody"`; one to `(other,1)` payload `"other"`. `Enqueue(all 8)` → nil.
2. `Enqueue(envs[:2])` again → nil (duplicates ignored).
3. `Pending(u, 1, 0, now, 100)` → exactly 5; element i has `MessageID == ids[i]`, `Payload[0] == i`; `Seq` strictly increasing.
4. `Pending(u, 1, got[1].Seq, now, 2)` → 2 envelopes, first is `ids[2]` (cursor paging + limit).
5. `Pending(u, 1, 0, now+2h, 100)` → 6, `[5]` is `scheduled` (released after `DeliverAt`, ordered after the others).
6. `Ack(u, 1, ids[0..2] + one unknown id)` → `3`, nil.
7. `Pending(u, 1, 0, now, 100)` → 2, first is `ids[3]`.
8. `d := AddDevice(u)` (id 2); enqueue one envelope to `(u, d)`; `RemoveDevice(u, d)`; `AddDevice(u)` again (reuses id 2); `Pending(u, d, 0, now, 10)` → empty ("mailbox survived device removal").
9. Story: `Enqueue{(other,1), story, ExpiresAt: now+24h}` → nil. `Pending(other, 1, 0, now+23h, 10)` contains it; `Pending(other, 1, 0, now+25h, 10)` does not.

### 9.5 `Media` (`now := time.Now().Truncate(time.Millisecond)`)
1. `m := {ID: new, OwnerID: owner, TotalSize: 65536*2+10 (=131082), ChunkSize: 65536, ChunkCount: 3, CreatedAt: now, ExpiresAt: now+1h}`; `CreateMedia(m)` → nil; again → `ErrConflict`.
2. `GetMedia(random)` → `ErrNotFound`. `GetMedia(m.ID)` → `TotalSize`, `ChunkCount == 3`, `OwnerID` equal, `CompletedAt` zero.
3. `chunk(i, size)`: `SHA256` = 32 zero bytes with `[0] = byte(i)`, `[1] = byte(size)`; `ObjectKey = "media/" + m.ID.String() + "/" + string(rune('0'+i))`.
4. `PutChunk(chunk(3, 10))` → `ErrInvalidInput` (index == ChunkCount).
5. `PutChunk{MediaID: random, Index 0, Size 1, SHA256 32 zero bytes, ObjectKey "x"}` → `ErrNotFound`.
6. `PutChunk(chunk(2, 10))` → `Received == 10`.
7. Replay `chunk(2, 10)` → nil, `Received == 10`.
8. `chunk(2, 10)` with random SHA256 → `ErrConflict`.
9. `PutChunk(chunk(0, 65536))` → nil, `CompletedAt` zero.
10. `PutChunk(chunk(1, 65536), done = now+1s)` → `Received == 131082`, `CompletedAt == done` (exact equality at ms precision).
11. `Chunks(m.ID)` → 3 chunks, `Index == i`, SHA256 equal, `ObjectKey != ""`. `Chunks(random)` → `ErrNotFound`.
12. `m2` (8 chunks, `TotalSize 65536*8`); 8 concurrent `PutChunk(chunk(i, 65536))` → all nil; `GetMedia(m2)` → `Received == TotalSize`, `CompletedAt` non-zero.
13. `DeleteMedia(m.ID)` → nil; again → `ErrNotFound`; `Chunks(m.ID)` → `ErrNotFound`.

### 9.6 `AccountSecurity`
**"registration lock survives re-registration"**
1. `u := register`; `SetRegistrationLock(u, 32B)` → nil.
2. `Register{ID: new ULID, PhoneHash: u.PhoneHash, …RegistrationID 3}` → nil, ID == u.ID.
3. `GetUser(u)` → lock equal; `UserByPhoneHash` → lock equal.
4. `SetRegistrationLock(u, nil)` → nil; `GetUser` → `RegistrationLock == nil`.
5. `SetRegistrationLock(random, lock)` → `ErrNotFound`; `GetUser(random)` → `ErrNotFound`.

**"account passkeys"**
1. `u, other := register, register`. `first = {u, cred 20B, pub 91B, SignCount 1, CreatedAt: (now-1m) truncated to ms}`, `second = {u, cred 20B, pub 91B, CreatedAt: now truncated to ms}`; both `AddPasskey` → nil.
2. `AddPasskey{other, first.CredentialID, 91B}` → `ErrConflict`.
3. `AddPasskey{random user, 20B, 91B}` → `ErrNotFound`.
4. Register a passkey account with `cred` (24B) → nil; `AddPasskey{u, cred}` → `ErrConflict` (registration passkey reused).
5. `ListPasskeys(u)` → exactly `[first, second]` (by CreatedAt), `list[0].LastUsedAt == nil`.
6. `TouchPasskey(u, first.cred, 5, used)` (used truncated to ms) → nil; `PasskeyByCredential(first.cred)` → `UserID == u`, `SignCount == 5`, `LastUsedAt == used`, `PublicKey` equal.
7. `TouchPasskey(other, first.cred, …)` → `ErrNotFound`; `RemovePasskey(other, first.cred)` → `ErrNotFound`.
8. `RemovePasskey(u, first.cred)` → nil; `PasskeyByCredential` → `ErrNotFound`; `ListPasskeys(u)` → 1.

### 9.7 `Directory`
1. `a, b := register, register`. `Username(a)` → `""`, nil.
2. `SetUsername(a, "ada_l")` → nil; `UserByUsername("ada_l")` → a.
3. `SetUsername(b, "ada_l")` → `ErrConflict`.
4. `SetUsername(a, "ada_lovelace")` → nil; `UserByUsername("ada_l")` → `ErrNotFound`.
5. `SetUsername(b, "ada_l")` → nil (released name claimable).
6. `SetUsername(a, "")` → nil; `Username(a)` → `""`.
7. `SetUsername(random, "ghost_user")` → `ErrNotFound`.
8. `SetDiscovery(a, 7, tagA)`, `SetDiscovery(b, 9, tagB)` → nil. `DiscoveryEntries([7, 8])` → exactly `[{a, 7, tagA}]`.
9. `SetDiscovery(b, 7, tagA)` → nil; `DiscoveryEntries([7, 9])` → exactly one entry, user b (a's entry removed by the shared tag; b's old bucket-9 entry replaced).
10. `DiscoveryEntries(nil)` → empty. `SetDiscovery(random, 1, 32B)` → `ErrNotFound`.

### 9.8 `AccountDeletion` (`now := time.Now().Truncate(time.Millisecond)`)
`populate(u, name, tag)` does, each → nil: `AddDevice` (RegistrationID 7, returns `companion`); `SetPushEndpoint(u, 1, {fcm, "fcm-"+name})`;
`PutPreKeys(u, 1, {Signed{1}, OneTime[{2}]})`; `Enqueue` one 40-byte envelope to `(u, 1)`; `AddPasskey{cred 16B, pub 65B, CreatedAt now}`;
`SetUsername(u, name)`; `SetDiscovery(u, 42, tag)`; `PutHistoryChunk(u, 16B transfer, 0, 10B, now+1h)`;
`CreateMedia{TotalSize 10, ChunkSize 65536, ChunkCount 1, ExpiresAt now+1h}` + `PutChunk{0, size 10, random sha, "media/<id>/0"}`;
`PutChallenge{32B nonce, account-delete, u, device 1, now+1h}`. Names are `"victim_"`/`"other_"` + the last 8 chars of a ULID lower-cased (valid usernames).
1. Populate `victim` and `other`. `MediaOwnedBy(victim)` → exactly `[media]`. `AccountDeletion(victim)` → `ErrNotFound`.
2. `DeleteAccount{victim, DeletedInApp, now}` → nil.
3. Victim gone: `GetUser`, `UserByPhoneHash` → `ErrNotFound`; for devices 1 and companion: `GetDevice` → `ErrNotFound`, `PreKeyCounts` → `{0,0}` with nil error, `Pending` → empty with nil error; `ListDevices` → empty, nil; `IdentityKey` → `ErrNotFound`; `PasskeyByCredential(cred)` → `ErrNotFound`; `Username(victim)` → `ErrNotFound`; `DiscoveryEntries([42])` contains neither the victim id nor `victimTag`; `GetMedia` → `ErrNotFound`; `MediaOwnedBy` → empty; `TakeChallenge(nonce)` → `ErrNotFound`.
4. `AccountDeletion(victim)` → `Channel == DeletedInApp`, `DeletedAt == now`. Second `DeleteAccount` → `ErrNotFound`.
5. Other untouched: `GetUser` ok; `ListDevices` → 2 with `devs[0].Push != nil`; `PreKeyCounts(other, 1).OneTime == 1`; `Pending(other, 1)` → 1; passkey found; username non-empty; media found; `TakeChallenge(otherNonce)` → `UserID == other`; `AccountDeletion(other)` → `ErrNotFound`.
6. `Register{ID: new, PhoneHash: victim.PhoneHash, RegistrationID 99}` → nil with an ID ≠ victim's.
(History-chunk deletion is required by the contract but not read back by the suite — add an assertion in Rust.)

### 9.9 Additions the Rust suite should make (gaps in the Go suite)
- Re-registration without an agreement key clears it (`Keys` comment).
- `TakeProvisioning` single use + expiry; `PutProvisioning` duplicate → `ErrConflict`; re-put after expiry succeeds.
- History chunks: put/get/replace/expiry/`DeleteHistory`, and deletion with the account.
- Mailbox default 30-day expiry (`Pending` at now+31d excludes an envelope enqueued with zero `ExpiresAt`).
- `Ack` across devices deletes nothing; `PreKeyCounts` for unknown device → zeros, nil.
- Concurrent `TakeChallenge` of one nonce → exactly one winner.
- Seq visibility ordering under concurrent `Enqueue` + `Pending`.

---

## 10. Other Go tests in scope (→ Rust tests)

| Test | File | Pins down |
|---|---|---|
| `TestAccounts`, `TestKeys`, `TestMailbox`, `TestMedia`, `TestPushEndpoints`, `TestAccountSecurity`, `TestDirectory`, `TestAccountDeletion` | `store/memory/memory_test.go` | run the §9 suite on MEM |
| `TestIntegrationAccounts`, `…PushEndpoints`, `…AccountSecurity`, `…Keys`, `…Mailbox`, `…Media`, `…Directory`, `…AccountDeletion` | `store/postgres/it_test.go` | same suite on PG (skipped unless `AETHER_IT=1`; DB URL `AETHER_IT_DATABASE_URL`, default `postgres://aether:aether-dev@localhost:5432/aether?sslmode=disable`; each test creates schema `it_<12 hex>` via `search_path`, migrates, drops it on cleanup) |
| `TestIntegrationMigrationsApplyOnceAndCreateSchema` | `it_test.go` | re-running `Migrate` applies nothing; `schema_migrations` has `len(migrations)` rows; tables `users, devices, identity_keys, signed_prekeys, one_time_prekeys, pq_prekeys, mailbox_queues, groups, group_members, channels, stories, media_chunks` exist (`to_regclass`); inserting a 3-byte `users.id` fails |
| `TestIntegrationAccountDeletionKeepsGroupsOfTheCreator` | `it_test.go` | raw-inserted user + group (`created_by` = user) + owner membership (role 3); `DeleteAccount{DeletedOnWeb}` succeeds; `groups.created_by` becomes NULL; membership rows gone |
| `TestEmbeddedMigrationsLoadInOrder` | `migrate_test.go` | ≥ 2 migrations, first is version 1 named `core_schema`; concatenated SQL contains `CREATE TABLE <t> (` for the 12 tables above |
| `TestLoadRejectsGapsAndBadNames` | `migrate_test.go` | `{0001_a.sql, 0003_c.sql}` rejected (gap); `{0001_a.sql, 2_b.sql}` rejected (bad name); empty FS rejected |
| `TestSchemaHasNoPlaintextMessageColumns` | `migrate_test.go` | §3.3 rules |
| `TestRoundTripAndKotlinVector` | `ulid/ulid_test.go` | vector §11.3 round-trips; lower-case parses; all-0xFF → `7ZZZZZZZZZZZZZZZZZZZZZZZZZ`; zero → `00000000000000000000000000` |
| `TestParseRejects` | `ulid_test.go` | `""`, `"8ZZZZZZZZZZZZZZZZZZZZZZZZZ"`, `"0000000000000000000000000U"`, 27×`0` rejected; `FromBytes(15 bytes)` rejected |
| `TestMonotonicWithinMillisecond` | `ulid_test.go` | fixed clock `UnixMilli(1_765_000_000_000)`: 10 000 consecutive ids strictly increase as bytes **and** as strings; last id's `Time()` == the fixed time |
| `TestBytesAcceptsEveryBase64Flavor` | `httpx/httpx_test.go` | `"+/8B"`, `"-_8B"` → `fb ff 01`; marshal of `fb ff 01` → `"+/8B"` (third case duplicates the first; add padded vectors in Rust, §12.1) |
| `TestDecodeJSONIsStrict` | `httpx_test.go` | rejects unknown field `{"A":1,"B":2}`, two values `{"A":1}{"A":2}`, and 65 537 spaces + `{}` (body over `MaxJSONBody`) |
| `TestRejectDotSegments` | `httpx_test.go` | table in §12.5 |
| `TestSelfSignedCoversHosts` | `server/server_test.go` | `LoadTLS("", "", "turn.example")` cert verifies for `localhost`, `gateway`, `turn.example`, `127.0.0.1`; key algorithm ECDSA |
| `TestHealthAndReadiness` | `server_test.go` | `/readyz` 200 with a passing check, 503 with a failing one; `/healthz` 200 even when a check fails |
| `TestAssetLinksServesAppLinkAndPasskeyRelations` | `server/assetlinks_test.go` | lower-case colon-less fingerprint input is normalised; 200 `application/json`; one statement, namespace `android_app`, package, 2 relations, first `delegate_permission/common.handle_all_urls` |
| `TestAssetLinksWithoutAppsIsNotFound` | `assetlinks_test.go` | no apps → 404 |
| `TestAssetLinksRejectsBadConfiguration` | `assetlinks_test.go` | empty package, no fingerprints, `"AA:BB"` (too short), `"ZZ"×32` (non-hex) → constructor error |
| `TestDefaults` | `config/config_test.go` | empty env: `HTTPAddr ":8443"`, `S3Bucket "aether-media"`, `AccessTTL 24h`, random 64-byte Ed25519 private key and 32-byte URL key, `DevOTP ""` |
| `TestExplicitValues` | `config_test.go` | lists split/trimmed (2 Android packages, 1 cert, 2 TURN URIs), `TURNTTL 1h`, `PublicURL "https://x.example/"` → `"https://x.example"`, LiveKit pair accepted, zero seed deterministic |
| `TestRejectsInvalid` | `config_test.go` | 8-byte seed; `AETHER_ACCESS_TTL=-1s`; TLS cert without key; S3 endpoint without keys; LiveKit key without secret; Android packages without certs; 8-byte URL signing key → all rejected |
| `TestInMemoryGatewayServesHealthAndAuth` | `app/app_test.go` | in-memory gateway: `GET /healthz` 200, `/readyz` 200, `/v1/devices` 401, `/v1/relay/ws` 401, `/v1/media/<ULID>` (unsigned) 403; `POST /v1/auth/phone/start {"phone":"+15551234567"}` 200 |
| `TestGatewayAccountDeletionPurgesObjectStorage` | `app/deletion_test.go` | cross-subsystem: account deletion removes the account's backup objects and media chunk blobs, keeps the other account's; deleted token → 401 on `/v1/backup/list`; `GET /account/delete` (web page) 200 |

No golden files exist for this subsystem (the only `testdata/` directory is `internal/codec/testdata`, covered elsewhere).
All vectors are inline and reproduced in §§11–14.

---

## 11. ULID (`internal/ulid`)

### 11.1 Binary form (wire and DB)
16 bytes: bytes 0..5 = 48-bit Unix time in **milliseconds**, big-endian; bytes 6..15 = 80 random bits (`crypto/rand`).
Type `ID [16]byte`. `IsZero()` = all zero. `Time()` = `time.UnixMilli(ms)`. `FromBytes(b)`: `len(b) != 16` → `ErrInvalid`
(`errors.New("ulid: invalid")`). Matches the Kotlin `:core:common` `Ulid` byte-for-byte.

### 11.2 Text form
- Alphabet (verbatim): `const alphabet = "0123456789ABCDEFGHJKMNPQRSTVWXYZ"` (Crockford, no I L O U).
- Encode: treat the 128 bits as a 130-bit number with two leading zero bits; emit 26 symbols of 5 bits, most
  significant first; always upper case. ⇒ first char ∈ `0..7`.
- Parse: exact length 26 (bytes); first char must decode to a value ≤ 7 (else `ErrInvalid`); every char must be in
  the alphabet, **upper or lower case** (decode table maps `alphabet[i]` and `alphabet[i] | 0x20`); Crockford aliases
  (`I`, `L`, `O`, `U`, `-`) are **not** accepted; any other byte → `ErrInvalid`.
- Byte order = string order = time order.

### 11.3 Vectors
| Bytes | Text |
|---|---|
| `01 8F 3A 6B 2C 00 01 02 03 04 05 06 07 08 09 0A` (ms = 1714672053248) | `01HWX6PB00041061050R3GG28A` |
| 16 × `FF` | `7ZZZZZZZZZZZZZZZZZZZZZZZZZ` |
| 16 × `00` | `00000000000000000000000000` |
Rejected: `""`, `8ZZZZZZZZZZZZZZZZZZZZZZZZZ`, `0000000000000000000000000U`, `000000000000000000000000000` (27).

### 11.4 Monotonic generator
`Generator.Next()` under a mutex: `ms = now().UnixMilli()`. If a previous id exists and `ms <= lastMs` (same
millisecond **or clock went backwards**): the new id = previous id with its 80-bit random part incremented by one
(big-endian carry from byte 15 to byte 6; the timestamp bytes are **kept from the previous id**, so ids never go back
in time). Otherwise fresh random bytes. Carry out of byte 6 is silently dropped (2^80 wrap; unreachable). One
process-wide generator backs `ulid.New()`.

---

## 12. `internal/httpx`

### 12.1 `Bytes` and base64 flavours
```go
// Bytes is a []byte that marshals as standard base64 and unmarshals standard or URL-safe base64, padded or
// not (WebAuthn clients use unpadded base64url).
type Bytes []byte
```
- **Marshal**: `json.Marshal(base64.StdEncoding.EncodeToString(b))` → standard alphabet, **padded**. A nil `Bytes`
  marshals as `""` (not `null`). (Plain Go `[]byte` fields — used by some handlers — marshal as padded std base64 and
  nil as `null`.)
- **Unmarshal**: JSON string → `DecodeBase64`. JSON `null` → empty (non-nil) bytes, **no error**. Non-string → error.
- **`DecodeBase64(s)`** (exact algorithm):
  1. strip **all** trailing `=` (`strings.TrimRight(s, "=")`; any number accepted, e.g. `QQ=====`);
  2. if the remainder contains `-` or `_` → `base64.RawURLEncoding.DecodeString`, else `base64.RawStdEncoding.DecodeString`.
  Consequences to reproduce: mixed alphabets fail (`"+-"`, `"AB-+"` → error); a single leftover char fails (`"Q"`);
  `""` → empty, no error; **non-zero trailing bits are accepted** (`"QR"` → `41`, same as `"QQ"`; Go's decoder is
  not strict — Rust `base64` crates reject this by default, enable "allow trailing bits"); CR/LF characters anywhere
  in the input are **ignored** (`"QUJD\nRA"` → `41424344`).

Vectors: `"+/8B"` → `fb ff 01`; `"-_8B"` → `fb ff 01`; marshal `fb ff 01` → `"+/8B"`; `"QQ"`, `"QQ=="`, `"QQ====="`, `"QR"` → `41`.

### 12.2 JSON error envelope (verbatim)
```go
// Error is the JSON error body.
type Error struct {
	Code    string `json:"code"`
	Message string `json:"message"`
}
```
`WriteError(w, status, code, msg)` = `WriteJSON(w, status, Error{Code: code, Message: msg})`. Exact bytes:
`{"code":"<code>","message":"<message>"}` + `"\n"`. The Android client reads only `code` (`ErrorBody(val code: String?)`,
`ignoreUnknownKeys`) and the `Retry-After` header.

### 12.3 `WriteJSON(w, status, v)`
Headers set before the status line: `Content-Type: application/json` (no charset), `Cache-Control: no-store`. Body =
`json.NewEncoder(w).Encode(v)` ⇒ compact JSON followed by **one `\n`**, with Go's HTML escaping (`<` → `\u003c`,
`>` → `\u003e`, `&` → `\u0026`, U+2028/U+2029 escaped), map keys sorted, struct fields in declaration order.
Go adds `Date` and `Content-Length` (small bodies) automatically.

### 12.4 Request decoding
```go
// MaxJSONBody bounds JSON request bodies.
const MaxJSONBody = 64 << 10   // 65536 bytes
// ProtobufContentType is used for protobuf request/response bodies.
const ProtobufContentType = "application/x-protobuf"
```
- `DecodeJSON(w, r, v)`: body limited by `http.MaxBytesReader(w, r.Body, 65536)` (exceeding ⇒ error
  `http: request body too large`, and Go marks the connection `Connection: close`); `DisallowUnknownFields()`;
  decode **one** value; then `if dec.More() → error "trailing data after JSON body"`. The caller chooses the status
  (typically 400 `invalid`).
  Go-isms to reproduce for compatibility (lenient acceptance): object keys match struct tags **case-insensitively**
  (`{"PHONE":"x"}` fills `phone`); duplicate keys → last wins; trailing whitespace accepted; a trailing `}` or `]`
  after the value is **accepted** (`dec.More()` returns false for them), any other trailing token is rejected; a body
  whose leading whitespace pushes it past 65536 bytes is rejected. Content-Type is **not** checked.
- `ReadProto(w, r, limit, m)`: read all of `http.MaxBytesReader(w, r.Body, limit)` then `proto.Unmarshal` (unknown
  fields preserved/ignored per protobuf rules). Content-Type not checked.
- `WriteProto(w, status, m)`: `proto.Marshal`; on marshal failure writes `500 {"code":"internal","message":"encode response"}`;
  else headers `Content-Type: application/x-protobuf`, `Cache-Control: no-store`, status, body.

### 12.5 `RejectDotSegments` (outermost middleware on every route)
```go
// RejectDotSegments answers 400 for request paths with "." or ".." segments. Go's ServeMux would otherwise
// 308-redirect them to the cleaned path, and a client that follows the redirect re-sends its write to a
// different name than it asked for. An API never needs dot segments, so they are refused outright.
```
Algorithm: split the **decoded** path `r.URL.Path` on `/`; if any segment is exactly `.` or `..` → `400`
`{"code":"invalid_path","message":"path must not contain dot segments"}\n` (via `WriteError`, so with
`Content-Type: application/json`, `Cache-Control: no-store`). Because the decoded path is used, `%2e%2e` / `%2E` count
as dot segments, and `%2F` splits segments. Applies to all methods.

| Path (PUT) | Status |
|---|---|
| `/v1/backup/objects/chunk/ab12` | 204 (passed through) |
| `/v1/backup/objects/chunk/../x` | 400 |
| `/v1/./media` | 400 |
| `/v1/media/..` | 400 |
| `/v1/media/a..b` | 204 (passed through) |

(The Go comment says 308; Go 1.26's ServeMux actually answers **301** for non-canonical paths — see §13.7.)

### 12.6 Informative: error codes emitted through `WriteError` across the gateway
Per-route documents are authoritative; this is the census of literal `(status, code)` pairs:
400 `invalid` (27×), 400 `invalid_username`, 400 `invalid_path`, 401 `unauthorized`, 401 `bad_code`, 403 `forbidden`,
403 `bad_signature`, 404 `not_found`, 409 `incomplete`, `username_taken`, `room_full`, `offset_mismatch`,
`identity_mismatch`, `device_limit`, `conflict`, `complete`, 410 `expired`, 413 `too_large`, 423 `registration_locked`,
429 `rate_limited`, 500 `internal`, 503 `turn_unavailable`, `otp_unavailable`, `livekit_unavailable`,
505 `no_duplex`. (Media/tus errors go through `tusError`, which also sets tus headers.)

---

## 13. `internal/server` and process lifecycle

### 13.1 Health and readiness (`health.go`)
Mounted in the app mux as `GET /healthz` and `GET /readyz` (Go 1.22+ patterns: `GET` also matches `HEAD`).

| Route | Status | Headers | Body (exact) |
|---|---|---|---|
| `GET /healthz` | 200 always (process liveness) | `Content-Type: application/json` (no `Cache-Control`) | `{"status":"ok"}` — 15 bytes, **no trailing newline** |
| `GET /readyz` | 200 if every check passes, else **503** | `Content-Type: application/json` | JSON object `{"<check name>":"ok" \| "<err.Error()>", …}` via `json.Encoder` ⇒ keys sorted, trailing `\n`; with no checks: `{}\n` |
| `HEAD` either | same status | same | no body |
| other methods | 405 (Go mux) | `Allow: GET, HEAD` | `Method Not Allowed\n` text/plain |

`/readyz` runs the checks **sequentially** under one shared `context.WithTimeout(r.Context(), 3*time.Second)`. Check
names and order: `postgres` (`pool.Ping`, only with `AETHER_DATABASE_URL`), `minio` (only with `AETHER_S3_ENDPOINT`),
`redis` (only with `AETHER_REDIS_ADDR`). In-memory development mode has no checks ⇒ `200 {}\n`. Error strings are
driver-specific (not byte-compatible; clients only use the status). The Android client probes `GET /healthz` (RTT
probe, sends `Cache-Control: no-store`) and possibly `HEAD /healthz`.

### 13.2 TLS (`tls.go`)
`LoadTLS(certFile, keyFile, hosts...)`:
- With `certFile != ""`: `tls.LoadX509KeyPair(certFile, keyFile)` (PEM chain + PEM key: PKCS#1/PKCS#8/SEC1).
- Else a fresh self-signed certificate **per process start** for `["localhost", "gateway", "127.0.0.1", "::1"] + hosts`
  (`cmd/gateway` passes no extra hosts).
- Config: `MinVersion: tls.VersionTLS13` (TLS 1.3 only), `NextProtos: []string{"h2", "http/1.1"}`; Go default TLS 1.3
  cipher suites and curves (X25519MLKEM768 hybrid, X25519, P-256, … per Go 1.26 defaults).

`SelfSigned(hosts)` — exact template:

| Field | Value |
|---|---|
| Key | ECDSA P-256 (`ecdsa.GenerateKey(elliptic.P256(), rand.Reader)`) |
| Serial | uniform random in `[0, 2^127)` |
| Subject (= Issuer) | `CN=aether-dev, O=Aether development` |
| NotBefore / NotAfter | now − 1 h / now + 90 × 24 h |
| KeyUsage | `DigitalSignature` only |
| ExtKeyUsage | `ServerAuth` |
| BasicConstraints | present (`BasicConstraintsValid: true`), `IsCA = false` |
| SAN | each host parsed as IP → IP SAN, else DNS SAN (`DNS:localhost, DNS:gateway, IP:127.0.0.1, IP:::1`) |
| Signature | ECDSA-with-SHA256 (self-signed by its own key) |

Because the dev certificate changes on every restart, any client certificate pin (`NetworkConfig.pins`) breaks;
production deployments must supply `AETHER_TLS_CERT`/`AETHER_TLS_KEY`.

### 13.3 HTTP/3 and `Alt-Svc` (`http3.go`)
`NewHTTP3(addr, handler, tlsCfg)` (quic-go `http3.Server`):

| Setting | Value |
|---|---|
| Listen | UDP on `cfg.HTTPAddr` (same port as TCP, default `:8443`) |
| TLS | `http3.ConfigureTLSConfig(tlsCfg.Clone())` ⇒ same certificate, TLS 1.3, ALPN **`h3`** only |
| `quic.Config.MaxIdleTimeout` | `60 * time.Second` |
| `quic.Config.KeepAlivePeriod` | `20 * time.Second` |
| `quic.Config.MaxIncomingStreams` | `256` ("Relay sessions hold one long-lived bidirectional stream each.") |
| `quic.Config.Allow0RTT` | `false` (the Android client enables 0-RTT; the server must refuse early data so it falls back to 1-RTT) |
| `http3.Server.IdleTimeout` | `120 * time.Second` (HTTP/3-layer idle; QUIC PINGs don't count) |
| Handler | the app handler directly (no `Alt-Svc` on HTTP/3 responses) |

`AltSvc(h3, next)` wraps the **TCP** handler: for every request with `r.ProtoMajor < 3` (HTTP/1.x and HTTP/2), before
calling the handler, append (not set) the header

```
Alt-Svc: h3=":8443"; ma=2592000
```

Exact format from quic-go v0.59.1 (`http3/server.go`, `generateAltSvcHeader`): ``fmt.Sprintf(`%s=":%d"; ma=2592000`, NextProtoH3, port)`` with `NextProtoH3 = "h3"`;
the port is the **actually bound UDP port** of the HTTP/3 listener (so `AETHER_HTTP_ADDR=":8443"` ⇒ `8443`; host part
ignored; multiple listeners would be comma-joined). If the QUIC listener is not up yet the header is silently omitted.
It is present on every TCP response, including 4xx/5xx and redirects. `ma=2592000` = 30 days.

### 13.4 Digital Asset Links (`assetlinks.go`)
Route `GET /.well-known/assetlinks.json`. Built once at startup from `AETHER_ANDROID_PACKAGES` × `AETHER_ANDROID_CERT_SHA256`:
**one statement per package, in env order, each carrying all configured fingerprints** (cartesian product).

```go
type assetStatement struct {
	Relation []string    `json:"relation"`
	Target   assetTarget `json:"target"`
}

type assetTarget struct {
	Namespace    string   `json:"namespace"`
	PackageName  string   `json:"package_name"`
	Fingerprints []string `json:"sha256_cert_fingerprints"`
}

// Digital Asset Links relations: verified App Links (Phase 179) and passkeys/credential sharing (Phase 082).
var assetRelations = []string{
	"delegate_permission/common.handle_all_urls",
	"delegate_permission/common.get_login_creds",
}
```
`NormalizeFingerprint(fp)`: `TrimSpace`, remove every `:` and ` `, hex-decode (either case); must be exactly 32 bytes,
else error `not a SHA-256 certificate fingerprint: %q`; output upper-case hex pairs joined by `:`.
Construction errors (gateway refuses to start): empty package or no fingerprints →
`android app %q needs a package name and at least one certificate fingerprint`; bad fingerprint → the error above.

Responses:
- Apps configured: `200`, `Content-Type: application/json`, `Cache-Control: public, max-age=3600`, body =
  `json.Marshal(statements)` (compact, **no trailing newline**). Exact body for package `com.aether.messenger` and
  fingerprint input `146de983c5730650d8eeb9952f34fc6416a08342e61dbea88a0496b23fcf44e5`:
  ```
  [{"relation":["delegate_permission/common.handle_all_urls","delegate_permission/common.get_login_creds"],"target":{"namespace":"android_app","package_name":"com.aether.messenger","sha256_cert_fingerprints":["14:6D:E9:83:C5:73:06:50:D8:EE:B9:95:2F:34:FC:64:16:A0:83:42:E6:1D:BE:A8:8A:04:96:B2:3F:CF:44:E5"]}}]
  ```
- No apps: `404` via `http.NotFound` ⇒ `Content-Type: text/plain; charset=utf-8`, `X-Content-Type-Options: nosniff`,
  body `404 page not found\n` (so Android never verifies against an empty list).

### 13.5 Timeouts and limits

| Where | Value |
|---|---|
| TCP `http.Server.ReadHeaderTimeout` | `const ReadHeaderTimeout = 30 * time.Second` — also bounds the TLS handshake (Go uses the smallest positive of Read/ReadHeader/Write timeouts for the handshake). Comment: "It must outlast the phase-187 2G profile: a request sent as a 15 s radio blackout begins, behind a few 1 s/2 s TCP retransmissions at 32 kbps, still has to be accepted (internal/chaos exercises exactly this)." |
| TCP `ReadTimeout`, `WriteTimeout`, `IdleTimeout` | unset (0) ⇒ no body read/write deadlines (long-lived WebSockets/uploads) and **no keep-alive idle timeout** on HTTP/1.1 (Go waits for the first bytes of the next request before starting the 30 s header timer) |
| TCP max header bytes | Go default `1 << 20` (+4096 slack) |
| HTTP/2 | Go defaults (e.g. 250 concurrent streams per connection) |
| QUIC / HTTP/3 | §13.3 |
| `/readyz` checks | 3 s total |
| Graceful shutdown | on SIGINT/SIGTERM: `h3.Shutdown` then `srv.Shutdown`, sharing one 10 s deadline |
| JSON body | 64 KiB (§12.4) |
| DB / Redis / S3 clients | library defaults (no explicit timeouts in this subsystem) |

### 13.6 Process lifecycle (`cmd/gateway/main.go`)
1. Logger: `slog` JSON handler to **stdout**.
2. `config.Load()`; error ⇒ log `"gateway stopped"` with `err`, exit code 1 (same for every later startup error).
3. Signal context (SIGINT, SIGTERM).
4. `app.OpenStores`: with `AETHER_DATABASE_URL` connect + ping + migrate; else in-memory stores (warning
   `AETHER_DATABASE_URL not set: using in-memory stores (data is lost on restart)`). Blobs: MinIO when
   `AETHER_S3_ENDPOINT`, else memory. Bus: Redis Streams when `AETHER_REDIS_ADDR`, else in-process.
5. `gateway migrate` (first argv) ⇒ return after step 4 (exit 0).
6. Warn when `AETHER_DEV_OTP` is set.
7. `app.New` (routes; handler = `httpx.RejectDotSegments(mux)`), `server.LoadTLS(cfg.TLSCertFile, cfg.TLSKeyFile)`.
8. Serve concurrently: HTTP/3 on UDP `HTTPAddr` with the bare handler; HTTPS on TCP `HTTPAddr` with
   `server.AltSvc(h3, handler)`, HTTP/1.1 + HTTP/2 (ALPN). Either listener failing ends the process.
9. Middleware order on TCP: `AltSvc` → `RejectDotSegments` → `ServeMux` → route (auth middleware per route).
Container: distroless `nonroot`, `EXPOSE 8443/tcp 8443/udp`, entrypoint `/gateway`.

### 13.7 Behaviour inherited from Go `net/http` (observable by clients; reproduce for drop-in fidelity)
- Unknown path: `404`, `Content-Type: text/plain; charset=utf-8`, `X-Content-Type-Options: nosniff`, body `404 page not found\n`.
- Known path, wrong method: `405`, `Allow:` = every method registered for that path, **sorted alphabetically**, joined
  by `", "` (a `GET` pattern also contributes `HEAD`, e.g. `DELETE, GET, HEAD, PUT`), `Content-Type: text/plain; charset=utf-8`,
  `X-Content-Type-Options: nosniff`, body `Method Not Allowed\n`.
- Non-canonical path not caught by `RejectDotSegments` (e.g. `//`, `/v1//x`): **301** redirect to the cleaned path,
  query preserved. Pattern `/x/` requested as `/x`: 301 to `/x/`.
- Plain HTTP on the TLS port: `HTTP/1.0 400 Bad Request` with body `Client sent an HTTP request to an HTTPS server.\n`.
- `Date` header on every response; `Content-Length` for small fully-buffered bodies, else chunked (HTTP/1.1).

---

## 14. Configuration (`internal/config/config.go`)

All configuration comes from environment variables. `or(v, def)` treats only the **empty string** as unset (values are
not trimmed). `list(v)` splits on `,`, trims spaces of each item, drops empty items. Durations use Go
`time.ParseDuration` syntax (`300ms`, `1.5h`, `1h30m`, `90s`, units `ns us µs ms s m h`; no `d`; a bare number other
than `0` is an error) and must be **> 0**. Booleans use `strconv.ParseBool` (`1 t T TRUE true True 0 f F FALSE false False` only).
`secretBytes`: empty ⇒ 32 random bytes; else `base64.StdEncoding` (standard alphabet, **padding required**) and
decoded length **≥ 32**. `signingKey` (JWT seed): empty ⇒ random Ed25519 key; else `base64.StdEncoding`, decoded length
exactly **32** (`seed must be 32 bytes`), `ed25519.NewKeyFromSeed`.

| Variable | Field | Default | Parsing / validation |
|---|---|---|---|
| `AETHER_HTTP_ADDR` | `HTTPAddr` | `:8443` | TCP and UDP listen address |
| `AETHER_PUBLIC_URL` | `PublicURL` | `https://localhost:8443` | all trailing `/` stripped (`TrimRight`); used in signed media URLs and tus `Location` |
| `AETHER_TLS_CERT` | `TLSCertFile` | "" | must be set together with `AETHER_TLS_KEY`; empty ⇒ self-signed dev cert |
| `AETHER_TLS_KEY` | `TLSKeyFile` | "" | see above |
| `AETHER_DATABASE_URL` | `DatabaseURL` | "" | empty ⇒ in-memory stores |
| `AETHER_REDIS_ADDR` | `RedisAddr` | "" | `host:port`; empty ⇒ in-process bus and room registry |
| `AETHER_REDIS_PASSWORD` | `RedisPassword` | "" | |
| `AETHER_S3_ENDPOINT` | `S3Endpoint` | "" | `host:port` (no scheme); empty ⇒ in-memory blobs |
| `AETHER_S3_ACCESS_KEY` | `S3AccessKey` | "" | required (with secret) when endpoint set |
| `AETHER_S3_SECRET_KEY` | `S3SecretKey` | "" | required (with access key) when endpoint set |
| `AETHER_S3_BUCKET` | `S3Bucket` | `aether-media` | |
| `AETHER_S3_USE_SSL` | `S3UseSSL` | `false` | ParseBool |
| `AETHER_JWT_SEED` | `JWTSigningKey` | random per process | std base64 of exactly 32 bytes |
| `AETHER_JWT_ISSUER` | `JWTIssuer` | `aether-gateway` | |
| `AETHER_ACCESS_TTL` | `AccessTTL` | `24h` | duration > 0 |
| `AETHER_URL_SIGNING_KEY` | `URLSigningKey` | 32 random bytes | secretBytes (≥ 32 bytes); HMAC-SHA256 key for media URLs |
| `AETHER_MEDIA_URL_TTL` | `MediaURLTTL` | `15m` | duration > 0 |
| `AETHER_DEV_OTP` | `DevOTP` | "" | non-empty ⇒ the only accepted OTP, no SMS sent (dev only; startup warning) |
| `AETHER_OTP_WEBHOOK_URL` | `OTPWebhookURL` | "" | SMS webhook; requires the secret |
| `AETHER_OTP_WEBHOOK_SECRET` | `OTPWebhookSecret` | nil | secretBytes when set (≥ 32 bytes); **not** randomised when empty |
| `AETHER_PHONE_PEPPER` | `PhonePepper` | 32 random bytes | secretBytes; also seeds the OPRF discovery key (`directory.NewOPRFKey`) |
| `AETHER_WEBAUTHN_RP_ID` | `WebAuthnRPID` | `aether.local` | |
| `AETHER_WEBAUTHN_ORIGINS` | `WebAuthnOrigins` | `"https://" + WebAuthnRPID` | list |
| `AETHER_ANDROID_PACKAGES` | `AndroidPackages` | none | list; both-or-neither with certs |
| `AETHER_ANDROID_CERT_SHA256` | `AndroidCertSHA256` | none | list; validated later by `AssetLinksHandler` (startup failure on bad fingerprint) |
| `AETHER_TURN_SECRET` | `TURNSecret` | "" | **raw string bytes** (not base64); empty disables TURN credentials |
| `AETHER_TURN_URIS` | `TURNURIs` | none | list |
| `AETHER_TURN_TTL` | `TURNTTL` | `24h` | duration > 0 |
| `AETHER_LIVEKIT_URL` | `LiveKitURL` | "" | |
| `AETHER_LIVEKIT_API_KEY` | `LiveKitAPIKey` | "" | together with secret |
| `AETHER_LIVEKIT_API_SECRET` | `LiveKitAPISecret` | "" | raw string |

Validation order and exact error messages (first failure wins):
1. `AETHER_S3_USE_SSL: <strconv error>`
2. `AETHER_ACCESS_TTL: <err>` / 3. `AETHER_MEDIA_URL_TTL: <err>` / 4. `AETHER_TURN_TTL: <err>` (non-positive ⇒ `must be positive`)
5. `AETHER_ANDROID_PACKAGES and AETHER_ANDROID_CERT_SHA256 must be set together`
6. `AETHER_PHONE_PEPPER: <err>` (short ⇒ `must be at least 32 bytes`)
7. `AETHER_OTP_WEBHOOK_SECRET: <err>`, or `AETHER_OTP_WEBHOOK_SECRET is required with AETHER_OTP_WEBHOOK_URL`
8. `AETHER_JWT_SEED: <err>` (`seed must be 32 bytes`)
9. `AETHER_URL_SIGNING_KEY: <err>`
10. `AETHER_TLS_CERT and AETHER_TLS_KEY must be set together`
11. `AETHER_S3_ACCESS_KEY and AETHER_S3_SECRET_KEY are required with AETHER_S3_ENDPOINT`
12. `AETHER_LIVEKIT_API_KEY and AETHER_LIVEKIT_API_SECRET must be set together`

Fixed (non-configurable) values wired in `app.New`: LiveKit `TokenTTL: 6 * time.Hour`, `RoomTTL: 24 * time.Hour`.
Test-only variables: `AETHER_IT=1`, `AETHER_IT_DATABASE_URL`. Compose passes `${VAR:-}` (empty) for unset secrets, which
`or`/`secretBytes` treat as unset.

Vector: `AETHER_JWT_SEED=AAAAAAAAAAAAAAAAAAAAAAAAAAAAAAAAAAAAAAAAAAA=` (32 zero bytes) ⇒ Ed25519 public key
`3b6a27bcceb6a42d62a3a8d02a6f0d73653215771de243a63ac048a18b59da29`; the 64-byte private key = seed ‖ public key.

---

## 15. Gotchas

1. **No sweeper**: expired verification sessions, challenges, mailbox rows, media rows and media blobs accumulate
   forever in Go. Only provisioning envelopes and history chunks are purged, opportunistically, on the next put.
2. **Mailbox seq is global**, not per device; gaps allowed; clients treat it as an opaque decimal cursor
   (`stream_pos`). Scheduled envelopes don't block the cursor.
3. **Expired single-use items are consumed**: `TakeChallenge`/`TakeProvisioning` delete the row even when they then
   report `ErrNotFound` for expiry.
4. **Boundary operators differ**: challenges/provisioning/verification expire at `now >= expires`; mailbox/history are
   live while `expires > now`; media expire only when `now > expires`; mailbox deliverable when `deliver_at <= now`.
5. **Two clocks in PG**: `now` arguments are the app clock; column defaults (`created_at`, 30-day mailbox expiry) and
   the provisioning/history purges use the DB clock (transaction start).
6. **Re-registration wipes devices but not the account's social state** (passkeys, username, discovery entry, history,
   media survive), replaces the identity key and clears the agreement key unless a new one is supplied, and keeps the
   registration lock.
7. **`Register` ignores the caller's `RegistrationLock`** and the primary's `DeviceID`; `AddDevice` ignores `DeviceID`.
8. **Deleted accounts' phone can re-register** as a brand-new account; `account_deletions` is only an audit/idempotency
   record consulted by the auth layer.
9. **`AddPasskey` conflict is global** (any account, either table) but `Register` does not check `account_passkeys`.
10. **Last-resort PQ key is never consumed**; one-time PQ and last-resort keys share a key-id namespace in PG.
11. **Key ids are `integer` in PG**: > 2^31−1 is an opaque 500-class error, not `ErrInvalidInput`.
12. **`PreKeyCounts` never fails for unknown devices** (zeros) whereas `TakeBundle` returns `ErrNotFound`.
13. **Signed-prekey "current" = newest `created_at`, ties broken by higher `key_id`**; re-uploading an old id makes it current again.
14. **`ErrIdentityKey` is dead code**; don't route anything to it.
15. **base64 leniency**: trailing-bit leniency, CR/LF skipping and unlimited trailing `=` must be reproduced for
   `httpx.Bytes`; standard library base64 decoders in Rust are strict by default.
16. **Encoder output ends with `\n`** for `WriteJSON`/`WriteError`/`/readyz`, but **not** for `/healthz` and
    `assetlinks.json`.
17. **HTML escaping** in `WriteJSON` (`\u003c` etc.) differs from serde_json's default output.
18. **JSON field names match case-insensitively** in Go; serde is case-sensitive. Decide deliberately (a strict Rust
    server would reject `{"PHONE":…}` that Go accepts; the Android client always sends exact names).
19. **Trailing `}`/`]` after a JSON body is accepted** by `DecodeJSON` (quirk of `dec.More()`).
20. **`RejectDotSegments` uses the decoded path**: `%2e%2e` is rejected with 400, `//` is not (it becomes a 301 from the mux).
21. **`Alt-Svc` uses the bound UDP port and is appended, not set**; it is absent on HTTP/3 responses and absent until
    the QUIC listener is up.
22. **0-RTT is disabled server-side** although the Android client enables it.
23. **Dev TLS certificate is regenerated every start** (pins break; 90-day validity, backdated 1 h).
24. **Random development secrets**: without `AETHER_PHONE_PEPPER` a restart changes every phone hash and the OPRF
    discovery key — with a persistent PostgreSQL this silently orphans all accounts' phone lookups. Without
    `AETHER_JWT_SEED` every restart invalidates all access tokens; without `AETHER_URL_SIGNING_KEY` all signed media URLs.
25. **Different secret encodings**: pepper/URL key/webhook secret/JWT seed are std base64 (padded), TURN and LiveKit
    secrets are raw strings.
26. **`/readyz` exposes backend error strings** in its JSON body (information leak in Go; clients only use the status).
27. **Enqueue to a missing device is silently dropped**, and duplicates keep the first payload — callers count
    "queued" as `len(devices)` regardless.
28. **Media completion ≠ size check**: `completed_at` is set when all chunk indexes exist, even if
    `received != total_size`; the service is responsible for size validation per chunk.
29. **`Pending` in PG doesn't return `ExpiresAt`**; nothing downstream needs it.
30. **Schema-only tables** (`groups`, `group_members`, `channels`, `channel_subscribers`, `stories`, `users.encrypted_profile`,
    `verification_sessions.verified`) must exist for the Go tests and for a drop-in on an existing DB, but no code
    path uses them.

---

## 16. Open questions for the port

1. Storage engine: if the Rust server must run against an existing Aether PostgreSQL (true drop-in), it must reuse
   these migrations verbatim and the `schema_migrations`/advisory-lock protocol (§4). If it uses an embedded engine,
   data migration from PG is out of scope of this contract — confirm which.
2. Should the Rust port add a sweeper (recommended) and, for media, accept 404 instead of 410 for long-expired uploads?
3. Seq visibility: PG's identity column can expose seq N before N−1 commits under concurrent enqueues; the Rust
   engine should be strictly ordered (§5.11) — confirm that tightening is acceptable (it is invisible to correct clients).
4. Key-id range: keep PG's signed-32-bit limit (reject > 2^31−1 with `ErrInvalidInput` → 400) or accept full `u32`?
   Check what range the Android client generates.
5. Go JSON leniencies (case-insensitive keys, trailing `}`): replicate or tighten? Tightening is safe for the Android
   client (exact field names) but not strictly "byte-for-byte".
6. HTTP/2 extended CONNECT (RFC 8441) for WebSockets over h2 is a Go-runtime detail not configured here; covered by
   the relay contract.
