# 02 — Account management (registration lock, account passkeys, companion linking, history relay, account deletion)

Status: normative contract for the Rust port. Derived by reading the Go gateway at commit `3370a27`; every
observable behaviour below was also checked by running the Go handlers. The probes ran against a scratch copy of
`backend/`, and the outputs are quoted in §10.

The Android client (`core/sync/.../account/AccountApi.kt`, `core/sync/.../history/HistoryTransports.kt`,
`feature/auth`, `feature/settings`) must keep working unchanged.

## 0. Scope and sources

| Concern | Go source (repo-relative) |
|---|---|
| Registration lock, account passkeys, added-passkey recovery | `backend/internal/auth/account.go` |
| Link code, provisioning envelope, companion link | `backend/internal/auth/linking.go` (logic), `backend/internal/auth/http.go` (routes) |
| History-transfer relay | `backend/internal/auth/history.go` (logic), `backend/internal/auth/http.go` (routes) |
| Account deletion (in-app and web), hooks, audit | `backend/internal/auth/deletion.go`, `backend/internal/auth/deletion_http.go` |
| Static web deletion page | `backend/internal/auth/web/delete.html`, `delete.js`, `delete.css` (embedded with `//go:embed`) |
| Shared helpers used here | `backend/internal/auth/service.go` (errors, constants, `nonce()`, OTP sessions), `phone.go` (E.164, limiter, code hash), `http.go` (`WriteServiceError`, `BearerToken`, `Middleware`), `backend/internal/httpx/httpx.go` |
| Storage | `backend/internal/store/store.go` (interface), `store/postgres/accounts.go` (normative SQL), `store/memory/memory.go`, migrations `0002`, `0004`, `0007`, `0008`, `0009` |
| Deletion hooks wiring | `backend/internal/app/app.go` (`SetDeletionHooks(a.Relay, a.Media, backups)`), `media/tus.go` `PurgeAccount`, `backup/backup.go` `PurgeAccount`, `relay/relay.go` `RevokeSessions` |
| Tests | `backend/internal/auth/{account,linking,history,deletion}_test.go`, helpers in `auth_test.go`; `backend/internal/app/{app,deletion}_test.go`; store conformance `backend/internal/store/storetest/storetest.go` (`AccountSecurity`, `AccountDeletion`, challenge cases) |

These topics are owned by other contract documents and only referenced here: token issuance and verification (EdDSA
JWT, `dkf` key fingerprint), `/v1/auth/*` registration, WebAuthn verification internals, E.164 normalisation, OTP
sender webhook, relay WebSocket framing, media/tus, backup objects, and the server-level HTTP stack (TLS, HTTP/3,
`Alt-Svc`, timeouts).

---

## 1. Conventions shared by every route in this document

### 1.1 Authentication (`authed` = `Service.Middleware`)

* Token extraction (`BearerToken`):
  1. If the `Authorization` header is longer than 7 bytes and its first 7 bytes equal `"bearer "` (ASCII
     case-insensitive), the token is `TrimSpace(h[7:])`.
  2. Otherwise the token is the `access_token` query parameter, and an empty string when that is absent. This also
     applies when an `Authorization` header is present but is not Bearer.
* `Authenticate(token)` does three checks: the JWT verifies, the device row `(sub, dev)` exists, and
  `KeyFingerprint(device.auth_key)` equals the `dkf` claim (constant-time compare). The token details are in the
  auth-core contract.
* Failure response for every `authed` route, and for `DELETE /v1/account` when the token is not a retry (§4.17):
  * Status `401`.
  * Header `WWW-Authenticate: Bearer realm="aether"`.
  * Body `{"code":"unauthorized","message":"missing or invalid access token"}\n`.
* The principal is `(UserID ulid.ID, DeviceID uint8)`. "Primary" means `DeviceID == store.PrimaryDevice` (`1`). The
  companion devices are `2..6`.
* Authentication always runs before the request body or path parameters are parsed. Example: an anonymous
  `PUT /v1/history/<bad>/x` answers 401, not 400.

### 1.2 JSON request bodies (`httpx.DecodeJSON`)

```go
const MaxJSONBody = 64 << 10
dec := json.NewDecoder(http.MaxBytesReader(w, r.Body, MaxJSONBody))
dec.DisallowUnknownFields()
if err := dec.Decode(v); err != nil { return err }
if dec.More() { return errors.New("trailing data after JSON body") }
```

Every decode failure answers `400 {"code":"invalid","message":<err.Error()>}`. Exact Go semantics, all verified by
probing:

| Input | Go behaviour | Message (Go text) |
|---|---|---|
| Empty body | error | `EOF` |
| Body > 65536 bytes (65536 is accepted) | error | `http: request body too large` |
| Unknown key | error | `json: unknown field "x"` |
| Second JSON value after the first (`{..} {}`, `{..}x`, `{..}garbage`) | error | `trailing data after JSON body` |
| Trailing `}` or `]` after the object (`{"phone":"x"}}`) | **accepted**, because `More()` is false before `]`/`}` | — |
| Whitespace before or after the object | accepted | — |
| Body `null` | **accepted**, all fields keep their zero value | — |
| Body `[]` or `"x"` | error | `json: cannot unmarshal array into Go value of type struct {...}` |
| Wrong JSON type for a field | error | e.g. `json: cannot unmarshal number into Go struct field .token of type string` |
| Negative or too large `registration_id` (uint32) | error | `json: cannot unmarshal number -5 into Go struct field .registrationBody.registration_id of type uint32` |
| Key case differs (`{"TOKEN":...}`, `{"Phone":...}`) | **accepted**: Go matches keys case-insensitively | — |
| Duplicate key (`{"phone":"x","PHONE":"y"}`) | accepted, the **last** value wins | — |
| `"field": null` for a string | accepted, the value stays `""` | — |
| `"field": null` for an `httpx.Bytes` field | accepted, the value becomes **empty non-nil** bytes (`UnmarshalJSON("null")` runs and decodes `""`) | — |
| Field absent for an `httpx.Bytes` field | the value stays **nil** | — |
| Field absent for a `uint32` field | `0` | — |
| Request `Content-Type` | **ignored**. No content type is required; `text/plain` and absent are both accepted. | — |

Rust requirements:
* Do **not** use `axum::Json` or any extractor that checks `Content-Type`. Read at most 65536 bytes, and answer 400
  `invalid` with the message `http: request body too large` beyond that.
* Use `deny_unknown_fields`.
* Treat `null` as the zero value.
* Distinguish *absent* from *present-but-empty* only where noted. That only matters for `credential_id` in §4.5.
* Case-insensitive keys, duplicate keys, and trailing `}`/`]` are Go accidents that the Android client never
  produces. Reproducing them is optional, and they are listed as gotchas in §11.
* JSON error **messages** for malformed bodies are Go-specific. Match the `code` (`invalid`) and the status. Copy the
  message texts listed above where it is cheap.

### 1.3 Binary fields in JSON (`httpx.Bytes`)

```go
// Bytes is a []byte that marshals as standard base64 and unmarshals standard or URL-safe base64, padded or
// not (WebAuthn clients use unpadded base64url).
type Bytes []byte
func DecodeBase64(s string) ([]byte, error) {
	s = strings.TrimRight(s, "=")
	if strings.ContainsAny(s, "-_") {
		return base64.RawURLEncoding.DecodeString(s)
	}
	return base64.RawStdEncoding.DecodeString(s)
}
```

**Encoding (responses):** standard alphabet with `=` padding (`base64.StdEncoding`). A 32-byte value becomes
44 characters ending in `=`.

**Decoding (requests), the exact algorithm:**
1. Strip **every** trailing `=`. Any number is accepted: `"AA==="` decodes to `00`.
2. If the remaining string contains `-` or `_`, use the URL-safe alphabet. Otherwise use the standard alphabet. Mixing
   alphabets is an error: `"+_8B"` gives `illegal base64 data at input byte 0`.
3. Decode with **no padding**:
   * `len % 4 == 1` is an error.
   * An `=` that is not trailing is an error.
   * `\r` and `\n` anywhere in the string are **skipped**: `"AA\nAA"` decodes to `000000`.
   * **Non-zero trailing bits are accepted**: `"AB"` decodes to `00`. Go's encodings are non-strict.
4. `""` and `null` decode to empty bytes.

Rust: use `base64::engine::GeneralPurpose` with `DecodePaddingMode::RequireNone` and
`.with_decode_allow_trailing_bits(true)` for both alphabets. Strip trailing `=` first, and remove `\r`/`\n` before
decoding. The error message text is Go's `illegal base64 data at input byte N`. It goes into the 400 body
`{"code":"invalid","message":...}`, and the exact `N` is not relied upon.

Test vectors (pinned by `TestBytesAcceptsEveryBase64Flavor`): `"+/8B"` and `"-_8B"` both decode to `fb ff 01`, and
`fb ff 01` encodes to `"+/8B"`.

### 1.4 Base64 in URL path segments, which differs per route

Path values are percent-decoded before use, as with Go `r.PathValue`. `%6Danifest` is equivalent to `manifest`.

| Route segment | Decoder | Padding | Alphabet | Required decoded length | Error status/message |
|---|---|---|---|---|---|
| `/v1/account/passkeys/{credential}` | `httpx.DecodeBase64` (§1.3) | optional (trailing `=` stripped) | std or url | ≥ 1 | 400 `auth: invalid request` |
| `/v1/provisioning/{id}` (PUT and GET) | `base64.RawURLEncoding` | **forbidden**: `...==` gives 400 | url only | 16 | 400 `auth: invalid request` for a decode failure, length rules in §4.10 and §4.11 |
| `/v1/history/{transfer}/...` | `base64.RawURLEncoding` | **forbidden** | url only | 16 | 400 `auth: invalid request` for a decode failure, `auth: invalid request: history chunk address` for a bad length |

The raw-URL decoders skip `\r`/`\n` and accept non-zero trailing bits, as in §1.3. The Android client always sends
URL-safe base64 without padding (`Base64.getUrlEncoder().withoutPadding()`). Example: 16 bytes of `0x07` is
`BwcHBwcHBwcHBwcHBwcHBw` (22 characters).

### 1.5 Response format

* JSON responses (`httpx.WriteJSON`):
  * Headers are exactly `Content-Type: application/json` (no charset) and `Cache-Control: no-store`, plus Go defaults
    (`Date`, plus `Content-Length` or chunked encoding).
  * The body is `json.Encoder.Encode(v)`, so it is **followed by a single `\n`**.
  * Objects built from `map[string]any` are emitted with **keys sorted lexicographically**.
  * Objects built from structs keep **declaration order**.
  * Go escapes `<`, `>`, `&`, U+2028 and U+2029 in strings as `\u003c` and so on. This is only relevant to error
    messages.
* Error body (`httpx.Error`):

  ```go
  type Error struct {
  	Code    string `json:"code"`
  	Message string `json:"message"`
  }
  ```

  It is serialized as `{"code":"…","message":"…"}\n`.
