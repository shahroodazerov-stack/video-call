# 01 — Auth core: registration, tokens, device registry, prekeys

Wire contract that the Rust gateway must reproduce **byte for byte** so the unchanged Android client
(`core/network`, `core/sync`, `core/crypto`) keeps working.

Source of truth (Go, commit `3370a27`):

| File | Content |
|---|---|
| `backend/internal/auth/http.go` | routes, middleware, error mapping, request/response structs |
| `backend/internal/auth/service.go` | business rules, validation, prekey upload/fetch |
| `backend/internal/auth/token.go` | `Principal`, EdDSA JWT issue/verify, key fingerprint |
| `backend/internal/auth/phone.go` | E.164 normalisation, phone HMAC, OTP code, webhook sender, rate limiter |
| `backend/internal/auth/webauthn.go`, `cbor.go` | passkey (WebAuthn) verification, strict CBOR decoder |
| `backend/internal/auth/account.go` | registration lock (affects `/v1/auth/phone/verify`), added-passkey recovery (affects `/v1/auth/passkey/login/finish`) |
| `backend/internal/httpx/httpx.go` | JSON/protobuf body codecs, base64 flavour, error body |
| `backend/internal/ulid/ulid.go` | ULID text form |
| `backend/internal/store/{store.go,memory/memory.go,postgres/accounts.go,postgres/keys.go}` | storage semantics and atomicity |
| `backend/migrations/0001,0002,0004,0006,0007,0009` | schema constraints that leak into behaviour |
| `backend/internal/directory/oprf.go` | discovery entry computed during phone registration |
| `proto/aether_wire.proto` | `PreKeyUpload`, `PreKeyBundle`, `PreKeyBundles`, `SignedPreKey`, `OneTimePreKey`, `PqPreKey` |

Everything in §17 "Generated vectors" was produced by running the Go code at this commit (a temporary
`go test -overlay` file, nothing committed). Ed25519 is deterministic, so a correct Rust port reproduces every hex string exactly.

---

## 1. Common HTTP conventions (apply to every route in this document)

### 1.1 Routing (Go 1.22 `http.ServeMux` semantics)

| Behaviour | Exact Go result | Rust requirement |
|---|---|---|
| Method mismatch on a known path | `405`, `Content-Type: text/plain; charset=utf-8`, `Allow: POST` (the methods registered), body `Method Not Allowed\n` | client never triggers this; match when cheap |
| Unknown path | `404`, `text/plain; charset=utf-8`, body `404 page not found\n` (not JSON) | same |
| `GET` pattern | **also serves `HEAD`** (body suppressed). `HEAD /v1/keys/{u}/{d}` therefore **consumes a one-time prekey** (verified). | replicate or document |
| Path contains a `.` or `..` segment | `400` JSON `{"code":"invalid_path","message":"path must not contain dot segments"}` (wrapper `httpx.RejectDotSegments` runs before routing). `a..b` inside a segment is fine. | same |
| Path wildcards | value is percent-decoded: `GET /v1/keys/{u}/%2A` behaves like `*` (verified) | same |
| Wildcard on empty segment | `DELETE /v1/devices/` → mux `404 page not found` (text) | same |
| Routing precedes auth | unknown path / wrong method on an authenticated route answers 404/405, never 401 | same |
| Request `Content-Type` | **never checked** (JSON or protobuf routes) | do not require it |

### 1.2 JSON request bodies (`httpx.DecodeJSON`)

```go
// MaxJSONBody bounds JSON request bodies.
const MaxJSONBody = 64 << 10
```

* Body read through `http.MaxBytesReader(w, r.Body, 65536)`; exceeding → error `http: request body too large` → 400 `invalid`.
* `dec.DisallowUnknownFields()` → unknown key → 400 `invalid`, message `json: unknown field "x"`.
* Exactly one JSON value; afterwards `if dec.More() { return errors.New("trailing data after JSON body") }`.
  **Quirk:** `More()` returns false when the next non-space byte is `}` or `]`, so `{"phone":"+14155550100"}}` is **accepted** (verified, 200). `{"a":1} x` and `{"a":1}{"a":2}` are rejected.
* Empty body → 400 `invalid`, message `EOF`.
* Go `encoding/json` quirks (verified): keys match struct tags **case-insensitively** (`{"PHONE":…}` accepted); duplicate keys → last wins; a JSON `null` leaves a scalar at its zero value; for `httpx.Bytes` fields `null` behaves like `""` (empty, non-nil — see §1.3).
* Integer fields: Go types are `uint32` (`registration_id`), `uint8` (`device_id`). A literal with fraction/exponent (`1.0`, `1e3`), a negative number, or an out-of-range value is a decode error → 400 `invalid` (message e.g. `json: cannot unmarshal number 256 into Go struct field deviceRef.device_id of type uint8`). Strings for numbers are errors.
* Every decode error is answered by the handler as `httpx.WriteError(w, 400, "invalid", err.Error())`. The message is Go library text; **the client only reads `code`**, so Rust may use its own message text for decode errors.

### 1.3 Binary fields in JSON (`httpx.Bytes`)

```go
// Bytes is a []byte that marshals as standard base64 and unmarshals standard or URL-safe base64, padded or
// not (WebAuthn clients use unpadded base64url).
type Bytes []byte

// DecodeBase64 accepts std/url alphabets with or without padding.
func DecodeBase64(s string) ([]byte, error) {
	s = strings.TrimRight(s, "=")
	if strings.ContainsAny(s, "-_") {
		return base64.RawURLEncoding.DecodeString(s)
	}
	return base64.RawStdEncoding.DecodeString(s)
}
```

Decode algorithm (must be reproduced exactly):

1. Strip **all** trailing `=` characters (any count).
2. If the remainder contains `-` or `_` → decode with the URL alphabet, no padding; otherwise the standard alphabet, no padding. A string mixing `+`/`/` with `-`/`_` fails.
3. Go's decoders are **non-strict**: non-zero trailing bits are accepted (`"zz"` decodes to 1 byte — verified) and `\r`/`\n` anywhere in the input are skipped. Rust `base64` needs `decode_allow_trailing_bits(true)`, `DecodePaddingMode::RequireNone`, and CR/LF removal to match.
4. `""` and JSON `null` → empty byte array (length 0). An **absent** field → `nil`. The only place where empty vs absent matters is `credential_id` in `/v1/auth/passkey/register/finish` (§9.3).
5. Illegal data → 400 `invalid`, message `illegal base64 data at input byte N`.

Encode: **standard alphabet, padded** (`base64.StdEncoding`), e.g. 32 bytes → 44 chars ending in `=`.

Exceptions that do **not** use `httpx.Bytes` encoding:

| Value | Encoding |
|---|---|
| `challenge`, `user_handle` in passkey `…/start` responses | `base64.RawURLEncoding` (URL alphabet, **no padding**) via `b64url()` |
| `challenge` inside `clientDataJSON` (client → server) | must be RawURL (no padding, URL alphabet) |
| JWT segments, key fingerprint `dkf` | RawURL |
| Path segment `{credential}`, `{id}`, `{transfer}` (other routes) | see appendix |

The Android client encodes every request byte field with `java.util.Base64.getEncoder()` (standard, padded) and decodes responses with the standard decoder, falling back to the URL decoder.

### 1.4 JSON responses (`httpx.WriteJSON`)

```go
func WriteJSON(w http.ResponseWriter, status int, v any) {
	w.Header().Set("Content-Type", "application/json")
	w.Header().Set("Cache-Control", "no-store")
	w.WriteHeader(status)
	_ = json.NewEncoder(w).Encode(v)
}
```

* Headers: exactly `Content-Type: application/json` (no charset) and `Cache-Control: no-store`.
* Body ends with a single `\n` (Encoder). Tests compare `TrimSpace(body)` in places, but emit the newline.
* `map[string]…` responses → keys **sorted** bytewise. Struct responses → declaration order. Both are specified per route below.
* HTML escaping on: `<` `>` `&` become `\u003c` `\u003e` `\u0026`; U+2028/2029 escaped; invalid UTF-8 → `\ufffd`.
* `time.Time` → RFC 3339 with nanoseconds, trailing fractional zeros trimmed, `Z` when the offset is zero (`"2026-01-02T03:04:05.123456Z"`, `"2026-01-02T03:04:05Z"`, zero time `"0001-01-01T00:00:00Z"`). PostgreSQL gives microsecond precision. The client treats timestamps as opaque strings. Rust should emit UTC `Z`.
* `204 No Content` responses: no body, no `Content-Type`, no `Cache-Control` (verified).

### 1.5 Error body and the service error mapping

```go
// Error is the JSON error body.
type Error struct {
	Code    string `json:"code"`
	Message string `json:"message"`
}
```

Body: `{"code":"<code>","message":"<message>"}\n`, headers as §1.4.

`WriteServiceError` — **evaluated top to bottom with `errors.Is` (first match wins)**:

| # | Error matched | Status | `code` | `message` |
|---|---|---|---|---|
| 1 | `ErrBadPhone`, `ErrInvalid`, `store.ErrInvalidInput` | 400 | `invalid` | `err.Error()` (full wrapped text, see table below) |
| 2 | `ErrBadCode` | 401 | `bad_code` | `wrong or expired code` |
| 3 | `ErrUnauthorized`, `ErrBadSignature` | 401 | `unauthorized` | `authentication failed` |
| 4 | `ErrIdentityMatch` | 409 | `identity_mismatch` | `err.Error()` = `auth: identity key does not match the registered identity` |
| 5 | `ErrRegistrationLocked` | 423 | `registration_locked` | `two-step verification PIN required` |
| 6 | `ErrForbidden` | 403 | `forbidden` | `not allowed for this device` |
| 7 | `ErrTooManyAttempts`, `ErrRateLimited` | 429 | `rate_limited` | `err.Error()` = `auth: too many attempts` / `auth: rate limited` |
| 8 | `ErrOTPUnavailable` | 503 | `otp_unavailable` | `auth: no OTP delivery configured` |
| 9 | `store.ErrNotFound` | 404 | `not_found` | `not found` |
| 10 | `store.ErrConflict` | 409 | `conflict` | `already exists` |
| 11 | `store.ErrDeviceLimit` | 409 | `device_limit` | `at most 5 companion devices` |
| 12 | anything else | 500 | `internal` | `internal error` |

No `Retry-After` header is ever set (the client reads one if present). No `WWW-Authenticate` on these service-level 401s.

