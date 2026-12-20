# 04 — Media (tus uploads, signed ranged downloads), encrypted backup objects, link previews

Wire contract for the Rust port of these Go packages:

| Go package | Files | Tests |
|---|---|---|
| `internal/media` | `tus.go`, `blob.go`, `signer.go`, `reader.go` | `media_test.go` |
| `internal/backup` | `backup.go` | `backup_test.go` |
| `internal/linkpreview` | `linkpreview.go`, `thumbhash.go` | `linkpreview_test.go` |

Supporting code read for this contract: `internal/httpx/httpx.go`, `internal/auth/http.go` (bearer middleware),
`internal/ulid/ulid.go`, `internal/store/store.go` and `store/{memory,postgres}/media.go`,
`store/storetest/storetest.go` (`Media`), `internal/config/config.go`, `internal/app/app.go`,
`migrations/0001_core_schema.sql`, `internal/smoke/smoke.go`, and the Android clients
(`core/media/.../tus/TusClient.kt`, `.../download/ChunkFetcher.kt`, `core/sync/.../HttpBackupBlobStore.kt`,
`core/network/.../preview/LinkPreviewClient.kt`).

The reference toolchain is **go1.26.12** (`go.mod`: `toolchain go1.26.12`; the effective GOROOT is
`/root/go/pkg/mod/golang.org/toolchain@v0.0.1-go1.26.12.linux-amd64`. **`/usr/local/go` is go1.24.7, so do not
read stdlib behaviour from it.**). Stdlib behaviour below (`http.ServeContent`, `ServeMux`, `encoding/json`) is
the go1.26.12 behaviour. Every response example in this file was captured from the real Go handlers. They were
probed with `go test -overlay` and no repository file was modified.

Keywords: **MUST** = needed for wire compatibility with the Android client or the Go server's observable behaviour;
**SHOULD** = Go behaviour worth keeping, though no current client depends on it; **MAY** = a permitted improvement.

---

## 0. Conventions shared by all three subsystems

### 0.1 JSON error body (`httpx.WriteError` → `httpx.WriteJSON`)

```go
type Error struct {
	Code    string `json:"code"`
	Message string `json:"message"`
}
```

* Headers: `Content-Type: application/json` (no charset), `Cache-Control: no-store`.
* Body: `json.NewEncoder(w).Encode(v)`, which means **compact JSON followed by a single `\n`**. Field order is `code`, then `message`.
* `WriteJSON` (used for success bodies too) has the same headers and the same trailing newline.

### 0.2 Go `encoding/json` string escaping (MUST for byte equality, SHOULD semantically)

Go's encoder is HTML-safe. The Rust encoder must produce the same bytes. `serde_json` does not do this by
default, so add a custom formatter:

| Input | Go output |
|---|---|
| `"` / `\` | `\"` / `\\` |
| U+0008, U+000C, `\n`, `\r`, `\t` | `\b`, `\f`, `\n`, `\r`, `\t` |
| other U+0000–U+001F | `\u00XX` (lower-case hex, e.g. `\u0001`, `\u001f`) |
| `<` `>` `&` | `\u003c` `\u003e` `\u0026` |
| U+2028, U+2029 | `\u2028`, `\u2029` |
| U+007F and all other non-ASCII | raw UTF-8 |
| invalid UTF-8 byte | `\ufffd` |

These escapes appear in real responses. For example, the signed-URL JSON contains `?exp=1800000900\u0026sig=…`,
and the `checksum_required` message contains `sha256 \u003cbase64\u003e`. The Android `FlatJson` parser decodes
`\uXXXX`, so raw `&` would also work. Use the Go form anyway. The link-preview **size budget (§3.9) is measured
on the Go-escaped encoding**, so for that endpoint the escaping changes behaviour, not only bytes.

### 0.3 Bearer authentication (`auth.(*Service).Middleware`)

* Token source: `Authorization` header, matched case-insensitively on `bearer ` (7 chars) with the rest
  whitespace-trimmed. If the header is absent, the `access_token` query parameter is used.
* Failure → `401`, header `WWW-Authenticate: Bearer realm="aether"`, body
  `{"code":"unauthorized","message":"missing or invalid access token"}\n`. A `401` from the middleware has **no
  `Tus-Resumable`** header.
* The principal is `{UserID ulid.ID, DeviceID uint8}`. All three subsystems use only `UserID`. Token validation is
  specified in the auth contract.
* The middleware runs **before** any handler check (`Tus-Resumable`, name validation, and so on).

### 0.4 Router behaviour that affects these routes (Go 1.22+ `ServeMux` + `httpx.RejectDotSegments`)

* The outermost handler is `httpx.RejectDotSegments(mux)`. It runs first. Any request whose decoded `r.URL.Path`
  has a segment exactly equal to `.` or `..` → `400 {"code":"invalid_path","message":"path must not contain dot segments"}\n`.
  `a..b` is not a dot segment.
* A `GET` pattern also matches `HEAD`. Every `GET` route below therefore serves `HEAD` too, with the same status and
  headers and no body.
* If the path matches but the method does not → `405`, `Allow: <sorted, comma-space separated>`,
  `Content-Type: text/plain; charset=utf-8`, `X-Content-Type-Options: nosniff`, body `Method Not Allowed\n`.
  This happens before auth. Observed `Allow` values:
  `/v1/media/uploads` → `GET, HEAD, OPTIONS, POST` (GET/HEAD come from `GET /v1/media/{id}`);
  `/v1/media/uploads/{id}` → `DELETE, HEAD, OPTIONS, PATCH`;
  `/v1/backup/objects/{name...}` → `GET, HEAD, PUT`; `/v1/backup/list` → `GET, HEAD`.
* A non-canonical path, e.g. one containing `//` → **`307 Temporary Redirect`** to the cleaned path, for every
  method, with the query kept. Go clients re-send PUT bodies on 307, so `PUT /v1/backup/objects/chunk//x` ends up
  storing `chunk/x`.
* No route matches → `404`, `text/plain`, body `404 page not found\n`.
* Path wildcards: `{id}` matches exactly one segment. `{name...}` matches the rest of the path. Both are
  **percent-decoded**, so `/v1/backup/objects/chunk%2Fab13` gives name `chunk/ab13`.
* Header names: Go canonicalises them on HTTP/1.1 (`Etag`, `Aether-Chunk-Manifest-Sha256`, `Www-Authenticate`).
  Clients compare case-insensitively, so any case is acceptable.

### 0.5 Configuration (`internal/config`)

| Env var | Go field | Default / parsing | Used by |
|---|---|---|---|
| `AETHER_PUBLIC_URL` | `PublicURL` | `"https://localhost:8443"`, then `strings.TrimRight(v, "/")` | tus `Location`, signed URLs |
| `AETHER_URL_SIGNING_KEY` | `URLSigningKey` | std base64 (padded), decoded length ≥ 32 bytes. If empty, **32 random bytes per process**. | media URL HMAC |
| `AETHER_MEDIA_URL_TTL` | `MediaURLTTL` | Go `time.ParseDuration` syntax (`15m`, `900s`, `1h30m`), must be > 0, default **15m** | signed URL TTL |
| `AETHER_S3_ENDPOINT` | `S3Endpoint` | empty → in-memory blobs (warn log) | blob store |
| `AETHER_S3_ACCESS_KEY` / `AETHER_S3_SECRET_KEY` | | both required if endpoint is set | |
| `AETHER_S3_BUCKET` | `S3Bucket` | `"aether-media"`. Created at startup if missing. | |
| `AETHER_S3_USE_SSL` | `S3UseSSL` | Go `strconv.ParseBool` (`1,t,T,TRUE,true,True,0,f,F,FALSE,false,False`), default false | |

Readiness: if S3 is configured, a `minio` health check calls `BucketExists`.
**Media chunks and backup objects share the one bucket** (key prefixes `media/` and `backup/`).

---

## 1. Media: tus 1.0.0 resumable upload + HMAC-signed ranged download

### 1.1 Constants (verbatim, `tus.go`)

```go
const (
	// ChunkSize is the fixed upload/storage chunk (one tus PATCH carries exactly one chunk).
	ChunkSize = 64 << 10
	// MaxUploadSize caps one media object (2 GiB of ciphertext).
	MaxUploadSize = 2 << 30
	// Retention of uploaded media.
	Retention = 30 * 24 * time.Hour

	TusVersion     = "1.0.0"
	TusExtensions  = "creation,checksum,termination,expiration"
	offsetOctets   = "application/offset+octet-stream"
	statusChecksum = 460 // tus checksum extension: Checksum Mismatch
)
```

`ChunkSize` = 65536. `MaxUploadSize` = 2147483648 (2^31). `Retention` = 720 h. The Android client derives the
same numbers (`MediaChunking.WIRE_CHUNK = 64*1024`, `MAX_CIPHERTEXT_BYTES = 2L shl 30`). One AES-GCM chunk of
65 520 plaintext bytes + 16-byte tag = exactly one 65 536-byte wire chunk.

### 1.2 Routes

| Method | Path | Auth | Handler |
|---|---|---|---|
| OPTIONS | `/v1/media/uploads` | none | tus discovery |
| OPTIONS | `/v1/media/uploads/{id}` | none | same response; `{id}` is not validated |
| POST | `/v1/media/uploads` | bearer (any user) | tus creation |
| HEAD | `/v1/media/uploads/{id}` | bearer (**owner only**) | tus offset |
| PATCH | `/v1/media/uploads/{id}` | bearer (**owner only**) | one chunk |
| DELETE | `/v1/media/uploads/{id}` | bearer (**owner only**) | tus termination |
| POST | `/v1/media/{id}/url` | bearer (**any** authenticated user) | mint signed download URL |
| GET, HEAD | `/v1/media/{id}?exp=&sig=` | **none**; authorisation is the HMAC signature | ranged download |

No protobuf on these routes. Request bodies are ignored and not read, except on PATCH.

### 1.3 Object model and storage

`store.MediaObject` / `store.MediaChunk` (Go):

```go
type MediaObject struct {
	ID          ulid.ID
	OwnerID     ulid.ID
	TotalSize   int64
	ChunkSize   int
	ChunkCount  int
	Received    int64
	CompletedAt time.Time
	CreatedAt   time.Time
	ExpiresAt   time.Time
}
type MediaChunk struct {
	MediaID   ulid.ID
	Index     int
	Size      int
	SHA256    []byte
	ObjectKey string
}
```

PostgreSQL schema (`migrations/0001_core_schema.sql`). A Rust server that shares the database must keep it unchanged:

```sql
CREATE TABLE media_objects (
    id            bytea PRIMARY KEY CHECK (octet_length(id) = 16),
    owner_id      bytea NOT NULL REFERENCES users (id) ON DELETE CASCADE,
    total_size    bigint NOT NULL CHECK (total_size > 0),
    chunk_size    integer NOT NULL DEFAULT 65536 CHECK (chunk_size = 65536),
    chunk_count   integer NOT NULL CHECK (chunk_count > 0),
    received      bigint NOT NULL DEFAULT 0,
    completed_at  timestamptz,
    created_at    timestamptz NOT NULL DEFAULT now(),
    expires_at    timestamptz NOT NULL DEFAULT now() + interval '30 days'
);
CREATE TABLE media_chunks (
    media_id     bytea NOT NULL REFERENCES media_objects (id) ON DELETE CASCADE,
    chunk_index  integer NOT NULL CHECK (chunk_index >= 0),
    size         integer NOT NULL CHECK (size BETWEEN 1 AND 65536),
    sha256       bytea NOT NULL CHECK (octet_length(sha256) = 32),
    object_key   text NOT NULL,
    created_at   timestamptz NOT NULL DEFAULT now(),
    PRIMARY KEY (media_id, chunk_index)
);
```