* `204` responses have no body and no `Content-Type` or `Cache-Control` header.
* Raw-bytes responses (history GET) have `Content-Type: application/octet-stream` and **no** `Cache-Control`.

### 1.6 Error mapping (`WriteServiceError`, verbatim order: the first match wins)

| Condition (`errors.Is`) | Status | `code` | `message` |
|---|---|---|---|
| `ErrBadPhone`, `ErrInvalid`, `store.ErrInvalidInput` | 400 | `invalid` | `err.Error()`: the full wrapped text, e.g. `auth: invalid request: provisioning envelope` |
| `ErrBadCode` | 401 | `bad_code` | `wrong or expired code` |
| `ErrUnauthorized`, `ErrBadSignature` | 401 | `unauthorized` | `authentication failed` (constant, never the wrapped text) |
| `ErrIdentityMatch` | 409 | `identity_mismatch` | `err.Error()` = `auth: identity key does not match the registered identity` |
| `ErrRegistrationLocked` | 423 | `registration_locked` | `two-step verification PIN required` |
| `ErrForbidden` | 403 | `forbidden` | `not allowed for this device` |
| `ErrTooManyAttempts`, `ErrRateLimited` | 429 | `rate_limited` | `err.Error()`: `auth: too many attempts` or `auth: rate limited` |
| `ErrOTPUnavailable` | 503 | `otp_unavailable` | `err.Error()` = `auth: no OTP delivery configured` |
| `store.ErrNotFound` | 404 | `not_found` | `not found` |
| `store.ErrConflict` | 409 | `conflict` | `already exists` |
| `store.ErrDeviceLimit` | 409 | `device_limit` | `at most 5 companion devices` |
| anything else | 500 | `internal` | `internal error` |

Error values (verbatim):

```go
ErrInvalid       = errors.New("auth: invalid request")
ErrUnauthorized  = errors.New("auth: unauthorized")
ErrForbidden     = errors.New("auth: forbidden")
ErrBadSignature  = errors.New("auth: signature verification failed")
ErrIdentityMatch = errors.New("auth: identity key does not match the registered identity")
ErrBadPhone        = errors.New("auth: phone number must be E.164 (+ and 8-15 digits)")
ErrOTPUnavailable  = errors.New("auth: no OTP delivery configured")
ErrBadCode         = errors.New("auth: wrong or expired code")
ErrTooManyAttempts = errors.New("auth: too many attempts")
ErrRateLimited     = errors.New("auth: rate limited")
var ErrRegistrationLocked = errors.New("auth: account is protected by a registration lock")
// store
ErrNotFound     = errors.New("store: not found")
ErrConflict     = errors.New("store: conflict")
ErrDeviceLimit  = errors.New("store: companion device limit reached")
ErrInvalidInput = errors.New("store: invalid input")
```

Wrapped `ErrInvalid` messages produced in this subsystem are exactly these four:
* `auth: invalid request: provisioning envelope`
* `auth: invalid request: history chunk address`
* `auth: invalid request: history chunk size`
* `auth: invalid request: device name too long` / `auth: invalid request: auth key must be 32 bytes` /
  `auth: invalid request: registration id`. These three come from `DeviceRegistration.validate`.

The plain `auth: invalid request` is used everywhere else.

The client only consumes `code` (`ApiException.errorCode`). It reads `Retry-After` when present, but the Go server
**never** sends `Retry-After` on these routes.

### 1.7 Router behaviour (Go 1.22+ `http.ServeMux`, wrapped in `httpx.RejectDotSegments`)

* Unknown path: `404`, `Content-Type: text/plain; charset=utf-8`, `X-Content-Type-Options: nosniff`, body
  `404 page not found\n`.
* Known path but wrong method: `405`, the same content type and nosniff headers, body `Method Not Allowed\n`, and an
  `Allow` header listing the methods alphabetically. Examples:
  * `GET /v1/account/registration-lock` gives `Allow: DELETE, PUT`.
  * `POST /account/delete` gives `Allow: GET, HEAD`.
  * `GET /v1/history/{t}` gives `Allow: DELETE`.
  * `DELETE /v1/history/{t}/{i}` gives `Allow: GET, HEAD, PUT`.
  * `GET /v1/account` gives `Allow: DELETE`.
* **A `GET` pattern also serves `HEAD`, and the handler runs with all its side effects.** A `HEAD` on
  `GET /v1/provisioning/{id}` therefore **consumes** the envelope. axum also routes HEAD to GET handlers, which keeps
  the behaviour identical.
* Trailing slash: `/account/delete/` and `/v1/history/<t>/` give 404 (text body).
* Any decoded path segment equal to `.` or `..` gives `400 {"code":"invalid_path","message":"path must not contain dot segments"}`
  before routing. Example: `/v1/provisioning/%2E%2E`.

### 1.8 Time and expiry conventions

* Clock: `s.cfg.Now()`, which is `time.Now()` in production. Tests inject a clock. In production the zone is UTC
  (distroless image without `/etc/localtime`).
* Expiry is evaluated as **expired iff `now >= expires_at`** (`!now.Before(expiresAt)`). This applies to challenges,
  provisioning envelopes, verification sessions and history chunks (history GET uses `expires_at > now`).
* JSON timestamps (`time.Time.MarshalJSON`) are RFC 3339 with nanoseconds and **trailing zeros trimmed**:
  * `2026-12-20T02:41:00.12Z`
  * `2026-12-20T02:41:00Z` (no fraction at all when the fraction is zero)
  * The zone is `Z` for UTC.

  Precision is nanoseconds when the value comes from the clock (the passkeys/finish response). It is microseconds
  when read back from PostgreSQL (the passkeys list). chrono's `SecondsFormat::AutoSi` (0/3/6/9 digits) is **not**
  identical, so trim the zeros manually. The Android client stores the string and parses it with `Instant.parse`,
  so any RFC 3339 instant works functionally.
* `expires_in` fields are `int(ttl.Seconds())`: `120` or `600`.

---

## 2. Constants (verbatim)

```go
// account.go
const registrationLockTokenSize = 32

// linking.go
const (
	linkTTL             = 10 * time.Minute
	provisioningIDBytes = 16
	maxEnvelopeBytes    = 16 * 1024
)

// history.go
const (
	historyTTL       = 24 * time.Hour
	historyIDBytes   = 16
	maxHistoryChunk  = 1 << 20
	maxHistoryChunks = 4096
)

// service.go
const (
	otpTTL         = 10 * time.Minute
	otpMaxAttempts = 5
	challengeTTL   = 2 * time.Minute
	nonceSize      = 32
	signatureSize    = ed25519.SignatureSize // 64
)
// NewService: otpRate: newLimiter(30 * time.Second), deleteLockRate: newLimiter(30 * time.Second)

// deletion.go
var deletionDomain = []byte("AETHER-DELETE-V1")
// service.go
var deleteCodeDomain = []byte("AETHER-DELETE-OTP-V1")
// deletion.go auditRef
sha256.Sum256(append([]byte("AETHER-AUDIT-REF-V1"), user[:]...))

// deletion_http.go
const deletionPageCSP = "default-src 'none'; script-src 'self'; style-src 'self'; connect-src 'self'; " +
	"img-src 'none'; form-action 'none'; frame-ancestors 'none'; base-uri 'none'"

// store.go
const MaxDevices = 6
const PrimaryDevice uint8 = 1
PurposeDevice        ChallengePurpose = "device"
PurposePasskey       ChallengePurpose = "passkey"
PurposePasskeyAdd    ChallengePurpose = "passkey-add"
PurposeLink          ChallengePurpose = "link"
PurposeAccountDelete ChallengePurpose = "account-delete"
DeletedInApp DeletionChannel = 1
DeletedOnWeb DeletionChannel = 2

// relay.go (revocation marker)
var revokeMarker = ulid.ID{0xff × 16}

// httpx
const MaxJSONBody = 64 << 10
```

| Derived value | Value |
|---|---|
| Nonce / link code / challenge length | 32 random bytes from the crypto RNG (`crypto/rand`) |
| Encoded nonce (std, padded) | 44 characters |
| Encoded passkey challenge (url, no padding) | 43 characters |
| Encoded `user_handle` (url, no padding, 16 bytes) | 22 characters |
| Provisioning envelope | 1 ..= 16384 bytes |
| History chunk | 1 ..= 1048576 bytes |
| History index | -1 (manifest) ..= 4095 |
| Encrypted device name | ≤ 512 bytes |
| Registration id | 1 ..= 2147483647 |
| Companion device ids | 2..6, the lowest free id is assigned |
| Limiter map prune threshold | when `len(last) > 100_000`, entries with `now - t >= interval` are dropped |

---

## 3. Storage model (PostgreSQL is normative)

### 3.1 Tables touched

```sql
-- 0001 users (relevant columns) + 0004
users(id bytea PK CHECK (octet_length(id)=16),
      phone_hash bytea UNIQUE CHECK (phone_hash IS NULL OR octet_length(phone_hash)=32),
      passkey_credential_id bytea UNIQUE, passkey_public_key bytea, passkey_sign_count bigint NOT NULL DEFAULT 0,
      encrypted_profile bytea, created_at timestamptz NOT NULL DEFAULT now(),
      registration_lock bytea CHECK (registration_lock IS NULL OR octet_length(registration_lock) = 32),
      CHECK (phone_hash IS NOT NULL OR passkey_credential_id IS NOT NULL))
-- 0004
account_passkeys(credential_id bytea PRIMARY KEY CHECK (octet_length(credential_id) BETWEEN 1 AND 1023),
                 user_id bytea NOT NULL REFERENCES users (id) ON DELETE CASCADE,
                 public_key bytea NOT NULL, sign_count bigint NOT NULL DEFAULT 0,
                 created_at timestamptz NOT NULL DEFAULT now(), last_used_at timestamptz)
INDEX account_passkeys_user ON account_passkeys (user_id, created_at)
-- 0002 + 0007 + 0009
auth_challenges(nonce bytea PRIMARY KEY CHECK (octet_length(nonce) = 32),
                purpose text NOT NULL CHECK (purpose IN ('device','passkey','passkey-add','link','account-delete')),
                user_id bytea, device_id smallint, expires_at timestamptz NOT NULL)   -- NO foreign key
-- 0007
provisioning_envelopes(id bytea PRIMARY KEY CHECK (length(id) = 16),
                       envelope bytea NOT NULL CHECK (length(envelope) <= 16384),
                       expires_at timestamptz NOT NULL)                              -- NOT tied to a user
-- 0008
history_chunks(user_id bytea NOT NULL REFERENCES users (id) ON DELETE CASCADE,
               transfer_id bytea NOT NULL CHECK (length(transfer_id) = 16),
               idx integer NOT NULL CHECK (idx BETWEEN -1 AND 4095),
               data bytea NOT NULL CHECK (length(data) <= 1048576),
               expires_at timestamptz NOT NULL,
               PRIMARY KEY (user_id, transfer_id, idx))
-- 0009
account_deletions(user_id bytea PRIMARY KEY CHECK (octet_length(user_id) = 16),
                  channel smallint NOT NULL CHECK (channel IN (1, 2)),
                  deleted_at timestamptz NOT NULL)
ALTER TABLE groups ... created_by ... REFERENCES users (id) ON DELETE SET NULL   -- groups outlive their creator
-- 0002
verification_sessions(id bytea PK 16, phone_hash bytea 32, code_hash bytea 32, attempts smallint DEFAULT 0,
                      verified boolean DEFAULT false /* unused */, created_at, expires_at, discovery_bucket, discovery_tag)
```