Error sentinels (verbatim):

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
ErrRegistrationLocked = errors.New("auth: account is protected by a registration lock")
ErrWebAuthn = errors.New("webauthn: verification failed")
store.ErrNotFound     = errors.New("store: not found")
store.ErrConflict     = errors.New("store: conflict")
store.ErrDeviceLimit  = errors.New("store: companion device limit reached")
store.ErrInvalidInput = errors.New("store: invalid input")
```

All 400 `invalid` messages produced in this subsystem (exact strings):

| Message | Raised by |
|---|---|
| `auth: phone number must be E.164 (+ and 8-15 digits)` | phone normalisation |
| `auth: invalid request` | path parameter parse failures (`DELETE /v1/devices/{device}`, `GET /v1/keys/{u}/{d}`) |
| `auth: invalid request: identity key must be 32 bytes` | registration validation |
| `auth: invalid request: identity agreement key must be 32 bytes` | registration / prekey upload |
| `auth: invalid request: auth key must be 32 bytes` | registration validation |
| `auth: invalid request: registration id` | registration validation |
| `auth: invalid request: device name too long` | registration validation |
| `auth: invalid request: at most 200 keys per upload` | prekey upload |
| `auth: invalid request: one-time prekey size` | prekey upload |
| `auth: invalid request: ML-KEM-768 key must be 1184 bytes` | prekey upload |
| `auth: invalid request: unknown push kind` | push endpoint |
| `auth: invalid request: push address` | push endpoint |
| `auth: invalid request: UnifiedPush endpoints must be https URLs` | push endpoint |
| `malformed PreKeyUpload` | `PUT /v1/keys` body (handler, not `WriteServiceError`) |
| `store: invalid input` (Postgres: `store: invalid input\n<pg error>`) | FK/CHECK violations |

### 1.6 Protobuf bodies

```go
const ProtobufContentType = "application/x-protobuf"
```

* `ReadProto(w, r, limit, m)`: whole body through `MaxBytesReader(limit)`, then `proto.Unmarshal` (unknown fields tolerated). Any failure → handler-specific 400.
* `WriteProto`: `proto.Marshal` (fields in field-number order), headers `Content-Type: application/x-protobuf`, `Cache-Control: no-store`, then status. Marshal failure → 500 `internal` / `encode response`.

### 1.7 ULID text form (`user_id`, `session_id`, `jti`, `sub`)

* Binary: 16 bytes = 48-bit big-endian Unix-ms timestamp + 80 random bits. New IDs come from a process-wide **monotonic** generator: within the same (or an earlier) millisecond the previous ID's 80-bit random part is incremented by one (big-endian carry over bytes 15..6).
* Text: 26 chars, Crockford alphabet `0123456789ABCDEFGHJKMNPQRSTVWXYZ`, encoding 2 zero bits followed by the 128 bits, 5 bits per char, **upper case** on output.
* `Parse`: length must be exactly 26; first char value must be ≤ 7; lower case accepted; **no** Crockford aliases (`I`,`L`,`O`,`U` are invalid).
* Vectors: `018f3a6b2c000102030405060708090a` ↔ `01HWX6PB00041061050R3GG28A`; all-`0xFF` ↔ `7ZZZZZZZZZZZZZZZZZZZZZZZZZ`; zero ↔ `00000000000000000000000000`; rejected: `""`, `8ZZZZZZZZZZZZZZZZZZZZZZZZZ`, `0000000000000000000000000U`, 27 chars.

---

## 2. Authentication middleware and `Principal`

```go
// Principal is an authenticated device.
type Principal struct {
	UserID   ulid.ID   // 16 bytes
	DeviceID uint8     // 1 = primary, 2..6 = companions
}
```

```go
const MaxDevices = 6               // store: primary + five companions
const PrimaryDevice uint8 = 1
```

### 2.1 Token extraction (`BearerToken`)

```go
if h := r.Header.Get("Authorization"); len(h) > 7 && strings.EqualFold(h[:7], "bearer ") {
	return strings.TrimSpace(h[7:])
}
return r.URL.Query().Get("access_token")
```

* First `Authorization` header value; scheme compared case-insensitively **including the single space** (`"bearer "`); everything after byte 7 is whitespace-trimmed (so `bearer   tok  ` works — verified).
* If the header is a bearer header with length > 7 its (possibly empty after trim) value is used and the query is **not** consulted.
* Otherwise (no header, `"Bearer "` exactly, `Basic …`, etc.) the URL query parameter `access_token` (first value, percent-decoded) is used. WebSocket clients rely on this.

### 2.2 `Authenticate(token)` — used by every authenticated route

1. `Tokens.Verify(token)` (§3.3). Any error → unauthorized.
2. `GetDevice(p.UserID, p.DeviceID)`; any error (not found **or a transient store error**) → unauthorized.
3. `subtle.ConstantTimeCompare(KeyFingerprint(device.AuthKey), dkf)` must be 1 (length mismatch → 0) → else unauthorized.
4. On success the principal is placed in the request context.

### 2.3 Middleware 401 (exact)

```
HTTP/1.1 401 Unauthorized
WWW-Authenticate: Bearer realm="aether"
Content-Type: application/json
Cache-Control: no-store

{"code":"unauthorized","message":"missing or invalid access token"}\n
```

Consequences: removed companions, re-registered accounts (new auth key) and deleted accounts lose access on the **next request**, without any token revocation list. The Android client (`AuthenticatedHttp`) reacts to **any** 401 by forcing a token refresh and replaying the request once.

---

## 3. Access tokens (EdDSA JWT)

### 3.1 Keys and configuration

| Setting | Env var | Default | Format |
|---|---|---|---|
| signing key | `AETHER_JWT_SEED` | random key per process (tokens die on restart) | standard base64 of a 32-byte Ed25519 **seed** (`ed25519.NewKeyFromSeed`); wrong length → startup error `seed must be 32 bytes` |
| issuer | `AETHER_JWT_ISSUER` | `aether-gateway` | string |
| TTL | `AETHER_ACCESS_TTL` | `24h` | Go duration, must be > 0 |

Sharing the seed with the Go gateway lets tokens survive a Go→Rust cut-over.

### 3.2 Issue (`Tokens.Issue`)

```go
type claims struct {
	jwt.RegisteredClaims
	Device uint8 `json:"dev"`
	// KeyFP binds the token to the device's auth key, so a re-registered or re-linked device slot with the
	// same id does not inherit tokens issued to its predecessor.
	KeyFP string `json:"dkf"`
}
c := claims{
	RegisteredClaims: jwt.RegisteredClaims{
		Issuer:    t.issuer,
		Subject:   p.UserID.String(),
		IssuedAt:  jwt.NewNumericDate(now),
		NotBefore: jwt.NewNumericDate(now.Add(-30 * time.Second)),
		ExpiresAt: jwt.NewNumericDate(now.Add(t.ttl)),
		ID:        ulid.New().String(),
	},
	Device: p.DeviceID,
	KeyFP:  keyFP,
}
```

Exact serialisation (golang-jwt v5.4.0):

* Header JSON (map, sorted keys): `{"alg":"EdDSA","typ":"JWT"}` → segment `eyJhbGciOiJFZERTQSIsInR5cCI6IkpXVCJ9` (constant).
* Payload JSON, this key order, no whitespace:
  `{"iss":…,"sub":…,"exp":…,"nbf":…,"iat":…,"jti":…,"dev":…,"dkf":…}`
  (`aud` is omitted because empty). `dev` is always present (number), `dkf` always present (string).
* NumericDates are **integers**: each instant is truncated to whole seconds *independently* (`exp = floor(now+ttl)`, `nbf = floor(now−30s)`, `iat = floor(now)`).
* Segments are base64url without padding; signature = Ed25519(signing key, ASCII `header "." payload`), 64 bytes → 86 chars.
* `jti` = a fresh ULID per token (never checked on verify).
* Token response: §8.8.

### 3.3 Verify (`Tokens.Verify`)

Accept iff **all** hold (otherwise the middleware answers 401):

1. Exactly three `.`-separated segments; no CR/LF in segments; each segment RawURL-base64 (no padding accepted; non-strict trailing bits).
2. Header decodes as a JSON object; `alg` must be a string naming a registered method **and** be in the allow-list `["EdDSA"]` (HS256 / `none` / anything else rejected). `typ`, `kid` ignored.
3. Ed25519 signature valid under the configured public key (cofactorless, non-strict key decoding, canonical `S` required — use `ed25519-dalek` `verify`, **not** `verify_strict`).
4. Claims decode into the struct (Go decoding is case-insensitive on keys; extra claims allowed; `dev` must be a JSON integer 0..255, else malformed).
5. `exp` **required**; valid iff `now < exp` (no leeway; at exactly `exp` the token is expired — verified).
6. `nbf` if present: valid iff `now >= nbf` (inclusive — verified).
7. `iat` not validated. `aud` not validated.
8. `iss` required and must equal the configured issuer exactly.
9. `sub` must `ulid.Parse` (§1.7).
10. `dev` must be in `1..6`.
11. Returns `Principal{sub, dev}` and `dkf` (checked in §2.2).

### 3.4 Key fingerprint (`dkf`)

```go
func KeyFingerprint(authKey []byte) string {
	h := sha256.Sum256(authKey)
	return base64.RawURLEncoding.EncodeToString(h[:12])
}
```

16 ASCII chars. Re-registering or re-linking with a **different** auth key invalidates all old tokens; re-using the **same** auth key keeps them valid.

---

## 4. Device challenge-response

```go
const challengeTTL = 2 * time.Minute
const nonceSize    = 32
// authDomain separates device-auth signatures from every other use of the device key.
var authDomain = []byte("AETHER-AUTH-V1")

