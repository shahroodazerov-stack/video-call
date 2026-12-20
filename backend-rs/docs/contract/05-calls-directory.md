# 05 — Calls (TURN, group rooms, 1:1 signalling) and Directory (usernames, contact discovery)

Wire contract for the Rust port. Source of truth (read-only):

| Area | Go files |
|---|---|
| Calls HTTP | `backend/internal/calls/http.go` |
| Room broker, registries, LiveKit JWT | `backend/internal/calls/rooms.go` (+ `github.com/livekit/protocol@v1.56.0/auth`, `github.com/golang-jwt/jwt/v5@v5.4.0`) |
| 1:1 signalling | `backend/internal/calls/signal.go` (+ `backend/internal/relay/relay.go` for framing/acks) |
| TURN REST credentials | `backend/internal/calls/turn.go` |
| Directory HTTP + rate limits | `backend/internal/directory/http.go` |
| Username normalisation | `backend/internal/directory/username.go` |
| Discovery HTTP | `backend/internal/directory/discovery.go` |
| OPRF / hash-to-curve | `backend/internal/directory/oprf.go` |
| Store semantics | `backend/internal/store/store.go` (`DirectoryStore`), `store/postgres/directory.go`, `store/memory/memory.go`, `migrations/0005_usernames.sql`, `migrations/0006_contact_discovery.sql` |
| Wiring / constants | `backend/internal/app/app.go`, `backend/internal/config/config.go` |
| Tests | `calls/calls_test.go`, `calls/e2e_test.go`, `directory/directory_test.go`, `directory/discovery_test.go`, `store/storetest/storetest.go` (`Directory`) |
| Android counterparts | `core/sync/.../calls/GroupCallRooms.kt`, `core/sync/.../discovery/DiscoveryApi.kt`, `core/sync/.../account/AccountApi.kt`, `core/crypto/.../discovery/DiscoveryOprf.kt`, `core/webrtc/.../ice/TurnCredentialProvider.kt`, `IceServerPlanner.kt` |

Every byte value below that is marked "verified" was reproduced by running the Go code (scratch copy) and, for
crypto, independently in Python.

---

## 1. Cross-cutting HTTP conventions that apply to every route in this document

### 1.1 Authentication
All seven routes are wrapped in `auth.Service.Middleware` (bearer access token; any registered device — primary or
companion — is accepted; the principal is `auth.Principal{UserID ulid.ID; DeviceID uint8}`). Token validation is
specified in the auth contract. Failure response (from `auth/http.go`):

```
HTTP/1.1 401
WWW-Authenticate: Bearer realm="aether"
Content-Type: application/json
Cache-Control: no-store

{"code":"unauthorized","message":"missing or invalid access token"}\n
```

Authentication runs **before** any handler logic (so a 401 is returned even when TURN/LiveKit are disabled).

### 1.2 JSON responses (`httpx.WriteJSON` / `httpx.WriteError`)
- Headers: `Content-Type: application/json` (no charset) and `Cache-Control: no-store`. Set on **every** JSON
  response, success or error.
- Body: Go `json.NewEncoder(w).Encode(v)` → compact JSON (no spaces) **followed by a single `\n`**.
- Go escapes `<` `>` `&` inside strings as `\u003c` `\u003e` `\u0026` (and U+2028/U+2029 as `\u2028`/`\u2029`).
- Struct field order = Go declaration order (given per response below). `map[string]string` bodies are emitted
  with keys sorted bytewise.
- Error body shape (`httpx.Error`):
  ```go
  type Error struct {
      Code    string `json:"code"`
      Message string `json:"message"`
  }
  ```
  → `{"code":"<code>","message":"<message>"}\n`.
- `204 No Content` responses are written with `w.WriteHeader(204)` only: **no** Content-Type, **no**
  Cache-Control, empty body.

### 1.3 JSON request decoding (`httpx.DecodeJSON`)
```go
const MaxJSONBody = 64 << 10   // 65536 bytes
dec := json.NewDecoder(http.MaxBytesReader(w, r.Body, MaxJSONBody))
dec.DisallowUnknownFields()
dec.Decode(v); if dec.More() → error "trailing data after JSON body"
```
Observable Go behaviour (verified) that the Rust decoder must mirror:

| Input | Result |
|---|---|
| empty body | error `EOF` → 400 `{"code":"invalid","message":"EOF"}` |
| `null` | OK, all fields zero-valued |
| `{}` / `{"room":null}` | OK, field = `""` |
| `{"x":1}` | error `json: unknown field "x"` (unknown fields rejected, **also inside nested objects**, e.g. discovery items) |
| `{"room":1}` | type error → 400 |
| `[]` | type error → 400 |
| `{} {}` | error `trailing data after JSON body` |
| `{}` + trailing whitespace | OK |
| `{"room":"a","room":"b"}` | OK, **last duplicate wins** (`"b"`) |
| `{"ROOM":"x"}` | OK — Go matches object keys to struct tags **case-insensitively** |
| body > 65536 bytes | error `http: request body too large` |
| JSON number with fraction/exponent into an `int` field (`1.0`, `1e2`) | type error → 400 |

The `message` of a decode error is Go's `err.Error()`; Android never parses it (only `code` and status). Rust need
only reproduce `code` and status; reproduce the literal messages `EOF`, `trailing data after JSON body`,
`http: request body too large` and `json: unknown field "<name>"` where cheap.

### 1.4 Router behaviour (Go 1.22+ `http.ServeMux`, wrapped in `httpx.RejectDotSegments`)
- A `GET` pattern also serves **`HEAD`** (same handler; body discarded). `HEAD /v1/usernames/{u}` therefore consumes
  a lookup-quota unit; `HEAD /v1/calls/turn` mints credentials.
- Wrong method on a known path → `405`, header `Allow: GET, HEAD` (or the registered method list), `Content-Type:
  text/plain; charset=utf-8`, `X-Content-Type-Options: nosniff`, body `Method Not Allowed\n`.
- Unknown path, empty wildcard segment (`/v1/usernames/`) or extra trailing slash (`/v1/usernames/abc/`) → `404`,
  `text/plain; charset=utf-8`, body `404 page not found\n`.
- Any `.` or `..` path segment → `400 {"code":"invalid_path","message":"path must not contain dot segments"}`
  (before routing/auth).
- `{room}` / `{username}` wildcards match exactly one non-empty segment; the value is **percent-decoded**
  (`/v1/usernames/%40Ab%63` → `@Abc`). `+` is NOT decoded to space.

---

## 2. Configuration and constants

### 2.1 Environment (from `config.go`, wired in `app.go`)

| Env var | Parsing | Default | Used for |
|---|---|---|---|
| `AETHER_TURN_SECRET` | **raw string → bytes (UTF-8), NOT base64** | `""` (TURN disabled) | HMAC-SHA1 key |
| `AETHER_TURN_URIS` | comma-separated; each item `TrimSpace`d; empty items dropped | none (TURN disabled) | `uris` |
| `AETHER_TURN_TTL` | Go `time.ParseDuration` (`"24h"`, `"90m"`, `"1h30m"`, `"1.5h"`, units `ns us µs ms s m h`); must be `> 0` else startup error | `24h` | credential lifetime |
| `AETHER_LIVEKIT_URL` | raw string | `""` | `url` in grants; empty ⇒ LiveKit disabled |
| `AETHER_LIVEKIT_API_KEY` | raw string | `""` | JWT `iss` |
| `AETHER_LIVEKIT_API_SECRET` | raw string, used as HS256 key bytes (UTF-8) | `""` | JWT signature |
| `AETHER_REDIS_ADDR` / `AETHER_REDIS_PASSWORD` | | `""` | when set, room registry is Redis (`RedisRooms`), else in-memory |
| `AETHER_PHONE_PEPPER` | std base64 (padded), decoded length **≥ 32** bytes; empty ⇒ 32 random bytes per process | random | OPRF key derivation (and phone hashing, see auth contract) |