These tables cascade from `users`: `devices`, which in turn cascades to prekeys, mailboxes and push columns,
`identity_keys`, `account_passkeys`, the username table, the discovery entry, `history_chunks`, media rows, channel
membership and stories.

### 3.2 Store operations and their atomicity

| Operation | Normative semantics |
|---|---|
| `PutChallenge(c)` | `INSERT INTO auth_challenges (nonce, purpose, user_id, device_id, expires_at)`. `user_id` is NULL when it is the zero ULID. `device_id` is NULL when it is 0. A duplicate nonce gives `ErrConflict`, which never happens in practice with 32 random bytes. |
| `TakeChallenge(nonce, now)` | **Atomic single use**: `DELETE FROM auth_challenges WHERE nonce=$1 RETURNING purpose,user_id,device_id,expires_at`. No row gives `ErrNotFound`. A row that is **expired is still deleted** and also gives `ErrNotFound`. The caller checks purpose, user and device **after** the row has been consumed. |
| `SetRegistrationLock(user, hash or nil)` | `UPDATE users SET registration_lock=$2 WHERE id=$1`. 0 rows gives `ErrNotFound`. |
| `AddPasskey(p)` | Empty credential id or public key gives `ErrInvalidInput`. One transaction: `SELECT EXISTS(users id FOR UPDATE)`, false gives `ErrNotFound`. Then if `users.passkey_credential_id = cred` gives `ErrConflict`. Then `INSERT account_passkeys(...)`, where a PK violation (23505) gives `ErrConflict`. `created_at` is the value passed in (the app clock). |
| `ListPasskeys(user)` | `ORDER BY created_at, credential_id` (oldest first, ties broken by bytewise credential id). |
| `RemovePasskey(user, cred)` | `DELETE ... WHERE user_id=$1 AND credential_id=$2`. 0 rows gives `ErrNotFound`, which covers another account's credential and the registration passkey. |
| `TouchPasskey(user, cred, count, at)` | Updates `sign_count` and `last_used_at`. 0 rows gives `ErrNotFound`. |
| `PutProvisioning(id, env, exp)` | First `DELETE FROM provisioning_envelopes WHERE expires_at <= now()` (DB clock, **all** ids). Then `INSERT`, where a live duplicate id gives `ErrConflict`. The two statements are not in one transaction. |
| `TakeProvisioning(id, now)` | **Atomic single use**: `DELETE ... WHERE id=$1 RETURNING envelope, expires_at`. No row gives `ErrNotFound`. An expired row is deleted and gives `ErrNotFound`. |
| `PutHistoryChunk(user, t, i, data, exp)` | First `DELETE FROM history_chunks WHERE expires_at <= now()` (global). Then an upsert: `ON CONFLICT (user_id, transfer_id, idx) DO UPDATE SET data=EXCLUDED.data, expires_at=EXCLUDED.expires_at`. Re-putting an index replaces the data **and refreshes the TTL**. |
| `GetHistoryChunk(user, t, i, now)` | `SELECT data ... WHERE user_id AND transfer_id AND idx AND expires_at > $now`. No row gives `ErrNotFound`. Rows are scoped by account, so another account gets `ErrNotFound`. |
| `DeleteHistory(user, t)` | Deletes every index of the transfer. Always succeeds, even when there is nothing to delete. |
| `AddDevice(d)` | One transaction: lock the user row (`SELECT 1 FROM users WHERE id=$1 FOR UPDATE`, no row gives `ErrNotFound`). Pick `min(g)` for g in `2..6` not present, none gives `ErrDeviceLimit`. Then insert. |
| `DeleteAccount(d)` | One transaction: `DELETE FROM users WHERE id=$1` (0 rows gives `ErrNotFound` and the transaction aborts). Then `DELETE FROM auth_challenges WHERE user_id=$1`, which covers link codes and passkey-add, device and delete challenges. Then `INSERT INTO account_deletions (user_id, channel, deleted_at) VALUES (...) ON CONFLICT (user_id) DO NOTHING`. |
| `AccountDeletion(user)` | `SELECT channel, deleted_at FROM account_deletions WHERE user_id=$1`. No row gives `ErrNotFound`. |
| Verification sessions | `BumpVerificationAttempts` is `UPDATE ... SET attempts = attempts + 1 ... RETURNING attempts`, which is atomic. `DeleteVerification` never fails on a missing row. |

Divergences in the in-memory store (`store/memory`), which the Rust port should **not** copy:
* `PutProvisioning` returns `ErrConflict` even when the existing envelope has expired, because it has no cleanup step.
* The deletion record map is overwritten instead of `DO NOTHING`. This is unreachable, because a second delete
  returns `ErrNotFound` first.

**What deletion does not remove:**
* Provisioning envelopes. They have no owner and expire within 10 minutes.
* Verification sessions. They are keyed by phone hash and expire within 10 minutes.
* Rate-limiter entries.
* Objects outside the DB are handled by the purgers (§5.2).

---

## 4. Routes

Summary:

| # | Method and path | Auth | Who | Success |
|---|---|---|---|---|
| 4.1 | `PUT /v1/account/registration-lock` | bearer | primary (see the order of checks) | 204 |
| 4.2 | `DELETE /v1/account/registration-lock` | bearer | primary | 204 |
| 4.4 | `POST /v1/account/passkeys/start` | bearer | primary | 200 JSON |
| 4.5 | `POST /v1/account/passkeys/finish` | bearer | **any device of the account** | 201 JSON |
| 4.6 | `GET /v1/account/passkeys` | bearer | any device | 200 JSON |
| 4.7 | `DELETE /v1/account/passkeys/{credential}` | bearer | primary | 204 |
| 4.9 | `POST /v1/devices/link-code` | bearer | primary | 200 JSON |
| 4.10 | `PUT /v1/provisioning/{id}` | bearer | primary | 204 |
| 4.11 | `GET /v1/provisioning/{id}` | **anonymous** | the 128-bit id is the capability | 200 JSON |
| 4.12 | `POST /v1/devices/link` | **anonymous** | the link code is the capability | 201 JSON |
| 4.13 | `PUT /v1/history/{transfer}/{index}` | bearer | any device | 204 |
| 4.14 | `GET /v1/history/{transfer}/{index}` | bearer | any device | 200 raw bytes |
| 4.15 | `DELETE /v1/history/{transfer}` | bearer | any device | 204 |
| 4.16 | `POST /v1/account/delete/challenge` | bearer | primary | 200 JSON |
| 4.17 | `DELETE /v1/account` | bearer, checked **inline, not via middleware** | primary | 204 |
| 4.18 | `POST /v1/account/delete/web/start` | anonymous | — | 200 JSON |
| 4.19 | `POST /v1/account/delete/web/confirm` | anonymous | — | 204 |
| 4.20 | `GET /account/delete`, `GET /account/delete/delete.js`, `GET /account/delete/delete.css` (+HEAD) | anonymous | — | 200 static |

Routes that do not parse a body ignore it completely, whatever the body contains. These are 4.2, 4.4, 4.6, 4.7, 4.9,
4.11, 4.14, 4.15 and 4.16. The Android client sends `{}` to 4.4, 4.9 and 4.16.

Each "Processing order" list below is normative: the **first** failing step decides the response.

### 4.1 `PUT /v1/account/registration-lock`

Request body:
```go
var body struct {
	Token httpx.Bytes `json:"token"`
}
```
The client sends `{"token":"<std b64 of 32 bytes>"}`. The token is the PIN-derived Two-Step Verification token:
Argon2id followed by HKDF, computed on the client (`core/crypto/.../twostep/RegistrationLockKey.kt`). The server
never derives it.

Processing order:
1. Authentication (§1.1). Failure gives 401.
2. `DecodeJSON`. Failure gives 400 `invalid`, with the Go message.
3. `len(token) == 0` (absent, `""` or `null`) gives 400 `invalid` `auth: invalid request`. This check runs **before**
   the primary check, so a companion sending an empty token gets 400, not 403.
4. `principal.DeviceID != 1` gives 403 `forbidden`.
5. `len(token) != 32` gives 400 `invalid` `auth: invalid request`.
6. `users.registration_lock = SHA-256(token)` (32 bytes). An unknown user gives 404 `not_found`. Any other error gives
   500.
7. `204`.

Semantics:
* This **replaces** any existing lock without asking for the old token. Possession of the primary device's token is
  the only authorization.
* The operation is idempotent.
* The lock survives phone re-registration and passkey recovery, because `Register` copies `existing.RegistrationLock`.

### 4.2 `DELETE /v1/account/registration-lock`

Processing order:
1. Authentication. Failure gives 401.
2. A non-primary device gives 403.
3. `registration_lock = NULL`. An unknown user gives 404.
4. `204`.

Clearing an account with no lock also gives 204.

### 4.3 Lock enforcement during phone re-registration (inside `POST /v1/auth/phone/verify`)

`checkRegistrationLock(phoneHash, token)` runs **after** the OTP session has been consumed. A wrong PIN therefore
costs a fresh SMS.

1. No user has `phone_hash`: pass, because the number is new.
2. `len(user.registration_lock) == 0`: pass.
3. `len(token) != 32` or `ConstantTimeCompare(SHA-256(token), lock) != 1` gives `ErrRegistrationLocked`, which is
   423 `registration_locked` `two-step verification PIN required`.

The token comes from the request field `registration_lock` (`httpx.Bytes`, `omitempty`). There is **no** extra rate
limiter on this path; the OTP limits are the throttle.

Passkey recovery (§4.8) **does not** check the registration lock.

**Idle accounts (Rust gateway only):** when the token is missing or wrong but no device of the account has signed in or
been connected to the relay for 7 days, the SMS code alone registers, the lock is removed and, as on any registration
without the PIN, added passkeys are removed.

### 4.4 `POST /v1/account/passkeys/start`

Processing order:
1. Authentication. Failure gives 401.
2. A non-primary device gives 403.
3. Generate `nonce = 32 random bytes`. Then `PutChallenge{Nonce: nonce, Purpose: "passkey-add", UserID: principal.UserID, DeviceID: 0 (NULL), ExpiresAt: now + 2m}`.
   A store error gives 500.
4. `200`, with the body built from a `map[string]any`, so the keys are sorted:
   ```json
   {"challenge":"<base64url-nopad(nonce), 43 chars>","rp_id":"<RP ID, e.g. aether.local>","user_handle":"<base64url-nopad(user id 16 bytes), 22 chars>","user_id":"<ULID 26 chars>"}
   ```
   The response does **not** contain `expires_in`.

   Example (probe):
   `{"challenge":"VoR4N4j8j07psqjwPYEDhJKXWngOhZzH9bSJffejF1M","rp_id":"aether.local","user_handle":"AaKRWJtZfZ6nm5lcHZdG-Q","user_id":"01MA8NH6TSFPFAF6WSBGESEHQS"}\n`