// DeviceAuthMessage is what a device signs to answer a challenge: domain || nonce || user id || device id.
func DeviceAuthMessage(nonce []byte, user ulid.ID, device uint8) []byte
```

Signed message layout (63 bytes for a 32-byte nonce):

| Offset | Length | Content |
|---|---|---|
| 0 | 14 | ASCII `AETHER-AUTH-V1` (`41 45 54 48 45 52 2d 41 55 54 48 2d 56 31`) |
| 14 | 32 | nonce exactly as stored/returned |
| 46 | 16 | user id, 16 raw ULID bytes |
| 62 | 1 | device id |

Signature: Ed25519 with the device **auth key** (`auth_key` registered for that device), 64 bytes. Mirrored by the client in `DeviceTokenAuthenticator.authMessage`.

---

## 5. Phone verification

### 5.1 `NormalizePhone`

```go
for i, r := range strings.TrimSpace(raw) {
	switch {
	case r == '+' && i == 0:
		b.WriteRune(r)
	case r >= '0' && r <= '9':
		b.WriteRune(r)
	case r == ' ' || r == '-' || r == '(' || r == ')' || r == '.':
	default:
		return "", ErrBadPhone
	}
}
s := b.String()
if len(s) < 9 || len(s) > 16 || s[0] != '+' || s[1] == '0' {
	return "", ErrBadPhone
}
```

* `TrimSpace` uses Unicode whitespace. Index `i` is the **byte** offset in the trimmed string; `+` only allowed at byte 0.
* Only ASCII digits; full-width digits rejected. Separators ` -().` dropped anywhere.
* Result `+` followed by 8..15 digits, first digit ≠ `0`.

| Input | Result (verified) |
|---|---|
| `+1 (415) 555-0100` | `+14155550100` |
| `+44 20 7946 0958` | `+442079460958` |
| `" +44 20 7946 0958 "` | `+442079460958` |
| `+12345678` (8 digits) | accepted |
| `+123456789012345` (15 digits) | accepted |
| `+1234567890123456` (16), `+1234567` (7) | `ErrBadPhone` |
| `4155550100`, `+0123456789`, `+1 415 abc`, `++4420`, `+4420+79460958`, `+４４2079460958` | `ErrBadPhone` |

### 5.2 Phone hash

`phone_hash = HMAC-SHA256(key = pepper, msg = ASCII E.164 string)` (32 bytes). Pepper: `AETHER_PHONE_PEPPER`, standard base64, decoded length ≥ 32 bytes (random 32 bytes when unset — then hashes do not survive restarts). The same pepper also derives the discovery OPRF key (§5.8). Numbers are never stored.

### 5.3 OTP code

```go
const otpTTL         = 10 * time.Minute
const otpMaxAttempts = 5
```

* Code = `DevOTP` (`AETHER_DEV_OTP`) when set, else `randomCode()`:
  read 8 random bytes, `v = big-endian uint64`; `limit = (1<<64-1)/1_000_000*1_000_000 = 18446744073709000000`; retry while `v >= limit`; code = `fmt.Sprintf("%06d", v % 1_000_000)` (6 ASCII digits, leading zeros kept).
* Stored `code_hash = SHA-256(context || code)` where `context` is:
  * registration (`purposeRegister`): the 16 raw session-ULID bytes;
  * account deletion via web (`purposeDelete`, other doc): `"AETHER-DELETE-OTP-V1"` || 16 session bytes.
  A session started for one purpose can never complete the other.
* The submitted code is an arbitrary string (no format check); compared as `ConstantTimeCompare(SHA-256(context||submitted), code_hash)`.

### 5.4 Send rate limit (`limiter`)

```go
otpRate: newLimiter(30 * time.Second)
```

* Key = `string(phone_hash)`; in-memory, **per replica**, minimum interval 30 s between *allowed* calls.
* `allow(key, now)`: deny iff an entry exists and `now − last < 30s` (denials do **not** refresh `last`); when allowed, `last = now`.
* When the map exceeds 100 000 entries, entries with `now − t >= interval` are pruned (on the allowing path).
* The slot is taken **before** the session is created and before the SMS is sent: a failed delivery still blocks a retry for 30 s.
* The same limiter instance is used by the web account-deletion start (`/v1/account/delete/web/start`): a deletion start and a registration start for the same number share the 30 s window.
* Formatting variants normalise to the same number (test: `+14155550100` then `+1 415 555 0100` → 429).

### 5.5 Delivery

| `DevOTP` | `Sender` | Behaviour |
|---|---|---|
| set | any | no SMS; the fixed code is the only accepted code (dev only) |
| empty | webhook configured | random code sent by webhook |
| empty | none | `ErrOTPUnavailable` → 503 (checked **before** rate limiting) |

Webhook sender (`AETHER_OTP_WEBHOOK_URL`, secret `AETHER_OTP_WEBHOOK_SECRET` std base64 ≥ 32 bytes, required with the URL):

* `POST <url>`, body = `json.Marshal(map[string]any{"to": e164, "code": code, "ttl_s": 600})` → keys **sorted**, no trailing newline, e.g. `{"code":"042133","to":"+447700900123","ttl_s":600}`.
* Headers: `Content-Type: application/json`; `X-Aether-Signature: <lowercase hex HMAC-SHA256(secret, exact body bytes)>`; Go default `User-Agent: Go-http-client/1.1`.
* HTTP client timeout 5 s; request bound to the incoming request context; **no retries**; redirects followed (Go default).
* Success iff status 2xx (body ignored). Failure → verification session deleted → handler returns **500 `internal`** (error is `deliver code: …`).

### 5.6 Verification session lifecycle (`checkCode`)

```
GetVerification(id)
  not found, or now >= expires_at        → ErrBadCode (401)      [expired rows are NOT deleted]
  other store error                      → 500