IDs are stored as the 16-byte binary ULID. The account-deletion migration (0009) relies on `ON DELETE CASCADE` from `users`.

**Blob key of chunk `i`**: `"media/" + <26-char ULID, canonical upper-case> + "/" + <decimal i, no padding>`, e.g.
`media/01ARZ3NDEKTSV4RRFFQ69G5FAV/0`. Must be identical if the bucket is shared with Go. S3 objects are written
with `Content-Type: application/octet-stream`. Blob reads are capped at `ChunkSize+1` bytes.

**Media ID**: `ulid.New()`, from a process-wide **monotonic** generator. Within the same millisecond it increments
the previous ID's 80-bit random part by 1, so IDs are predictable. See gotcha G-M1. Text form: 26-char Crockford
base32 (`0123456789ABCDEFGHJKMNPQRSTVWXYZ`), first char ≤ `7`. `ulid.Parse` accepts **lower-case** too, but not
`I/L/O/U` aliases. Every emitted form (Location, signed URL, HMAC input) uses `id.String()`, which is upper-case.

**Lifecycle**

```
created (Received=0) --PATCH*--> partial --last PATCH--> completed (CompletedAt=now)
any state --DELETE by owner--> gone (rows + blobs deleted)
any state, after ExpiresAt (= CreatedAt + 30 days, never extended) --> "expired" (owner: 410; others: 404)
```

* `ChunkCount = ceil(TotalSize / 65536)`. Chunk `i` covers bytes `[i*65536, min((i+1)*65536, TotalSize))`. Every
  chunk except the last is exactly 65 536 bytes.
* Go has **no** expiry sweeper. Expired rows and blobs stay until account deletion (`PurgeAccount`). The Rust
  server MAY add a sweeper. Owners would then see 404 instead of 410 after the sweep, which the client handles the
  same way (`isGone = 404 || 410`).

**Store contract** (`store.MediaStore`, pinned by `storetest.Media`)

| Op | Semantics |
|---|---|
| `CreateMedia(m)` | Inserts. A duplicate ID returns `ErrConflict` (the tus handler maps every error to 500). |
| `GetMedia(id)` | `ErrNotFound` if absent. **No expiry filtering**; handlers check `ExpiresAt`. |
| `PutChunk(c, now)` | **Atomic per object** (PG: `SELECT … FOR UPDATE` on the object row, in one tx). Missing object → `ErrNotFound`. `Index<0 \|\| Index>=ChunkCount` → `ErrInvalidInput`. Same `(media_id, index)` with the **same** digest → no-op, returns the current object (`Received` unchanged). Different digest → `ErrConflict`. Otherwise insert the chunk, `received += size`, and if `completed_at IS NULL` and `count(chunks) == chunk_count` set `completed_at = now`. Returns the updated object. Out-of-order indexes are allowed at the store level; the HTTP layer enforces order. Concurrent writes of distinct chunks must all land exactly once. |
| `Chunks(id)` | `ErrNotFound` if the object is absent. Otherwise all chunks ordered by index (may be empty). |
| `DeleteMedia(id)` | Deletes the object and cascades to chunks. Absent → `ErrNotFound`. |
| `MediaOwnedBy(owner)` | IDs ordered by binary ID. |

### 1.4 Shared tus header helpers

* `tusHeaders(w)`: `Tus-Resumable: 1.0.0`, `Cache-Control: no-store`.
* `tusError(status, code, msg)` = `tusHeaders` + JSON error (§0.1).
* `uploadHeaders(m)` = `tusHeaders` + `Upload-Offset: <Received>` + `Upload-Length: <TotalSize>` +
  `Upload-Expires: <ExpiresAt in UTC, http.TimeFormat>`.
  `http.TimeFormat` = `Mon, 02 Jan 2006 15:04:05 GMT` (IMF-fixdate; literal `GMT`; two-digit day).
* `checkTus`: if `Tus-Resumable` is not exactly `1.0.0` (string compare after the HTTP stack trims surrounding
  whitespace) → `412`, `Tus-Version: 1.0.0` + `tusError(412, "tus_version", "Tus-Resumable: 1.0.0 required")`.

### 1.5 `OPTIONS /v1/media/uploads[/{id}]`

No auth, no `Tus-Resumable` check. Response **204**, no body, headers exactly:

```
Aether-Chunk-Size: 65536
Cache-Control: no-store
Tus-Checksum-Algorithm: sha256
Tus-Extension: creation,checksum,termination,expiration
Tus-Max-Size: 2147483648
Tus-Resumable: 1.0.0
Tus-Version: 1.0.0
```

### 1.6 `POST /v1/media/uploads` (creation)

Checks run in this order. The first failure wins.

| # | Condition | Status | `code` | `message` | Extra headers |
|---|---|---|---|---|---|
| 1 | bearer invalid | 401 | `unauthorized` | `missing or invalid access token` | `WWW-Authenticate` |
| 2 | `Tus-Resumable` ≠ `1.0.0` | 412 | `tus_version` | `Tus-Resumable: 1.0.0 required` | `Tus-Version: 1.0.0`, tus headers |
| 3 | `Upload-Defer-Length` header non-empty (any value) | 400 | `defer_unsupported` | `Upload-Length is required` | tus headers |
| 4 | `Upload-Length` does not parse as base-10 int64 (Go `strconv.ParseInt(s,10,64)`: optional `+`/`-` sign, leading zeros OK, no `_`, no spaces) or ≤ 0 | 400 | `bad_length` | `Upload-Length must be a positive integer` | tus headers |
| 5 | `Upload-Length` > 2147483648 | 413 | `too_large` | `Upload-Length exceeds Tus-Max-Size` | tus headers |
| 6 | store insert fails | 500 | `internal` | `internal error` | tus headers |

Success → **201**, empty body (`Content-Length: 0`):

```
Cache-Control: no-store
Location: <PublicURL>/v1/media/uploads/<ULID>
Tus-Resumable: 1.0.0
Upload-Expires: <now+30d UTC, http.TimeFormat>
Upload-Offset: 0
```

Row: `{ID: new ULID, OwnerID: principal.UserID, TotalSize, ChunkSize: 65536, ChunkCount: ceil(size/65536), CreatedAt: now, ExpiresAt: now+720h}`.

Notes:
* `Upload-Length: +5` is accepted (Go ParseInt). `Upload-Length: 2147483648` is accepted (equal to the max).
* `Upload-Metadata`, `Upload-Concat`, `X-HTTP-Method-Override` and any request body are **ignored**. There is no
  creation-with-upload: `Upload-Offset` is always 0.
* `Location` is absolute and built from the configured `PublicURL`, not from the request `Host`. The Android
  `TusClient.isUploadUrl` requires it to have the **same scheme, host and port** as the client's base URL, under
  `<base>/v1/media/uploads/`. The client takes the media ID as `url.substringAfterLast('/').substringBefore('?')`.
  So `Location` MUST end in `/<ULID>`.

### 1.7 `HEAD /v1/media/uploads/{id}` (offset)

Order: auth (401) → `checkTus` (412) → `owned()` → success.

`owned()` (shared by HEAD/PATCH/DELETE):

| Condition | Status | `code` | `message` |
|---|---|---|---|
| `{id}` not a ULID | 404 | `not_found` | `no such upload` |
| not in store **or** `OwnerID != principal.UserID` (indistinguishable) | 404 | `not_found` | `no such upload` |
| `now > ExpiresAt` (strictly after) | 410 | `expired` | `upload expired` |

All carry tus headers. For HEAD the JSON body is suppressed, but `Content-Type`/`Content-Length` describe it.

Success → **200**, no body, `uploadHeaders(m)`:
```
Cache-Control: no-store
Tus-Resumable: 1.0.0
Upload-Expires: Sun, 14 Feb 2027 08:00:00 GMT
Upload-Length: 65636
Upload-Offset: 0
```
A completed upload still answers 200, with `Upload-Offset == Upload-Length`.

### 1.8 `PATCH /v1/media/uploads/{id}` (exactly one chunk)

Checks in this exact order. The order decides which status wins.

| # | Check | Failure status / `code` / `message` | Headers on failure |
|---|---|---|---|
| 1 | bearer | 401 `unauthorized` | WWW-Authenticate |
| 2 | `Tus-Resumable == "1.0.0"` | 412 `tus_version` | Tus-Version + tus |
| 3 | `Content-Type`: take the part before the first `;`, trim spaces, compare **case-sensitively** to `application/offset+octet-stream` | 415 `content_type` `Content-Type must be application/offset+octet-stream` | tus |
| 4 | `owned()` (§1.7) | 404 `not_found` / 410 `expired` | tus |
| 5 | `Upload-Offset` parses as base-10 int64 and is ≥ 0 (missing header → error) | 400 `bad_offset` `Upload-Offset required` | tus |
| 6 | `offset == m.Received` | 409 `offset_mismatch` `Upload-Offset does not match the stored offset` | **uploadHeaders(m)** (current Upload-Offset/Length/Expires) |
| 7 | not completed (`CompletedAt` zero) | 409 `complete` `upload already complete` | **uploadHeaders(m)** |
| 8 | `Upload-Checksum` valid (below) | 400 `checksum_required` `Upload-Checksum: sha256 <base64> required for every chunk` (JSON: `\u003cbase64\u003e`) | tus |
| 9 | read the body through a limit of 65 537 bytes; read error | 400 `read` `could not read chunk` | tus |
| 10 | `len(body) == expected`, where `expected = min(65536, TotalSize - offset)` | 400 `chunk_size` `each PATCH carries exactly one chunk of <expected> bytes` | tus |
| 11 | `sha256(body) == checksum` | **460** `checksum_mismatch` `chunk SHA-256 does not match Upload-Checksum` | tus |
| 12 | blob `Put(key, body)`, key = `media/<ID>/<offset/65536>` | 503 `storage` `chunk storage unavailable` | tus |
| 13 | `PutChunk({ID, idx, len, sum, key}, now)`: `ErrConflict` | 409 `chunk_conflict` `chunk already stored with a different digest` | tus |
| 13b | any other store error (including `ErrInvalidInput`) | 500 `internal` `internal error` | tus |

Success → **204**, no body, `uploadHeaders(updated)` with `Upload-Offset` = new `Received`.

`Upload-Checksum` parsing (`parseChecksum`):
1. `strings.TrimSpace(header)`, then split at the **first ASCII space** (tab is not a separator).
2. The algorithm must equal `sha256` case-insensitively (`SHA256` OK). `md5 …` → 400 `checksum_required`.
3. The value is `TrimSpace`d and decoded with **standard base64 with padding** (`base64.StdEncoding`): exactly 44
   chars ending in `=` for 32 bytes. Unpadded or URL-alphabet values → 400. Go's decoder ignores embedded `\r`/`\n`
   and does not require zero trailing bits; that leniency MAY be reproduced.