### 4.5 `POST /v1/account/passkeys/finish`

Request body:
```go
var body struct {
	Challenge         httpx.Bytes `json:"challenge"`
	CredentialID      httpx.Bytes `json:"credential_id"`
	ClientDataJSON    httpx.Bytes `json:"client_data_json"`
	AttestationObject httpx.Bytes `json:"attestation_object"`
}
```

Processing order:
1. Authentication. Failure gives 401. **There is no primary-device check.** A companion can finish a ceremony that the
   primary started, as long as the challenge belongs to the same account.
2. `DecodeJSON`. Failure gives 400.
3. `TakeChallenge(challenge, now)`, which consumes the challenge whatever happens next. **Any** error (not found,
   expired, or a DB error), or `purpose != "passkey-add"`, or `challenge.user_id != principal.UserID`, gives 401
   `unauthorized` `authentication failed`. The device id is **not** compared.
4. `RP.VerifyRegistration(challenge, client_data_json, attestation_object, credentialID)`. Failure gives 401. The full
   rules are in the WebAuthn section of the auth-core contract:
   * client data `type == "webauthn.create"`.
   * client data `challenge` decoded with **raw base64url** must equal the challenge (constant-time).
   * The origin is in the configured list.
   * The attestation object (CBOR) has `fmt` in {`none`,`packed`,`android-key`,`android-safetynet`,`apple`}.
     Attestation statements are not verified.
   * authData:
     * at least 37 bytes long
     * rpIdHash = SHA-256(RP ID)
     * flags `UP` (0x01) and `UV` (0x04) are required
     * `AT` (0x40) is required
     * credential id length is 1..1023
   * The COSE key is ES256 (kty 2, alg -7, crv 1, 32-byte x/y, on-curve) or EdDSA (kty 1, alg -8, crv 6, 32-byte x).
   * **Credential id check:** when `credential_id` was **absent** from the JSON (Go nil), the check is skipped. When
     it is present, including `""` or `null`, which become empty non-nil bytes, it must equal the attested credential
     id byte-for-byte. Otherwise the result is 401.
   * The public key is stored as PKIX/SubjectPublicKeyInfo DER, and `SignCount` comes from authData.
5. `AddPasskey{UserID, CredentialID: attested id, PublicKey: DER, SignCount, CreatedAt: now}`. Errors map as follows:
   * The credential is already an added passkey of any account, or the registration passkey of any user: 409
     `conflict` `already exists`.
   * Empty id or key: 400.
   * The user is gone: 404.
   * Anything else: 500.
6. `201`, with a struct body (declaration order):
   ```go
   type passkeyResponse struct {
   	CredentialID httpx.Bytes `json:"credential_id"`
   	CreatedAt    time.Time   `json:"created_at"`
   	LastUsedAt   *time.Time  `json:"last_used_at,omitempty"`
   }
   ```
   The body is `{"credential_id":"<std b64 padded>","created_at":"<RFC3339Nano>"}\n`. `last_used_at` is omitted.
   Probe output, with the memory store and the clock giving nanoseconds and the trailing zero trimmed:
   `{"credential_id":"Y3JlZGVudGlhbC0wMU1BOFA0NjBTWUc0WkRISks5U0Q5SDFaWQ==","created_at":"2026-12-20T02:57:34.74604515Z"}\n`

### 4.6 `GET /v1/account/passkeys`

Processing order:
1. Authentication. Failure gives 401. **Any device** of the account may list.
2. `ListPasskeys(user)`. A store error gives 500.
3. `200` with `{"passkeys":[ passkeyResponse... ]}`:
   * The array is never `null`. An empty list gives `{"passkeys":[]}\n`.
   * The order is `created_at` ascending, then `credential_id` ascending.
   * `last_used_at` is present only after the passkey was used for recovery.
   * Probe output after a recovery:
     `{"passkeys":[{"credential_id":"Y3JlZGVudGlhbC0wMU1BOFA0NjBTWUc0WkRISks5U0Q5SDFaWQ==","created_at":"2026-12-20T02:57:34.74604515Z","last_used_at":"2026-12-20T02:57:34.747345162Z"}]}\n`

Only **added** passkeys are listed. The registration passkey on `users` is not.

### 4.7 `DELETE /v1/account/passkeys/{credential}`

Processing order:
1. Authentication. Failure gives 401.
2. `cred = DecodeBase64(percent-decoded {credential})` using the flexible decoder of §1.3. A decode error or
   `len(cred) == 0` gives 400 `invalid` `auth: invalid request`. Example: `%3D%3D` decodes to `""`, which is empty
   and gives 400. A std-alphabet `/` has to be sent as `%2F`; a raw `/` adds a path segment and gives 404.
3. A non-primary device gives 403.
4. `RemovePasskey(user, cred)`. A missing credential, or one owned by another account, gives 404 `not_found`.
5. `204`.

The client sends `Base64.getUrlEncoder().withoutPadding()`, e.g. `/v1/account/passkeys/___-`.

### 4.8 Recovery with an added passkey (inside `POST /v1/auth/passkey/login/finish`)

The route belongs to auth-core. Its fallback branch is in `account.go`. The outer handler first:
* validates the registration body as primary (`validate(true)`)
* takes the challenge, which must have `purpose == "passkey"` and a zero user id
* looks the credential up as a **registration** passkey (`UserByPasskey`)

Only when that lookup fails does `finishAddedPasskeyLogin` run:
1. `PasskeyByCredential(credential_id)` in `account_passkeys`. Not found gives 401.
2. `RP.VerifyAssertion(challenge, client_data_json, authenticator_data, signature, pk.PublicKey, pk.SignCount)`.
   Failure gives 401. This includes a counter that does not increase, unless both counters are 0.
3. `TouchPasskey(pk.UserID, cred, newCount, now)` sets `sign_count = newCount` and `last_used_at = now`. An error is
   mapped through §1.6.
4. `GetUser(pk.UserID)`, then `Register(User: <the existing user unchanged>, IdentityKey, IdentityAgreement, Primary device)`.
   Register takes the re-registration path:
   * The ULID, `created_at`, **registration lock**, phone hash and registration passkey are kept.
   * **All devices** and, by cascade, their prekeys and mailboxes are deleted.
   * The identity key and agreement are replaced.
   * A new device 1 is inserted.
5. The response is the auth-core `registeredResponse`: `200 {"user_id":"<ULID>","device_id":1}\n`.

Added passkeys and history chunks survive this passkey re-registration. Only devices are wiped. A **phone**
re-registration (§4.3) of an account without a registration lock removes its added passkeys, because the number may
have changed hands.

### 4.9 `POST /v1/devices/link-code`

Processing order:
1. Authentication. Failure gives 401.
2. A non-primary device gives 403.
3. Generate `nonce = 32 random bytes`. Then `PutChallenge{Purpose: "link", UserID: principal.UserID, DeviceID: NULL, ExpiresAt: now + 10m}`.
4. `200`, with the body built from a map: `{"code":"<std b64 padded, 44 chars>","expires_in":600}\n`.

The code is single use: the first `TakeChallenge` consumes it, whatever the outcome. Several codes can be live at
the same time.

### 4.10 `PUT /v1/provisioning/{id}` (the primary parks the sealed envelope)

Request body:
```go
var body struct {
	Envelope httpx.Bytes `json:"envelope"`
}
```

Processing order:
1. Authentication. Failure gives 401.
2. `id = base64.RawURLEncoding.DecodeString(percent-decoded {id})`. A decode error, including any `=` padding, gives
   400 `invalid` `auth: invalid request`.
3. `DecodeJSON`. Failure gives 400.
4. A non-primary device gives 403.
5. `len(id) != 16` **or** `len(envelope) == 0` **or** `len(envelope) > 16384` gives 400 `invalid`
   `auth: invalid request: provisioning envelope`.
6. The store purges expired envelopes globally. It then inserts `(id, envelope, now + 10m)`. A live envelope already
   under this id gives 409 `conflict` `already exists`.
7. `204`.

The envelope is opaque ciphertext: X25519 + AES-GCM, sealed to the companion's QR key. The gateway never inspects
it, and it is **not bound to the parking account**.

### 4.11 `GET /v1/provisioning/{id}` (the companion takes it, anonymously, once)

Processing order:
1. No authentication. A bearer token, if present, is ignored.
2. RawURL-decode `{id}`. Failure gives 400 `invalid` `auth: invalid request`.
3. `len(id) != 16` gives 400 `invalid` `auth: invalid request`, with **no** suffix. This differs from the PUT.
4. `TakeProvisioning(id, now)` atomically deletes and returns the row. Absent gives 404. Expired gives 404, and the
   row is deleted.
5. `200`, with the body built from a map: `{"envelope":"<std b64 padded>"}\n`.

The client polls this route and maps 404 to "not parked yet". `HEAD` also consumes the envelope (§1.7).

### 4.12 `POST /v1/devices/link` (the companion registers itself with the code)

Request body. The registration fields are embedded and flattened, and the order does not matter:
```go
type registrationBody struct {
	IdentityKey                httpx.Bytes `json:"identity_key"`
	IdentityAgreementKey       httpx.Bytes `json:"identity_agreement_key,omitempty"`
	IdentityAgreementSignature httpx.Bytes `json:"identity_agreement_signature,omitempty"`
	AuthKey                    httpx.Bytes `json:"auth_key"`
	RegistrationID             uint32      `json:"registration_id"`
	EncryptedName              httpx.Bytes `json:"encrypted_name,omitempty"`
}
var body struct {
	registrationBody
	Code httpx.Bytes `json:"code"`
}
```

The Android client sends every field: `code`, `identity_key`, `identity_agreement_key` and
`identity_agreement_signature` (possibly `""`), `auth_key`, `registration_id`, and `encrypted_name` when it has one
(`explicitNulls=false` drops it otherwise).

Processing order:
1. No authentication.
2. `DecodeJSON`. Failure gives 400.
3. `validate(primary=false)`. Validation happens **before** the code is consumed, so a malformed body does not burn
   the code. Each failure gives 400 `invalid`:
   * `len(auth_key) != 32` gives `auth: invalid request: auth key must be 32 bytes`.
   * `registration_id == 0 || registration_id > 2147483647` gives `auth: invalid request: registration id`.
   * `len(encrypted_name) > 512` gives `auth: invalid request: device name too long`.
   * `identity_key`, `identity_agreement_key` and `identity_agreement_signature` are **not** validated for companions.
     The agreement fields are accepted and ignored.
4. `TakeChallenge(code, now)`, which consumes the code:
   * `ErrNotFound` (unknown or expired) or `purpose != "link"` gives 401 `unauthorized` `authentication failed`.
   * Any **other** store error gives 500. Contrast §4.5, where every error gives 401.
   * Any other purpose's nonce presented here is consumed and gives 401.