attempts = BumpVerificationAttempts(id)   (atomic increment, returns new value)
attempts > 5                              → DeleteVerification; ErrTooManyAttempts (429)
ConstantTimeCompare(hash(ctx||code), code_hash) fails → ErrBadCode (401)
DeleteVerification(id) (error → 500)      → success
```

* Attempts 1..5 are evaluated; the **6th call returns 429 even with the correct code** and deletes the session; later calls get 401 `bad_code` (session gone).
* Single use: a successful verification deletes the session; re-use → 401 `bad_code`.
* Not atomic in Go (get → bump → compare → delete): two concurrent correct submissions can both succeed. A Rust implementation may make it atomic (strictly safer, wire-identical).
* No background sweeper deletes expired sessions (or expired challenges); Rust may add one (not observable).

### 5.7 Registration lock (Two-Step Verification) on phone re-registration

```go
const registrationLockTokenSize = 32
lockHash(token) = SHA-256(token)
```

After the code check succeeded (code already consumed): `UserByPhoneHash(phone_hash)`;
not found → pass; other error → 500; user without lock → pass; else require `len(registration_lock) == 32 && ConstantTimeCompare(SHA-256(registration_lock), users.registration_lock) == 1`, otherwise `ErrRegistrationLocked` → **423** `registration_locked`. A wrong PIN token therefore needs a fresh OTP. The lock survives re-registration. (The lock is set via `PUT/DELETE /v1/account/registration-lock`, appendix.) **Passkey recovery does not check the lock.**

### 5.8 Contact-discovery publication

`Config.Discovery` is always wired in production (`directory.Index`). Two steps:

1. **`StartPhone` (registration purpose only)**, while the number is in memory: `bucket, tag = Entry(e164)`; stored in the verification session (`discovery_bucket` int NOT NULL DEFAULT 0, `discovery_tag` bytea NULL). An `Entry` error → 500 and no session.
2. **After a successful `Register`** in `VerifyPhone`, if `v.DiscoveryTag != nil`: `SetDiscovery(user, bucket, tag)` — replaces the user's previous entry and deletes **any other user's** entry with the same tag (the number moved). Errors are only logged (`discovery entry not published`); the registration still answers 200. Passkey registrations publish nothing. Abandoned verifications publish nothing.

Entry derivation (`directory/oprf.go`, specified fully in the directory contract):

* OPRF key `k`: for `ctr` in 0..255, `HMAC-SHA256(pepper, "Aether_Discovery_OPRF_Key_v1" || BE32(ctr))`, first value accepted as a P-256 scalar (`1 ≤ k < n`).
* `H2C(e164)`: for `ctr` in 0..255, `x = SHA-256("Aether_Discovery_H2C_v1" || byte(ctr) || e164) mod p`; first `x` with `x³−3x+b` a square; `y` = the **even** root.
* `tag = SHA-256("Aether_Discovery_Tag_v1" || X)` where `X` = 32-byte big-endian x-coordinate of `k·H2C(e164)`.
* `bucket = big-endian uint16 of SHA-256("Aether_Discovery_Bucket_v1" || e164)[0..2]`.
* Vector (`TestCrossLanguageVectors`): pepper `test-pepper`, `+447400123456` → scalar `8d49956a6e383415dda119965c7bb7d111825fdde4b75bc52a75f3f035de7c10`, point `04dede15bc12541459f1bdab57753d8a6c00a4af6e31d1f8eb8c059484d6ccd9e907870aac22e293a9e6d7c13d32a79a0529a5fc5d695a04c9eaf3bdc056ddeaf0`, tag `f0d599473a011ed50405da73553dbbe19c5d8bdda78ba9db65b6147d0ed9a2e7`, bucket `30166`.

---

## 6. Device registration body (`registrationBody`) and validation

```go
type registrationBody struct {
	IdentityKey                httpx.Bytes `json:"identity_key"`
	IdentityAgreementKey       httpx.Bytes `json:"identity_agreement_key,omitempty"`
	IdentityAgreementSignature httpx.Bytes `json:"identity_agreement_signature,omitempty"`
	AuthKey                    httpx.Bytes `json:"auth_key"`
	RegistrationID             uint32      `json:"registration_id"`
	EncryptedName              httpx.Bytes `json:"encrypted_name,omitempty"`
}
```

It is **embedded** (flattened) into the phone-verify, passkey-finish, `POST /v1/devices` and `POST /v1/devices/link` bodies. All fields optional at the JSON level (missing = zero value).

```go
const signatureSize = ed25519.SignatureSize // 64
const curveKeySize  = 32
const keyTypeX25519   byte = 0x05
const keyTypeMLKEM768 byte = 0x0A
```

`validate(primary bool)` — order matters for which error wins:

| Step | Applies to | Check | Failure |
|---|---|---|---|
| 1 | primary | `len(identity_key) == 32` | 400 `…identity key must be 32 bytes` |
| 2 | primary | agreement (below) | 400 or 401 |
| 3 | all | `len(auth_key) == 32` | 400 `…auth key must be 32 bytes` |
| 4 | all | `1 <= registration_id <= 2147483647` (`1<<31-1`) | 400 `…registration id` |
| 5 | all | `len(encrypted_name) <= 512` bytes (decoded) | 400 `…device name too long` |

Agreement (`identity_agreement_key` + `identity_agreement_signature`):

* both empty → no agreement (allowed; can be published later with a prekey upload).
* otherwise `verifyAgreement(identity, key, sig)`:
  1. `len(key) != 32` → 400 `…identity agreement key must be 32 bytes` (also when key empty but signature present);
  2. `len(sig) != 64 || len(identity) != 32 || !Ed25519.Verify(identity, 0x05 || key, sig)` → **401** `unauthorized` (`ErrBadSignature`), also when the signature is empty but the key present.
* The X25519 key itself is not validated (any 32 bytes).

`primary = true` for phone verify and passkey finish; `false` for `POST /v1/devices` and `POST /v1/devices/link` (identity and agreement fields are then **not** validated by `validate`; `POST /v1/devices` ignores them entirely).

Nothing else about the keys is checked (all-zero auth keys are accepted).

---

## 7. `Register` storage semantics (shared by phone verify and passkey finish/login)

Input: `User` (new ULID or existing id, `phone_hash` xor/and passkey fields), identity key, optional agreement, primary device `{auth_key, registration_id, encrypted_name}`. One transaction (Postgres; memory store under one mutex):

1. If both `phone_hash` and `passkey_credential_id` are nil → `store.ErrInvalidInput` (400).
2. Look up an existing user `WHERE (phone_hash = $1) OR (passkey_credential_id = $2)` (`FOR UPDATE`).
3. **Existing** (re-registration):
   * keep `id`, `created_at`, `registration_lock`;
   * if the new `phone_hash` is nil keep the old one; if the new passkey credential is nil keep the old passkey id/public key/sign count;
   * `DELETE FROM devices WHERE user_id` — cascades signed/one-time/PQ prekeys and mailbox queues of **every** device (push endpoints live on the device row);
   * update the user row.
   **Not** removed: added passkeys (`account_passkeys`), username, discovery entry, pending challenges.
4. **New**: insert user (`created_at = now()`); a ULID collision → `ErrConflict` (409).
5. Upsert `identity_keys(user_id, public_key, agreement_key, agreement_signature)` — agreement **replaced or cleared (NULL)**.
6. Insert device `(user_id, 1, auth_key, registration_id, encrypted_name)`; `created_at = last_seen_at = now()`.

The response always reports `device_id: 1` (constant, `store.PrimaryDevice`).

---

## 8. Route reference

Legend: **Auth** = `anon` (no token checked) or `bearer` (middleware §2; any device of any account unless stated).

### 8.1 `POST /v1/auth/phone/start` — anon

Request JSON:
```go
var body struct {
	Phone string `json:"phone"`
}
```

Order: decode (400) → normalise (400 `ErrBadPhone`) → no sender & no dev OTP (503) → phone hash → rate limit (429 `auth: rate limited`) → new session ULID → code → session `{id, phone_hash, code_hash, attempts 0, expires_at = now+10m, discovery entry}` → `CreateVerification` → send (failure: delete session, 500).

Response 200 (map → sorted keys):
```json
{"expires_in":600,"session_id":"01HWX6PB00041061050R3GG28A"}
```
`expires_in = int(otpTTL.Seconds())`.

### 8.2 `POST /v1/auth/phone/verify` — anon

Request JSON (flat):
```go
var body struct {
	SessionID        string      `json:"session_id"`
	Code             string      `json:"code"`
	RegistrationLock httpx.Bytes `json:"registration_lock,omitempty"`
	registrationBody
}
```
Accepted keys: `session_id, code, registration_lock, identity_key, identity_agreement_key, identity_agreement_signature, auth_key, registration_id, encrypted_name`.

Order (each step's failure short-circuits):

| # | Step | Failure |
|---|---|---|
| 1 | decode JSON | 400 `invalid` |
| 2 | `ulid.Parse(session_id)` | **401 `bad_code`** |
| 3 | `validate(primary=true)` — **before** any attempt is consumed (a forged agreement signature → 401 and the same session can be retried) | 400 / 401 `unauthorized` |
| 4 | `checkCode` (§5.6) | 401 `bad_code` / 429 `rate_limited` (`auth: too many attempts`) / 500 |
| 5 | registration lock (§5.7) | 423 |
| 6 | `Register` with `User{ID: new ULID, PhoneHash}` (§7) | 400/409/500 |
| 7 | discovery publish (§5.8), errors ignored | — |

Response 200 (struct order):
```go
type registeredResponse struct {
	UserID   string `json:"user_id"`
	DeviceID uint8  `json:"device_id"`
}
```
```json
{"user_id":"01HWX6PB00041061050R3GG28A","device_id":1}
```
The user id is the **existing** id on re-registration.

### 8.3 `POST /v1/auth/passkey/register/start` — anon

Request body **ignored entirely** (not read; any content accepted — the client sends `{}`).

Side effect: allocate `user_id = ulid.New()`; store challenge `{nonce: 32 random bytes, purpose "passkey", user_id, device_id 0/NULL, expires_at = now+2m}`.

Response 200 (map → sorted keys), all byte values **RawURL base64**:
```json
{"challenge":"AAECAwQFBgcICQoLDA0ODxAREhMUFRYXGBkaGxwdHh8","rp_id":"aether.local","user_handle":"AY86aywAAQIDBAUGBwgJCg","user_id":"01HWX6PB00041061050R3GG28A"}
```
`user_handle` = RawURL(16 raw bytes of `user_id`). `rp_id` = `AETHER_WEBAUTHN_RP_ID` (default `aether.local`). Store error → 500.

### 8.4 `POST /v1/auth/passkey/register/finish` — anon

```go
var body struct {
	Challenge         httpx.Bytes `json:"challenge"`
	CredentialID      httpx.Bytes `json:"credential_id"`
	ClientDataJSON    httpx.Bytes `json:"client_data_json"`
	AttestationObject httpx.Bytes `json:"attestation_object"`
	registrationBody
}
```

| # | Step | Failure |
|---|---|---|
| 1 | decode | 400 |
| 2 | `validate(primary=true)` (challenge not yet consumed) | 400/401 |
| 3 | `TakeChallenge(challenge)` — consumed now; must exist, be unexpired, purpose `passkey`, **non-zero** user id (i.e. a registration challenge) | 401 `unauthorized` |
| 4 | `VerifyRegistration` (§9) with `credential_id` (absent → not compared) | 401 `unauthorized` |
| 5 | `UserByPasskey(cred.ID)` exists (registration passkey of any user) | **409 `conflict`** |
| 6 | `Register(User{ID: challenge.user_id, passkey_credential_id, passkey_public_key = SPKI DER, passkey_sign_count})` | 400/409/500 |

Response 200 `{"user_id":"<challenge user id>","device_id":1}`. No discovery publication. Re-use of the challenge → 401.
Note: an existing **added** passkey (`account_passkeys`) with the same credential id is *not* detected here.

### 8.5 `POST /v1/auth/passkey/login/start` — anon

Body ignored. Store challenge `{nonce 32 bytes, purpose "passkey", user_id zero/NULL, expires_at now+2m}`.
Response 200: `{"challenge":"<RawURL>","rp_id":"aether.local"}`.

### 8.6 `POST /v1/auth/passkey/login/finish` — anon (account recovery onto a new primary)

```go
var body struct {
	Challenge         httpx.Bytes `json:"challenge"`
	CredentialID      httpx.Bytes `json:"credential_id"`
	ClientDataJSON    httpx.Bytes `json:"client_data_json"`
	AuthenticatorData httpx.Bytes `json:"authenticator_data"`
	Signature         httpx.Bytes `json:"signature"`
	registrationBody
}
```

| # | Step | Failure |
|---|---|---|
| 1 | decode | 400 |
| 2 | `validate(primary=true)` | 400/401 |
| 3 | `TakeChallenge` — consumed; purpose `passkey` with **zero** user id (a login challenge) | 401 |
| 4a | `UserByPasskey(credential_id)` found (registration passkey): `VerifyAssertion(…, user.passkey_public_key, user.passkey_sign_count)` | 401 |
| 5a | `UpdatePasskeySignCount(user, newCount)` (separate write, before Register) | 500 |
| 6a | `Register(User{ID, passkey cred/key, sign_count=newCount})` (phone hash kept, lock kept) | — |
| 4b | not found → `PasskeyByCredential(credential_id)` (added passkey); missing → 401 | 401 |
| 5b | `VerifyAssertion(…, added.public_key, added.sign_count)`; then `TouchPasskey(user, cred, newCount, now)` | 401 / 404 / 500 |
| 6b | `GetUser`; `Register(User = full existing user row)` | — |

Response 200 `{"user_id":"<existing id>","device_id":1}`. All previous devices, their prekeys and tokens are gone. The registration lock is **not** checked.

### 8.7 `POST /v1/auth/challenge` — anon

```go
type deviceRef struct {
	UserID   string `json:"user_id"`
	DeviceID uint8  `json:"device_id"`
}
```

| # | Step | Failure |
|---|---|---|
| 1 | decode (`device_id` > 255 → decode error) | 400 |
| 2 | `ulid.Parse(user_id)` | **401 `unauthorized`** |
| 3 | `GetDevice(user, device)` not found (incl. device 0) | 401; other store error 500 |
| 4 | store challenge `{nonce 32 random, purpose "device", user, device, expires now+2m}` | 500 |

Response 200 (sorted): `{"expires_in":120,"nonce":"AAECAwQFBgcICQoLDA0ODxAREhMUFRYXGBkaGxwdHh8="}` — nonce in **standard padded** base64 (the client decodes with `Base64.getDecoder()`, which rejects `-`/`_`).
No rate limiting. 200 vs 401 reveals whether a `(user, device)` exists (existing behaviour).

### 8.8 `POST /v1/auth/token` — anon

Flat body: `{"user_id": string, "device_id": uint8, "nonce": bytes, "signature": bytes}`
```go
var body struct {
	deviceRef
	Nonce     httpx.Bytes `json:"nonce"`
	Signature httpx.Bytes `json:"signature"`
}
```

| # | Step | Failure |
|---|---|---|
| 1 | decode | 400 |
| 2 | `ulid.Parse(user_id)` | 401 |
| 3 | `TakeChallenge(nonce)` — **consumed even if later checks fail**; must be unexpired (`now < expires_at`), purpose `device`, same user, same device | 401 |
| 4 | `GetDevice` (device may have been removed meanwhile) | 401 |
| 5 | `len(signature) == 64 && Ed25519.Verify(device.auth_key, DeviceAuthMessage(nonce, user, device), signature)` | 401 `unauthorized` |
| 6 | `TouchDevice(user, device, now)` — sets `last_seen_at`; error ignored | — |
| 7 | issue JWT (§3.2) with `dkf = KeyFingerprint(device.auth_key)` | 500 |

Response 200 (sorted keys):
```json
{"access_token":"<jwt>","expires_in":86400,"token_type":"Bearer"}
```
`expires_in = int(ttl.Seconds())` (truncated). The client caches the token until `expires_in − 60 s`.

### 8.9 `GET /v1/devices` — bearer (any device)

Response 200:
```go
type deviceResponse struct {
	DeviceID       uint8       `json:"device_id"`
	RegistrationID uint32      `json:"registration_id"`
	EncryptedName  httpx.Bytes `json:"encrypted_name,omitempty"`
	CreatedAt      time.Time   `json:"created_at"`
	LastSeenAt     time.Time   `json:"last_seen_at"`
}
// body: map[string]any{"devices": out}   (out is never null: [] when empty)
```
```json
{"devices":[{"device_id":1,"registration_id":77,"created_at":"2026-01-02T03:04:05.123456Z","last_seen_at":"2026-01-02T03:04:05Z"},{"device_id":2,"registration_id":5,"encrypted_name":"AQID","created_at":"…","last_seen_at":"…"}]}
```
Sorted by `device_id` ascending. `encrypted_name` omitted when empty. Push endpoints are **not** listed. `last_seen_at` changes only on token issuance (and starts at `now()` on insert in Postgres; the memory store leaves both times at the zero value `0001-01-01T00:00:00Z`).

### 8.10 `POST /v1/devices` — bearer, **primary only** (link a companion directly)

Body: `registrationBody` (flat). Order: decode (400) → caller device ≠ 1 → **403** → `validate(primary=false)` (400) → `AddDevice` → 201.
`identity_key` / agreement fields are accepted and **ignored** (not compared with the account identity — unlike `/v1/devices/link`).

`AddDevice`: lock the user row (`SELECT … FOR UPDATE`), pick the **lowest free id in 2..6**, insert; none free → **409 `device_limit`**; unknown user → 404. Concurrency: 8 parallel adds → exactly 5 succeed (storetest).

Response **201** `{"user_id":"<caller user>","device_id":<n>}`.

### 8.11 `DELETE /v1/devices/{device}` — bearer

1. `strconv.ParseUint(device, 10, 8)`: decimal digits only, leading zeros allowed (`007` → 7), no sign, ≤ 255 → else **400** `auth: invalid request`.
2. `device == 1` → **403** (nobody can remove the primary).
3. caller is a companion and `device != caller.device` → **403**.
4. `RemoveDevice` → not found → **404** (e.g. `0`, `7..255`, already removed).
5. **204**. The row delete cascades the device's prekeys, mailbox and push endpoint; its tokens fail on the next request. A removed slot is reused by the next link (lowest free id).

### 8.12 `PUT /v1/devices/self/push` — bearer

```go
var body struct {
	Kind    string `json:"kind"`
	Address string `json:"address"`
}
const maxPushAddress = 2048
```

Validation (in order): `kind` ∈ {`fcm`, `unifiedpush`} exactly (case-sensitive) else 400 `unknown push kind`; `address != ""` and `len(address) <= 2048` **bytes** else 400 `push address`; `unifiedpush` requires `strings.HasPrefix(address, "https://")` (case-sensitive) else 400 `UnifiedPush endpoints must be https URLs`. FCM tokens are otherwise unvalidated.
Stores `(push_kind, push_address)` on the caller's device row (replacing). Missing device → 404. Response **204**.

### 8.13 `DELETE /v1/devices/self/push` — bearer

Clears both columns (NULL). Always **204** (also when none was set); 404 only if the device row vanished.

### 8.14 `PUT /v1/keys` — bearer

Body: raw protobuf `aether.wire.v1.PreKeyUpload`, limit **`1<<20` bytes**; oversize or unparsable → **400** `{"code":"invalid","message":"malformed PreKeyUpload"}`. An empty body is a valid empty message (→ 204).

```proto
message SignedPreKey { uint32 key_id = 1; bytes public_key = 2; bytes signature = 3; uint64 created_at = 4; }
message OneTimePreKey { uint32 key_id = 1; bytes public_key = 2; }
message PqPreKey { uint32 key_id = 1; bytes public_key = 2; bytes signature = 3; bool last_resort = 4; }
message PreKeyUpload {
  bytes identity_key = 1;
  SignedPreKey signed_prekey = 2;
  repeated OneTimePreKey one_time_prekeys = 3;
  repeated PqPreKey pq_prekeys = 4;
  PqPreKey last_resort_pq_prekey = 5;
  bytes identity_agreement_key = 6;
  bytes identity_agreement_signature = 7;
}
```

```go
const maxOneTimeUpload = 200
const pqPublicKeySize  = 1184 // ML-KEM-768 encapsulation key
```

Processing order (first failure wins):

| # | Check | Failure |
|---|---|---|
| 1 | `identity = IdentityKey(caller user)` | 404 if missing |
| 2 | if `identity_key` non-empty: `ConstantTimeCompare(identity_key, identity)` | **409 `identity_mismatch`** |
| 3 | if agreement key **or** signature non-empty: `verifyAgreement(stored identity, key, sig)` (§6) — any device of the account may (re-)publish | 400 (key size) / 401 |
| 4 | if `signed_prekey` present: `len(public_key) == 32 && verify(public_key, signature)` | **401** (a wrong-size SPK is 401, not 400) |
| 5 | `len(one_time_prekeys) <= 200 && len(pq_prekeys) <= 200` (last resort not counted) | 400 `at most 200 keys per upload` |
| 6 | each one-time key `len(public_key) == 32` (no signature) | 400 `one-time prekey size` |
| 7 | each PQ key `len(public_key) == 1184` | 400 `ML-KEM-768 key must be 1184 bytes` |
| 7' | … and `verify(public_key, signature)` | 401 |
| 8 | `last_resort_pq_prekey` if present: same as 7/7' | 400/401 |
| 9 | if agreement: `SetIdentityAgreement` (own statement, **committed before** step 10) | 404/500 |
| 10 | `PutPreKeys` (one transaction) | 404 (device gone) / 500 |

Signature rule (`verify(pub, sig)`): `len(sig) == 64` and Ed25519 under the **stored** account identity over either
`pub` (raw) **or** `prefix || pub`, where `prefix = 0x0A` if `len(pub) == 1184` else `0x05`. A 32-byte key signed with the `0x0A` prefix is rejected.
The uploaded `last_resort` flag and `created_at` are ignored; the message position decides.

`PutPreKeys` storage semantics (Postgres; device row locked `FOR UPDATE`, missing → 404):

* signed prekey: upsert by `(user, device, key_id)` with `created_at = now()`; then keep only the 2 newest rows (`ORDER BY created_at DESC, key_id DESC LIMIT 2`). Bundles serve the newest. (Memory store keeps only one; observably equivalent.)
* one-time keys: upsert by key id (same id replaces the public key) — append semantics otherwise.
* PQ keys: upsert by key id with `last_resort = false`.
* last resort: delete the device's current last-resort row, then upsert by key id with `last_resort = true` (at most one per device: unique partial index).
* Key ids go into `integer` columns: ids ≥ 2³¹ make Postgres fail → 500 (client ids are 1..0xFFFFFF).

Response **204**.

### 8.15 `GET /v1/keys/count` — bearer

Response 200 (`map[string]int`, sorted): `{"one_time":N,"pq":M}` — counts for the **calling device**; `pq` excludes the last-resort key. No keys ever uploaded → `{"one_time":0,"pq":0}`. Pinned by test: exactly `{"one_time":2,"pq":1}`.

### 8.16 `GET /v1/keys/{user}/{device}` — bearer (any authenticated device; no relationship check)

1. `ulid.Parse(user)` fails → **404 `not_found`** (lower case accepted).
2. `device == "*"` (after percent-decoding) → all bundles:
   * `ListDevices(user)` sorted by id; for each, `TakeBundle`; devices without a bundle (`ErrNotFound`) are skipped; other errors → 500;
   * zero bundles (unknown user included) → **404**;
   * 200 protobuf `PreKeyBundles{bundles}` in device-id order. **Consumes one one-time key and one one-time PQ key per device**, not atomic across devices.
3. otherwise `ParseUint(device, 10, 8)`; error or `0` → **400** `auth: invalid request` (`01` → 1 accepted, `+1` rejected).
4. `TakeBundle(user, device)`: no device, no identity, or **no signed prekey** → **404**.
5. 200 protobuf `PreKeyBundle`, `Content-Type: application/x-protobuf`, `Cache-Control: no-store`.

```proto
message PreKeyBundle {
  bytes user_id = 1;                       // 16 raw ULID bytes
  uint32 device_id = 2;
  uint32 registration_id = 3;
  bytes identity_key = 4;                  // Ed25519, 32 bytes
  SignedPreKey signed_prekey = 5;          // key_id, public_key, signature (created_at never set)
  OneTimePreKey one_time_prekey = 6;       // absent when exhausted
  PqPreKey pq_prekey = 7;                  // one-time PQ (last_resort=false) else last resort (last_resort=true); absent if neither
  bytes identity_agreement_key = 8;        // empty/absent if never published
  bytes identity_agreement_signature = 9;
}
message PreKeyBundles { repeated PreKeyBundle bundles = 1; }
```

There is **no JSON bundle shape**; bundles are protobuf only.

`TakeBundle` (one transaction):
* `registration_id` from the device row, identity + agreement from `identity_keys` (agreement set iff `agreement_key` non-empty);
* newest signed prekey (`ORDER BY created_at DESC, key_id DESC LIMIT 1`);
* **delete and return** the one-time key with the **lowest key id** (`FOR UPDATE SKIP LOCKED`: concurrent fetchers get distinct keys);
* **delete and return** the lowest-id non-last-resort PQ key; if none, **return without deleting** the last-resort key (`last_resort = true`); if none, no `pq_prekey`.

Storetest pin: 20 OTKs + 3 PQ + 1 last resort, 20 concurrent fetches → 20 distinct OTKs, each PQ key once, last resort 17 times; 21st fetch: no OTK, last-resort PQ.

---

## 9. WebAuthn (passkeys)

```go
const (
	flagUserPresent  = 0x01
	flagUserVerified = 0x04
	flagAttested     = 0x40
)
type RelyingParty struct {
	ID      string   // AETHER_WEBAUTHN_RP_ID, default "aether.local"
	Origins []string // AETHER_WEBAUTHN_ORIGINS (comma list, trimmed), default "https://"+ID
}
```

Android passkeys produce origins `android:apk-key-hash:<…>`; they must be listed in `AETHER_WEBAUTHN_ORIGINS`. (`/.well-known/assetlinks.json` is served by the server package; see the server contract.)

### 9.1 `clientDataJSON` check

```go
type clientData struct {
	Type      string `json:"type"`
	Challenge string `json:"challenge"`
	Origin    string `json:"origin"`
}
```
* `json.Unmarshal` (lenient: unknown fields such as `crossOrigin`, `topOrigin` ignored; keys case-insensitive). Invalid JSON → fail.
* `type` must equal `webauthn.create` (registration) / `webauthn.get` (assertion) exactly.
* `challenge` decoded with **RawURL** (padding or std alphabet → fail) and constant-time compared with the request `challenge` bytes.
* `origin` must be an exact member of `Origins`.

### 9.2 Authenticator data

| Offset | Length | Field |
|---|---|---|
| 0 | 32 | `rpIdHash` |
| 32 | 1 | flags |
| 33 | 4 | `signCount` (big-endian uint32) |
| 37 | … | if flags & 0x40 (AT): AAGUID (16), credIdLen (2, BE), credId, COSE key (CBOR) |

* `len < 37` → fail.
* AT set: `len(rest) >= 18`; `1 <= credIdLen <= 1023` and enough bytes; COSE key = first CBOR item of the remainder and must be a map. **Bytes after the COSE key (extensions, ED flag 0x80) are ignored.**
* AT required for registration; for assertions AT is optional but parsed if set.
* `checkAuthData`: `rpIdHash == SHA-256(rp.ID)` (constant time), `UP` (0x01) set, `UV` (0x04) set. BE/BS flags ignored.

### 9.3 Registration (`VerifyRegistration`)

1. client data check (`webauthn.create`).
2. CBOR-decode `attestation_object` (§9.7); **trailing bytes after the top-level item are ignored**; must be a map.
3. `authData = m["authData"]` as bytes (missing/wrong type → nil → "too short").
4. `fmt = m["fmt"]` as string ∈ {`none`, `packed`, `android-key`, `android-safetynet`, `apple`}; anything else (incl. `tpm`, `fido-u2f`, missing) → fail. **`attStmt` is never inspected or verified** — every allowed format is treated like `none`.
5. parse auth data (AT required) + `checkAuthData`.
6. if request `credential_id` is **non-nil** (present in JSON, even `""`/`null`) it must equal the attested credential id byte-for-byte. Absent → skipped. (Verified: absent → 200, `""` → 401, `null` → 401.)
7. COSE → public key (§9.4) → stored as PKIX SubjectPublicKeyInfo DER (§9.5); sign count from auth data (not checked).

### 9.4 COSE key

Map keys are CBOR ints. Values read as `int64` (an absent/mistyped entry reads as 0 / nil):
`kty = m[1]`, `alg = m[3]`, `crv = m[-1]`, `x = m[-2]` (bytes), `y = m[-3]` (bytes).

| Accepted combination | Requirements |
|---|---|
| EC2 / ES256 / P-256: `kty=2, alg=-7, crv=1` | `len(x)=len(y)=32`; point must be on P-256 (coordinates < p) |
| OKP / EdDSA / Ed25519: `kty=1, alg=-8, crv=6` | `len(x)=32`; **no point validation** |

Everything else (RS256 `-257`, Ed25519 `-19`, P-384, …) → fail. Other map entries ignored.

### 9.5 Stored public key encoding (DB compatibility)

`x509.MarshalPKIXPublicKey`:
* P-256 (91 bytes): `3059301306072a8648ce3d020106082a8648ce3d030107034200` ‖ `04` ‖ X ‖ Y
* Ed25519 (44 bytes): `302a300506032b6570032100` ‖ 32-byte key

### 9.6 Assertion (`VerifyAssertion`)

1. client data check (`webauthn.get`).
2. parse auth data (AT optional) + `checkAuthData`.
3. `signed = authenticatorData || SHA-256(clientDataJSON)` (raw request bytes).
4. Parse stored DER: ECDSA → `ecdsa.VerifyASN1(pub, SHA-256(signed), signature)` (DER-encoded signature required, raw r‖s rejected, high-S accepted); Ed25519 → `ed25519.Verify(pub, signed, signature)`; other key types → fail. Unparsable DER → error (wrapped as 401).
5. Counter: `if (new != 0 || stored != 0) && new <= stored → fail` ("signature counter did not increase"). Both zero passes (authenticators without counters).
6. Returns `new`, which the caller persists.

Every WebAuthn failure surfaces as **401 `unauthorized` / `authentication failed`**.

### 9.7 CBOR decoder (strict subset; must match accept/reject behaviour)

```go
const maxCBORDepth = 16
```

* Head: `major = b>>5`, `info = b&0x1F`; `info < 24` immediate; 24/25/26/27 → 1/2/4/8-byte big-endian argument (truncated → error); **28..31 (reserved/indefinite/break) → error**.
* Major 0 → `int64` when ≤ MaxInt64 else `uint64`. Major 1 → `-1 - arg` (arg > MaxInt64 → error).
* Major 2/3 → byte/text string of `arg` bytes (copied; text **not** UTF-8 validated); `arg > remaining` → error.
* Major 4 → array; `arg > remaining bytes` → error (cheap length bound); items decoded at depth+1.
* Major 5 → map; same length bound; **keys must decode to `int64` or text** (byte-string/uint64/float keys → error); **duplicate keys → error**; key order and canonical (minimal) encodings are **not** enforced.
* Major 6 (tag) → tag number ignored, inner item decoded at depth+1.
* Major 7: `20` false, `21` true, `22` null, `23` undefined (→ null), `25` half float, `26` float32, `27` float64; anything else (incl. `24` one-byte simple, 0..19) → error.
* Depth: top item depth 0, nested items depth+1; `depth > 16` → error.
* Returns `(item, rest)`; callers ignore `rest` (trailing data allowed).

Reject vectors (`TestCBORDecoderRejectsMalformed`): `[]`, `1f`, `5f`, `59 00`, `42 01`, `a1 01`, `a2 01 01 01 02` (dup key), `a1 41 00 01` (bytes key), 40 × `81` (depth).
Accept vector: `a2 01 02 20 f5 ff` → `{1: 2, -1: true}` with rest `ff`.

---

## 10. Storage model (fields this subsystem relies on)

| Table | Columns / constraints that matter |
|---|---|
| `users` | `id bytea(16) PK`; `phone_hash bytea(32) UNIQUE NULL`; `passkey_credential_id bytea UNIQUE NULL`; `passkey_public_key bytea` (SPKI DER); `passkey_sign_count bigint DEFAULT 0`; `registration_lock bytea(32) NULL`; `created_at`; CHECK phone or passkey present |
| `devices` | PK `(user_id, device_id)`; `device_id smallint CHECK 1..6`; `auth_key bytea(32)`; `registration_id integer CHECK > 0`; `encrypted_name bytea NULL`; `created_at`, `last_seen_at DEFAULT now()`; `push_kind text NULL CHECK IN ('fcm','unifiedpush')`; `push_address text NULL CHECK octet_length <= 2048`; both NULL or both set; `ON DELETE CASCADE` from users |
| `identity_keys` | PK `user_id`; `public_key bytea(32)`; `agreement_key bytea(32) NULL`; `agreement_signature bytea(64) NULL`; both NULL or both set |
| `signed_prekeys` | PK `(user,device,key_id integer)`; `public_key(32)`; `signature(64)`; `created_at`; cascade from device |
| `one_time_prekeys` | PK `(user,device,key_id)`; `public_key(32)` |
| `pq_prekeys` | PK `(user,device,key_id)`; `public_key(1184)`; `signature(64)`; `last_resort bool`; unique partial index one last resort per device |
| `verification_sessions` | `id(16) PK`; `phone_hash(32)`; `code_hash(32)`; `attempts smallint`; `expires_at`; `discovery_bucket int NOT NULL DEFAULT 0`; `discovery_tag bytea NULL` (also an unused `verified bool`) |
| `auth_challenges` | `nonce bytea(32) PK`; `purpose text CHECK IN ('device','passkey','passkey-add','link','account-delete')`; `user_id bytea NULL`; `device_id smallint NULL`; `expires_at` |
| `account_passkeys` | `credential_id bytea(1..1023) PK`; `user_id`; `public_key`; `sign_count bigint`; `created_at`; `last_used_at NULL` |

Challenge purposes: `"device"`, `"passkey"` (registration: user id set; login: user id zero/NULL), `"passkey-add"`, `"link"`, `"account-delete"`. All purposes share one nonce namespace; **taking a nonce deletes it whatever the purpose**, so e.g. sending a passkey challenge to `/v1/auth/token` burns it.

### 10.1 Single-use and expiry summary

| Object | TTL | Expired when | Consumed by | Consumed on failure? |
|---|---|---|---|---|
| verification session | 10 min | `now >= expires_at` | successful code check; attempt 6; delivery failure | wrong code: no (attempt counted); expired: not deleted |
| device challenge | 2 min | `now >= expires_at` | `/v1/auth/token` | **yes** (any mismatch or bad signature) |
| passkey registration / login challenge | 2 min | same | `…/finish` | **yes** (after body validation passed) |
| link code (`purpose link`) | 10 min | same | `/v1/devices/link` | yes |
| one-time prekey / one-time PQ prekey | none | — | each bundle fetch (incl. `*`, incl. `HEAD`) | — |
| last-resort PQ key | none | — | never consumed | — |
| access token | `AETHER_ACCESS_TTL` (24 h) | `now >= exp` | not single use | — |

### 10.2 Atomicity / ordering requirements

* `Register`: one transaction (lookup `FOR UPDATE` → delete devices → update/insert user → upsert identity → insert primary).
* `AddDevice`: lock user row, lowest free id, insert — must be race-free (5 of 8 concurrent succeed).
* `TakeChallenge`: atomic delete-returning (`DELETE … RETURNING`), then expiry check.
* `TakeBundle`: one transaction; concurrent fetchers must never receive the same one-time key.
* `PutPreKeys`: one transaction; identity-agreement update is a **separate, earlier** write.
* Passkey login: sign-count update (or `TouchPasskey`) is a separate write **before** `Register`.
* Discovery publish: after `Register`, separate, best effort.
* `TouchDevice` after signature verification, best effort.

---

## 11. Constants (verbatim Go)

```go
// service.go
otpTTL         = 10 * time.Minute
otpMaxAttempts = 5
challengeTTL   = 2 * time.Minute
nonceSize      = 32
maxOneTimeUpload = 200
pqPublicKeySize  = 1184 // ML-KEM-768 encapsulation key
signatureSize    = ed25519.SignatureSize
curveKeySize     = 32
maxPushAddress   = 2048
var authDomain = []byte("AETHER-AUTH-V1")
var deleteCodeDomain = []byte("AETHER-DELETE-OTP-V1")
keyTypeX25519   byte = 0x05
keyTypeMLKEM768 byte = 0x0A
otpRate: newLimiter(30 * time.Second), deleteLockRate: newLimiter(30 * time.Second)
// validate(): RegistrationID == 0 || RegistrationID > 1<<31-1 ; len(EncryptedName) > 512
// token.go
NotBefore: now.Add(-30 * time.Second)
// Verify: c.Device < 1 || c.Device > 6 → reject
// phone.go: limiter prune threshold len(l.last) > 100_000 ; webhook client Timeout: 5 * time.Second
// account.go
registrationLockTokenSize = 32
// linking.go
linkTTL = 10 * time.Minute ; provisioningIDBytes = 16 ; maxEnvelopeBytes = 16 * 1024
// cbor.go
maxCBORDepth = 16
// webauthn.go: credential id length 1..1023
// http.go: PUT /v1/keys ReadProto limit 1<<20
// httpx: MaxJSONBody = 64 << 10
// store: MaxDevices = 6 ; PrimaryDevice uint8 = 1
```

## 12. Timing summary

| Item | Value |
|---|---|
| OTP validity | 10 min (`expires_in: 600`, webhook `ttl_s: 600`) |
| OTP attempts | 5 evaluated, 6th → 429 + session deleted |
| OTP send rate | 1 per phone hash per 30 s per replica (shared with web-deletion start) |
| Device / passkey challenge | 2 min (`expires_in: 120`) |
| Access token | `AETHER_ACCESS_TTL` default 24 h; `nbf = iat − 30 s`; no exp leeway |
| Client token refresh | client-side, 60 s before `expires_in` |
| Webhook | 5 s timeout, no retry |
| Rate limits on `/v1/auth/challenge`, `/token`, passkey starts | none |
| Server-wide | `ReadHeaderTimeout = 30 * time.Second` (TCP); QUIC/HTTP3 settings in the server contract |
| Keepalives / backoff | none in this subsystem |

## 13. Configuration consumed here

| Env var | Default | Notes |
|---|---|---|
| `AETHER_JWT_SEED` | random | std base64, exactly 32 bytes |
| `AETHER_JWT_ISSUER` | `aether-gateway` | |
| `AETHER_ACCESS_TTL` | `24h` | Go duration, > 0 |
| `AETHER_PHONE_PEPPER` | random 32 bytes | std base64, ≥ 32 bytes; also OPRF key seed |
| `AETHER_DEV_OTP` | empty | fixed accepted code, disables SMS (log warning at startup) |
| `AETHER_OTP_WEBHOOK_URL` | empty | enables the webhook sender |
| `AETHER_OTP_WEBHOOK_SECRET` | — | std base64 ≥ 32 bytes; required with the URL |
| `AETHER_WEBAUTHN_RP_ID` | `aether.local` | |
| `AETHER_WEBAUTHN_ORIGINS` | `https://<rp id>` | comma-separated, items trimmed, empty items dropped |