Startup validation: `AETHER_LIVEKIT_API_KEY` and `AETHER_LIVEKIT_API_SECRET` must be both set or both empty
(`"AETHER_LIVEKIT_API_KEY and AETHER_LIVEKIT_API_SECRET must be set together"`). URL is not cross-checked.

### 2.2 Hard-coded values (not configurable)

| Constant | Value | Where |
|---|---|---|
| `calls.MaxParticipants` | `64` | rooms.go |
| `Broker.TokenTTL` (prod) | `6 * time.Hour` | app.go |
| `Broker.RoomTTL` (prod) | `24 * time.Hour` | app.go |
| LiveKit `EmptyTimeout` | `300` (s) | rooms.go |
| LiveKit `DepartureTimeout` | `30` (s) | rooms.go |
| `calls.MaxCallIDLen` | `64` (bytes) | signal.go |
| `directory.defaultLookups` | `30` per account per fixed 1-minute window | http.go (prod uses default) |
| `directory.defaultDiscoveryPerDay` | `5000` evaluations per account per fixed 24 h window | discovery.go (prod uses default) |
| `directory.MaxDiscoveryBatch` | `500` items per request | discovery.go |
| `directory.BucketBits` | `16` | oprf.go |
| `minUsername` / `maxUsername` | `3` / `32` | username.go |
| OPRF domains | `"Aether_Discovery_H2C_v1"`, `"Aether_Discovery_Tag_v1"`, `"Aether_Discovery_Bucket_v1"`, `"Aether_Discovery_OPRF_Key_v1"` | oprf.go |

Feature gates:
- `TURN.Enabled()` ⇔ `t != nil && len(t.Secret) > 0 && len(t.URIs) > 0`.
- `Broker.Enabled()` ⇔ `b != nil && b.APIKey != "" && b.APISecret != "" && b.URL != ""`.
- `POST /v1/discovery` is registered only when an OPRF key exists. In production `app.go` always creates one (both
  memory and Postgres stores provide `Directory`), so **the route is always registered**.

---

## 3. TURN REST credentials (Coturn `use-auth-secret`, draft-uberti-behave-turn-rest)

### 3.1 Algorithm (`TURN.Credentials(user ulid.ID)`)
```
expiry   = floor_unix_seconds(now + TTL)                 // time.Now().Add(TTL).Unix()
username = decimal(expiry) + ":" + user.String()         // user = ULID of the AUTHENTICATED ACCOUNT (not device), 26-char uppercase Crockford
password = base64.StdEncoding( HMAC-SHA1(key = secret_bytes, msg = username_utf8) )   // standard alphabet, padded, always 28 chars
ttl_s    = uint32(TTL / time.Second)                     // truncated whole seconds
uris     = copy of configured URIs (order preserved, never empty when enabled)
```
No caching: each call mints fresh credentials (username changes every second).

Go struct and proto:
```go
type turnJSON struct {
    Username string   `json:"username"`
    Password string   `json:"password"`
    TTL      uint32   `json:"ttl_s"`
    URIs     []string `json:"uris"`
}
```
```proto
message TurnCredentials {
  string username = 1;   // "<expiry-unix-seconds>:<userId>"
  string password = 2;   // base64(HMAC-SHA1(shared_secret, username))
  uint32 ttl_s = 3;
  repeated string uris = 4;
}
```
The Android client derives the expiry by parsing the username prefix before `:` as a Long
(`IceServerPlanner.expiresAtEpochSeconds`) and refreshes 5 min before it; the `<expiry>:` prefix format is
therefore load-bearing for the client as well as Coturn.

### 3.2 `GET /v1/calls/turn`

| | |
|---|---|
| Auth | bearer (any device) |
| Request | no body, no query params (both ignored) |
| 200 | `{"username":"…","password":"…","ttl_s":<uint32>,"uris":["…",…]}\n` — `Cache-Control: no-store` |
| 503 (TURN disabled) | `{"code":"turn_unavailable","message":"calls: TURN is not configured"}` |
| 401 | see §1.1 |

Verified example (secret `s`, TTL 1h, uris `["turn:x"]`):
`{"username":"1797738472:01MA8NJD6JWHSZY5VS47QFSCJ2","password":"M1H1UTo9XsB16ivxEYLqL92Yv54=","ttl_s":3600,"uris":["turn:x"]}`

The same credentials are also returned over the relay in answer to `CallSignal.turn_request` (§5).

---

## 4. Group-call rooms (LiveKit token broker)

### 4.1 Identifiers
- **Room id**: a ULID in canonical 26-char text form (`0123456789ABCDEFGHJKMNPQRSTVWXYZ`).
  Parsing rules (`ulid.Parse`): exactly 26 chars; each char in the alphabet **or its ASCII lower-case form**; no
  Crockford aliases (`I L O U` are invalid, verified); first char value must be `≤ 7` (`'8'`…`'Z'` first → invalid).
  `String()` always emits upper-case.
- Fresh room ids come from `ulid.New()` (48-bit ms timestamp + 80 random bits, monotonic within a ms).
- Android derives group room ids deterministically: `room = ULID(first 16 bytes of SHA-256("Aether_GroupCallRoom_v1" ‖ groupId))`
  and **rejects the grant if `grant.room` ≠ the requested room** (`"broker admitted to an unexpected room"`).