4. The decoded length must be 32.

Recovery protocol relied on by the client:
* `409` carries the authoritative `Upload-Offset`, which the client reads as `serverOffset`. A retried PATCH
  whose first attempt was stored but whose 204 was lost gets `409 offset_mismatch`, and the client moves forward.
* `460`: retry the same chunk. 404/410: the upload is gone, start over. Other 4xx are permanent.
* The offset can only equal `Received`, which is always a multiple of 65 536 until completion. Effectively, only
  `offset = k*65536` in strictly increasing order is ever accepted.

Gotcha (G-M2): the blob is written (step 12) **before** the DB record (step 13), under a deterministic key. Two
concurrent PATCHes for the same offset with **different** bytes both pass step 6. The second `Put` overwrites the
first blob, and its `PutChunk` gets `ErrConflict`. The DB then holds digest A while the blob holds bytes B, and
every later download fails the integrity check. The Rust port MAY serialise PATCHes per upload (e.g. per-ID mutex
or `SELECT … FOR UPDATE` before the blob write) without any wire change.

### 1.9 `DELETE /v1/media/uploads/{id}` (termination)

Order: 401 → 412 → `owned()` (404/410) → `Chunks(id)` (error other than NotFound → 500 `internal`) →
`Blobs.Delete(all chunk keys)` (error → **503** `storage` `chunk storage unavailable`) → `DeleteMedia` (error other
than NotFound → 500) → **204**, no body, headers `Tus-Resumable: 1.0.0`, `Cache-Control: no-store`.

* Blobs are deleted first, then rows.
* Completed uploads can be terminated. Afterwards signURL and download return 404.
* A second DELETE returns 404 `no such upload`. The client treats `204` and `404` as success.
* Expired uploads cannot be terminated (410).

### 1.10 `POST /v1/media/{id}/url` (mint a signed download URL)

Any authenticated account can mint a URL for any media ID. The Go code comments that media IDs are unguessable
128-bit ULIDs shared only inside E2E-encrypted messages, and the bytes are ciphertext. The request body is ignored
and there is no `Tus-Resumable` requirement.

| Condition | Status | Body |
|---|---|---|
| `{id}` not a ULID | 404 | `{"code":"not_found","message":"no such media"}\n` |
| not in store, or `now > ExpiresAt` | 404 | same |
| `CompletedAt` zero (upload incomplete) | 409 | `{"code":"incomplete","message":"upload not complete"}\n` |
| ok | 200 | `{"url":"<PublicURL>/v1/media/<ULID>?exp=<exp>\u0026sig=<sig>","expires_at":<exp>}\n` |

```go
type signedURL struct {
	URL       string `json:"url"`
	ExpiresAt int64  `json:"expires_at"`
}
```

`<ULID>` is the canonical upper-case form even if the request used lower case. `expires_at` is an integer of Unix
seconds (the client regex is `-?\d+`, so no float). Headers: `Content-Type: application/json`,
`Cache-Control: no-store`. Signed URLs are **not single-use**: they are valid for any number of requests and any
ranges until `exp`.

Captured example:
```
{"url":"http://127.0.0.1:46829/v1/media/01MA8NPRQA8HVVBFWYK69RH28B?exp=1800000900\u0026sig=sobJ8N162yiSDQ9iTPzIPTMxtwmsDnIZEZ3ZpAHRKMY","expires_at":1800000900}
```

### 1.11 Signed URL crypto (`signer.go`)

```go
// Signer mints and checks ephemeral download URLs: exp (unix seconds) and
// sig = base64url(HMAC-SHA256(key, "aether-media-v1" ‖ 0 ‖ id ‖ 0 ‖ exp)).
```

* `exp = floor_to_second(now + TTL)` as Unix seconds (Go `Add(ttl).Truncate(time.Second)`).
* MAC input bytes: `"aether-media-v1"` (15 ASCII bytes) ‖ `0x00` ‖ `id.String()` (26 ASCII bytes, upper-case) ‖
  `0x00` ‖ decimal ASCII of `exp` (`strconv.FormatInt(exp,10)`: no sign, no leading zeros).
* `sig = base64.RawURLEncoding(HMAC-SHA256(key, input))`: URL alphabet, **no padding**, 43 chars.
* Query string emitted: exactly `exp=<exp>&sig=<sig>`, in that order.
* `Verify(id, expStr, sigStr)` (query values via `r.URL.Query().Get`, first value wins):
  1. `exp, err := strconv.ParseInt(expStr, 10, 64)`. Error (including missing) → `ErrURLSignature` → **403**.
  2. `sig := RawURLEncoding.DecodeString(sigStr)`. Error (including padded `=`) → 403. Then constant-time
     `hmac.Equal(sig, mac(id, exp))` → 403 on mismatch. The MAC is recomputed over `FormatInt(exp)`, so a
     non-canonical `exp` such as `+1800000900` or `01800000900` **verifies** (pinned in §5 vectors). The `id` is
     the parsed ULID re-stringified, so a lower-case ID in the path also verifies.
  3. `if now.Unix() > exp` → `ErrURLExpired` → **410**. The URL is valid through the whole second `exp`.
* The signature is checked **before** the media lookup. Any unsigned or bad request for a well-formed ID returns
  403, even if the ID does not exist (pinned by `app_test`: `GET /v1/media/<random ulid>` → 403).

### 1.12 `GET|HEAD /v1/media/{id}?exp=&sig=` (download)

No auth. Any `Authorization` header is ignored. Order:

| # | Condition | Status | Body |
|---|---|---|---|
| 1 | `{id}` not a ULID (e.g. `GET /v1/media/uploads`) | 404 | `{"code":"not_found","message":"no such media"}\n` |
| 2 | signature valid but expired | 410 | `{"code":"expired","message":"download URL expired"}\n` |
| 2b | any other signature failure | 403 | `{"code":"bad_signature","message":"invalid download URL"}\n` |
| 3 | not in store, or `now > ExpiresAt` | 404 | `no such media` (as #1) |
| 4 | incomplete | 409 | `{"code":"incomplete","message":"upload not complete"}\n` |
| 5 | `Chunks()` error | 500 | `{"code":"internal","message":"internal error"}\n` |
| 6 | `len(chunks) != ChunkCount` or `chunks[i].Index != i` for some i | 500 | `internal` (logged "media object inconsistent") |
| 7 | serve (below) | 200/206/304/412/416 | |

Headers set before serving, so they appear on every status from step 7 unless noted:

```
Content-Type: application/octet-stream
Etag: "<lower-case hex of manifest[0:16]>"          (32 hex chars, double-quoted, strong)
Aether-Chunk-Size: 65536
Aether-Chunk-Manifest-Sha256: <std base64 padded of manifest (32 bytes)>
Cache-Control: private, max-age=0, no-transform
Last-Modified: <CompletedAt UTC, http.TimeFormat>     (seconds precision)
```

`manifest = SHA-256(chunk[0].sha256 ‖ chunk[1].sha256 ‖ … ‖ chunk[n-1].sha256)`, i.e. SHA-256 over the
concatenated **raw 32-byte** per-chunk digests in index order. It equals the client's `chunk_manifest_sha256`.

Serving follows Go `http.ServeContent(w, r, "", m.CompletedAt, reader)` exactly. With `size = TotalSize`:

**(a) Preconditions** (RFC 7232 order, as Go implements it):
1. `If-Match` present: a comma list. `*` → pass. Otherwise pass if any entry is a valid ETag that
   **strongly** equals our ETag (weak `W/` tags never match). No match → **412**, empty body, `Content-Length: 0`,
   all pre-set headers kept.
   If absent: `If-Unmodified-Since` (date parsed as IMF-fixdate / RFC 850 / ANSI C) → pass iff
   `trunc_sec(CompletedAt) <= date`, else 412. An unparseable date is ignored.
2. `If-None-Match` present: `*` → **304**. Otherwise **weak** comparison (strip `W/` on both sides); any match
   → **304**.
   If absent: `If-Modified-Since` (GET/HEAD) → **304** iff `trunc_sec(CompletedAt) <= date`.
   A 304 response deletes `Content-Type`, `Content-Length`, `Content-Encoding` and `Last-Modified` (because an
   ETag exists). It keeps `Etag`, `Cache-Control`, `Aether-Chunk-Size`, `Aether-Chunk-Manifest-Sha256`. No body.
3. If `Range` and `If-Range` are both present: an ETag-form `If-Range` must strongly equal our ETag; a date-form
   `If-Range` must equal `CompletedAt` in whole Unix seconds. Otherwise, or if it is unparseable, **ignore
   `Range`** (serve 200 full).

**(b) Range parsing** (Go 1.26 `parseRange`):
* No `Range` → 200 full.
* Must start with exactly `bytes=` (case-sensitive). Otherwise → 416 `invalid range`.
* If `count(",") + 1 > 200` → **ignore the header entirely** (200 full). This is new in Go 1.26 and the default limit.
* Split on `,`, trim spaces/tabs, skip empty elements. Each element must contain `-`, otherwise invalid.
  * `-N` (suffix): N non-empty, not starting with `-`, int64 ≥ 0, else invalid. If `N > size`, `N = size`. Range = `[size-N, size)`.
    `bytes=-0` gives a zero-length range → **206 `Content-Range: bytes <size>-<size-1>/<size>`, `Content-Length: 0`** (Go quirk, captured).
  * `S-` / `S-E`: S int64 ≥ 0, else invalid. If `S >= size`, mark "no overlap" and skip this element. Empty E → to
    end. Otherwise E int64, and `S > E` → invalid. If `E >= size`, `E = size-1`.
* If nothing remains and some element was "no overlap" → **416** with `Content-Range: bytes */<size>`, body
  `invalid range: failed to overlap\n`.
* Any "invalid" → **416**, body `invalid range\n`, no `Content-Range`.
* If the sum of range lengths > size → ignore ranges (200 full).
* 416 responses (Go `serveError`): **delete `Cache-Control`, `Etag`, `Last-Modified`**, set
  `Content-Type: text/plain; charset=utf-8` and `X-Content-Type-Options: nosniff`, keep `Aether-Chunk-*`.

**(c) Success**:
* `Accept-Ranges: bytes` on 200/206 (not on 304/412/416).
* One range → **206**, `Content-Range: bytes S-E/size`, `Content-Length: E-S+1`.
* More than one range → **206**, `Content-Type: multipart/byteranges; boundary=<60 lower-case hex chars = 30 random bytes>`,
  exact `Content-Length`, body (captured, object `a…z…` of 30 bytes, `Range: bytes=0-1, 10-11`):
  ```
  --B\r\nContent-Range: bytes 0-1/30\r\nContent-Type: application/octet-stream\r\n\r\nab\r\n--B\r\nContent-Range: bytes 10-11/30\r\nContent-Type: application/octet-stream\r\n\r\nkl\r\n--B--\r\n
  ```
* No range → **200**, `Content-Length: size`.
* HEAD → identical status and headers, no body.

**(d) Streaming and integrity** (`objectReader`): the body is produced one 64 KiB chunk at a time. Each chunk blob is
fetched (`Get`, capped at 65 537 bytes) and **re-verified**: `len == chunk.Size` and `sha256 == chunk.SHA256`. A blob
error or integrity failure happens **after the status line and headers have been sent**, so Go aborts the body
(truncated response, connection closed). The client detects it (`checkSize` → IOException). The Rust port MUST
NOT finish such a response cleanly with a short body: abort the stream or connection. It MAY pre-fetch the first
needed chunk before sending headers so that storage outages become 5xx.

Android client usage (`RangeChunkFetcher`): one `Range: bytes=i*65536-min((i+1)*65536,len)-1` per chunk. It
expects **206** with exactly that many bytes, or 200 (it slices the full body). On **403/410** it re-mints the URL
once. A URL is reused until 30 s before `expires_at`.

### 1.13 Authorisation matrix (media)

| Action | Who |
|---|---|
| OPTIONS | anyone |
| create | any authenticated device; owner = its `UserID` |
| HEAD/PATCH/DELETE upload | only devices of the owner account (`OwnerID == principal.UserID`). Others get 404, never 403. |
| mint URL | any authenticated device of any account, for any existing, unexpired, completed ID |
| download | anyone holding a valid, unexpired signed URL |

### 1.14 `PurgeAccount(user)` (account deletion hook, `auth.AccountPurger`)

```go
type AccountPurger interface {
	PurgeAccount(ctx context.Context, user ulid.ID) (int, error)
}
```

`MediaOwnedBy(user)` → for each ID (binary order): `Chunks` (NotFound tolerated) → `Blobs.Delete(keys)` (error →
return `(total, err)`) → `total += len(keys)` → `DeleteMedia` (NotFound tolerated). Returns the number of chunk
**blobs** removed and is idempotent (a second call returns 0). Purgers run before the account rows are deleted, in
the order `[media, backup]`. A failure aborts deletion so the client can retry.

### 1.15 Timing

No server-side retries, backoff or rate limits on media routes. Clock-driven values: `Upload-Expires`
(create + 720 h), signed URL TTL (default 15 min), `Retention`. Server-wide `ReadHeaderTimeout = 30 s` (cross-cutting).

---

## 2. Backup object store (`internal/backup`)

An opaque per-account namespace for the Android BackupEngine's encrypted chunks, sealed manifests and the `latest`
pointer. The server never sees plaintext.

### 2.1 Constants (verbatim)

```go
const (
	// MaxObjectSize bounds one object: a 4 MiB content-defined chunk plus AEAD overhead, or a sealed manifest.
	MaxObjectSize = 5 << 20
	// MaxList bounds one listing.
	MaxList = 100_000
)
const purgeBatch = 1000
var validName = regexp.MustCompile(`^[a-z0-9]+(/[A-Za-z0-9._-]+)*$`)
```

`MaxObjectSize` = 5 242 880 bytes (inclusive). The Android client uses the identical regex
(`HttpBackupBlobStore.NAME`) and `MAX_OBJECT = 5 shl 20`.

### 2.2 Routes (all behind the bearer middleware; principal = any device of the account)

| Method | Path | Purpose |
|---|---|---|
| PUT | `/v1/backup/objects/{name...}` | store (idempotent overwrite, last write wins) |
| HEAD | `/v1/backup/objects/{name...}` | existence (chunk de-duplication) |
| GET | `/v1/backup/objects/{name...}` | fetch |
| GET (and HEAD) | `/v1/backup/list?prefix=<p>` | names under a prefix, sorted |

**Key layout**: `Namespace(user) = "backup/" + user.String() + "/"`. Object key = namespace + name. All devices of
an account share one namespace, and accounts cannot see each other's namespaces.

### 2.3 Name validation (`objectKey`) for PUT/HEAD/GET

`name` = the percent-decoded `{name...}` remainder. Rejected with **400**
`{"code":"invalid","message":"invalid object name"}\n` if **any** of:
* `len(name) > 256` (bytes; 256 is accepted),
* it does not match `^[a-z0-9]+(/[A-Za-z0-9._-]+)*$`: the first segment is lower-case alphanumeric, later segments
  are `[A-Za-z0-9._-]+`, there are no empty segments, and no trailing `/`,
* it contains `..` anywhere (e.g. `chunk/a..b`, `chunk/...`).

Precedence: `RejectDotSegments` runs first, so `chunk/../x` and `chunk/.` → 400 `invalid_path`. `chunk//x` →
307 to `chunk/x` (§0.4). The principal check runs before name validation (401 `unauthorized`
`authentication required` if the context has no principal; unreachable behind the real middleware). The name is
validated **before** the body is read.

Accepted examples (captured): `latest`, `chunk/ab12`, `chunk/AB.c_d-e`, `manifest/2026/01`, `a`×256.
Rejected: `Chunk/AB`, `chunk/`, `chunk/a b`, `chunk/a..b`, `""` (`GET /v1/backup/objects/`), `a`×257.

### 2.4 PUT

* Body is read through `http.MaxBytesReader(w, body, 5<<20)`. **Any** read error, including too large or a client
  abort → **413** `{"code":"too_large","message":"object exceeds the size limit"}\n`. Exactly 5 242 880 bytes →
  accepted; 5 242 881 → 413.
* `Content-Type` is not checked (the client sends `application/octet-stream`). An empty body is allowed (0-byte object).
* Store error → 500 `{"code":"internal","message":"store object"}\n`.
* Success → **204**, no body, no extra headers.

### 2.5 HEAD

* Invalid name → 400 with JSON headers (body suppressed by HEAD).
* `Exists(key)`: error → **500**; absent → **404**; present → **200**. All three are bare `WriteHeader`: **no body,
  no Content-Type, no Cache-Control**. MinIO: `StatObject`, `NoSuchKey` → absent.
* The client maps 404 → `false`, 2xx → `true`, anything else → exception.

### 2.6 GET

* `GetUpTo(key, 5<<20)`: `ErrBlobNotFound` → **404** `{"code":"not_found","message":"not found"}\n`.
  Any other error (including an object larger than 5 MiB stored out-of-band) → 500
  `{"code":"internal","message":"read object"}\n`.
* Success → **200**, `Content-Type: application/octet-stream`, `Cache-Control: no-store`, body = exact bytes.
  No ETag and no Range support.

### 2.7 GET /v1/backup/list

* `prefix = r.URL.Query().Get("prefix")` (first value; `+` decodes to space; missing → `""` = whole namespace).
* `strings.Contains(prefix, "..") || len(prefix) > 256` → **400** `{"code":"invalid","message":"invalid prefix"}\n`.
  The prefix is **not** regex-checked. It is a raw byte-prefix match, not segment-aware: `ch` matches `chunk/…`.
* `List(namespace+prefix, 100000)`: keys sorted ascending by bytes (S3 ListObjectsV2 order, or `sort.Strings` for
  memory), truncated to the first 100 000 **silently**, with no continuation marker. Error → 500
  `{"code":"internal","message":"list objects"}\n`.
* **200** `{"names":[...]}\n`. Names have the namespace stripped. The array is never `null`: empty → exactly
  `{"names":[]}` + `\n` (pinned by test). `Content-Type: application/json`, `Cache-Control: no-store`.

```go
type listResponse struct {
	Names []string `json:"names"`
}
```

Captured: `{"names":["chunk/AB.c_d-e","chunk/ab12","chunk/ab13","chunk/exact","chunk/x"]}\n` (upper case sorts before lower case).

### 2.8 Storage and purge

* Objects live in the media bucket (or memory). `Put` overwrites. S3 objects are written with
  `Content-Type: application/octet-stream`.
* `PurgeAccount(user)`: loop { `List(Namespace(user), 1000)`; empty → return total; `Delete(keys)`; `total += len` }.
  Returns the count removed (1005 objects → 1005 over two batches). It never touches other namespaces.
  The Rust port SHOULD guard against an infinite loop if `Delete` reports success but the objects remain.
* Backup routes are always registered: both the memory and the MinIO blob stores implement `backup.Objects`.

---

## 3. Link-preview privacy proxy (`internal/linkpreview`)

### 3.1 Constants (verbatim)

```go
const (
	// MaxResponseBytes bounds the JSON returned to the client.
	MaxResponseBytes = 15 << 10
	maxHTMLBytes     = 512 << 10
	maxImageBytes    = 2 << 20
	maxImagePixels   = 40_000_000
	maxURLLength     = 2048
	maxTitleRunes    = 300
	maxDescRunes     = 1000
	maxSiteRunes     = 100
	maxRedirects     = 3
	fetchTimeout     = 8 * time.Second
	userAgent        = "AetherLinkPreview/1.0 (+privacy proxy; no cookies)"
	cacheTTL         = time.Hour
	cacheEntries     = 4096
)
const maxThumbSide = 100 // thumbhash.go
```

### 3.2 Route

`GET /v1/preview?url=<absolute http(s) URL>` (HEAD also matches), behind the bearer middleware. Any account can
call it. There is **no rate limit** (gotcha G-P6). The client URL-encodes the target with `URLEncoder` (space →
`+`). The server decodes with Go `url.ParseQuery` (`+` → space). A malformed query yields an empty `url` → 400.

### 3.3 Response

```go
type Preview struct {
	URL         string      `json:"url"`
	Title       string      `json:"title,omitempty"`
	Description string      `json:"description,omitempty"`
	SiteName    string      `json:"site_name,omitempty"`
	ThumbHash   httpx.Bytes `json:"thumb_hash,omitempty"`
	ImageWidth  int         `json:"image_width,omitempty"`
	ImageHeight int         `json:"image_height,omitempty"`
}
```

* **200**, `Content-Type: application/json`, **`Cache-Control: private, max-age=3600`**, body = `json.Marshal(fitBudget(p))`.
  This body has **no trailing newline**, unlike error bodies. Field order as declared. `url` is always present.
  Other fields are omitted when `""`/`0`/empty. `thumb_hash` = **standard base64 with padding**
  (`httpx.Bytes.MarshalJSON`). The client decodes with `java.util.Base64.getDecoder()` (std alphabet, padding optional).
* Upstream `Set-Cookie` and all other upstream headers are never relayed.
* Captured (the test page, see §3.10 vector V-TH-7):
  ```
  {"url":"http://127.0.0.1:32817/article","title":"The Real Title","description":"A description.","site_name":"Example News","thumb_hash":"2jYKLJQEW5eBh3iId3cEcUjgdw==","image_width":320,"image_height":160}
  ```

Errors (`httpx.WriteError`: `application/json`, `no-store`, trailing `\n`). Note the **UPPER-CASE codes**, which the
client switches on (`LinkPreviewClient.reasonOf`):

| Status | `code` | `message` | Cause |
|---|---|---|---|
| 400 | `BAD_URL` | `url is required and must be at most 2048 bytes` | empty or `len(raw) > 2048` (bytes) |
| 400 | `BAD_URL` | `only absolute http(s) URLs without credentials are allowed` | parse error; scheme not `http`/`https` (Go lowercases the scheme, so `HTTP://` is OK); empty host; **any** userinfo, even `http://@host/` |
| 400 | `BAD_URL` | `only ports 80 and 443 are allowed` | explicit port not in {`""`, `80`, `443`}. `https://h:80/`, `http://h:443/` and `http://h:/` are accepted. |
| 422 | `BLOCKED_DESTINATION` | `destination is not a public web address` | dial guard or redirect policy (§3.6) |
| 422 | `NOT_HTML` | `the link does not point to a web page` | page `Content-Type` is not HTML |
| 502 | `UPSTREAM` | `the page could not be fetched` | any other error: DNS, TLS, timeout, non-2xx, too many redirects, body read error |

### 3.4 URL validation and cache key

`validateURL(raw)`: the checks above, then `u.Fragment = ""`. The cache key and the fetched URL are Go's
`(*url.URL).String()` of that parse. Go does **not** normalise host case, default ports or dot segments, and it
re-escapes only what is needed. Captured: `http://Example.COM` → `http://Example.COM`;
`http://example.com:443/a/../b?x=1#f` → `http://example.com:443/a/../b?x=1`; `https://example.com:/p` unchanged;
`http://example.com/a b` → `http://example.com/a%20b`; `%7E` is preserved. A WHATWG serializer (Rust `url` crate)
differs: it lowercases the host, drops default ports and resolves dot segments. That changes the cache key and,
more visibly, the response `url` field (§3.8). See G-P1.

### 3.5 Cache (in-process, per replica)

* Map `key → {preview (before fitBudget), expires = now + 1h}` plus an insertion-order list.
* Lookup hit iff present and `!(now > expires)`. Expired entries are not removed on lookup.
* Store: append the key to the order list only if it is new (a refresh does not move it). Then evict from the front
  while `len(order) > 4096` (FIFO, not LRU).
* Only successes are cached. There is no negative caching and no request coalescing: concurrent misses each fetch.
* A cache hit serves the same bytes as the miss (`fitBudget` runs on every write).

### 3.6 Upstream HTTP client (`NewClient`): the SSRF and privacy policy

| Setting | Value |
|---|---|
| Proxy | **none** (`Proxy: nil`). Ignore `HTTP(S)_PROXY` env vars. |
| Cookie jar | none |
| Dial timeout | 5 s (`net.Dialer{Timeout: 5s, Control: guardDial}`) |
| TLS handshake timeout | 5 s. Default system roots; certificate errors → 502. |
| Response header timeout | 6 s |
| Client timeout (per request incl. body) | 8 s |
| Overall deadline | **one** `context.WithTimeout(r.Context(), 8s)` shared by the page fetch **and** the image fetch |
| HTTP/2 | `ForceAttemptHTTP2: true` |
| Idle pool | `MaxIdleConns: 64`, `IdleConnTimeout: 30s` |
| Compression | Go transport default: sends `Accept-Encoding: gzip` and transparently gunzips. Size limits apply to the **decoded** body. |

Request headers are exactly `User-Agent: AetherLinkPreview/1.0 (+privacy proxy; no cookies)` and `Accept: <a>`, plus
transport-generated `Host` and `Accept-Encoding: gzip`. `<a>` = `text/html,application/xhtml+xml` for the page and
`image/*` for the image. Nothing from the client request is forwarded: no Cookie, Authorization, X-Forwarded-For,
X-Real-IP, Forwarded, Accept-Language or Referer.

**Redirects** (`CheckRedirect`):
* `if len(via) >= 3 → error "too many redirects"` → 502. `via` holds all previous requests, so **at most 2
  redirects are followed**, i.e. 3 requests in total. A third redirect fails. (Verified empirically. The code comment
  says "at most maxRedirects hops", which is off by one.)
* Each hop target goes through `validateURL(target, nil)`: scheme, host, userinfo, port ∈ {80, 443, ""} and
  length ≤ 2048. Failure → `errBlocked` → **422 BLOCKED_DESTINATION** (not 400).
* Headers are reset to `User-Agent` + the original request's `Accept`. This also strips the `Referer` Go would add.
* Methods: always GET.

**Dial guard** (`guardDial`, runs after DNS resolution, on every connection attempt to every resolved address, so
DNS rebinding cannot bypass it):
* `net.SplitHostPort(address)` fails → blocked. Port ≠ `80` and ≠ `443` → blocked (even if `ExtraPorts` allowed it
  at URL level; `ExtraPorts` is test-only and nil in production).
* `netip.ParseAddr(host)` fails or `!IsPublic(addr)` → blocked. The error wraps `errBlocked` → 422.

**`IsPublic(addr)`**: `addr = addr.Unmap()` (`::ffff:a.b.c.d` → IPv4). It returns false if any of the following
holds, true otherwise:

| Rule | IPv4 ranges | IPv6 ranges |
|---|---|---|
| `!IsValid()` | – | – |
| `!IsGlobalUnicast()` | `0.0.0.0`, `255.255.255.255`, loopback, multicast, link-local | `::`, `::1`, `ff00::/8`, `fe80::/10` |
| `IsPrivate()` | `10.0.0.0/8`, `172.16.0.0/12`, `192.168.0.0/16` | `fc00::/7` |
| `IsLoopback()` | `127.0.0.0/8` | `::1` |
| `IsLinkLocalUnicast()` | `169.254.0.0/16` | `fe80::/10` |
| `IsMulticast()` | `224.0.0.0/4` | `ff00::/8` |
| `IsUnspecified()` | `0.0.0.0` | `::` |
| `nonPublic` list | `0.0.0.0/8`, `100.64.0.0/10`, `192.0.0.0/24`, `192.0.2.0/24`, `198.18.0.0/15`, `198.51.100.0/24`, `203.0.113.0/24`, `240.0.0.0/4` | `64:ff9b::/96`, `2001:db8::/32` |

Everything else is "public". That includes, deliberately or not, `192.88.99.0/24`, `2002::/16` (6to4),
`2001::/32` (Teredo), `64:ff9b:1::/48`, `100::/64`, `fec0::/10` and IPv4-compatible `::a.b.c.d` (e.g.
`::a00:1` is **public**). Reproduce these exactly (G-P4).

### 3.7 Fetch pipeline (`fetch`)

1. **Page**: GET target. A non-2xx final status → 502. A `3xx` without `Location` is returned as-is → non-2xx → 502.
   `Content-Type` is parsed with `mime.ParseMediaType` (media type lower-cased). It must be exactly `text/html` or
   `application/xhtml+xml`. A missing or unparseable `Content-Type` → **422 NOT_HTML**. There is no sniffing.
   Body: read up to `512 KiB + 1`. If longer, **truncate** to 524 288 bytes (not an error). A read error → 502.
   `final` = URL of the last request (after redirects).
2. **Parse** metadata from the (possibly truncated) bytes (§3.8).
3. **Assemble**: `URL = final.String()`, `Title = truncate(title, 300)`, `Description = truncate(desc, 1000)`,
   `SiteName = truncate(site, 100)`. If a canonical URL resolved (§3.8), `URL = canonical.String()`.
4. **Image** (only if an image URL resolved): GET with `Accept: image/*` under the same redirect and dial policy
   and the **same 8 s context**. Requires 2xx and a parsed media type starting with `image/`. Body ≤ 2 MiB
   (2 097 152) **strictly**: a longer body is an error. Then decode and compute the ThumbHash (§3.10). **Any failure
   only drops the thumbnail**: the preview still returns 200 without `thumb_hash` and without dimensions.
5. Cache the result, then respond.

### 3.8 Metadata extraction (`parseMeta`), with tokenizer semantics of `golang.org/x/net/html` v0.65.0

The page is **not** charset-decoded; bytes are treated as UTF-8. The tokenizer (not a tree builder) is run
token by token:

* **Stop** at the first start or self-closing tag named `body`, at the first end tag `head`, or at EOF/error.
  Pages without `<body>`/`</head>` are scanned to the end, so a `<meta>` after `<p>` text still counts (captured).
* Tag and attribute names are lower-cased by the tokenizer. Attribute values and text have entities decoded
  (full HTML5 named and numeric entities; in attributes, legacy entities followed by alnum or `=` are left as-is).
  `\r\n` becomes `\n`.
* **Raw-text elements**: `iframe noembed noframes noscript plaintext script style textarea title xmp`. Their
  content is a single text token, so a `<meta>` inside `<noscript>`, `<script>` and so on is **ignored** (captured).
  `title` and `textarea` content is entity-decoded; the others are not.
* `<title>` start tag sets `inTitle`. The **first** text token while `inTitle` and while `htmlTitle == ""` becomes
  `htmlTitle = clean(text)`. `</title>` or `<title/>` clears `inTitle`.
* `<meta>` with attributes: iterate attributes in order. `property` **or** `name` sets
  `key = lower(trim(value))` (if both are present, the later attribute wins). `content` sets
  `content = clean(value)`. Then:

| key | target | repeated tags |
|---|---|---|
| `og:title` | title | last wins (even an empty `content=""` overwrites) |
| `og:description` | description | last wins |
| `og:site_name` | siteName | last wins |
| `og:image`, `og:image:url`, `og:image:secure_url` | ogImage | **first non-empty wins** (shared slot) |
| `og:url` | ogURL | last wins |
| `twitter:title` | twTitle | last wins |
| `twitter:description` | twDesc | last wins |
| `twitter:image` | twImage | last wins |
| `description` | metaDesc | last wins |

  No other sources are read: no `twitter:image:src`, `<link rel=canonical>`, `<link rel=icon>`, `itemprop` or JSON-LD.
* **Finish**:
  * `title = firstNonEmpty(og:title, twitter:title, htmlTitle)`
  * `description = firstNonEmpty(og:description, twitter:description, description)`
  * `siteName = og:site_name`, or if empty `strings.TrimPrefix(final.Hostname(), "www.")` (IPv6 without brackets,
    case preserved; e.g. `127.0.0.1`, `example.com`). The fallback is not passed through `clean`.
  * `image = resolve(final, firstNonEmpty(ogImage, twImage))`, `canonical = resolve(final, ogURL)`, where
    `resolve` does a Go `url.Parse` relative resolution (RFC 3986, dot segments removed). The result must be
    `http`/`https` with no userinfo and a port in {"", 80, 443}, else nil. The fragment is cleared.
* `clean(s) = strings.Join(strings.Fields(strings.ToValidUTF8(s, "\uFFFD")), " ")`.
  `ToValidUTF8` replaces each **run** of invalid bytes with **one** U+FFFD. Rust `String::from_utf8_lossy`
  emits one U+FFFD per maximal invalid subsequence, which is **different**, so write a run-collapsing variant.
  `Fields` splits on Unicode White_Space (same set as Rust `char::is_whitespace`: includes U+0085, U+00A0, U+2028…).
* `truncate(s, n)`: if `runeCount(s) <= n` return s. Otherwise
  `strings.TrimSpace(string(runes[:n-1])) + "…"` (U+2026). Captured: `truncate("hello world",7)="hello…"`,
  `truncate("abc  def",6)="abc…"`.

Captured edge page: `og:title "first"` then `og:title ""` → title falls back to `twitter:title` `tw "t"`.
`og:description` in `<noscript>` is ignored, so `<META NAME="Twitter:Description">` wins.
`og:image ""`, `og:image:secure_url …a.png#x`, `og:image …b.png` → image = `…a.png`.
`og:url "/canon?a=1&amp;b=2#frag"` → `url` = `http://host:port/canon?a=1\u0026b=2` in the JSON.

### 3.9 Size budget (`fitBudget`)

Apply the steps cumulatively, stopping at the first state whose `json.Marshal` (Go-escaped, §0.2) length is
**`< 15360`**:
0. as is;
1. `Description = truncate(Description, 250)`;
2. `Description = ""`;
3. `Title = truncate(Title, 75)`;
4. `URL = truncate(URL, 512)`;
5. if still too big: `Preview{URL: truncate(URL, 256)}` (all other fields dropped; URL already ≤ 512 runes from step 4).

In practice only an enormous `og:url` canonical can trigger steps 3–5 (captured: 20 000-char URL + 300 `<` title +
1 000 `&` description → final length 982, title 75 runes, description removed, URL 512 runes). The client refuses
bodies over 16 KiB.

### 3.10 Image decoding and ThumbHash (byte-exact)

**Decode** (`decodeThumb`): Go `image.DecodeConfig`/`image.Decode` with **only GIF, JPEG and PNG registered**.
The format comes from magic bytes, not from Content-Type. WebP, AVIF, SVG and others produce no thumbnail.
If `cfg.Width*cfg.Height > 40_000_000` → no thumbnail. Reported `image_width`/`image_height` =
`img.Bounds().Dx()/Dy()` of the **decoded** image:
* PNG/JPEG: the full image size. JPEG EXIF orientation is **ignored** (raw dimensions).
* GIF: the **first frame's** rectangle (may be smaller than the logical screen, and `Min` may be non-zero).

**Downscale** (`ImageThumbHash`), integer box filter, exactly:

```
W,H = bounds.Dx(), bounds.Dy();  (W<1||H<1 → error, no thumb)
scale = min(1.0, 100.0 / max(W,H))                       // f64
tw = max(1, round_half_away_from_zero(W*scale)); th likewise   // Go math.Round == Rust f64::round
for ty in 0..th:  y0 = minY + (ty*H)/th;  y1 = minY + ((ty+1)*H)/th        // integer division
  for tx in 0..tw: x0 = minX + (tx*W)/tw; x1 = minX + ((tx+1)*W)/tw
    sr=sg=sb=sa=count=0 (u64)
    for y in y0..max(y1,y0+1): for x in x0..max(x1,x0+1):
        (r,g,b,a) = img.At(x,y).RGBA()            // 16-bit, alpha-PREMULTIPLIED, 0..=0xffff
        if a>0 { sr += r*0xffff/a; sg += g*0xffff/a; sb += b*0xffff/a }   // u64 integer division
        sa += a; count += 1
    push u8((sr/count)>>8), u8((sg/count)>>8), u8((sb/count)>>8), u8((sa/count)>>8)  // truncating casts
hash = ThumbHash(tw, th, rgba)
```

Fully transparent pixels add 0 to the RGB sums but still count, which darkens partially transparent blocks. Keep that.

**Go `RGBA()` per decoded pixel type.** PNG and GIF are lossless, so exact parity is achievable:

| Decoded as (Go) | When | `RGBA()` (16-bit premultiplied) |
|---|---|---|
| `color.RGBA` (`*image.RGBA`) | PNG truecolor 8-bit without tRNS | `R*0x101, G*0x101, B*0x101, 0xffff` |
| `color.NRGBA` (`*image.NRGBA`) | PNG RGBA8, GA8, gray/truecolor 8-bit **with tRNS** | `a=A*0x101; R*0x101*a/0xffff, …, a` (u32 integer) |
| `color.RGBA64` | PNG truecolor 16-bit without tRNS | as-is, alpha 0xffff |
| `color.NRGBA64` | PNG RGBA16, GA16, 16-bit with tRNS | `R*A/0xffff, …, A` |
| `color.Gray` | PNG gray 1/2/4/8-bit without tRNS (low depths scaled ×0xff/×0x55/×0x11) | `Y*0x101` ×3, `0xffff` |
| `color.Gray16` | PNG gray 16 without tRNS | `Y` ×3, `0xffff` |
| `*image.Paletted` | PNG palette: entries `color.RGBA{r,g,b,0xff}`, or `color.NRGBA{r,g,b,a}` for entries covered by tRNS; out-of-range index → opaque black | per entry type above |
| `*image.Paletted` | GIF: entries `color.RGBA{r,g,b,0xff}`; transparent index → `color.RGBA{0,0,0,0}`; out-of-range index with palette < 256 → decode error | per entry |
| `color.YCbCr` (`*image.YCbCr`) | JPEG colour | see below |
| `color.Gray` | JPEG grayscale | `Y*0x101` |
| `color.CMYK` | JPEG CMYK/YCCK | `w=0xffff-K*0x101; r=(0xffff-C*0x101)*w/0xffff`, … |

JPEG (`color.YCbCr.RGBA()`, chroma **nearest-sampled** via `image.YCbCr.COffset`; no fancy upsampling):
```
yy1 := int32(Y) * 0x10101; cb1 := int32(Cb) - 128; cr1 := int32(Cr) - 128
r := yy1 + 91881*cr1;               if uint32(r)&0xff000000 == 0 { r >>= 8 } else { r = ^(r >> 31) & 0xffff }
g := yy1 - 22554*cb1 - 46802*cr1;   (same clamp)
b := yy1 + 116130*cb1;              (same clamp)
→ (r, g, b, 0xffff)
COffset: 4:4:4 (y-minY)*CStride+(x-minX); 4:2:2 (y-minY)*CStride+(x/2-minX/2); 4:2:0 (y/2-minY/2)*CStride+(x/2-minX/2);
         4:4:0 (y/2-minY/2)*CStride+(x-minX); 4:1:1 (y-minY)*CStride+(x/4-minX/4); 4:1:0 (y/2-minY/2)*CStride+(x/4-minX/4)
```
Byte-exact JPEG parity would also need Go's `image/jpeg` IDCT and decoder. Rust JPEG crates (jpeg-decoder,
zune-jpeg, libjpeg-turbo) differ by ±1 in samples and usually upsample chroma, so the JPEG ThumbHash may differ in
a few nibbles. Nothing verifies the hash (the client renders it as a blur placeholder and forwards it in
`LinkPreview.thumb_hash`), so JPEG parity is **SHOULD**. PNG/GIF parity and the core encoder are **MUST**
(vectors in §5).