---

## 14. Go tests → Rust tests

No golden files exist for this subsystem (`internal/codec/testdata` belongs to the codec). Vectors are inline in tests or generated in §17.

Test helpers to port: `newEnv` (in-memory store, issuer `aether-test`, TTL 1 h, pepper `pepper-pepper-pepper-pepper-0123`, RP `aether.local`, origin `android:apk-key-hash:test`); `registerPhone` (dev OTP `123456`, `registration_id` 77); `login` (challenge → sign `DeviceAuthMessage` → token); `signedUpload(keys, otks, pqs)` (SPK id 1, OTK ids 10+i, PQ ids 100+i, last resort id 999, raw-key signatures); a minimal CBOR encoder and a software authenticator (`authData`, `attestation` with `fmt "none"` and empty `attStmt`, `clientDataJSON` = `json.Marshal({type, challenge (RawURL), origin, crossOrigin:false})`).

| Go test | Behaviour pinned |
|---|---|
| `auth_test.go` `TestNormalizePhone` | §5.1 good/bad tables |
| `TestPhoneRegistrationLoginAndDeviceRegistry` | wrong code 401; resend of same number (other formatting) within 30 s → 429; right code 200; session reuse 401; token with identity key instead of auth key 401; token alg `EdDSA`; unauthenticated `GET /v1/devices` 401; 5 companion links 201, 6th 409; list has 6 devices; companion link 403, companion removes other 403, removes itself 204, its token then 401; primary removing device 1 → 403; primary removes companion 204 |
| `TestOTPAttemptsAndDelivery` | webhook body `to`/6-digit `code`/`ttl_s` 600 and valid `X-Aether-Signature`; 5 wrong codes 401; 6th (correct) 429; no sender + no dev OTP → 503 |
| `TestReRegistrationRevokesOldDevices` | re-registration keeps user id; old token 401; old auth key cannot obtain a token |
| `TestPreKeyUploadAndAtomicFetch` | bad SPK signature 401; 800-byte ML-KEM key 400; foreign identity 409; good upload 204; count body exactly `{"one_time":2,"pq":1}`; 3 fetches: one-time PQ first, then last resort; 2 distinct OTKs; signatures verify; `*` → 1 bundle; user without upload 404 |
| `TestTokensRejectTamperingAndExpiry` | round trip (principal + `dkf`); expired; wrong issuer; HS256 token signed with the public key bytes rejected; swapped payload rejected |
| `TestPasskeyRegistrationAndRecovery` (ES256 and EdDSA) | finish returns the start's `user_id`; challenge reuse 401; device can log in; foreign origin 401; tampered auth data 401; recovery 200; previous device 401; counter replay 401 |
| `TestWebAuthnRejectsWrongRPAndType` | wrong rpIdHash, wrong type, wrong challenge rejected; valid accepted with matching credential id |
| `TestCBORDecoderRejectsMalformed` | §9.7 vectors |
| `TestPreKeyUploadAcceptsTypePrefixedSignatures` | `0x05`-prefixed SPK and `0x0A`-prefixed PQ signatures accepted; SPK signed with `0x0A` prefix → 401 |
| `TestIdentityAgreementKeyAtRegistrationReachesBundles` | forged agreement signature at verify → 401 **without consuming the session**; correct → 200; bundle carries key + signature that verify against the bundle identity |
| `TestIdentityAgreementKeyPublishedWithPreKeyUpload` | tampered signature 401; 31-byte key 400; good 204; `*` bundle carries key; a companion may re-publish; foreign binding from a companion 401 |
| `TestPushEndpointRegistry` | unauthenticated 401; `apns`, empty address, `http://` UnifiedPush → 400; https UnifiedPush 204 and stored; DELETE clears |
| `TestVerifiedNumbersArePublishedForContactDiscovery` | `Entry` computed once with the normalised number at start; `Publish(user, bucket)` after verify; an abandoned start publishes nothing |
| `account_test.go` `TestRegistrationLockGuardsPhoneReRegistration` | 5-byte lock token 400; lock set 204; verify without token 423; wrong token 423; right token 200; other numbers unaffected |
| `TestRegistrationLockOnlyFromPrimaryAndClearable` | lock clear 204; unauthenticated 401 (appendix route) |
| `TestAddedPasskeyLifecycleAndRecovery` | an **added** passkey recovers the account through `/v1/auth/passkey/login/finish` (same user id) |
| `httpx_test.go` `TestBytesAcceptsEveryBase64Flavor` | `"+/8B"`, `"-_8B"` → `fb ff 01`; marshal → `"+/8B"` |
| `TestDecodeJSONIsStrict` | unknown field, two JSON values, > 64 KiB → error |
| `TestRejectDotSegments` | `/x/../y`, `/v1/./media`, `/v1/media/..` → 400; `a..b` OK |
| `ulid_test.go` `TestRoundTripAndKotlinVector`, `TestParseRejects`, `TestMonotonicWithinMillisecond` | §1.7 |
| `storetest` `Accounts/*` | verification lifecycle (attempt counter 1,2,3; discovery fields kept); challenges single use + expired rejected; re-register keeps id, drops companions, replaces identity; passkey accounts + sign count; account needs phone or passkey; 8 concurrent links → 5 ok / 3 `ErrDeviceLimit`; freed slot 3 reused; unknown user → not found |
| `storetest` `Keys` | §8.16 concurrency pin; exhausted bundle; SPK rotation served; upload for missing device → not found; agreement absent → published → registered |
| `storetest` `PushEndpoints`, `AccountSecurity` | endpoint set/list/clear; lock survives re-registration; added passkey conflicts with any registration passkey |
| `directory` `TestCrossLanguageVectors` | §5.8 vector |
| `smoke` (`internal/smoke/smoke.go`) | end-to-end client sequence: phone start/verify (with agreement), challenge/token, `GET /v1/devices`, `PUT /v1/keys` (SPK signed with `0x05` prefix), `GET /v1/keys/{u}/{d}`; can be pointed at the Rust server |