- **Participant identity** (`calls.Identity`): `lowercase_hex(userID[16 bytes]) + ":" + decimal(deviceID)`, e.g.
  `01927f726cd31d115158b83e93c0f47e:3` for user `01J9ZQ4V6K3M8N2P5R7T9W1X3Y`, device 3 (verified). Equals the
  Android call participant id (also names the participant's media sender key) — must match exactly.

### 4.2 Routes

| Method | Path | Auth | Body | Success |
|---|---|---|---|---|
| POST | `/v1/calls/rooms` | bearer | optional `{"room":"<ULID>"}` | `201` RoomGrant |
| POST | `/v1/calls/rooms/{room}/token` | bearer | ignored (never read) | `200` RoomGrant |
| DELETE | `/v1/calls/rooms/{room}/participant` | bearer | ignored | `204` empty |

RoomGrant (field order = JSON order):
```go
type RoomGrant struct {
    Room            string `json:"room"`
    URL             string `json:"url"`
    Token           string `json:"token"`
    ExpiresAt       int64  `json:"expires_at"`
    Participants    int    `json:"participants"`
    MaxParticipants int    `json:"max_participants"`
}
```
- `room`: the registry key (see 4.4 for case subtleties).
- `url`: `AETHER_LIVEKIT_URL` verbatim.
- `token`: LiveKit JWT (4.5).
- `expires_at`: `(now + TokenTTL).Unix()` in seconds (broker clock) = slot expiry; ≈ JWT `exp`.
- `participants`: number of unexpired reserved slots **after** this join, including the caller.
- `max_participants`: `64`.

All successful grant responses carry `Cache-Control: no-store` (+ the WriteJSON headers).

#### `POST /v1/calls/rooms` — create (or create-or-join)
Exact order:
1. If `r.ContentLength != 0` → `DecodeJSON` into `struct{ Room string \`json:"room"\` }`; on error →
   `400 {"code":"invalid","message":<decode error>}`. (Decoding happens **before** the LiveKit-enabled check, so a
   bad body yields 400 even when LiveKit is disabled.) `ContentLength == 0` (no body / `Content-Length: 0`) skips
   decoding. A chunked/unknown-length request (`ContentLength == -1`) IS decoded, so an empty chunked body → 400 `EOF`.
2. `!Broker.Enabled()` → `503 {"code":"livekit_unavailable","message":"calls: LiveKit is not configured"}`.
3. `room = ulid.New().String()`; if `body.room != ""`: parse it; failure →
   `400 {"code":"invalid","message":"calls: room id must be a ULID"}`; else `room = parsed.String()`
   (**canonicalised to upper-case**).
4. `Rooms.Create(room, now + RoomTTL)` — create if absent; an existing unexpired room is kept unchanged (its slots
   and its original expiry; **expiry is not extended**). Error → 500.
5. `Join` (below) and return **201** with the grant. A full room → 409 even on this route.

#### `POST /v1/calls/rooms/{room}/token` — join
1. `!Enabled()` → 503 `livekit_unavailable` (as above).
2. `ulid.Parse(room)` fails → `404 {"code":"not_found","message":"no such room"}` (**not** 400).
3. `now = broker clock`; `until = now + TokenTTL`; `identity = Identity(principal)`.
4. `Rooms.Join(room, identity, now, until, 64)`:
   - room missing/expired → `404 {"code":"not_found","message":"no such room"}`
   - full → `409 {"code":"room_full","message":"room has reached 64 participants"}`
   - other error → log `"room broker failed"` + `500 {"code":"internal","message":"internal error"}`
5. Mint JWT; JWT error → 500 `internal`.
6. `200` RoomGrant with `room` = **the raw path value as given** (not re-canonicalised).

#### `DELETE /v1/calls/rooms/{room}/participant` — leave
1. `!Enabled()` → 503 `livekit_unavailable`.
2. `Rooms.Leave(room_raw_path_value, identity)` — **no ULID validation**, idempotent, unknown room is fine.
3. Error → 500 `internal`; else `204` (no headers/body).
Android treats 503 on leave as success and uses `executeOrNull` (404 tolerated).

Error mapping (`writeRoomError`, applies to all three):

| Error | Status | `code` | `message` |
|---|---|---|---|
| `ErrLiveKitDisabled` | 503 | `livekit_unavailable` | `calls: LiveKit is not configured` |
| `ErrBadRoomID` | 400 | `invalid` | `calls: room id must be a ULID` |
| `ErrRoomNotFound` | 404 | `not_found` | `no such room` |
| `ErrRoomFull` | 409 | `room_full` | `room has reached 64 participants` |
| anything else | 500 | `internal` | `internal error` |

### 4.3 Membership rules
- There is **no ACL**: any authenticated device that knows (or derives) a room id may join. Unguessability of the id
  is the only protection (media is E2E-encrypted by the clients).
- Capacity: ≤ 64 distinct **identities** (= devices; two devices of one user use two slots) with unexpired slots.
- Re-joining with an identity that already holds a slot never fails with "full"; it refreshes that slot's expiry to
  `now + TokenTTL` and does not increase the count.
- Slots are reservations, not presence: a crashed device keeps its slot until expiry (6 h in prod). `Leave` frees it
  early. Leaving does not revoke an issued LiveKit token.
- Rooms expire `RoomTTL` (24 h) after **creation** regardless of activity; afterwards `…/token` returns 404 until some
  member calls `POST /v1/calls/rooms {"room": id}` again, which recreates it with an empty slot set.

### 4.4 Room registry semantics

Interface (all implementations must be atomic per call):
```go
Create(ctx, room string, expires time.Time) error
Join(ctx, room, identity string, now, until time.Time, max int) (int, error)   // returns reserved-slot count
Leave(ctx, room, identity string) error
```

**Memory (`MemoryRooms`, single replica; one mutex)**
- `Create`: if a room exists **and `time.Now()` (wall clock, not the broker clock) is before its expiry** → no-op;
  otherwise (absent or expired) replace with `{expires, members: {}}`.
- `Join`: room absent or `now.After(expires)` → delete it, `ErrRoomNotFound`. (So at exactly `now == expires` the
  room is still valid.) Prune members whose expiry `≤ now` (`!exp.After(now)`). If identity not held and
  `len(members) >= max` → `ErrRoomFull` (pruning is kept). Else `members[identity] = until`; return `len(members)`.
- `Leave`: delete member if room exists; always `nil`.
- No background GC (expired rooms are only dropped by a later `Join`). Rust may add GC without wire impact.

**Redis (`RedisRooms`, shared across replicas)** — keys and script must be byte-identical if Go and Rust replicas
share one Redis during migration:
- Keys: marker `aether:room:<room>`; members sorted set `aether:room:<room>:m` (member = identity, score = slot
  expiry in **Unix ms**). No hash tags (single-node Redis assumed; both keys must live on one node for EVAL).
- `Create`: go-redis `SetNX(ctx, roomKey, "1", time.Until(expires))` → on the wire
  `SET aether:room:<room> 1 PX <ms> NX` (go-redis uses `PX` when the duration is not a whole number of seconds,
  `EX <s>` when it is). Result ignored (existing marker keeps its value **and TTL**).
- `Join`: `EVALSHA`/`EVAL` of exactly this script with `KEYS = [marker, members]`,
  `ARGV = [identity, now_ms, until_ms, max]` (decimal strings):
  ```lua
  if redis.call('EXISTS', KEYS[1]) == 0 then return -2 end
  redis.call('ZREMRANGEBYSCORE', KEYS[2], '-inf', ARGV[2])
  local held = redis.call('ZSCORE', KEYS[2], ARGV[1])
  local n = redis.call('ZCARD', KEYS[2])
  if not held and n >= tonumber(ARGV[4]) then return -1 end
  redis.call('ZADD', KEYS[2], ARGV[3], ARGV[1])
  redis.call('PEXPIRE', KEYS[2], math.max(redis.call('PTTL', KEYS[1]), 1))
  return redis.call('ZCARD', KEYS[2])
  ```
  Reply mapping: `-2` → `ErrRoomNotFound`; `-1` → `ErrRoomFull`; any other negative → internal error
  (`"calls: unexpected registry reply"`); else count. `ZREMRANGEBYSCORE … ARGV[2]` is inclusive, matching the
  memory `≤ now` prune. The members key always inherits the marker's remaining TTL (if the marker had no TTL,
  `PTTL = -1` → members expire after 1 ms: the marker **must** be created with a TTL).
- `Leave`: `ZREM aether:room:<room>:m <identity>` (raw path value, no validation).

**Case subtlety (verified):** `CreateRoom` canonicalises to upper-case, but `Join` (path route) and `Leave` use the
raw path string as the registry key. `POST /v1/calls/rooms/01j9…/token` (lower-case) for a room created as
`01J9…` returns **404**. Android always sends upper-case (`Ulid.toString()`), so this is invisible to the client;
the Rust port should reproduce it (or canonicalise — see Open questions).

### 4.5 LiveKit access token (exact)
Built with `lkauth.NewAccessToken(APIKey, APISecret).SetIdentity(identity).SetValidFor(TokenTTL)
.SetVideoGrant(&VideoGrant{RoomJoin: true, Room: room}).SetRoomConfig(&livekit.RoomConfiguration{Name: room,
MaxParticipants: 64, EmptyTimeout: 300, DepartureTimeout: 30}).ToJWT()`.

- Format: compact JWS, `base64url-no-pad(header) "." base64url-no-pad(payload) "." base64url-no-pad(sig)`.
- Header (verified bytes): `{"alg":"HS256","typ":"JWT"}`
- Signature: `HMAC-SHA256(key = APISecret UTF-8 bytes, msg = "<b64header>.<b64payload>")`.
- Payload (verified bytes; keys in this order, no whitespace):
  ```json
  {"iss":"<APIKey>","sub":"<identity>","exp":<iat+TokenTTLs>,"nbf":<iat>,"iat":<iat>,"identity":"<identity>","video":{"roomJoin":true,"room":"<room>"},"roomConfig":{"name":"<room>","emptyTimeout":300,"departureTimeout":30,"maxParticipants":64}}
  ```
  - `iat` = `nbf` = **wall-clock** `time.Now()` truncated to whole seconds (the library ignores `Broker.Now`);
    `exp` = `iat + TokenTTL` (21600 in prod). Integers, not floats.
  - No `aud`, `jti`, `name`, `kind`, `metadata`, `attributes`.
  - `video` contains only `roomJoin` and `room`. **Do not** emit `roomCreate`, `roomAdmin`, `roomList`,
    `canPublish`, `canSubscribe`, `canPublishData` etc.: LiveKit treats absent `canPublish/canSubscribe/canPublishData`
    as granted, and the Go test asserts `RoomCreate == false && RoomAdmin == false`.
  - `roomConfig` is LiveKit's protojson of `RoomConfiguration` (camelCase names, numbers as JSON numbers, zero
    fields omitted).