5. **Only if** `len(identity_key) != 0`:
   * Load the account identity key. An error is mapped through §1.6, e.g. a missing identity gives 404.
   * `ConstantTimeCompare(identity, identity_key) != 1` gives 409 `identity_mismatch`
     `auth: identity key does not match the registered identity`.
   * The code has already been consumed by step 4, so the companion must obtain a new one.
   * An absent or empty `identity_key` skips this check entirely.
6. `AddDevice{UserID: code.user_id, AuthKey, RegistrationID, EncryptedName}` assigns the lowest free id in 2..6. All
   taken gives 409 `device_limit` `at most 5 companion devices`. The user is gone gives 404.
7. `201`, with the struct body `registeredResponse` (declaration order):
   ```go
   type registeredResponse struct {
   	UserID   string `json:"user_id"`
   	DeviceID uint8  `json:"device_id"`
   }
   ```
   Example: `{"user_id":"01MA8NJC9YH3AW0DYWX73NQHD1","device_id":3}\n`.

Linking flow for context (ARCHITECTURE.md §linking):
1. The companion shows a QR code containing a 16-byte provisioning id and an ephemeral key.
2. The primary calls `POST /v1/devices/link-code`, seals `{identity, link code, ...}` to the QR key, and calls
   `PUT /v1/provisioning/{id}`.
3. The companion calls `GET /v1/provisioning/{id}`, opens the envelope locally, and calls `POST /v1/devices/link`.

### 4.13 `PUT /v1/history/{transfer}/{index}`

The body is **raw bytes**, not JSON. The client sends `Content-Type: application/octet-stream`; the server ignores
the content type.

Path parsing (`historyAddress`), applied to all three history routes:
```go
transfer, err := base64.RawURLEncoding.DecodeString(r.PathValue("transfer"))   // err → ErrInvalid
index := -1
if v := r.PathValue("index"); v != "manifest" && v != "" {
	if index, err = strconv.Atoi(v); err != nil { → ErrInvalid }
}
```
`strconv.Atoi` behaves as follows:
* An optional leading `+` or `-` is accepted.
* Leading zeros are accepted.
* Whitespace (`%20`), `0x` prefixes and anything that overflows int64 give `ErrInvalid`.

Consequences:
* `manifest`, `-1`, `-0001` and `%6Danifest` all address the manifest (index -1).
* `+5` and `0005` both address index 5.
* `-0` addresses index 0.

Processing order:
1. Authentication. Failure gives 401. Any device of the account is accepted, with no primary check.
2. A transfer base64 error or an index parse error gives 400 `invalid` `auth: invalid request`.
3. Read the body through `io.LimitReader(body, 1048577)`. This is a limit, not `MaxBytesReader`: a larger body is
   **truncated** to 1048577 bytes rather than rejected at read time. A read error gives 400 `auth: invalid request`.
4. `len(transfer) != 16 || index < -1 || index >= 4096` gives 400 `auth: invalid request: history chunk address`.
5. `len(data) == 0 || len(data) > 1048576` gives 400 `auth: invalid request: history chunk size`.
6. The store purges expired chunks globally, then upserts `(user, transfer, index)` with `data` and
   `expires_at = now + 24h`. Each PUT refreshes only that chunk's TTL.
7. `204`.

### 4.14 `GET /v1/history/{transfer}/{index}`

Processing order:
1. Authentication. Failure gives 401.
2. Parse the address as in §4.13 step 2.
3. Validate the address as in §4.13 step 4.
4. Fetch the unexpired chunk of **this principal's account**. Missing, expired, or another account's chunk gives
   404 `not_found` (JSON).
5. `200`, with:
   * `Content-Type: application/octet-stream`
   * no `Cache-Control`
   * the body exactly as stored

The client reads it with `maxResponseBytes = 1 MiB + 1` and maps 404 to null.

### 4.15 `DELETE /v1/history/{transfer}`

Processing order:
1. Authentication. Failure gives 401.
2. RawURL-decode the transfer. Failure gives 400 `auth: invalid request`.
3. `len(transfer) != 16` gives 400 `auth: invalid request: history chunk address`. The index is fixed at 0 for
   validation.
4. Delete every chunk of `(user, transfer)`. Deleting nothing is not an error.
5. `204`.

### 4.16 `POST /v1/account/delete/challenge`

Processing order:
1. Authentication. Failure gives 401. A token of an already deleted account fails here with 401.
2. A non-primary device gives 403.
3. Generate `nonce = 32 random bytes`. Then `PutChallenge{Purpose: "account-delete", UserID, DeviceID: 1, ExpiresAt: now + 2m}`.
4. `200`, with the body built from a map: `{"expires_in":120,"nonce":"<std b64 padded, 44 chars>"}\n`.
   Example: `{"expires_in":120,"nonce":"avkB9wTmUN9UoeDun8KXH6uAjEI1zIwQbV6jeyllbKw="}\n`.

### 4.17 `DELETE /v1/account` (in-app deletion)

This route is **not** wrapped in the middleware. The reason, verbatim: *"a retry of a deletion that already
succeeded carries a token whose device no longer exists, and must still answer 204."*

Request body:
```go
var body struct {
	Nonce            httpx.Bytes `json:"nonce"`
	Signature        httpx.Bytes `json:"signature"`
	RegistrationLock httpx.Bytes `json:"registration_lock,omitempty"`
}
```

Processing order:
1. `token = BearerToken(r)`. The header or `?access_token=` is used, as in §1.1.
2. `Authenticate(token)` failed:
   * If `alreadyDeleted(token)` is true, respond `204` immediately. **The body is not read.** `{}`, garbage and an
     empty body all give 204.
   * Otherwise respond 401 with `WWW-Authenticate: Bearer realm="aether"` and
     `{"code":"unauthorized","message":"missing or invalid access token"}`.
   * `alreadyDeleted(token)` is true when all of these hold:
     * The JWT verifies on its own (signature, alg, issuer, `exp` present and not passed, `nbf`, `sub` is a ULID,
       `dev` is 1..6). The device row and key fingerprint are **not** checked.
     * `account_deletions` has a row for `sub`.
     * Then the **purgers run again**, as `purge(user)`. An error there is only logged as a warning
       (`account deletion retry: purge incomplete`). The result is still 204.
   * So a retry only works while the old access token is still valid. The default `AETHER_ACCESS_TTL` is 24h.
3. `DecodeJSON`. Failure gives 400. An empty body gives `{"code":"invalid","message":"EOF"}`.
4. `principal.DeviceID != 1` gives 403. This check runs **before** the challenge is consumed, so a companion does not
   burn the primary's challenge.
5. `TakeChallenge(nonce, now)`, which consumes the challenge. Any error, or `purpose != "account-delete"`, or a user
   mismatch, or `challenge.device_id != principal.DeviceID`, gives 401 `unauthorized` `authentication failed`.
   Examples: a missing or empty nonce, a replayed nonce, a device-login nonce from `POST /v1/auth/challenge`.
6. `GetDevice(user, device)`. Failure gives 401.
7. `len(signature) != 64` or `!ed25519.Verify(device.auth_key, AccountDeletionMessage(nonce, user, device), signature)`
   gives 401. `ErrBadSignature` maps to 401 `unauthorized`. A signature over `DeviceAuthMessage` (domain
   `AETHER-AUTH-V1`) is rejected because the domain differs.
8. `GetUser(user)`. An error is mapped through §1.6.
9. `checkDeletionLock(user, registration_lock)` (§5.4). It gives 429 `rate_limited` `auth: rate limited` or 423
   `registration_locked`. Note that the challenge has **already been consumed**: after a 423 or 429 the client must
   fetch a new challenge.
10. `deleteAccount(user, channel=1 /* DeletedInApp */)` (§5.1). A purge failure gives 500 and the account is kept.
11. `204`.

### 4.18 `POST /v1/account/delete/web/start`

Request body:
```go
var body struct {
	Phone string `json:"phone"`
}
```

Processing order. This is `startVerification(rawPhone, purposeDelete)`, shared with `/v1/auth/phone/start`:
1. `DecodeJSON`. Failure gives 400.
2. `NormalizePhone(raw)`. Failure gives 400 `invalid` `auth: phone number must be E.164 (+ and 8-15 digits)`. The
   rules:
   * `strings.TrimSpace`.
   * Iterate runes with their byte offset `i`:
     * `+` is kept only when `i == 0`.
     * Digits `0-9` are kept.
     * `' '`, `'-'`, `'('`, `')'` and `'.'` are dropped.
     * Anything else is an error.
   * The result must have length 9..16, start with `+`, and have `s[1] != '0'`.
3. If no `DevOTP` and no `Sender` is configured: 503 `otp_unavailable` `auth: no OTP delivery configured`.
4. `hash = HMAC-SHA256(pepper, e164)`. `otpRate.allow(string(hash), now)` failing gives 429 `rate_limited`
   `auth: rate limited`. **The limiter is shared with registration starts**: a phone/start for the same number less
   than 30s earlier blocks the deletion start, and the other way round.
5. `id = ulid.New()`. `code = DevOTP`, or else 6 uniformly random digits, zero-padded (rejection sampling on a
   uint64).
6. `CreateVerification{ID: id, PhoneHash: hash, CodeHash: SHA-256("AETHER-DELETE-OTP-V1" || id[16] || code), Attempts: 0, ExpiresAt: now + 10m}`.
   No discovery entry is computed for the delete purpose. A store error gives 500.
7. If `DevOTP == ""`, call `Sender.Send(ctx, e164, code, 10m)`. The webhook body is `{"to","code","ttl_s":600}` and
   is described in auth-core; it does not say whether the code is for registration or deletion. A send error deletes
   the session and gives 500 `internal`.
8. `200`, with the body built from a map: `{"expires_in":600,"session_id":"<ULID>"}\n`.

The same answer is given whether or not an account exists for the number. The SMS is sent either way.

### 4.19 `POST /v1/account/delete/web/confirm`

Request body:
```go
var body struct {
	SessionID        string      `json:"session_id"`
	Code             string      `json:"code"`
	RegistrationLock httpx.Bytes `json:"registration_lock,omitempty"`
}
```
The web page never sends `registration_lock`. The page tells users that PIN-protected accounts must be deleted in
the app. The API still accepts the field.

Processing order:
1. `DecodeJSON`. Failure gives 400.
2. `ulid.Parse(session_id)`. Failure gives 401 `bad_code` `wrong or expired code`. Parsing accepts exactly 26
   Crockford characters in either case: `0-9A-HJKMNP-TV-Z` plus lower case. The first character must be ≤ `7`.
   There is no I/L/O aliasing.