**ThumbHash encoder** (`ThumbHash(w, h, rgba)`; equals the evanw reference encoder). It requires `1 ≤ w,h ≤ 100`
and `len(rgba) == 4*w*h`. `round(x) = floor(x + 0.5)` (JS `Math.round`), which is **not** `f64::round`.
`cos` = **Go's pure-Go `math.Cos`** (below). Evaluate f64 expressions in exactly this order with **no FMA**
(the Go build is GOAMD64=v1, so it never fuses):

```
n = w*h; avgR=avgG=avgB=avgA=0.0
for each pixel (R,G,B,A bytes): alpha = A/255; avgR += alpha/255*R; avgG += alpha/255*G; avgB += alpha/255*B; avgA += alpha
if avgA > 0 { avgR /= avgA; avgG /= avgA; avgB /= avgA }
hasAlpha = avgA < n;  lLimit = hasAlpha ? 5.0 : 7.0;  longest = max(w,h) as f64
lx = max(1, int(round(lLimit*w/longest)));  ly = max(1, int(round(lLimit*h/longest)))
per pixel: alpha=A/255; r = avgR*(1-alpha) + alpha/255*R; g, b likewise
           L = (r+g+b)/3;  P = (r+g)/2 - b;  Q = r - g;  Aa = alpha
encode(ch, nx, ny):
  dc=0; ac=[]; scale=0
  for cy in 0..ny: cx=0; while cx*ny < nx*(ny-cy):
      fx[x] = cos(PI/w * cx * (x+0.5))   for x in 0..w        // ((PI/w)*cx)*(x+0.5)
      f = 0; for y in 0..h: fy = cos(PI/h * cy * (y+0.5)); for x in 0..w: f += ch[x+y*w] * fx[x] * fy   // (c*fx)*fy
      f /= n
      if cx>0 || cy>0 { ac.push(f); scale = max(scale, |f|) } else { dc = f }
      cx += 1
  if scale > 0 { ac[i] = 0.5 + 0.5/scale*ac[i] }
  return dc, ac, scale
(lDC,lAC,lS) = encode(L, max(3,lx), max(3,ly)); (pDC,pAC,pS) = encode(P,3,3); (qDC,qAC,qS) = encode(Q,3,3)
if hasAlpha: (aDC,aAC,aS) = encode(Aa,5,5)
isLandscape = w > h
header24 = round(63*lDC) | round(31.5+31.5*pDC)<<6 | round(31.5+31.5*qDC)<<12 | round(31*lS)<<18 | hasAlpha<<23
header16 = (isLandscape ? ly : lx) | round(63*pS)<<3 | round(63*qS)<<9 | isLandscape<<15
hash = [header24 & 0xff, header24>>8 & 0xff, header24>>16 & 0xff, header16 & 0xff, header16>>8 & 0xff]
if hasAlpha: hash.push(round(15*aDC) | round(15*aS)<<4)
acStart = len(hash); i = 0
for ac in [lAC, pAC, qAC] (+ [aAC] if hasAlpha): for f in ac:
    pos = acStart + i>>1; grow hash with 0 up to pos; hash[pos] |= u8(round(15*f) << ((i&1)*4)); i += 1
```