- Verified full example (APIKey `APIaether`, identity `01927f726cd31d115158b83e93c0f47e:3`,
  room `01J9ZQ4V6K3M8N2P5R7T9W1X3Z`, TokenTTL 1h): payload
  `{"iss":"APIaether","sub":"01927f726cd31d115158b83e93c0f47e:3","exp":1797738329,"nbf":1797734729,"iat":1797734729,"identity":"01927f726cd31d115158b83e93c0f47e:3","video":{"roomJoin":true,"room":"01J9ZQ4V6K3M8N2P5R7T9W1X3Z"},"roomConfig":{"name":"01J9ZQ4V6K3M8N2P5R7T9W1X3Z","emptyTimeout":300,"departureTimeout":30,"maxParticipants":64}}`.
  (Tokens cannot be golden-compared byte-for-byte because `iat` is wall-clock; compare decoded claims + verify
  signature.)
- Library precondition: `ToJWT` fails with `ErrKeysMissing` if key or secret empty (prevented by `Enabled()`).
  LiveKit itself requires secrets ≥ 32 chars; the gateway does not check.

---

## 5. 1:1 call signalling over the relay (`calls.Signaler`)

Installed with `relay.SetCallHandler(signaler.Handle)`; invoked for every `ClientFrame{call = 5}` from an
authenticated relay session. Signals are never persisted except hangups. No per-signal rate limit exists.

### 5.1 Protobuf (from `proto/aether_wire.proto`, field numbers authoritative)
```proto
message CallSignal {
  bytes call_id = 1;  bytes from_user = 2;  uint32 from_device = 3;  bytes to_user = 4;  uint32 to_device = 5;
  oneof payload {
    SdpOffer offer = 6;            // {string sdp = 1; bool video = 2;}
    SdpAnswer answer = 7;          // {string sdp = 1;}
    IceCandidates ice = 8;         // {repeated IceCandidate candidates = 1;}  IceCandidate{string candidate=1; string sdp_mid=2; uint32 sdp_mline_index=3;}
    IceRestartOffer ice_restart = 9;   // {string sdp = 1;}
    HangupDetail hangup = 10;      // {Reason reason = 1;} REASON_UNSPECIFIED=0 NORMAL=1 BUSY=2 DECLINED=3 TIMEOUT=4 FAILED=5 ANSWERED_ELSEWHERE=6
    TurnCredentialsRequest turn_request = 11;   // {}
    TurnCredentials turn_credentials = 12;      // server → client only
    RingingNotice ringing = 13;    // {}
  }
}
ClientFrame.call = 5;  ServerFrame.call = 5;  ServerFrame.error = 12;  ServerFrame.ack_seq = 13 (packed)
ServerError { Code code = 1; string message = 2; uint32 ref_seq = 3; uint32 retry_after_ms = 4; }
  Code: CODE_UNSPECIFIED=0 BAD_FRAME=1 UNAUTHORIZED=2 RATE_LIMITED=3 UNKNOWN_RECIPIENT=4 STALE_DEVICE_LIST=5 PAYLOAD_TOO_LARGE=6 INTERNAL=7 PREKEYS_EXHAUSTED=8
```

### 5.2 Coded errors (returned to the sending device as `ServerError`)
```go
ErrBadSignal       = &signalError{wire.ServerError_BAD_FRAME,         "calls: malformed call signal"}
ErrUnknownCallee   = &signalError{wire.ServerError_UNKNOWN_RECIPIENT, "calls: unknown callee or device"}
ErrTURNUnavailable = &signalError{wire.ServerError_INTERNAL,          "calls: TURN is not configured"}
```
Relay mapping (`relay.go` `handle`): coded error → `ServerFrame{error: {code, message: err.Error(), ref_seq: cf.seq}}`;
uncoded error (store/router failure) → logged, `ServerFrame{error: {INTERNAL, "internal error", ref_seq}}`.
If no handler is installed: `BAD_FRAME "call signalling is not enabled"` (never in prod).

### 5.3 `Handle(from Principal, sig)` — exact decision order
1. `len(call_id) == 0 || len(call_id) > 64` → `ErrBadSignal`. (Applies to `turn_request` too.)
2. Payload is `turn_request`:
   - `!TURN.Enabled()` → `ErrTURNUnavailable` (code INTERNAL).
   - else reply (to the sender only, never routed):
     `ServerFrame{call: CallSignal{call_id: <same bytes>, turn_credentials: Credentials(from.UserID)}}` — no
     from/to fields set. All other request fields are ignored.
3. `to_user` must be exactly 16 bytes → else `ErrBadSignal`.
4. `devices = ListDevices(callee)` (ascending device id). `store.ErrNotFound` → `ErrUnknownCallee`; other error →
   uncoded (INTERNAL). Unknown user ⇒ empty list.
5. Target selection:
   - `to_device == 0`: payload `offer` or `hangup` → all callee devices; **any other payload (including none) →
     `ErrBadSignal`**.
   - `to_device != 0`: the single device whose id equals `to_device` (compared as uint32; `to_device > 255` never
     matches), else empty.
6. If `callee == from.UserID`, remove `from.DeviceID` from targets (never echo to the sender; calling one's own other
   device is allowed).
7. Targets empty → `ErrUnknownCallee`. (So a bad device/unknown user wins over payload validation.)
8. `out = clone(sig)`; overwrite `out.from_user = from.UserID (16 bytes)`, `out.from_device = from.DeviceID`.
   Every other field (call_id, to_user, to_device, payload, and unknown fields in Go) is forwarded unchanged —
   client-supplied `from_*` is always replaced.
9. Payload validation and persistence class:

| payload | validation (else `ErrBadSignal`) | delivery |
|---|---|---|
| `offer` | `sdp != ""` | live-only (msgID zero) |
| `answer` | `sdp != ""` | live-only |
| `ice_restart` | `sdp != ""` | live-only |
| `ice` | `len(candidates) > 0` (contents not checked) | live-only |
| `ringing` | — (to_device required by step 5) | live-only |
| `hangup` | — (reason not checked) | **mailboxed**: `msgID = ulid.New()` |
| `turn_credentials`, unset | always `ErrBadSignal` | — |

10. `Router.Route(callee, targets, msgID, ServerFrame{call: out}, deliverAt = zero)`; error → uncoded (INTERNAL).
    - Live-only (`msgID` zero): publish to the bus for each target device; offline devices simply miss it (a stale
      offer must never ring later).
    - Hangup: the marshalled `ServerFrame{call: out}` (no seq) is enqueued in each target device's mailbox with the
      same `message_id = msgID` and the mailbox default expiry (30 days; Postgres `COALESCE(NULL, now() + interval '30 days')`,
      skipping devices that no longer exist, `ON CONFLICT DO NOTHING`), then published live. Delivery is
      de-duplicated per session by `message_id` (relay `markSeen`), so a live device receives it once; it stays in
      the mailbox until acked (relay contract).
11. If payload is `answer`: `mine = ListDevices(from.UserID)` (error → uncoded INTERNAL, *after* the answer was
    already routed); `others = mine \ {from.DeviceID}`; if non-empty, route live-only to `(from.UserID, others)`:
    ```
    ServerFrame{call: CallSignal{call_id: sig.call_id, from_user: from.UserID, from_device: from.DeviceID,
                                 to_user: from.UserID, /* to_device unset (0) */
                                 hangup: {reason: ANSWERED_ELSEWHERE (6)}}}
    ```
    This goes to **all** other devices of the answering user (whether or not they rang).
12. Return `[ServerFrame{}]` (an empty frame).

### 5.4 What the sender receives (relay framing)
- The relay appends `cf.seq` to `ack_seq` of the **first** reply frame when `cf.seq != 0` — this includes error
  frames. So:
  - success → one empty `ServerFrame{ack_seq: [seq]}` (if `seq == 0`, a completely empty frame is still sent);
  - `turn_request` → `ServerFrame{call: {call_id, turn_credentials}, ack_seq: [seq]}`;
  - error → `ServerFrame{error: {code, message, ref_seq: seq}, ack_seq: [seq]}`.