3. `checkCode(session, code, purposeDelete)`:
   1. `GetVerification(id)`. Not found, or `now >= expires_at`, gives 401 `bad_code`. The attempt counter is not
      bumped and the session is not deleted. Other errors give 500.
   2. `attempts = BumpVerificationAttempts(id)`. An error gives 500.
   3. `attempts > 5` deletes the session and gives 429 `rate_limited` `auth: too many attempts`. So the 6th wrong
      attempt gives 429, and every attempt after that gives 401 `bad_code`.
   4. `ConstantTimeCompare(SHA-256("AETHER-DELETE-OTP-V1" || id || code), stored) != 1` gives 401 `bad_code`.
      * The code string is hashed **verbatim**, with no trimming.
      * A session started via `/v1/auth/phone/start` was hashed without the domain, so it **can never** confirm a
        deletion, but each try still costs one of its attempts.
      * The reverse is also true: deletion sessions cannot complete `/v1/auth/phone/verify`.
   5. `DeleteVerification(id)` makes the session single use. An error gives 500.
4. `UserByPhoneHash(session.phone_hash)`. **Not found gives 204**, so unknown numbers cannot be told apart. Other
   errors give 500.
5. `checkDeletionLock(user, registration_lock)` (§5.4) gives 429 or 423. The OTP session is already consumed, so
   retrying needs a new start, which is limited to one per 30s per number.
6. `deleteAccount(user, channel=2 /* DeletedOnWeb */)`.
7. `204`.

### 4.20 Static web deletion page

| Route (GET, and therefore HEAD) | Embedded file (serve **byte-identical**) | `Content-Type` | Size (bytes) | SHA-256 |
|---|---|---|---|---|
| `/account/delete` | `backend/internal/auth/web/delete.html` | `text/html; charset=utf-8` | 2675 | `2ee362afe9dc0688930b8e47790fbde0b156e36026230d9063c357bcf8f4d4bc` |
| `/account/delete/delete.js` | `backend/internal/auth/web/delete.js` | `text/javascript; charset=utf-8` | 3279 | `8226b748018d622815018ef5995cb793f27c552391ae8718162d7aba25042bea` |
| `/account/delete/delete.css` | `backend/internal/auth/web/delete.css` | `text/css; charset=utf-8` | 827 | `112ed9222095ca10e30f482d5b620c377d0d4a625c110cd4f203e8ebcd54889f` |

Rust embedding, from a crate under `backend-rs/crates/<name>/`, would look like
`include_bytes!(concat!(env!("CARGO_MANIFEST_DIR"), "/../../../backend/internal/auth/web/delete.html"))`. The other
option is to copy the three files into `backend-rs/assets/account-delete/` and add a unit test asserting the sizes
and SHA-256 values above.

File properties:
* All files use LF line endings, with no CR anywhere.
* `delete.js` is UTF-8 and contains non-ASCII characters (`…` and `›`).
* The HTML links the assets by absolute path (`/account/delete/delete.css`, `/account/delete/delete.js`).
* The HTML has no inline script or style. The CSP requires that.

Response headers. All are set with `Header().Set`, so each appears once:
```
Content-Type: <per table>
Content-Security-Policy: default-src 'none'; script-src 'self'; style-src 'self'; connect-src 'self'; img-src 'none'; form-action 'none'; frame-ancestors 'none'; base-uri 'none'
X-Content-Type-Options: nosniff
Referrer-Policy: no-referrer
X-Frame-Options: DENY
Cache-Control: public, max-age=300
```

Other behaviour:
* Status is 200. The handler has no ETag, no Last-Modified and no conditional-request handling, and it ignores
  query strings.
* HEAD returns the same headers without a body. Go omits `Content-Length` on HEAD.
* On HTTP/1.1, Go sends the CSS with `Content-Length` and the HTML and JS chunked (larger than 2048 bytes). Always
  sending `Content-Length` is fine.
* If the embedded file cannot be read, the response is 500 `internal` `internal error`. That is unreachable.

What the page's JavaScript does:
* It POSTs `{"phone": <trimmed input>}` to `/v1/account/delete/web/start` and expects 200 with `session_id`.
* It then POSTs `{"session_id","code"}` to `/v1/account/delete/web/confirm` and expects 204.
* Requests use `credentials: 'omit'` and `cache: 'no-store'`.
* On failure it reads the error `code` and handles `invalid`, `bad_code`, `rate_limited`, `registration_locked` and
  `otp_unavailable`.

---

## 5. Account deletion engine

### 5.1 `deleteAccount(user, channel)`, strictly in this order

1. `devices = ListDevices(user)`. Snapshot the device ids before the rows disappear. An error is returned, mapped
   through §1.6 (500).
2. `objects, err = purge(user)`. Each configured `AccountPurger` runs **sequentially, in order**, and the first error
   stops the run. On error the account **is kept**, the same error is returned (500), and the client may retry. The
   object count is summed for the log only.
3. `Accounts.DeleteAccount({UserID, Channel, DeletedAt: now})` is one DB transaction (§3.2): delete the `users` row,
   which cascades; delete the user's `auth_challenges`; insert the audit row. `ErrNotFound` is **tolerated** and
   treated as success, because a concurrent request finished first. Any other error is returned (500).
4. If a revoker is configured, call `RevokeSessions(ctx, user, deviceIDs)`. An error is only logged:
   `slog.Warn("account deleted: live sessions not revoked", "account", auditRef, "err", err)`.
5. Log `slog.Info("account deleted", "account", auditRef(user), "channel", "app"|"web", "devices", len(ids), "objects_purged", objects)`.
6. Return success, which becomes 204.

Purging object storage first means a failure leaves the account in place for a retry. The rows themselves are
removed in one transaction.

### 5.2 Purgers wired in production (`app.New`)

The order is `[]auth.AccountPurger{a.Media}`, plus the backup service when the blob store implements
`backup.Objects`. Both the memory and MinIO blob stores do.

1. Media (`media/tus.go`):
   * `ids = MediaOwnedBy(user)`.
   * For each id:
     * `chunks = Chunks(id)`. `ErrNotFound` is ignored.
     * `Blobs.Delete(chunk object keys)`. The keys look like `media/<mediaULID>/<index>`.
     * `DeleteMedia(id)`. `ErrNotFound` is ignored.
   * Returns the number of chunk objects deleted.
2. Backup (`backup/backup.go`):
   * `prefix = "backup/" + user.String() + "/"`.
   * Loop: `keys = Objects.List(prefix, 1000)`, then stop when the list is empty or on error. Otherwise
     `Objects.Delete(keys)`.
   * Returns the number of keys deleted.

### 5.3 Session revoker (`relay.Relay.RevokeSessions`)

The revoker publishes one delivery per device id, `Bus.Publish(user, device, Delivery{MessageID: 0xFF×16, Frame: empty})`,
and returns the first error.

* The Redis bus does `XADD aether:dev:<ULID>:<device> MAXLEN ~ 1000 * id <16×0xFF> f ""` followed by
  `EXPIRE <key> 86400`.
* The memory bus does a non-blocking send to the local subscribers.

A live session receiving it handles it as follows:
1. It sends `ServerFrame{error: ServerError{code: UNAUTHORIZED (2), message: "account deleted", ref_seq: 0}}`. The
   connection's next `seq` is stamped as in normal frames.
2. It closes the WebSocket with status 1000 and reason `"session closed"`.

The rows are already gone at that point, so no new token or session can be opened.

### 5.4 Registration lock on deletion (`checkDeletionLock`)

```go
if len(u.RegistrationLock) == 0 { return nil }                       // unlocked: token ignored, no throttling
if !s.deleteLockRate.allow("delete:"+u.ID.String(), s.cfg.Now()) { return ErrRateLimited }   // 429
if len(token) != 32 || subtle.ConstantTimeCompare(lockHash(token), u.RegistrationLock) != 1 { return ErrRegistrationLocked } // 423
return nil
```

* The limiter is a per-replica, in-memory minimum-interval limiter with a **30s** interval. The key is `delete:`
  followed by the 26-character upper-case ULID.
* `allow` behaviour:
  * If the previous allowed time `t` exists and `now - t < interval`, it returns false **without** refreshing `t`.
  * Otherwise it sets `t = now` and returns true.
* So **every** evaluated attempt, whether it then succeeds or fails, takes the slot. A correct token presented within
  30s of any earlier locked attempt gets 429.
* The limiter key is shared by the in-app and web channels.
* Sequence pinned by test, with clock offsets:
  * t=0, no token: 423
  * t=0, correct token: 429
  * t=60s, wrong token: 423
  * t=120s, correct token: 204

### 5.5 Audit tombstone

* Table: `account_deletions(user_id 16 bytes, channel 1 = app or 2 = web, deleted_at = app clock)`.
* Uses:
  * It is the idempotency key for retried `DELETE /v1/account` (§4.17).
  * It lets the operator count deletions.
* It holds no phone hash, key or other personal data.
* After deletion the phone number can register again, and gets a **fresh ULID**. The `users` row is gone, so
  `phone_hash` is free.

`auditRef(user) = hex(SHA-256("AETHER-AUDIT-REF-V1" || user[16])[0:8])`, which is 16 lowercase hex characters. It is
the only account reference written to logs.

---

## 6. Crypto and byte layouts

| Item | Exact definition |
|---|---|
| Deletion signature message | `AccountDeletionMessage = "AETHER-DELETE-V1" (16 ASCII bytes) ‖ nonce (the 32 bytes as sent, which equal the stored challenge) ‖ user id (16 raw ULID bytes) ‖ device id (1 byte, 0x01)`, 65 bytes in total. Domain-separated from login (`"AETHER-AUTH-V1"`, same layout). |
| Deletion signature | Ed25519 (RFC 8032 pure, no prehash) by the **device auth key** stored in `devices.auth_key`, 64 bytes. Verified with Go `crypto/ed25519.Verify`: cofactorless, rejects non-canonical `S`, accepts non-canonical encodings of `A`. In Rust use `ed25519_dalek::VerifyingKey::verify` (**not** `verify_strict`, which also rejects small-order points that Go accepts). |
| Registration-lock stored value | `SHA-256(token)` where `token` is exactly 32 bytes. Compared in constant time. |
| Web deletion OTP hash | `SHA-256("AETHER-DELETE-OTP-V1" ‖ session id (16 raw ULID bytes) ‖ code (UTF-8 as received))`. The registration OTP is `SHA-256(session id ‖ code)`. Compared in constant time. |
| Phone hash | `HMAC-SHA256(pepper, E.164 string)` (auth-core). |
| Link code, challenges, nonces | 32 bytes from a CSPRNG. Looked up by exact bytes. |
| Provisioning id, transfer id | 16 bytes, chosen by the client. The server only checks the length. |
| Audit ref | `hex(SHA-256("AETHER-AUDIT-REF-V1" ‖ user[16])[:8])`. Log only. |
| Passkey public key | PKIX SubjectPublicKeyInfo DER (`x509.MarshalPKIXPublicKey`) of an ECDSA P-256 or Ed25519 key. |

---

## 7. Timing summary