Android tests that pin the same contract from the client side: `core/network/.../DeviceTokenAuthenticatorTest.kt`, `core/network/.../AuthenticatedHttpTest.kt` (401 → refresh + replay, `Retry-After`, 404 → null), `core/sync/.../HttpAccountApiTest.kt`, `core/sync/.../prekey/HttpPreKeyServerApiTest.kt`, `core/sync/.../prekey/ServerBundleSessionTest.kt` (a bundle without `pq_prekey` or with a spliced agreement key is unusable).

---

## 15. Gotchas (easy to get wrong)

1. **Two base64 output flavours.** Everything is std+padding except the passkey `…/start` `challenge`/`user_handle` (RawURL). Inputs accept all flavours, non-strict trailing bits, any number of trailing `=`.
2. **JSON key order**: `map` responses sorted (`expires_in` before `session_id`, `access_token` < `expires_in` < `token_type`, `challenge` < `rp_id` < `user_handle` < `user_id`), struct responses in field order (`user_id`, `device_id`). Trailing `\n`.
3. **Status for unparsable ids is route-specific**: `session_id` → 401 `bad_code`; `user_id` on challenge/token → 401 `unauthorized`; `{user}` in key fetch → 404; `{device}` → 400.
4. **Validation before consumption**: phone verify and passkey finish validate the registration body *before* consuming the OTP attempt / challenge; token issuance consumes the challenge *before* checking anything.
5. **6th OTP attempt is 429 even with the right code.**
6. **Rate limit slot consumed before delivery**, shared with web deletion, per replica, no `Retry-After`.
7. **Wrong-size signed prekey → 401** (not 400); wrong-size one-time / PQ keys → 400; identity agreement key size → 400 but its signature → 401.
8. **Prekey signatures over raw or type-prefixed keys**; prefix chosen by length (1184 → `0x0A`, else `0x05`), verified against the *stored* identity, not the uploaded `identity_key`.
9. **Agreement update is committed before the prekeys** and survives a failing `PutPreKeys`.
10. **`POST /v1/devices` ignores `identity_key`**; `/v1/devices/link` checks it.
11. **`credential_id` absent vs empty** in passkey register finish (§9.3).
12. **Attestation statements are never verified**; only the `fmt` allow-list. Only ES256 (P-256) and EdDSA (Ed25519, alg −8) COSE keys.
13. **Passkey recovery bypasses the registration lock** and keeps the account's phone hash.
14. **Re-registration with the same auth key keeps old tokens valid** (fingerprint unchanged).
15. **Middleware turns store errors into 401**, not 500.
16. **`Authorization: Bearer <spaces>`** yields an empty token (401) and does *not* fall back to `access_token`.
17. **JWT exp is exclusive, nbf inclusive, no leeway**, integer seconds truncated independently.
18. **HEAD on bundle routes consumes keys**; `%2A` equals `*`; `01` equals `1`.
19. **`*` fetch consumes keys of every device** and 404s only when no device has a signed prekey.
20. Bundles **without a last-resort key** omit `pq_prekey` once one-time PQ keys run out (the client then cannot start a session).
21. Ed25519: use non-strict verification (Go accepts small-order points and non-canonical `A`; rejects non-canonical `S`).
22. ECDSA assertions need **DER** signatures.
23. Memory-store quirks (zero `created_at`, single SPK) are not contract; Postgres semantics are.
24. Lenient Go JSON (case-insensitive keys, trailing `}`/`]`, duplicate keys last-wins) is never exercised by the client; replicating it is optional.
25. **Expired verification sessions and challenges are never swept** in Go.
26. 200-vs-401 from `/v1/auth/challenge` reveals whether `(user, device)` exists.