- Every frame written by the relay gets the connection's next server `seq` appended as field 1 (relay contract).
- The server does **not** inject TURN credentials into offers or any other signal; credentials are only sent in
  answer to `turn_request` (or via `GET /v1/calls/turn`).

---

## 6. Usernames

### 6.1 Normalisation (`NormalizeUsername(raw)`) — exact
```
name = ToLower( TrimPrefix( TrimSpace(raw), "@" ) )
```
- `TrimSpace`: Go `unicode.IsSpace` set at both ends (ASCII `\t \n \v \f \r space`, U+0085, U+00A0, U+1680,
  U+2000–U+200A, U+2028, U+2029, U+202F, U+205F, U+3000). Verified: `"\u00a0ada\u00a0"` → `ada`,
  `"ada\u2028"` → `ada`.
- Exactly **one** leading `@` is removed, **after** trimming (`" @ada "` → `ada`; `"@ ada"` invalid; `"@@ada"`
  invalid).
- `ToLower` is Go's **per-rune simple case mapping** (`unicode.ToLower`), not full Unicode lower-casing. The only
  non-ASCII runes that map into ASCII are (verified exhaustively): `U+0130 İ → i` and `U+212A K (Kelvin) → k`.
  So `"\u0130da"` → `ida` (valid) and `"\u212Aelvin"` → `kelvin` (valid). Rust's `str::to_lowercase` maps `İ` to
  `"i\u{307}"` (invalid) — **must special-case** (see Gotchas).
- Validation of the lowered `name`:
  1. rune count in `[3, 32]`;
  2. first rune `a–z`; each later rune `a–z`, `0–9` or `_`;
  3. must not contain `__`, must not end with `_`;
  4. not in the reserved set:
     `aether admin administrator support help security official staff system root moderator team`.
- Equivalent regex on the lowered string: `^[a-z][a-z0-9]*(?:_[a-z0-9]+)*$`, length 3–32, not reserved.
- Returns the lowered string. (DB also enforces `CHECK (username ~ '^[a-z][a-z0-9_]{2,31}$')`.)

Test table (`TestNormalizeUsername`): good `"@Ada_Lovelace"→"ada_lovelace"`, `" grace7 "→"grace7"`, `"abc"→"abc"`;
bad `"ab"`, `"7ada"`, `"ada__l"`, `"ada_"`, `"ada-l"`, `"ädä"`, `"admin"`, `"a234567890123456789012345678901234"`
(34 chars). Also verified: `"Admin"`/`"@admin"` rejected (reserved after lowering), 32 `a`s accepted, 33 rejected,
`"_ab"`, `"a1_"`, `"a\x00b"` rejected.

### 6.2 Routes

| Method | Path | Auth | Request | Success |
|---|---|---|---|---|
| PUT | `/v1/account/username` | bearer | `{"username":"<string>"}` | `200 {"username":"<normalized>"}` |
| DELETE | `/v1/account/username` | bearer | none (not read) | `204` |
| GET (+HEAD) | `/v1/usernames/{username}` | bearer | — | `200 {"user_id":"<ULID>","username":"<normalized>"}` |

**PUT (claim)** order:
1. `DecodeJSON` into `struct{ Username string \`json:"username"\` }` → `400 {"code":"invalid","message":<err>}`
   (empty body → `"EOF"`).
2. Normalise; failure → `400 {"code":"invalid_username","message":"3-32 characters: a-z, 0-9 and _, starting with a letter"}`.
3. `SetUsername(principal.UserID, name)`:
   - `ErrConflict` (held by another account) → `409 {"code":"username_taken","message":"username already taken"}`
   - `ErrNotFound` (account gone) → `404 {"code":"not_found","message":"not found"}`
   - other → `500 {"code":"internal","message":"internal error"}`
4. `200 {"username":"<name>"}`. Claiming replaces (and frees) the account's previous username; re-claiming the
   name you already hold succeeds (Postgres refreshes `claimed_at`).

**DELETE (release)**: `SetUsername(uid, "")` → `204` (also when nothing was held); `ErrNotFound` → 404 `not_found`;
other → 500.

**GET (lookup)** order:
1. Rate limit **first** (every request, valid or not, counts): over limit →
   `429 {"code":"rate_limited","message":"too many lookups"}` (no `Retry-After`).
2. Normalise the (percent-decoded) path value; failure → `404 {"code":"not_found","message":"not found"}`
   (not 400).
3. `UserByUsername(name)`: `ErrNotFound` → 404 same body; other → 500.
4. `200 {"user_id":"<26-char ULID>","username":"<name>"}` (map → keys sorted: `user_id` before `username`).
   One's own username resolves too (no self-exclusion).

Android: `PUT` expects `username` back; lookup decodes only `user_id`; lookup 404 → `null`; the client
URL-encodes the handle with `URLEncoder` (`@` → `%40`).

### 6.3 Lookup rate limiter (exact)
Per account `UserID` (all devices share it), in-process (per replica, lost on restart), fixed window:
```
limit = LookupsPerMinute (0 ⇒ 30)
win = windows[uid]
if win == nil || now - win.start >= 1 minute: win = {start: now, count: 0}
win.count++                      // incremented even when the request is refused
allow = win.count <= limit
```
Test (limit 3): 3 lookups → 404, 4th → 429, after `now += 1 minute` → 404 again.

### 6.4 Store semantics (`DirectoryStore`)
- `SetUsername(uid, name)` (atomic; Postgres transaction):
  - account must exist → else `ErrNotFound`;
  - `name == ""` → `DELETE FROM usernames WHERE user_id = $1`;
  - else `INSERT INTO usernames (user_id, username) VALUES ($1,$2) ON CONFLICT (user_id) DO UPDATE SET
    username = EXCLUDED.username, claimed_at = now()`; unique violation on `username` (SQLSTATE 23505) →
    `ErrConflict`.
- `Username(uid)` → `""` when none; `ErrNotFound` for unknown account.
- `UserByUsername(name)` → `ErrNotFound` when unclaimed.
- Schema (`0005_usernames.sql`):
  ```sql
  CREATE TABLE usernames (
      user_id    bytea PRIMARY KEY REFERENCES users (id) ON DELETE CASCADE,
      username   text NOT NULL UNIQUE CHECK (username ~ '^[a-z][a-z0-9_]{2,31}$'),
      claimed_at timestamptz NOT NULL DEFAULT now()
  );
  ```
  Account deletion removes the username (cascade; memory store mirrors it).

---

## 7. Contact discovery (OPRF-based PSI over P-256)

### 7.1 Group and primitives
- Curve: NIST P-256 / secp256r1. `p = 0xffffffff00000001000000000000000000000000ffffffffffffffffffffffff`,
  `n = 0xffffffff00000000ffffffffffffffffbce6faada7179e84f3b9cac2fc632551`, `a = −3`,
  `b = 0x5ac635d8aa3a93e7b3ebbd55769886bc651d06b0cc53b0f63bce3c3e27d2604b`. `p ≡ 3 (mod 4)` so
  `sqrt(v) = v^((p+1)/4) mod p` (valid iff its square equals `v`).
- Only x-coordinates (32-byte big-endian) cross the wire as OPRF outputs; `x(s·Q) = x(s·(−Q))`, so either y-lift
  works.
- Hash: SHA-256. MAC: HMAC-SHA256. All strings are their UTF-8 bytes; `e164` is the normalised phone string
  (`+` + digits, e.g. `+447400123456`, as produced by `auth.NormalizePhone`).

### 7.2 Server key (`NewOPRFKey(secret = AETHER_PHONE_PEPPER bytes)`)
```
for ctr in 0..=255 (uint32):
    cand = HMAC-SHA256(key = secret, msg = "Aether_Discovery_OPRF_Key_v1" || BE32(ctr))
    if 0 < int(cand) < n: return k = int(cand)      // Go ecdh.P256().NewPrivateKey: rejects 0 and ≥ n, never reduces
error "directory: cannot derive OPRF key"
```
All replicas must share the pepper; an unset pepper (random per boot) makes stored tags unmatchable after restart.