| Item | Value | Scope |
|---|---|---|
| Passkey-add challenge TTL | 2 min (`challengeTTL`) | DB row |
| Deletion challenge TTL | 2 min, `expires_in: 120` | DB row |
| Link code TTL | 10 min (`linkTTL`), `expires_in: 600` | DB row |
| Provisioning envelope TTL | 10 min (`linkTTL`) | DB row |
| History chunk TTL | 24 h from the **latest PUT of that chunk** | DB row |
| Web deletion OTP session | 10 min (`otpTTL`), at most 5 attempts | DB row |
| OTP send limiter (shared by registration and web deletion) | 1 start per 30 s per phone hash | in-memory, per replica |
| Deletion lock limiter | 1 evaluated attempt per 30 s per locked account | in-memory, per replica |
| Retry window for an idempotent `DELETE /v1/account` | lifetime of the access token (default 24 h) | JWT `exp` |
| Static page cache | `public, max-age=300` | HTTP |
| Expired-row cleanup | provisioning and history: on every PUT (global `DELETE ... expires_at <= now()`). Challenges and verification sessions: never swept here; they are only deleted when taken. | — |

There are no retries, backoff or keepalives in this subsystem.

---

## 8. Deterministic test vectors (computed with the Go code; no golden files exist)

No golden or testdata files exist for this subsystem. The Go tests use random keys, so the values below were
computed by running the Go functions (`auth.AccountDeletionMessage`, `ed25519.Sign`, `httpx.Bytes`).

```
user ULID "01ARZ3NDEKTSV4RRFFQ69G5FAV" = bytes 01563e3ab5d3d6764c61efb99302bd5b
nonce = 32 × 0x01  (std b64 "AQEBAQEBAQEBAQEBAQEBAQEBAQEBAQEBAQEBAQEBAQE=")
AccountDeletionMessage(nonce, user, 1) (65 bytes) =
  4145544845522d44454c4554452d5631 0101010101010101010101010101010101010101010101010101010101010101
  01563e3ab5d3d6764c61efb99302bd5b 01
Ed25519 seed 32 × 0x07 → public key ea4a6c63e29c520abef5507b132ec5f9954776aebebe7b92421eea691446d22c
signature over that message =
  8a0d26b4657eb7358c55e4d65d1b1e8ddcec52f38d12884b72c0cff850bc52f893b55bd511b2c02ffb3cebb2883e8ecfdf91a33f82c96b2e196aab6925953306
  (std b64 "ig0mtGV+tzWMVeTWXRsejdzsUvONEohLcsDP+FC8UviTtVvVEbLAL/s867KIPo7P35GjP4LJay4ZaqtpJZUzBg==")
lock hash of 32 zero bytes      = 66687aadf862bd776c8fc18b8e9f8e20089714856ee233b3902a591d0d5f2925
lock hash of token[0]=7, rest 0 = f5411ec7e51e46159c654bdbdf3cc20785a217b87384810ed2e541dc0016943a
session ULID "01HZY5K3J8Q4W7XVBN2M6T9RCE" = bytes 018ffc598e48b9387eed75150da4e18e
delete OTP hash(code "123456")   = e6aafd9f8bb4e201cb7a9da00a2e8822a955ce1cfa4997e66d6db032985a98af
register OTP hash(code "123456") = 9d3c516352e462f20b0b1f51a200d3d0db0c272c823ad02567871383d6395af8
auditRef(user "01ARZ3NDEKTSV4RRFFQ69G5FAV") = 03153412817baad1
user_handle (base64url-nopad of user bytes) = AVY-OrXT1nZMYe-5kwK9Ww
provisioning id 16 × 0x07 → path segment BwcHBwcHBwcHBwcHBwcHBw ; transfer 16 × 0x03 → AwMDAwMDAwMDAwMDAwMDAw
httpx.Bytes decode: "AA=="→00, "AA"→00, "AA==="→00, "AB"→00, "AAA="→0000, "-_8B"→fbff01, "+/8B"→fbff01,
  "AA\nAA"→000000, ""→(empty), null→(empty, non-nil), "+_8B"→error, "A"→error
time JSON: 2026-12-20T02:41:00.120Z → "2026-12-20T02:41:00.12Z"; 2026-12-20T02:41:00Z → "2026-12-20T02:41:00Z"
```

The Kotlin client test `core/sync/src/test/.../account/AccountDeletionTest.kt:148` builds the same message layout
(`"AETHER-DELETE-V1".toByteArray() + nonce + user.toBytes() + byteArrayOf(1)`).

The WebAuthn test authenticator used by the passkey tests is in `backend/internal/auth/auth_test.go`:
`cborEnc`, `newAuthenticator`, `coseKey`, `authData`, `attestation`, `clientDataJSON`, `sign`. It uses rpID
`aether.local` and origin `android:apk-key-hash:test`. Port it as a Rust test helper.

---

## 9. Go tests that become Rust tests

### 9.1 Subsystem tests (`backend/internal/auth`)

Setup used by all of these tests:
* `newEnv(t, "123456", nil)`: memory store, issuer `aether-test`, token TTL 1h, pepper
  `pepper-pepper-pepper-pepper-0123`, RP `aether.local`.
* `deletionEnv`: OTP limiter interval set to 0, a controllable clock, and recording purger and revoker. The purger
  returns 3 objects per call.

| Go test | File | What it pins |
|---|---|---|
| `TestRegistrationLockGuardsPhoneReRegistration` | `account_test.go` | A 5-byte token gives 400. A 32-byte token gives 204. Re-registering the locked number gives 423 without a token, 423 with a token that has one bit flipped, and 200 with the right token. Another, unlocked number registers normally. |
| `TestRegistrationLockOnlyFromPrimaryAndClearable` | `account_test.go` | PUT gives 204, then DELETE gives 204, after which the stored lock is empty. PUT without a token gives 401. The companion case is not covered despite the name; see §10. |
| `TestAddedPasskeyLifecycleAndRecovery` | `account_test.go` | start returns `user_id` equal to the account. finish gives 201, and a second finish with the same body gives 401 (challenge single use). The list has 1 entry. The added passkey recovers the account via `/v1/auth/passkey/login/finish` (200, same `user_id`), and the new device 1 can log in. Afterwards DELETE `/v1/account/passkeys/<b64url>` gives 204 and the list is empty. |
| `TestCompanionLinkingRelaysOneEnvelopeAndOneCode` | `linking_test.go` | GET before PUT gives 404. Anonymous PUT gives 401. PUT gives 204. A second PUT under the same id gives 409. GET gives 200 with the envelope; a second GET gives 404. link-code gives 200. A forged 32-byte code gives 401. A wrong identity gives a non-201 response and consumes the code. A fresh code gives 201 with `device_id` 2 and the right `user_id`. Reusing the code gives 401. The companion can log in. A companion calling link-code or provisioning PUT gives 403. |
| `TestHistoryRelayIsScopedToTheAccount` | `history_test.go` | PUT `/manifest` and `/0` give 204. GET returns the exact bytes. Another account gets 404. Anonymous gets 401. Index `4096` gives 400. DELETE of the transfer gives 204, and the manifest then gives 404. |
| `TestAccountDeletionInAppRemovesTheAccountAndRevokesAccess` | `deletion_test.go` | Signed delete gives 204. Afterwards: the user and devices are gone, the audit channel is 1, the purger was called once with the user, and the revoker got `[1, companionId]` in device-id order. Both tokens get 401 on `/v1/devices`. Login gives 401. challenge gives 401. A retry with the old token and `{}` gives 204 **and the purge runs again** (2 calls). Anonymous delete gives 401. The other account is unaffected. The same number re-registers with a **new** ULID. |
| `TestAccountDeletionRequiresAFreshProofFromThePrimary` | `deletion_test.go` | Token only (`{}`) gives 401. A companion challenge gives 403. A companion delete with a valid proof gives 403. A signature by a foreign key gives 401. A login-domain signature gives 401. A replayed nonce gives 401. A `/v1/auth/challenge` nonce gives 401. Throughout, the account is untouched and the purger was not called. |
| `TestAccountDeletionWithRegistrationLockNeedsThePinToken` | `deletion_test.go` | The limiter sequence in §5.4: 423, then 429 (right token but throttled), then after +1 min a wrong token gives 423, then after +1 min the right token gives 204. Each attempt fetches a new challenge. |
| `TestAccountDeletionFailedPurgeKeepsTheAccount` | `deletion_test.go` | A purger error gives 500 and the account still works (GET `/v1/devices` 200). Once the purger recovers, a new proof gives 204. |
| `TestWebDeletionVerifiesThePhoneWithADeletionCode` | `deletion_test.go` | A registration session at web/confirm gives 401. A deletion session at phone/verify gives 401 (purpose binding). Start accepts formatted input `+1 555 777 0006`. A wrong code gives 401, then the right code gives 204. The audit channel is 2, the old token gets 401, and the purger ran once. Reusing the session gives 401. An unknown number gives 204. A locked account gives 423 without a token, and 204 with the token after +1 min. |
| `TestDeletionPageIsServedWithAStrictPolicy` | `deletion_test.go` | The 3 assets give 200 with the right Content-Type prefix. The CSP contains `default-src 'none'` and `frame-ancestors 'none'` and no `unsafe`. `nosniff` is present. The JS references both web endpoints. The HTML has no `<script>` element and no `style=` attribute. |

### 9.2 Gateway wiring tests (`backend/internal/app`)

| Go test | File | What it pins |
|---|---|---|
| `TestInMemoryGatewayServesHealthAndAuth` | `app_test.go` | The fully wired handler (`AETHER_DEV_OTP=123456`) returns: `/healthz` 200, `/readyz` 200, `/v1/devices` 401, `/v1/relay/ws` 401, `GET /v1/media/<ulid>` 403, and `POST /v1/auth/phone/start` 200. |
| `TestGatewayAccountDeletionPurgesObjectStorage` | `deletion_test.go` | Real purgers in the wired gateway. After an in-app delete: the deleted user has 0 objects under `backup/<ULID>/` while the other account keeps 1; the media chunk blob `media/<upload>/0` is gone; `GET /v1/backup/list` with the old token gives 401; and `GET /account/delete` gives 200. |

### 9.3 Store conformance (`backend/internal/store/storetest/storetest.go`)

Port these as Rust store tests:
* `Accounts` / "challenges are single use and expire": a take succeeds once and a second take gives `ErrNotFound`.
  An expired challenge gives `ErrNotFound`.
* `AccountSecurity` / "registration lock survives re-registration": the lock is kept by `Register` and is visible via
  `UserByPhoneHash`. Clearing it gives nil. An unknown user gives `ErrNotFound`.
* `AccountSecurity` / "account passkeys":
  * `ErrConflict` for a credential that is already added to another account.
  * `ErrConflict` for a credential that is another user's registration passkey.
  * `ErrNotFound` for an unknown user.
  * The list is ordered by `created_at` and `last_used_at` is nil.
  * Touch sets the count and `last_used_at`.
  * Touch or remove from another account gives `ErrNotFound`.
  * After remove, the credential is gone.
* `AccountDeletion`: everything is removed, including challenges, history and discovery. The other account is
  untouched. The audit row is written. A second `DeleteAccount` gives `ErrNotFound`. The phone registers a fresh ULID.