Hash length = 5 + (alpha ? 1 : 0) + ceil(#AC / 2). An opaque 4×4 gives 24 bytes. The flags are `hash[2]>>7`
(alpha) and `hash[4]>>7` (landscape).

Go `math.Cos` (src/math/sin.go, pure Go on amd64/arm64; arguments here are < 2^29 so `trigReduce` is never
reached). Port it verbatim. libm `cos` can differ in the last ulp and flip a nibble at a rounding boundary:

```
PI4A = 7.85398125648498535156e-1; PI4B = 3.77489470793079817668e-8; PI4C = 2.69515142907905952645e-15
_sin = [1.58962301576546568060e-10, -2.50507477628578072866e-8, 2.75573136213857245213e-6,
        -1.98412698295895385996e-4, 8.33333333332211858878e-3, -1.66666666666666307295e-1]
_cos = [-1.13585365213876817300e-11, 2.08757008419747316778e-9, -2.75573141792967388112e-7,
        2.48015872888517045348e-5, -1.38888888888730564116e-3, 4.16666666666665929218e-2]
cos(x): (NaN/Inf → NaN) sign=false; x=|x|; j = u64(x * (4/PI)); y = j as f64
        if j&1==1 { j+=1; y+=1 }; j &= 7; z = ((x - y*PI4A) - y*PI4B) - y*PI4C
        if j>3 { j-=4; sign=!sign }; if j>1 { sign=!sign }; zz = z*z
        if j==1||j==2: y = z + z*zz*((((((_sin[0]*zz)+_sin[1])*zz+_sin[2])*zz+_sin[3])*zz+_sin[4])*zz+_sin[5])
        else:          y = 1.0 - 0.5*zz + zz*zz*((((((_cos[0]*zz)+_cos[1])*zz+_cos[2])*zz+_cos[3])*zz+_cos[4])*zz+_cos[5])
        return sign ? -y : y
```

This algorithm, re-implemented independently from this text (Python, Go-cos port), reproduced **all 10 vectors in
§5.3 byte-for-byte**.

---

## 4. Error-code catalogue (this subsystem)

| Route group | Status | `code` | `message` |
|---|---|---|---|
| any authn route | 401 | `unauthorized` | `missing or invalid access token` |
| any | 400 | `invalid_path` | `path must not contain dot segments` |
| tus | 412 | `tus_version` | `Tus-Resumable: 1.0.0 required` |
| tus create | 400 | `defer_unsupported` | `Upload-Length is required` |
| tus create | 400 | `bad_length` | `Upload-Length must be a positive integer` |
| tus create | 413 | `too_large` | `Upload-Length exceeds Tus-Max-Size` |
| tus | 404 | `not_found` | `no such upload` |
| tus | 410 | `expired` | `upload expired` |
| PATCH | 415 | `content_type` | `Content-Type must be application/offset+octet-stream` |
| PATCH | 400 | `bad_offset` | `Upload-Offset required` |
| PATCH | 409 | `offset_mismatch` | `Upload-Offset does not match the stored offset` |
| PATCH | 409 | `complete` | `upload already complete` |
| PATCH | 400 | `checksum_required` | `Upload-Checksum: sha256 <base64> required for every chunk` |
| PATCH | 400 | `read` | `could not read chunk` |
| PATCH | 400 | `chunk_size` | `each PATCH carries exactly one chunk of <N> bytes` |
| PATCH | 460 | `checksum_mismatch` | `chunk SHA-256 does not match Upload-Checksum` |
| PATCH/DELETE | 503 | `storage` | `chunk storage unavailable` |
| PATCH | 409 | `chunk_conflict` | `chunk already stored with a different digest` |
| media | 500 | `internal` | `internal error` |
| sign/download | 404 | `not_found` | `no such media` |
| sign/download | 409 | `incomplete` | `upload not complete` |
| download | 403 | `bad_signature` | `invalid download URL` |
| download | 410 | `expired` | `download URL expired` |
| download | 416 | (text/plain) | `invalid range` / `invalid range: failed to overlap` |
| backup | 400 | `invalid` | `invalid object name` / `invalid prefix` |
| backup | 413 | `too_large` | `object exceeds the size limit` |
| backup | 404 | `not_found` | `not found` |
| backup | 500 | `internal` | `store object` / `read object` / `list objects` |
| backup | 401 | `unauthorized` | `authentication required` (no principal; unreachable behind middleware) |
| preview | 400/422/502 | `BAD_URL` / `BLOCKED_DESTINATION` / `NOT_HTML` / `UPSTREAM` | §3.3 |

---

## 5. Test vectors

The Go tests contain **no golden files or testdata** for these packages; all fixtures are random or synthetic. The
vectors below were generated from the unmodified Go code (go1.26.12, linux/amd64) for this contract and
cross-checked independently (Python `hmac`/`hashlib`, Python re-implementation of §3.10). Put them in Rust unit tests.

### 5.1 Signed URL

| Key | ID (text / hex) | now | TTL | `exp` | `sig` |
|---|---|---|---|---|---|
| bytes `00 01 … 1f` (32) | `01ARZ3NDEKTSV4RRFFQ69G5FAV` / `01563e3ab5d3d6764c61efb99302bd5b` | 1 800 000 000 s | 15 min | 1800000900 | `uZR5nLlCj6etzJ6pjybTwdz3dqUqWCIO1GpRisNkN2s` |
| same | same | 1 800 000 000.999999999 s | 15 min | 1800000900 (floored) | same as above |
| ASCII `k` | same | 1 800 000 000 s | 1 min | 1800000060 | `f_gYjBYby4pw8ZjdISAcL5Toq8se0Pe_rHJXPpVpcNk` |

MAC input of row 1 (hex):
`6165746865722d6d656469612d763100303141525a334e44454b545356345252464651363947354641560031383030303030393030`.
The query string is `exp=1800000900&sig=uZR5nLlCj6etzJ6pjybTwdz3dqUqWCIO1GpRisNkN2s`.

Verify (row 1 key, sig): at now=1800000900 → ok. At 1800000901 → `ErrURLExpired`.
`sig+"="` → `ErrURLSignature`. `exp="+1800000900"` → ok. `exp="01800000900"` → ok.
`exp+3600` with the same sig → `ErrURLSignature`. Wrong key → `ErrURLSignature`.
A lower-case ID parses to the same ID and verifies.

### 5.2 Manifest, ETag and Upload-Expires

Object = 65 636 bytes, `byte[i] = i % 251` (2 chunks):
* chunk 0 sha256 (b64) `S2QNhas7ow/QLJ/J20qJKPQWMirScCLqWKZaruaKTfI=`
* chunk 1 sha256 (b64) `LxXxjM8wXky56YYEJXcF7C1bLFOx+HN8XBIoYMXPBKg=`
* `Aether-Chunk-Manifest-Sha256: 0LZlsy/3oOWQxZEfpqaQYVUVXmriJ3j9tR+VoUa60E8=`
* `Etag: "d0b665b32ff7a0e590c5911fa6a69061"`

`Upload-Expires` for a create at Unix 1 800 000 000: `Sun, 14 Feb 2027 08:00:00 GMT`.
Download captured at completion time `Fri, 15 Jan 2027 08:00:00 GMT` (`Last-Modified`).
Ranges on that object: `bytes=65530-65545` → `Content-Range: bytes 65530-65545/65636`, 16 bytes.
`bytes=65600-` and `bytes=65600-99999999` → `bytes 65600-65635/65636`. `bytes=99999-` → 416 + `bytes */65636`.
`bytes=10-5` and `items=0-5` → 416 `invalid range`. `bytes=-0` → 206, `bytes 65636-65635/65636`, empty body.
`bytes=0-65635,0-10` (sum > size) → 200 full.

### 5.3 ThumbHash

| ID | Input | len | hex | base64 |
|---|---|---|---|---|
| V-TH-1 | `ThumbHash(4,4, [200,30,30,255]×16)` | 24 | `955a03070078543e8f78787788487858888ea333080f8802` | `lVoDBwB4VD6PeHh3iEh4WIiOozMID4gC` |
| V-TH-2 | `ThumbHash(4,4, [200,30,30,0, 10,10,10,255]×8)` | 25 | `0208820500586b208987840827000000000084708888887878` | `AgiCBQBYayCJh4QIJwAAAAAAhHCIiIh4eA==` |
| V-TH-3 | `ThumbHash(1,1,[0,0,0,255])` | 24 | `000802070000000000000000000000000000000000000000` | `AAgCBwAAAAAAAAAAAAAAAAAAAAAAAAAA` |
| V-TH-4 | `ThumbHash(1,1,[255,255,255,255])` | 24 | `3f087e070008f708888788708f7088f80888000000000000` | `Pwh+BwAI9wiIh4hwj3CI+AiIAAAAAAAA` |
| V-TH-5 | `ThumbHash(1,1,[0,0,0,0])` | 25 | `00088205000000000000000000000000000000000000000000` | `AAiCBQAAAAAAAAAAAAAAAAAAAAAAAAAAAA==` |
| V-TH-6 | `ThumbHash(3,2,[255,0,0,255, 0,255,0,255, 0,0,255,255, 255,255,0,128, 0,255,255,64, 255,0,255,0])` | 23 | `d9d88593a4997b785088776fa6b79f8a78787b87884808` | `2diFk6SZe3hQiHdvprefinh4e4eISAg=` |
| V-TH-7 | `ImageThumbHash` of 320×160 `color.RGBA{R:x, G:y, B:128, A:255}` (the test's gradient; also equal after PNG encode→decode) → w=320 h=160 | 19 | `da360a2c94045b97818778887777047148e077` | `2jYKLJQEW5eBh3iId3cEcUjgdw==` |
| V-TH-8 | `ImageThumbHash` of 400×100 all-zero `RGBA` → 400×100 | 23 | `0008820180000000000000000000000000000000000000` | `AAiCAYAAAAAAAAAAAAAAAAAAAAAAAAA=` |
| V-TH-9 | `ImageThumbHash` of 250×173 `NRGBA{R:u8(x*7), G:u8(255-y), B:u8((x+y)*3), A:u8(55+(x*200)/249)}` → 250×173 | 23 | `a3a8851b8a2977775f7878776f77078970878888788878` | `o6iFG4opd3dfeHh3b3cHiXCHiIh4iHg=` |
| V-TH-10 | `ImageThumbHash` of 30×60 `RGBA{R:u8(x*8), G:u8(y*4), B:u8(200-y*3), A:255}` → 30×60 | 19 | `1cf8097c18706788788887787887757008f788` | `HPgJfBhwZ4h4iId4eId1cAj3iA==` |

`ThumbHash(101,1,…)` → error.

### 5.4 Regenerating and probing Go behaviour without touching the repo

`go test -overlay overlay.json -run TestX ./internal/<pkg>/`, where `overlay.json` maps a virtual
`internal/<pkg>/zz_probe_test.go` to a file in a scratch directory. The probe can reuse the package's test helpers
(`newFixture`, `setup`, `call`). The captured responses in this document were produced that way.

---

## 6. Go tests → Rust tests

### 6.1 `internal/media/media_test.go`

| Go test | Pins down |
|---|---|
| `TestTusDiscovery` | Unauthenticated `OPTIONS /v1/media/uploads` → 204 with `Tus-Version: 1.0.0`, `Tus-Extension` ∋ `checksum`, `Tus-Checksum-Algorithm: sha256`, `Aether-Chunk-Size: 65536`. |
| `TestResumableUploadAndRangedDownload` (`runResumableFlow`, memory blobs) | 3 chunks + 1234 B. First PATCH → 204 `Upload-Offset: 65536`. HEAD resumes at 65536. Sign before completion → 409. Upload completes. **Another user (bob) mints** a URL with `expires_at > now`. Full GET = data, `Accept-Ranges: bytes`. Manifest header = b64(sha256(concat chunk digests)). Ranges `0-9`, `65530-65545`, `131072-end`, `len-100…len-1` → 206 with exact `Content-Range`. `bytes=-50` → last 50. `bytes=<len+10>-` → 416. `If-None-Match: <etag>` → 304. HEAD → 200 + `Content-Length`. `sig=A<sig>` → 403. A signature reused for another ID → 403. +16 min → 410. Foreign DELETE → 404. Owner DELETE → 204. HEAD afterwards → 404. All 4 chunk blobs gone. |
| `TestUploadRejections` | Status table: no auth 401; no tus header 412; `Upload-Length: 0` 400; `Upload-Defer-Length` 400; `MaxUploadSize+1` 413; wrong checksum 460; missing checksum 400; `md5 AAAA` 400; wrong offset 409; short chunk 400; 65537-byte chunk 400; foreign upload 404; `uploads/nope` 404; missing Content-Type 415; unsigned download 403. **No blob stored** by any rejected request. PATCH after completion → 409. After `Retention+1h`, HEAD → 410. |
| `TestSignerConstantTimeVerify` | Sign at fixed clock (1.8e9, TTL 1 min): verify ok and `exp = now+60`. A later `exp` with the old sig → `ErrURLSignature`. A different key → `ErrURLSignature`. |
| `TestIntegrationMinIOBlobs` | (`AETHER_IT=1`) MinIO: `Ping`, `Get` of a missing key → `ErrBlobNotFound`, full resumable flow on S3. |
| `TestPurgeAccountDeletesOnlyTheOwnersUploads` | Alice has a 2-chunk and a 1-chunk upload, Bob a 2-chunk one (5 blobs). Purge Alice → returns 3. 2 blobs remain. No rows for Alice. Bob's offset is intact. A second purge → 0. |

### 6.2 `internal/backup/backup_test.go` (uses a fake authn: `Bearer <ulid>` = that user)

| Go test | Pins down |
|---|---|
| `TestPutGetHeadListAreIsolatedPerAccount` | PUT a 3 MiB object → 204. PUT `manifest/ff00` → 204. GET round-trip. HEAD 200 when present, 404 when missing. `list?prefix=chunk/` → `["chunk/ab12"]`. Bob GETs Alice's name → 404. Bob's list body (trimmed) is **exactly** `{"names":[]}`. 2 objects stored. |
| `TestRejectsBadNamesOversizeAndAnonymous` | `chunk/../x`, `Chunk/AB`, `chunk/a b`, `chunk/` → 400 (or 404). 5 MiB+1 → 413. Unauthenticated list → 401. |
| `TestPurgeAccountErasesOnlyThatNamespace` | 1005 objects → purge returns 1005 (batches of 1000). Alice's list → `"names":[]`. Bob's object intact. |

### 6.3 `internal/linkpreview/linkpreview_test.go` (test `Service` uses the httptest client plus `ExtraPorts`)

| Go test | Pins down |
|---|---|
| `TestPreviewExtractsOpenGraphAndThumbHash` | `/moved#frag` (302 → `/article`). OG title whitespace collapsed (`"  The   Real Title "` → `The Real Title`). OG description and site name. `url` ends in `/article` (final URL). The `<meta>` after `<body>` is ignored. ThumbHash 15–30 bytes, 320×160. Body < 15360. |
| `TestUpstreamSeesNoClientIdentityAndCookiesAreNotRelayed` | Client `Cookie`, `X-Forwarded-For`, `X-Real-Ip`, `Forwarded`, `Authorization`, `Accept-Language` are not seen upstream, and there is no `Referer`. Upstream UA = the constant. Upstream `Set-Cookie` is not relayed. |
| `TestFallbacksCacheAndBudget` | `<title>` fallback. `site_name` = host `127.0.0.1`. No thumb. A 50 000×`é` description → under budget. The second identical request is a cache hit (1 upstream hit). |
| `TestRejectsBadAndNonPublicDestinations` | `""`, `ftp://…`, `javascript:…`, `https://user:pw@…`, `:8080` → 400. `application/zip` → 422. With the production `NewClient()`: `http://127.0.0.1/`, `http://localhost/`, `http://10.0.0.1/`, `localhost:<port>` → 422 or 400. |
| `TestDialGuard` | `[::1]:443`, `127.0.0.1:80`, `10.0.0.1:443`, `169.254.169.254:80`, `8.8.8.8:8080`, `garbage` are blocked. `8.8.8.8:443` is allowed. |
| `TestIsPublic` | True: `8.8.8.8`, `2606:4700::1111`. False: `127.0.0.1`, `10.1.2.3`, `172.16.0.1`, `192.168.1.1`, `169.254.169.254`, `100.64.0.1`, `0.0.0.0`, `::1`, `fe80::1`, `fd00::1`, `::ffff:10.0.0.1`, `64:ff9b::a00:1`, `224.0.0.1`. |
| `TestThumbHashShape` | Opaque 4×4 → 24 bytes with alpha bit (`h[2]>>7`) 0. Half-transparent → alpha bit 1. 101×1 rejected. `ImageThumbHash` of 400×100 → dims 400×100, landscape bit `h[4]>>7` = 1. |

### 6.4 Related tests elsewhere that touch these routes

| Test | Pins down |
|---|---|
| `store/storetest.Media` (memory + PG) | Store contract in §1.3: duplicate create → conflict; out-of-range index → invalid input; chunk for a missing object → not found; idempotent replay; digest conflict; completion stamps the given `now`; ordered `Chunks`; 8 concurrent distinct chunks complete exactly once; delete twice → not found; `Chunks` after delete → not found. |
| `app/app_test.go` | Unauthenticated `GET /v1/media/<random ULID>` → **403**. |
| `app/deletion_test.go` | Account deletion purges that user's backup namespace (the other user's is untouched) and media chunk blobs. Afterwards `GET /v1/backup/list` with the old token → 401. |
| `httpx/httpx_test.go` `TestRejectDotSegments` | `/v1/backup/objects/chunk/../x`, `/v1/./media`, `/v1/media/..` → 400. `/v1/media/a..b` passes. |
| `smoke/smoke.go` `media` | End-to-end: 2.5 chunks, resume from HEAD offset 65536, each PATCH response `Upload-Offset` = end. Signed URL `RequestURI` ranged GET `bytes=65436-65635` → 206 and exact bytes. Use this as the Go→Rust conformance smoke. |

Additional Rust tests recommended (behaviour verified by the probes above): JSON byte-equality of every error
body (§4); 405 `Allow` lists; 307 on `//`; 304/412/416 header sets; multipart byteranges format; `bytes=-0`; ranges
count > 200 ignored; the `Upload-Length: +5` acceptance; lowercase-ID download; `exp` non-canonical acceptance;
redirect limit (2 followed, the third fails → 502); `fitBudget` steps; the `clean` invalid-UTF-8 run collapse;
`<noscript>` meta ignored; first-wins `og:image`.

---

## 7. Gotchas (easy to get wrong)

**Media**
* **G-M1** ULIDs come from a process-wide **monotonic** generator. Two IDs minted in the same millisecond differ by
  +1 in the low bits. Combined with "any authenticated user may mint a URL for any media ID", an attacker who
  learns one ID can guess neighbours. The bytes are E2E ciphertext, so the exposure is metadata and size. The Rust
  port MAY use fully random 80-bit entropy per media ID. That is wire-compatible: IDs are opaque 26-char ULIDs.
* **G-M2** Blob written before the DB row with a deterministic key (see §1.8). Racing PATCHes can corrupt a chunk.
* The auth middleware runs first. Then the `Tus-Resumable` check runs **before** Content-Type and ownership, and
  the 415 check runs **before** ownership (a foreign upload with the wrong Content-Type → 415, not 404).
* The offset mismatch (409) is checked **before** completion and checksum.
* 409 responses carry `Upload-Offset`/`Upload-Length`/`Upload-Expires`. 460/400 responses do not.
* `Tus-Resumable` appears on every tus response except the middleware's 401 and the mux 405.
* The signURL and download endpoints do **not** emit tus headers and do not require `Tus-Resumable`.
* Expiry comparisons are strict `now > ExpiresAt` (uploads) and `now.Unix() > exp` (URLs).
* `Content-Type` comparison is case-sensitive. `Upload-Checksum` algorithm comparison is case-insensitive.
* `Upload-Defer-Length` with **any** non-empty value is rejected, even with a valid `Upload-Length`.
* Download errors raised inside `ServeContent` (416) strip `Cache-Control`/`Etag`/`Last-Modified` but keep `Aether-*`.
* The download ETag is the manifest prefix, **not** a hash of the bytes. It is stable across re-signing.
* A missing `AETHER_URL_SIGNING_KEY` gives a random per-process key. Signed URLs then break on restart and across
  replicas. The client copes (403 → re-mint once). Production must set the key.
* `PublicURL` must match the client's configured origin exactly, or the Android client discards the upload URL.

**Backup**
* The name is checked against the **decoded** path. `%2F` makes extra segments.
* `..` anywhere in the name → 400 `invalid` (`a..b` included), while a bare `.`/`..` segment → 400 `invalid_path`
  (different `code`).
* HEAD success/404/500 responses are **bare** (no JSON, no Content-Type). PUT 204 has no headers beyond the defaults.
* `list` is truncated at 100 000 with no indication. The prefix may be any string without `..`.
* Any PUT body read error maps to 413, not 400 or 499.

**Link preview**
* **G-P1** The `url` field is Go's `url.URL.String()` (host case, explicit `:443`, `..` segments preserved for the
  non-redirected target; redirect targets and `og:url` are RFC 3986-resolved). A WHATWG URL library changes it.
  The value is embedded into outgoing chat messages (`Content.link_preview.url`), so aim for the Go form.