### 7.3 Hash-to-curve (`HashToCurve(e164)`, try-and-increment; clients implement the same map)
```
for ctr in 0..=255 (one byte):
    x = int_be(SHA-256("Aether_Discovery_H2C_v1" || byte(ctr) || e164)) mod p
    rhs = (x^3 − 3x + b) mod p
    y = rhs^((p+1)/4) mod p
    if y^2 mod p != rhs: continue
    if y is odd: y = p − y                  // even root
    return 0x04 || x (32 B BE, left-padded) || y (32 B BE)      // 65-byte SEC1 uncompressed
panic("directory: hash to curve exhausted")   // probability ~2^-256
```

### 7.4 Bucket and tag
```
Bucket(e164) = BE16( SHA-256("Aether_Discovery_Bucket_v1" || e164)[0..2] )          // 0..65535
Tag(x)       = SHA-256("Aether_Discovery_Tag_v1" || x)                                // x = 32-byte x-coordinate
Entry(e164)  = (Bucket(e164), Tag( x(k · HashToCurve(e164)) ))
```
Note the bucket input is the plain concatenation domain‖e164 (no separator, no counter).

### 7.5 Point parsing / evaluation (`Evaluate(point) = x(k·Q)`)
Accepted encodings (anything else → `ErrBadPoint` "directory: not a P-256 point"):
- `len == 65 && b[0] == 0x04` → full SEC1 uncompressed validation (coordinates < p, on curve; identity impossible).
- `len == 33 && b[0] ∈ {0x02, 0x03}` → `x = int_be(b[1..])`; `x ≥ p` → bad; `rhs = x³−3x+b`; no square root →
  bad; choose `y` with parity = (b[0] == 0x03); validate.
- Everything else (empty, `0x00` identity, `0x05` compact, `0x06/0x07` hybrid, other lengths) → bad.
Output: 32-byte big-endian x of `k·Q`.

### 7.6 Protocol
- **Registration (auth subsystem)**: during `POST` phone-start with purpose *register* the gateway computes
  `Entry(e164)` while the number is in memory and stores `(discovery_bucket, discovery_tag)` on the verification
  session (`0006` adds `discovery_bucket integer NOT NULL DEFAULT 0, discovery_tag bytea` to
  `verification_sessions`). After successful registration it calls `SetDiscovery(newUser, bucket, tag)`; a failure
  is only logged (`"discovery entry not published"`), never fails registration. Not computed for deletion OTPs.
- **Client query**: per contact, `P = HashToCurve(e164)`, random `r ∈ [1, n)`, `B = r·P` sent SEC1-compressed
  (33 bytes; Android `getEncoded(true)`), together with `Bucket(e164)`.
- **Server**: returns `x(k·B)` per item plus all `(bucket, tag, user)` entries in the requested buckets.
- **Client unblind**: lift `x(k·B)` (either parity), multiply by `r⁻¹ mod n`, take x → `x(k·P)` → `Tag` → match
  locally. The server never sees a number or an unkeyed hash, only 16-bit buckets.

### 7.7 `POST /v1/discovery`

| | |
|---|---|
| Auth | bearer (any device; quota per account) |
| Request | `{"items":[{"b":<int>,"p":"<std base64 SEC1 point>"}, …]}` |
| 200 | `{"evaluated":["<std b64 32-byte x>", …],"entries":[{"b":<int>,"t":"<std b64 32-byte tag>","u":"<ULID>"}, …]}\n` |

Go types (JSON order = field order):
```go
type discoveryRequest struct {
    Items []struct {
        Bucket int    `json:"b"`
        Point  string `json:"p"`
    } `json:"items"`
}
type discoveryMatch struct {
    Bucket int    `json:"b"`
    Tag    string `json:"t"`
    UserID string `json:"u"`
}
type discoveryResponse struct {
    Evaluated []string         `json:"evaluated"`
    Entries   []discoveryMatch `json:"entries"`
}
```
Processing order (exact):
1. `DecodeJSON` (strict, 64 KiB, unknown fields rejected also inside items) → `400 {"code":"invalid","message":<err>}`.
   Missing `"b"` ⇒ 0 (a valid bucket); missing `"p"` ⇒ `""`.
2. `len(items) == 0 || len(items) > 500` (incl. `"items":null`/absent) → `400 {"code":"invalid","message":"1-500 items per request"}`.
3. Quota `spend(uid, len(items))` → over → `429 {"code":"rate_limited","message":"daily discovery quota exhausted"}`
   (nothing charged on refusal). **Charged before item validation**: a request that then fails in step 4 still
   consumes its `len(items)` units.
4. For each item in order (first failure aborts the whole request with 400; nothing partial is returned):
   - `b < 0 || b >= 65536` → `"bucket out of range"`;
   - `base64.StdEncoding.DecodeString(p)` fails → `"point encoding"` (standard alphabet only; padding required;
     `-`/`_` rejected; Go silently ignores `\r`/`\n`; non-zero trailing pad bits accepted, e.g. `"AR=="` → `0x01`;
     `""` decodes to empty bytes, which then fails the point check);
   - `Evaluate` fails → `"not a P-256 point"`;
   - `evaluated[i] = StdEncoding(x)` (44 chars, padded); buckets de-duplicated preserving first-seen order.
   (All three use `code` `invalid`, status 400.)
5. `DiscoveryEntries(buckets)`; error → `500 {"code":"internal","message":"internal error"}`.
6. Entries: every stored entry in those buckets **except the caller's own account**, ordered by `user_id` bytes
   ascending (Postgres `ORDER BY user_id`, memory `bytes.Compare`), each `{"b":bucket,"t":StdB64(tag),"u":ULID}`.
   `entries` is always a JSON array (`[]` when empty, never `null`). `evaluated` has exactly `len(items)` elements in
   request order (duplicates evaluated individually).
7. `200`. Nothing about the request is stored or logged.

Size note: 500 compressed items ≈ 30 KB, 500 uncompressed ≈ 53 KB — both under the 64 KiB body cap.

### 7.8 Discovery quota (exact)
Per account, in-process (per replica), fixed 24 h window:
```
limit = DiscoveryPerDay (0 ⇒ 5000)
q = quota[uid]
if q == nil || now - q.start >= 24h: q = {start: now, count: 0}
if q.count + n > limit: refuse (no charge)
q.count += n; allow
```
Test (limit 600): 4 malformed requests (3 of them charged 1 each), 501 items → 400 (not charged), 500 → 200,
200 → 429, `now += 25h` → 200 for 200.

### 7.9 Store semantics
- `SetDiscovery(uid, bucket, tag)` (Postgres transaction): account must exist (else `ErrNotFound`);
  `DELETE FROM discovery_entries WHERE tag = $1 AND user_id <> $2` (the number moved to a new account);
  `INSERT … ON CONFLICT (user_id) DO UPDATE SET bucket = EXCLUDED.bucket, tag = EXCLUDED.tag`.
- `DiscoveryEntries(buckets)`: empty/nil list → empty result; else `WHERE bucket = ANY($1) ORDER BY user_id`.
- Schema (`0006_contact_discovery.sql`):
  ```sql
  CREATE TABLE discovery_entries (
      user_id bytea PRIMARY KEY REFERENCES users (id) ON DELETE CASCADE,
      bucket  integer NOT NULL CHECK (bucket BETWEEN 0 AND 65535),
      tag     bytea NOT NULL UNIQUE CHECK (length(tag) = 32)
  );
  CREATE INDEX discovery_entries_bucket ON discovery_entries (bucket);
  ```
  One entry per account; tags globally unique. Account deletion removes the entry.

---

## 8. Test vectors (must be reproduced by Rust tests)

No golden files exist for these packages (no `testdata/`); all vectors are inline constants.