### 9.4 Shared helpers (`backend/internal/httpx/httpx_test.go`)

* `TestBytesAcceptsEveryBase64Flavor`
* `TestDecodeJSONIsStrict`: unknown field, a second JSON object, and a body of 64 KiB + 1 are all rejected.
* `TestRejectDotSegments`

### 9.5 Client-side tests that encode the same contract (for reference)

* `core/sync/src/test/kotlin/com/aether/core/sync/account/HttpAccountApiTest.kt`: verbs, paths, URL-safe ids,
  `{"passkeys":[...]}` parsing, and the 404 to null mapping for provisioning.
* `.../account/AccountDeletionTest.kt`: challenge path, `registration_lock` omitted when null, and the message layout.
* `.../history/HttpHistoryRelayTest.kt`: `/v1/history/<b64url>/manifest|<n>`.

---

## 10. Extra behaviours observed by probing the Go handlers (add as Rust tests)

| Request | Go response |
|---|---|
| `PUT /v1/account/registration-lock` `{"token":"AAAA"}` (3 bytes) | 400 `{"code":"invalid","message":"auth: invalid request"}` |
| the same with `{"token":null}`, `{}` | 400 `auth: invalid request` |
| the same with an empty body | 400 `{"code":"invalid","message":"EOF"}` |
| the same with `{"token":"!!"}` | 400 `illegal base64 data at input byte 0` |
| the same with `{"token":"AA","x":1}` | 400 `json: unknown field "x"` |
| the same with `{"TOKEN":"<32B std b64>"}` | **204**, because Go keys are case-insensitive |
| the same with a 32-byte token plus `=====` | 204 |
| the same with 70000 bytes of whitespace and `{}` | 400 `http: request body too large` |
| the same from a **companion** with `{"token":""}` | **400**, because the empty check comes before the primary check |
| the same from a companion with a 5-byte or 32-byte token | 403 |
| `GET /v1/account/registration-lock` | 405 `Allow: DELETE, PUT` |
| companion: `GET /v1/account/passkeys` | 200 `{"passkeys":[]}` |
| companion: passkeys/start, `DELETE passkeys/AAAA`, link-code, delete/challenge, `DELETE /v1/account` with `{}` | 403 |
| companion: `DELETE /v1/account` with `{"nonce":1}` | 400, because body decoding comes before the primary check |
| companion: `PUT /v1/history/<t>/0` | 204 |
| `POST /v1/account/passkeys/finish` `{}` | 401 `authentication failed` |
| `DELETE /v1/account/passkeys/AAAA` (not registered) | 404 `not_found` |
| `DELETE /v1/account/passkeys/%3D%3D` | 400 `auth: invalid request` |
| `PUT /v1/provisioning/<22-char id>` `{"envelope":""}` | 400 `auth: invalid request: provisioning envelope` |
| `PUT /v1/provisioning/<id>==` | 400 `auth: invalid request` |
| `PUT /v1/provisioning/AAAA` (3-byte id) | 400 `auth: invalid request: provisioning envelope` |
| PUT with a 16385-byte envelope | 400 `...: provisioning envelope` |
| PUT with a 16384-byte envelope | 204 |
| `GET /v1/provisioning/AAAA` or `/<id>=` | 400 `auth: invalid request` |
| `POST /v1/devices/link` `{}` | 400 `auth: invalid request: auth key must be 32 bytes` |
| link with an unknown code and a valid body | 401 `authentication failed` |
| link with `"registration_id":-5` | 400 (Go json error) |
| link with `encrypted_name` of 513 bytes | 400 `auth: invalid request: device name too long`, and the code is **not** consumed |
| 6th link while devices 1..6 exist, correct identity | 409 `{"code":"device_limit","message":"at most 5 companion devices"}` |
| link with a non-matching identity | 409 `{"code":"identity_mismatch","message":"auth: identity key does not match the registered identity"}` |
| link with a code taken after `now ≥ minted + 10 min` | 401 |
| `PUT /v1/history/<t>/-1` then `GET .../manifest` | 204, then 200 `m` |
| `PUT .../+5` then `GET .../0005`, or `GET .../-0001` for the manifest | same chunk |
| `PUT .../-2`, `.../4096`, or a 3-byte transfer | 400 `auth: invalid request: history chunk address` |
| `PUT .../x`, `.../%204`, `.../99999999999999999999` | 400 `auth: invalid request` |
| `PUT` with an empty body, or with 1048577 bytes | 400 `auth: invalid request: history chunk size` |
| `PUT .../4095` with 1 byte | 204 |
| `GET /v1/history/<t>` (no index) | 405 `Allow: DELETE` |
| `PUT /v1/history/<t>/` | 404 (text) |
| `HEAD /v1/history/<t>/manifest` (missing) | 404 with no body |
| `PUT /v1/history/<t>/-1?access_token=<jwt>` | 204 (query-parameter token) |
| `DELETE /v1/account` with a valid token and no body | 400 `EOF` |
| `DELETE /v1/account` with a valid token and `{}` | 401 `authentication failed`, **without** `WWW-Authenticate` |
| `DELETE /v1/account` without a token | 401 `missing or invalid access token`, **with** `WWW-Authenticate` |
| `POST .../web/start` `{"phone":"12"}` | 400 `auth: phone number must be E.164 (+ and 8-15 digits)` |
| `POST .../web/start` for a number that started registration within 30 s | 429 `auth: rate limited` |
| `POST .../web/confirm` `{"session_id":"x",...}` or an unknown ULID | 401 `bad_code` |
| confirm 7 times with a wrong code | 401 ×5, then 429 `auth: too many attempts`, then 401 |
| confirm with a **lower-case** session ULID | accepted (204) |
| `HEAD /account/delete` | 200, all page headers, no body |
| `GET /account/delete/` | 404. `POST /account/delete` gives 405 `Allow: GET, HEAD` |

---

## 11. Gotchas (things that are easy to get wrong)

1. **Bodies:** accept JSON whatever the `Content-Type`, and strictly reject unknown fields. `null` means the zero
   value. Keep the 64 KiB cap and its 400 response. `POST` routes without a body schema must ignore the body, because
   the client sends `{}`.
2. **The three base64 dialects:**
   * JSON fields are decoded leniently (§1.3) and encoded std with padding.
   * Provisioning ids and history transfer ids in the path are **URL-safe without padding only**.
   * The passkey credential in the path is lenient.
   * The passkey challenge and `user_handle` in responses are URL-safe without padding.
   * Every decoder accepts non-zero trailing bits.
3. **Order of checks decides the status code.** Reproduce the processing orders exactly:
   * Registration lock: empty check, then 403, then length check.
   * Delete: body, then 403, then challenge consumption.
   * Link: validation before consuming the code, then identity check after consuming it.
4. **Single use means consumed even on failure.** Challenges, link codes and provisioning envelopes are deleted by
   the first take attempt: a wrong purpose, a wrong user, a later signature failure, an identity mismatch, or expiry.
   The client must obtain a new one each time.
5. **`passkeys/finish` has no primary check**, while `passkeys/start` does. The challenge's device id is not
   compared. Store errors from `TakeChallenge` give 401 in finish, but 500 in `/v1/devices/link` (non-NotFound
   errors).
6. **`credential_id` absent vs present:** absent skips the equality check, while present (including `""` or `null`)
   enforces it. Use `Option<Vec<u8>>` together with a "field present" flag.
7. **`DELETE /v1/account` handles a failed authentication itself.** A token that verifies as a JWT but belongs to a
   deleted account gives **204 without reading the body**, and the purge runs again. Every other authentication
   failure gives 401 with `WWW-Authenticate`. 401 responses for a bad proof carry no `WWW-Authenticate`.
8. **The deletion lock limiter consumes the slot on every evaluated attempt**, including successful ones. A rejected
   attempt does not refresh the window. The key is `delete:<ULID>` and is shared by the in-app and web channels. It
   only applies to locked accounts.
9. **The OTP start limiter is shared** between `/v1/auth/phone/start` and `/v1/account/delete/web/start`, and keyed
   by phone hash.
10. **Web confirm must not reveal whether an account exists:**
    * An unknown number gives 204.
    * Start always gives 200 and sends an SMS.
    * Passkey-only accounts (no phone) can never be deleted on the web, and also answer 204.
11. **Deletion order:** list devices, then purge objects, then one DB transaction, then revoke, then log. A purge
    failure gives 500 with the account kept. A DB `ErrNotFound` (concurrent delete) is a success. Revoke and
    log failures never change the status.
12. **The challenge cleanup is explicit:** `auth_challenges` has no foreign key, so `DeleteAccount` deletes the
    user's challenges in the same transaction. Provisioning envelopes are not removed; they expire.
13. **HEAD on GET routes executes the GET handler**, so HEAD on a provisioning envelope consumes it.
14. **History:** `index` accepts `manifest`, `-1`, signs and leading zeros. The body is capped by truncation at
    1 MiB + 1 and then size-checked. An upsert refreshes the 24 h TTL per chunk. The GET response has no
    `Cache-Control` and is not JSON. There is no device-role check; any device of the account may read and write.
15. **JSON output details:**
    * There is a trailing `\n`.
    * Map-built bodies have sorted keys: `{"expires_in":…,"nonce":…}`, `{"code":…,"expires_in":…}`,
      `{"expires_in":…,"session_id":…}`, and `{"challenge","rp_id","user_handle","user_id"}`.
    * Struct-built bodies keep declaration order: `{"user_id","device_id"}` and
      `{"credential_id","created_at","last_used_at"}`.
    * `{"passkeys":[]}` is never `null`.
16. **Timestamps:** RFC 3339 with the fraction trimmed to the minimum number of digits and `Z`. chrono's `AutoSi`
    differs.
17. **The registration lock is not checked on passkey recovery**, and PUT replaces a lock without the old token.
    Keep both behaviours. They are deliberate trust decisions: possession of a passkey, or the primary device.
18. **Passkey uniqueness is asymmetric** (auth-core). Adding a passkey rejects credentials that are already
    registration passkeys. Registering a passkey account only checks `users.passkey_credential_id`, not
    `account_passkeys`. If both exist, login prefers the registration passkey.
19. **Static assets must be byte-identical**, including the UTF-8 `…` and `›` in `delete.js`. Header values must be
    exact. The CSP forbids inline script and style.
20. **Postgres vs memory:** implement the Postgres semantics. That means an expired provisioning id can be reused
    after cleanup, and audit inserts use `ON CONFLICT DO NOTHING`.

## 12. Open questions for the port

* Rate limiters are per replica and in memory in Go. Is the Rust server single-process (EliteDesk deploy)? If it is,
  an in-process map matches. If it is not, decide whether to share the limiter state.
* Should the Rust server deliberately reproduce Go's case-insensitive JSON keys and its acceptance of a trailing `}`
  or `]`? The client never relies on them. This doc recommends: not required.
* Go JSON error *messages* for malformed bodies (type mismatch texts) cannot be reproduced exactly. Confirm that
  `code` plus status parity is acceptable. The client only reads `code`.