---

## 16. Appendix — other routes registered by `auth.Routes` (summary only)

These share the middleware, error mapping and `registrationBody`; they are specified in their own contract documents.

| Route | Auth | Essentials |
|---|---|---|
| `POST /v1/devices/link-code` | bearer, primary only (403) | 32-byte code stored as challenge purpose `link`, TTL 10 min; 200 `{"code":<std b64>,"expires_in":600}`; body ignored |
| `POST /v1/devices/link` | anon | body `registrationBody` + `code`; order: decode → `validate(false)` → `TakeChallenge(code)` (missing/expired/wrong purpose → 401; consumed) → if `identity_key` non-empty must equal the account identity (409) → `AddDevice` (409 `device_limit`) → **201** `{"user_id","device_id"}` |
| `PUT /v1/provisioning/{id}` | bearer, primary only | `{id}` RawURL base64 of 16 bytes (else 400); body `{"envelope": bytes}` 1..16384 bytes; TTL 10 min; existing id → 409; 204 |
| `GET /v1/provisioning/{id}` | anon | single-use take; 200 `{"envelope": <std b64>}` or 404 |
| `PUT/GET /v1/history/{transfer}/{index}`, `DELETE /v1/history/{transfer}` | bearer | `{transfer}` RawURL 16 bytes; `{index}` `manifest` (= −1) or 0..4095; raw body 1..1 MiB; TTL 24 h; scoped to the caller's account; GET `application/octet-stream` |
| `PUT/DELETE /v1/account/registration-lock` | bearer, primary only | `{"token": 32 bytes}`; stores SHA-256(token); 204 |
| `POST /v1/account/passkeys/start`, `/finish`, `GET /v1/account/passkeys`, `DELETE /v1/account/passkeys/{credential}` | bearer | add/list/remove recovery passkeys (purpose `passkey-add`) |
| `POST /v1/account/delete/challenge`, `DELETE /v1/account`, `POST /v1/account/delete/web/{start,confirm}`, `GET /account/delete[...]` | mixed | account deletion (domain `AETHER-DELETE-V1`) |