### 8.1 From Go tests (authoritative)
| Test | Inputs | Expected |
|---|---|---|
| `TestTURNCredentialsMatchCoturnRESTScheme` | secret `aether-turn-secret`, user `01J9ZQ4V6K3M8N2P5R7T9W1X3Y`, now `1_800_000_000`, TTL 24h, uris `["turns:turn.aether.local:443?transport=tcp"]` | username `1800086400:01J9ZQ4V6K3M8N2P5R7T9W1X3Y`, password `5UOcveF92H7kWtj1And+75JNYes=`, ttl_s `86400` (also verified with Python `hmac`) |
| `TestCrossLanguageVectors` (also pinned by Android `core:crypto` `DiscoveryOprfTest`) | pepper `test-pepper`, e164 `+447400123456` | scalar `8d49956a6e383415dda119965c7bb7d111825fdde4b75bc52a75f3f035de7c10`; point `04dede15bc12541459f1bdab57753d8a6c00a4af6e31d1f8eb8c059484d6ccd9e907870aac22e293a9e6d7c13d32a79a0529a5fc5d695a04c9eaf3bdc056ddeaf0`; tag `f0d599473a011ed50405da73553dbbe19c5d8bdda78ba9db65b6147d0ed9a2e7`; bucket `30166` |

### 8.2 Additional vectors computed from the Go code (scratch harness; independently re-derived in Python for the first row)
OPRF key `test-pepper` (ctr 0 accepted). `x` = `x(k·HashToCurve(e164))`.

| e164 | bucket | point (uncompressed) | x | tag |
|---|---|---|---|---|
| `+447400123456` | 30166 | `04dede15…ddeaf0` (above) | `3b26993ec2b08a951a870bd398f0a8658ebbfc41fc23f1780f65637477249525` | `f0d599473a011ed50405da73553dbbe19c5d8bdda78ba9db65b6147d0ed9a2e7` |
| `+15551234567` | 16589 | `04aaf0997cf1011fff817aa2da069d156ccfa4d769604c58c8322c51caba74fd61121828c6a2bc8bc6d4d01d82384fcf311f0575b25c6dff5cb27d05e8f45949f2` | `7fa96a06eb66845671e23749e11af577a5b568a06645cff059390e913ec81397` | `d9d6f8debc9a81d0403475fc543fab156716d5f14c1812dc44dfc75d5765165d` |
| `+15550000001` | 7707 | `04c0b02fd37ef1d0641072d88da8fcbb7b590a4b52eeacc3de3ba3cc3a487b70abbd15ece0b666ba189f813c3026f11902dce029125f025b3b580fff166e8c4ca4` | `7e28dca21200237bed1e514a5c7154430783bf8eff6fe96b78020f52217421f7` | `2247637aefeda1d049b751ce14a5762503a4ef46996d9a61483b25cd0384e3c6` |
| `+15550000002` | 15010 | `0499a5ff878834726a99f48defead171f3141e25d79a8935cb0b6e2e0b9103d1101bab0053cff6feb0a9c29c6374d482d17a5058ae4341ea70500857c65fe7ef96` | `beebf0d98845dc0fe1396cb340589b2564f608a88f333cf758d6aa5db313df66` | `687f530fc37db52dc3e98eb34e7fc89a1d16e5a9f4ca741e7d890da1279fc649` |
| `+15550000003` | 13521 | `049d1219de14052d74da894a8a21ae23d572c3e838efb4e3d07ab988bfd4e40a4112b478178066110085972cbf40fc91a384d5f909ef4f3ea6a8fd12d96b8c7f5e` | `991581649913bbe8ecf4f660f11748389156ebe295d0b1fc2ef800e07a724a36` | `6544eeacbef9e90564ea5f91334a2f547432a9b0af4e2199623ff5bc80dbbb0a` |

- Key derivation `pepper` (used by `TestBlindedEvaluationMatchesTheStoredTag`): scalar
  `13293f608424248353bb3a06185d33e0219ef393aed2fb2777c2197fa0366448` (ctr 0).
- Evaluate accepts all three encodings of the same point with identical output: for `+447400123456`, compressed
  `02dede15bc12541459f1bdab57753d8a6c00a4af6e31d1f8eb8c059484d6ccd9e9`, the same with prefix `03`, and the
  uncompressed point all give `x = 3b26993e…249525`.
- Fixed-blind vector (key `test-pepper`, `r = 0x11…11` (32 bytes of 0x11), number `+447400123456`):
  blinded `B` (compressed, prefix forced to 02 as in the Go test client) `028a8c1e75c986944958320ccc73208ea4cb6b223435ce42dbdff8d94269180541`
  = base64 `AoqMHnXJhpRJWDIMzHMgjqTLayI0Nc5C29/42UJpGAVB`; evaluated
  `dafc186da45965c93b3de7766caa1ecb498c0c18a984f0f82d295d2e0f6c41be` = base64
  `2vwYbaRZZck7Ped2bKoey0mMDBiphPD4LSldLg9sQb4=` (same with prefix 03). Unblinding with `r⁻¹ mod n` must yield
  tag `f0d59947…a2e7`.
- HTTP: `POST /v1/discovery {"items":[{"b":7707,"p":"AsCwL9N+8dBkEHLYjaj8u3tZCktS7qzD3jujzDpIe3Cr"}]}` with key
  `test-pepper` and empty store → `200 {"evaluated":["fijcohIAI3vtHlFKXHFUQweDv47/b+lreAIPUiF0Ifc="],"entries":[]}\n`.
- ULID ↔ bytes: `01J9ZQ4V6K3M8N2P5R7T9W1X3Y` ↔ `01927f726cd31d115158b83e93c0f47e`; identity for device 3:
  `01927f726cd31d115158b83e93c0f47e:3`. Lower-case input `01j9zq4v6k3m8n2p5r7t9w1x3y` parses to the same id;
  `81J9…`, `…3I`, `…3O` are invalid; `7ZZZZZZZZZZZZZZZZZZZZZZZZZ` is the maximum valid id.
- LiveKit JWT: header/payload bytes in §4.5.

---

## 9. Go tests → Rust tests