* **G-P2** Error codes are UPPER-CASE (`BAD_URL`…), unlike the rest of the API.
* **G-P3** Success body: **no trailing newline**, `Cache-Control: private, max-age=3600`. Error bodies: trailing
  newline, `no-store`.
* **G-P4** `IsPublic` is the exact rule set in §3.6, not "Rust std `is_global`". IPv4-compatible IPv6, 6to4, Teredo,
  NAT64 local-use and site-local are allowed. `::ffff:` mapped addresses are unmapped first. Apply the check on
  every connect attempt after DNS, and to the port (80/443 only).
* **G-P5** Only 2 redirects are followed. A redirect to a disallowed target is **422** (blocked), not 400 or 502.
* **G-P6** There is no rate limit and no request coalescing. The cache is per replica, FIFO with 4096 entries,
  1 h TTL, keyed by the pre-redirect URL, and shared by all users.
* **G-P7** One 8 s budget covers page plus image. A slow page silently loses its thumbnail.
* **G-P8** The HTML body is truncated at 512 KiB, never an error. The image body is an error above 2 MiB. Both
  limits apply after gzip decoding.
* **G-P9** Text decoding: no charset handling. Invalid UTF-8 **runs** collapse to one U+FFFD. Whitespace is
  collapsed with Unicode `Fields`. Truncation is by **runes**, cutting `n-1` runes, `TrimSpace`, then `…`.