---

## 17. Generated vectors (from the Go implementation; must match exactly)

Common inputs: user `01HWX6PB00041061050R3GG28A` (`018f3a6b2c000102030405060708090a`); nonce/challenge = bytes `00 01 … 1f`;
`seed(b)` = Ed25519 key from the 32-byte seed `b × 32`.

**Device auth message** (nonce, user, device 2), 63 bytes:
```
4145544845522d415554482d5631000102030405060708090a0b0c0d0e0f101112131415161718191a1b1c1d1e1f018f3a6b2c000102030405060708090a02
```
Auth key `seed(0x01)` public: `8a88e3dd7409f195fd52db2d3cba5d72ca6709bf1d94121bf3748801b40f6f5c`
Signature: `9f161e0da766b3a096829e744a171d5bf7b36e89be4e6eabdc76cfe9e547700ceba6cc7a420648b15e61a060cce0bd9de0c2d2f4e87f5fa1782a384d1a846c0c`
Nonce as returned by `/v1/auth/challenge`: `AAECAwQFBgcICQoLDA0ODxAREhMUFRYXGBkaGxwdHh8=`
`KeyFingerprint(auth pub)`: `NHUPmL1Z_PyUbaRa`

**JWT** — signing key `seed(0x02)` (public `8139770ea87d175f56a35466c34c7ecccb8d8a91b4ee37a25df60f5b8fc9b394`), issuer `aether-gateway`, now `2026-01-01T00:00:00.5Z`, TTL 24 h, jti `01KC000000NAXWSQFEZW8J4CT4`, dev 2, dkf above:
```
eyJhbGciOiJFZERTQSIsInR5cCI6IkpXVCJ9.eyJpc3MiOiJhZXRoZXItZ2F0ZXdheSIsInN1YiI6IjAxSFdYNlBCMDAwNDEwNjEwNTBSM0dHMjhBIiwiZXhwIjoxNzY3MzEyMDAwLCJuYmYiOjE3NjcyMjU1NzAsImlhdCI6MTc2NzIyNTYwMCwianRpIjoiMDFLQzAwMDAwME5BWFdTUUZFWlc4SjRDVDQiLCJkZXYiOjIsImRrZiI6Ik5IVVBtTDFaX1B5VWJhUmEifQ.sXH4_8VnBYjJ48cMBlqLjM0xYQcz8RHmKlgbeZipsG0UFpK9H0v3w4IpagcQF2-pB1eotqyTY8tjcxcr_mVLCw
```
Payload: `{"iss":"aether-gateway","sub":"01HWX6PB00041061050R3GG28A","exp":1767312000,"nbf":1767225570,"iat":1767225600,"jti":"01KC000000NAXWSQFEZW8J4CT4","dev":2,"dkf":"NHUPmL1Z_PyUbaRa"}`.
Verification at `2026-01-02T00:00:00Z` (= exp) → expired; 1 ns earlier → valid; at `2025-12-31T23:59:30Z` (= nbf) → valid; 1 ns earlier → not valid yet.

**Phone hash** pepper `pepper-pepper-pepper-pepper-0123`, `+14155550100`:
`e2d6cccdf6dc766f8af1b5d0102695d6af6f33a388227b3097a37b58391db1a6`

**Code hash** (session = user id above, code `123456`): registration `e245862826a82619d9c2d40f2c725cef1a6969c4fe34c9c895ddc08784de2370`; deletion purpose `d4d95e390d03a3adf39ba688258084d26681609fbbb92c6aa020723450dcb4ce`.

**OTP webhook** secret `webhook-secret-webhook-secret-01`, to `+447700900123`, code `042133`:
body `{"code":"042133","to":"+447700900123","ttl_s":600}`, `X-Aether-Signature: fbb7a4215e18cf156c82173c824abea13bf33a2b3f5ef06efe3256e2202ab21a`.

**Identity agreement** identity `seed(0x03)` (public `ed4928c628d1c2c6eae90338905995612959273a5c63f93636c14614ac8737d1`), key `09 × 32`, signature over `05 ‖ key`:
`928373b7da269e910dadc808fed81717d5b5e9440f9089ff94772fe22b75bf3adaf8d4ccdfc344aa513be0359519b8c4dbd3e2ef734d8243a6dfb3af135cf801`

**WebAuthn (Ed25519 authenticator `seed(0x04)`, credential id ASCII `credential-0001`, rp `aether.local`, origin `android:apk-key-hash:test`, challenge `00..1f`)**
* `SHA-256("aether.local")` = `c977d60a96438483268b9c2714d466c53b87f6ac7c90f1a0502ebb59c9e89ebc`
* clientDataJSON (create): `{"challenge":"AAECAwQFBgcICQoLDA0ODxAREhMUFRYXGBkaGxwdHh8","crossOrigin":false,"origin":"android:apk-key-hash:test","type":"webauthn.create"}`
* attestationObject (flags `0x45`, counter 1):
  `a363666d74646e6f6e656761747453746d74a06861757468446174615870c977d60a96438483268b9c2714d466c53b87f6ac7c90f1a0502ebb59c9e89ebc450000000100000000000000000000000000000000000f63726564656e7469616c2d30303031a4010103272006215820ca93ac1705187071d67b83c7ff0efe8108e8ec4530575d7726879333dbdabe7c`
* → credential id `63726564656e7469616c2d30303031`, stored key `302a300506032b6570032100ca93ac1705187071d67b83c7ff0efe8108e8ec4530575d7726879333dbdabe7c`, sign count 1.
* Assertion: clientDataJSON same with `"type":"webauthn.get"`; authenticatorData `c977d60a96438483268b9c2714d466c53b87f6ac7c90f1a0502ebb59c9e89ebc0500000002`; signature `f8fd60c41a7bca55e690a8493eb5e1642273190968dbb09b76a815196ac13a0372c49532d52b661ef5600938283714676121c534910ab55c008fcf164a31f904` → new count 2 (stored 1); with stored count 2 → "signature counter did not increase".
* P-256 SPKI of the generator point: `3059301306072a8648ce3d020106082a8648ce3d030107034200046b17d1f2e12c4247f8bce6e563a440f277037d812deb33a0f4a13945d898c2964fe342e2fe1a7f9b8ee7eb4a7c0f9e162bce33576b315ececbb6406837bf51f5`

**Protobuf** bundle `{user_id = user above, device_id 2, registration_id 4242, identity_key aabb, signed_prekey{1, 01, 02}, one_time_prekey{10, 03}, pq_prekey{999, 04, 05, last_resort true}, identity_agreement_key 06, identity_agreement_signature 07}`:
```
0a10018f3a6b2c000102030405060708090a10021892212202aabb2a0808011201011a01023205080a1201033a0b08e7071201041a010520014201064a0107
```
`PreKeyBundles` with that one bundle: `0a3f` ‖ the bytes above.

**JSON bodies** (exact, including newline): see §8; error example `{"code":"invalid","message":"auth: invalid request: at most 200 keys per upload"}\n`; HTML escaping example: message `<&>` → `"\u003c\u0026\u003e"`.

**OTP rejection limit**: `18446744073709000000`.

---

## 18. Open questions for the Rust implementation

1. Storage: will the Rust server reuse the Go PostgreSQL schema (then SPKI DER, `integer` key ids, signed-prekey retention of 2 and challenge purposes must match) or its own store?
2. Keep or fix: non-atomic OTP check, cross-purpose challenge burning, passkey recovery bypassing the registration lock, HEAD consuming prekeys, lenient JSON quirks.
3. OTP rate limiting is per replica in Go; a multi-replica Rust deployment needs a shared limiter if the 30 s window must hold globally.
4. No sweeper for expired sessions/challenges in Go; decide whether Rust adds one.
5. Postgres rejects prekey ids ≥ 2³¹ with a 500; decide whether to keep `integer` columns (client uses ≤ 0xFFFFFF).