| Go test | File | Pins down |
|---|---|---|
| `TestTURNCredentialsMatchCoturnRESTScheme` | calls_test.go | username `<expiry>:<ULID>`, HMAC-SHA1 std-base64 password vector, `ttl_s`, URI copy; `Enabled()` false without secret and for nil |
| `TestSignalRouting` | calls_test.go | offer to_device 0 rings all 3 callee devices live-only with server-stamped `from_user/from_device` (spoofed `from_user` overwritten, `video` preserved); untargeted ringing → BAD_FRAME; answer → caller device + ANSWERED_ELSEWHERE to answerer's other devices `[1,3]` in ascending order; ice / ice_restart targeted & live-only; hangup mailboxed (non-zero msgID) to all 3; turn_request answered with creds whose username ends `:<alice ULID>` and never routed; 7 malformed signals → BAD_FRAME (no call id, 65-byte id, 1-byte to_user, empty SDP, empty candidates, server-only payload, empty payload); unknown user / nonexistent device 6 / answer to self-device → UNKNOWN_RECIPIENT; TURN nil → ErrTURNUnavailable |
| `TestBrokerMemory` (`runBroker`) | calls_test.go | create → participants 1, max 64, url echoed; JWT verifies with secret, `iss` = API key, identity = `Identity()`; grant `roomJoin` + `room` only, no `roomCreate`/`roomAdmin`; `roomConfig.maxParticipants == 64`; wrong secret fails; 63 more joins → counts 2..64; 65th → room_full; owner rejoin keeps 64; leave frees a slot; after 2 h all 1-h slots expired → participants 1; unknown ULID and non-ULID → not found |
| `TestBrokerDisabled` | calls_test.go | empty secret → `ErrLiveKitDisabled` |
| `TestIntegrationBrokerRedis` | calls_test.go | `runBroker` against Redis (`AETHER_IT=1`, `AETHER_REDIS_ADDR`, default `localhost:6379`) — same semantics as memory |
| `TestIntegrationLiveKitAcceptsBrokerTokens` | calls_test.go | real LiveKit `GET {AETHER_LIVEKIT_HTTP:-http://localhost:7880}/rtc/validate?access_token=…` → 200 for brokered token, non-200 for wrong secret (keys `aether-dev` / `dev-livekit-secret-change-me-0123456789`) |
| `TestBrokerRequestedRoomIsCreateOrJoin` | calls_test.go | `CreateRoom(first, id)` → room == id, participants 1; second member same id → participants 2 (no reset); `"not-a-ulid"` → `ErrBadRoomID` |
| `TestIdentityMatchesClientParticipantID` | calls_test.go | identity = lowercase hex(16 B) + `:3` |
| `TestCallThroughRelay` | e2e_test.go | full flow over a real relay session (codec + proto): turn_request reply, offer rings b1 & b2 with `from_device 1`/`from_user alice`, answer reaches a1 with `from_device 2`, b1 gets ANSWERED_ELSEWHERE, ice_restart and ice delivered; error frame `ref_seq` = sender's seq |
| `TestCallEndpoints` | e2e_test.go | real auth middleware: `GET /v1/calls/turn` 200, `ttl_s 3600`, password = HMAC of returned username, `Cache-Control: no-store`; `POST /v1/calls/rooms` (no body) 201 with token; join 200; unknown room 404; leave 204; TURN nil → 503; LiveKit key empty → 503; no bearer → 401 |
| `TestNormalizeUsername` | directory_test.go | normalisation table (§6.1) |
| `TestClaimLookupAndRelease` | directory_test.go | claim `@Ada_L` 200; other account `ada_l` → 409; `x` → 400; lookup `ADA_L` → 200 with `user_id`; release 204; lookup after release 404 |
| `TestLookupsAreRateLimitedPerAccount` | directory_test.go | limit 3: 3×404, 4th 429, after 1 min 404 |
| `TestHashToCurveIsDeterministicAndOnCurve` | discovery_test.go | deterministic, input-sensitive, valid uncompressed point, even y |
| `TestCrossLanguageVectors` | discovery_test.go | §8.1 vector (shared with Android) |
| `TestBlindedEvaluationMatchesTheStoredTag` | discovery_test.go | blind→evaluate→unblind tag == `Entry` tag (key `pepper`, `+15551234567`); blinding randomised; `[2,1,2,3]` rejected |
| `TestDiscoveryFindsRegisteredContactsWithoutSeeingNumbers` | discovery_test.go | 3 published accounts; query `[+15550000002, +15550000099, +15550000001]` from `me`: `evaluated` length 3, exactly one match (ada), caller's own entry never returned, entry buckets correct, no digits `5550000` in body |
| `TestDiscoveryValidatesAndRateLimits` | discovery_test.go | 400 for empty items, bucket 70000, 3-byte point, `"%%%"`; 501 items → 400; quota 600: 500 OK, 200 → 429, +25 h → OK |
| `storetest.Directory` | store/storetest/storetest.go | store conformance: fresh username `""`; claim/lookup; conflict; rename frees old; re-claim by other; clear; unknown user ErrNotFound; discovery set/list by bucket; tag move deletes old owner's entry; nil buckets → empty; unknown user ErrNotFound |

---

## 10. Gotchas (easy to get wrong)

1. **TURN secret is raw bytes**, not base64 (unlike `AETHER_PHONE_PEPPER`, JWT seed, etc.). HMAC is **SHA-1**,
   output **standard** base64 **with** padding. Username uses the **user** ULID (upper-case), not the device.
2. `ttl_s` truncates sub-second TTL; `expiry` floors `now + TTL`.
3. `POST /v1/calls/rooms` decides "has body" by `Content-Length != 0`; JSON decode precedes the LiveKit check.
4. Create canonicalises the room id to upper-case; join/leave use the raw path string (lower-case join → 404).
5. Join route returns **404** (not 400) for a malformed room id; create route returns **400** `invalid`.
6. Leave never validates the room id and returns 204 for unknown rooms (503 only when LiveKit is disabled).
7. Room expiry is **not** extended by activity; slot expiry is extended by rejoin.
8. LiveKit `iat/nbf/exp` use the wall clock, while `expires_at` uses the (injectable) broker clock.
9. Do not add `canPublish`/`canSubscribe` etc. to the video grant; keep `roomConfig` camelCase protojson field
   names (`emptyTimeout`, `departureTimeout`, `maxParticipants`).
10. Redis `PEXPIRE members max(PTTL(marker),1)`: the marker must have a TTL or members vanish after 1 ms.
11. Signaller check order matters for which error a client sees: call-id → turn_request → to_user length →
    device lookup/target → self-exclusion → empty targets (UNKNOWN_RECIPIENT) → payload validation (BAD_FRAME).
    `to_device == 0` with anything but offer/hangup is BAD_FRAME even if the payload is valid.
12. Answer triggers ANSWERED_ELSEWHERE to **all** other devices of the answering user, `to_device` unset, live-only.
13. Only hangup is mailboxed; it gets a fresh ULID message id shared by all target devices.
14. The success reply to a call signal is an **empty** ServerFrame carrying only `ack_seq` (and server seq); error
    frames also carry `ack_seq`.
15. Username `ToLower` is Go simple per-rune mapping: `U+0130 → 'i'`, `U+212A → 'k'` must be handled exactly like
    Go. Rust `to_lowercase()` turns `İ` into `"i\u{307}"` (2 chars) but maps `U+212A → 'k'` like Go. Verified by
    exhaustive scan: `U+0130` is the **only** char whose Rust lowercase is multi-char, so the faithful Rust
    implementation is `if c == '\u{130}' { 'i' } else { single char of c.to_lowercase() }` applied per char.
16. `TrimSpace` set: Go `unicode.IsSpace` and Rust `char::is_whitespace` are **identical** (verified exhaustively:
    `0009–000D 0020 0085 00A0 1680 2000–200A 2028 2029 202F 205F 3000`), so `str::trim()` is exact. Only one `@` is
    stripped, after trimming.
17. Lookup: rate limit counts **before** validation; invalid names → **404** `not_found`, not 400.
18. Lookup/discovery limits are keyed by account, in-memory, fixed windows; the lookup counter increments on refused
    requests; the discovery quota is charged before per-item validation and not charged when refused.
19. Discovery point base64 is **strict standard** (`StdEncoding`): URL-safe alphabet and missing padding are
    rejected (unlike `httpx.DecodeBase64` used elsewhere), but `\r`/`\n` are ignored and non-canonical trailing bits
    are accepted — configure Rust's `base64` engine with `decode_allow_trailing_bits(true)` and strip CR/LF first.
20. Point parser must pre-check `(len, tag)` ∈ {(65, 0x04), (33, 0x02|0x03)} before handing bytes to `p256`
    (which would otherwise accept extra encodings such as compact `0x05`).
21. OPRF key derivation rejects (does not reduce) candidates ≥ n; counter is a 4-byte big-endian uint32, whereas
    the hash-to-curve counter is a single byte.
22. `entries` must serialise as `[]` not `null`; entries sorted by raw user-id bytes; caller excluded.
23. Go JSON decoding is case-insensitive for keys and last-duplicate-wins; Android sends exact lower-case keys, so
    exact parity is optional (see Open questions).
24. `HEAD` is served by GET routes (consumes lookup quota, mints TURN creds).
25. Discovery entries are published at registration by the auth flow; `SetDiscovery` deletes any *other* account's
    entry with the same tag (number re-registered) inside the same transaction.

---

## 11. Open questions for the Rust port

1. Keep the Go room-id case quirk (raw path value as registry key ⇒ lower-case join 404) or canonicalise? Android
   is unaffected either way; mixed Go/Rust replicas sharing Redis need identical keys, so canonical upper-case is
   the only safe choice if canonicalising.
2. Rate-limit/quota windows are per replica and in-memory in Go; should Rust move them to Redis (behaviour change
   in multi-replica deployments) or keep per-process state?
3. JSON decode parity: replicate Go's case-insensitive key matching / last-duplicate-wins, or accept only exact keys
   (Android-compatible, stricter)?
4. Decode-error `message` strings are Go-specific; confirm that matching only `code` + status is acceptable.
5. `TokenTTL` (6 h) and `RoomTTL` (24 h) are hard-coded in Go; keep them hard-coded or expose env vars with these
   defaults?
6. Discovery quota charging before item validation looks unintentional; preserve for parity (tests pass either
   way) or charge only valid requests?