* **G-P10** Tokenizer semantics, not DOM: `<noscript>` content is opaque. Parsing stops at `<body>` or `</head>`.
  Without them the whole document is scanned.
* **G-P11** The ThumbHash `round` is `floor(x+0.5)`, while the downscale uses `math.Round` (half away from zero).
  `cos` must be Go's. No FMA. PNG/GIF colour conversion must follow Go's 16-bit premultiplied `RGBA()` and then
  un-premultiply with integer division.
* **G-P12** Reported image dimensions are the decoded bounds: the GIF first frame and un-rotated JPEG.
* **G-P13** `fitBudget` measures **Go-escaped** JSON (`<` → 6 bytes), with a strict `<` comparison against 15360.

---

## 8. Open questions for the port

1. **Expiry sweeping**: Go never deletes expired uploads or blobs (only account purge does). Should Rust add a
   sweeper (MAY; owners then see 404 instead of 410), and should it also cover abandoned incomplete uploads?
2. **PATCH race (G-M2)**: fix in Rust (per-upload lock or conditional blob key) or replicate exactly? It is not
   wire-visible except in the failure case.
3. **Media ID entropy (G-M1)**: switch to non-monotonic ULIDs for media? Wire-compatible, but it diverges from the
   shared `ulid.New()` semantics other subsystems may rely on for ordering.
4. **JPEG ThumbHash parity**: accept nibble-level differences, or port Go's `image/jpeg`? No client or server
   verification depends on it.
5. **Link-preview `url` serialisation (G-P1)**: is a Go-`url.URL.String()`-compatible serializer required, or is the
   WHATWG form acceptable given that only the client consumes it?
6. **Truncated download bodies on storage errors** (§1.12 d): keep Go's abort-after-headers or pre-fetch to return a
   proper 5xx (MAY)?
