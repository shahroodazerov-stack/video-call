# 03 — Realtime relay (WebSocket + HTTP/2/3 stream, codec, session state machine, bus)

Implementation-grade contract for the Rust port of the Go realtime gateway. Everything here was read from the Go
sources and their tests; nothing is aspirational. Where the Go behaviour is surprising it is still the contract
(see §14 "Gotchas") unless §15 lists it as an open question.

Sources (Go, read-only reference):

| Area | Files |
|---|---|
| Relay core | `backend/internal/relay/relay.go`, `conn.go`, `http.go`, `bus.go`, `redisbus.go` |
| Relay tests | `backend/internal/relay/relay_test.go`, `transport_test.go`, `redis_it_test.go` |
| Codec | `backend/internal/codec/codec.go`, `codec_test.go`, `golden_test.go`, `testdata/*`, `chat_v1.zdict` |
| Wire schema | `proto/aether_wire.proto` → `backend/internal/wire/aether_wire.pb.go`, `wire_test.go` |
| Call signalling inside the relay | `backend/internal/calls/signal.go`, `turn.go`, `calls_test.go`, `e2e_test.go` |
| Wiring / transports | `backend/internal/app/app.go`, `backend/internal/server/http3.go`, `timeouts.go`, `cmd/gateway/main.go` |
| Storage used by the relay | `backend/internal/store/store.go`, `store/postgres/mailbox.go`, `store/memory/memory.go`, `migrations/0001_core_schema.sql`, `0003_mailbox_sequence.sql` |
| Android peer (must keep working unchanged) | `core/network/.../transport/{FrameConnection,OkHttpWebSocketConnector,CronetStreamConnector,RelaySession}.kt`, `core/network/.../codec/{WireFrameCodec,ZstdDictionaryCompressor,FrameHeader}.kt`, `core/sync/.../engine/SyncEngine.kt` |

Notation: "ms" = Unix epoch milliseconds as `uint64`; "ULID" = 16 raw bytes (wire form); `now` = the server clock read
at the point described. Byte strings are hex.

---

## 0. Constants (verbatim Go)

`backend/internal/relay/relay.go`:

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

// revokeMarker tags the empty bus delivery that ends a device's session (account deletion). Routed messages always
// carry a frame, so an empty delivery with this id can only come from RevokeSessions.
var revokeMarker = ulid.ID{0xff, 0xff, 0xff, 0xff, 0xff, 0xff, 0xff, 0xff, 0xff, 0xff, 0xff, 0xff, 0xff, 0xff, 0xff, 0xff}
```

`backend/internal/relay/conn.go` / `http.go`:

```go
// MaxFrameSize bounds one codec frame (header + body) in either direction.
const MaxFrameSize = 256 << 10
// LengthPrefixBytes is the size of the stream framing's big-endian length prefix (spec phase 064).
const LengthPrefixBytes = 4
// Subprotocol is negotiated on the WebSocket fallback.
const Subprotocol = "aether.relay.v1"
// StreamContentType marks the length-prefixed duplex stream used over HTTP/3 (and HTTP/2).
const StreamContentType = "application/vnd.aether.frames"
```

`backend/internal/codec/codec.go`:

```go
const (
	// MinCompressSize: only payloads strictly larger than this are compressed.
	MinCompressSize = 48
	// CodecRaw and CodecZstdDict are the high-nibble codec flags.
	CodecRaw      = 0x0
	CodecZstdDict = 0x1
	// DictChatV1 is the version nibble of chat_v1.zdict.
	DictChatV1 = 1
	// DefaultMaxDecoded bounds decompressed size (zip-bomb guard); frames are far smaller in practice.
	DefaultMaxDecoded = 4 << 20

	zstdMagic = 0xFD2FB528
)
// Frame header descriptor bits (RFC 8878 §3.1.1.1.1).
const (
	fhdDictIDMask    = 0x03
	fhdSingleSegment = 0x20
)
var dictIDSizes = [4]int{0, 1, 2, 4}
```

`backend/internal/calls/signal.go`: `const MaxCallIDLen = 64`.

`backend/internal/relay/redisbus.go`: `NewRedisBus` → `maxLen: 1000, ttl: 24 * time.Hour, block: 5 * time.Second`.

`backend/internal/store/store.go`: `const MaxDevices = 6`, `const PrimaryDevice uint8 = 1`.

Derived numeric values (use these exact numbers):

| Name | Value |
|---|---|
| `MaxFrameSize` | 262 144 bytes (codec frame = header byte + body, *compressed* size) |
| `maxCiphertext` | 196 608 bytes (`EncryptedMessage.ciphertext`) |
| `DefaultMaxDecoded` | 4 194 304 bytes (decompressed payload) |
| `MinCompressSize` | 48 (compress only if `len(payload) > 48`) |
| `dedupeWindow` | 4 096 message ids per connection |
| `drainPage` | 100 envelopes per mailbox query |
| `maxSyncLimit` | 500 envelopes per `SyncCursor` reply |
| initial catch-up drain limit | `maxSyncLimit*1000` = 500 000 envelopes |
| `maxAckIDsPerBatch` | 1 000 ids |
| `maxFanout` | 1 024 user ids (16 384 bytes of `fanout_recipients`) |
| `scheduleHorizon` | 86 400 000 ms (24 h) |
| `mailboxRetention` | 2 592 000 000 ms (30 days) |
| `MaxDevices` | 6 (device ids 1..6; 1 = primary) |
| `MaxCallIDLen` | 64 bytes |

---

## 1. HTTP endpoints

Registered by `(*Relay).Routes(mux, authn)`:

```go
mux.Handle("GET /v1/relay/ws", authn(http.HandlerFunc(r.serveWebSocket)))
mux.Handle("POST /v1/relay/stream", authn(http.HandlerFunc(r.serveStream)))
```

Both are served on the TCP TLS listener (HTTP/1.1 + HTTP/2) and on the HTTP/3 (QUIC/UDP) listener, same address
(`AETHER_HTTP_ADDR`), same handler tree.

### 1.1 Middleware applied in front of both routes (order: outermost first)

1. **Alt-Svc** (TCP listener only, `server.AltSvc`): every response with `ProtoMajor < 3` gets
   `Alt-Svc: h3=":<port>"; ma=2592000` (quic-go `SetQUICHeaders`; omitted if the QUIC listener is not up yet). This
   includes 401/405/426 responses. Cronet relies on it to discover QUIC.
2. **Dot-segment rejection** (`httpx.RejectDotSegments`): any path segment equal to `.` or `..` → `400`
   JSON `{"code":"invalid_path","message":"path must not contain dot segments"}`.
3. **Go ServeMux method/path matching**: path must be exactly `/v1/relay/ws` / `/v1/relay/stream` (no trailing slash,
   otherwise 404). Wrong method → `405 Method Not Allowed`, `text/plain`, `Allow: GET, HEAD` (ws) or `Allow: POST`
   (stream). Note: Go's `GET` pattern also matches `HEAD`. Method check happens **before** auth.
4. **Auth middleware** (`auth.Service.Middleware`):
   - Token source: `Authorization` header if its value is longer than 7 chars and starts with `bearer ` (case-insensitive);
     token = rest, whitespace-trimmed. Otherwise the query parameter `access_token`.
   - Valid iff the access token verifies (see the auth contract document for the token format) **and** the device row
     `(user_id, device_id)` still exists **and** the token's auth-key fingerprint equals `KeyFingerprint(device.AuthKey)`
     (constant-time compare). So a removed device or a rotated auth key gets 401 at connect time.
   - Failure → `401`, headers `WWW-Authenticate: Bearer realm="aether"`, `Content-Type: application/json`,
     `Cache-Control: no-store`, body exactly `{"code":"unauthorized","message":"missing or invalid access token"}` followed by `\n`.
   - Success → request context carries `Principal{UserID ulid.ID, DeviceID uint8}`. This principal is the **only**
     sender identity the relay ever uses (client-supplied sender fields are overwritten, §6).
   - Auth is checked **once at connect**; an open session is never re-authenticated (token expiry, device removal do
     not end it — only account deletion does, §10).
5. Handler: if the principal is somehow missing → `401 {"code":"unauthorized","message":"missing principal"}`
   (unreachable behind the middleware).

### 1.2 `GET /v1/relay/ws` — WebSocket fallback (library: `github.com/coder/websocket` v1.8.15)

Accept options: `Subprotocols: []string{"aether.relay.v1"}`, `CompressionMode: websocket.CompressionDisabled`,
`InsecureSkipVerify: false`, no `OriginPatterns`.

Handshake validation (after auth succeeded), in this order:

| Check | Failure response |
|---|---|
| `r.ProtoAtLeast(1,1)` | `426 Upgrade Required`, text body |
| `Connection` header contains token `Upgrade` (case-insensitive) | `426`, response headers `Connection: Upgrade`, `Upgrade: websocket` |
| `Upgrade` header contains token `websocket` (case-insensitive) | `426`, same headers |
| method is `GET` (a `HEAD` reaches here) | `405` |
| `Sec-WebSocket-Version` == `13` | `400`, header `Sec-WebSocket-Version: 13` |
| exactly one `Sec-WebSocket-Key`, std-base64 of 16 bytes (trimmed) | `400` |
| `Origin` absent, or `Origin` URL host equals `Host` (case-insensitive) | `403 Forbidden` (Android/OkHttp sends no `Origin`) |

Note: an HTTP/2 request (no RFC 8441 extended CONNECT support) fails the `Connection` check → 426.

Success: `101 Switching Protocols` with `Upgrade: websocket`, `Connection: Upgrade`, `Sec-WebSocket-Accept`
(RFC 6455), and `Sec-WebSocket-Protocol: <client token>` **only if** the client offered `aether.relay.v1`
(case-insensitive match; the client's spelling is echoed). If the client offers no/other subprotocols the upgrade
still succeeds **without** a `Sec-WebSocket-Protocol` header (the Go smoke tool `internal/smoke` dials without a
subprotocol and must keep working). `Sec-WebSocket-Extensions` is never returned (permessage-deflate is never
negotiated, even if offered). The Android OkHttp connector **requires** the response header to equal
`aether.relay.v1` exactly, else it aborts.

After upgrade:

| Aspect | Behaviour |
|---|---|
| Message type | One **binary** message = one codec frame (§2). No length prefix. |
| Inbound text message | `ReadFrame` returns error `relay: text frames are not supported` → session ends (§4.6). No error frame. |
| Read limit | `ws.SetReadLimit(MaxFrameSize)`: a message of up to 262 144 bytes is accepted; a larger one makes the library send close `1009` (MessageTooBig) with reason `read limited at 262145 bytes` and the session ends. |
| Outbound | `ws.Write(ctx, MessageBinary, frame)`: one unfragmented binary message per codec frame. No size check on WS writes. |
| WS ping/pong | The server never sends WS pings. Client WS pings are answered automatically with a pong carrying the same payload while a read is pending. Liveness is application-level (`ClientFrame.ping`, §5.6). |
| Idle/read timeouts | None. A session can stay open indefinitely. |
| Close by server | On session end the server calls `ws.Close(1000 /*StatusNormalClosure*/, "session closed")` (close handshake, library waits ≤5 s for the peer's close). **Race:** when the session ends for a reason other than a read error (revocation, write error, drain error) Go first cancels the session context; coder/websocket reacts to a cancelled read context by closing the TCP connection *without* a close frame. Which happens first is nondeterministic, so clients see either close 1000 "session closed" or an abrupt EOF. Rust: always send close 1000 "session closed" (a strict subset of observed Go behaviour). |
| Close by client | Library echoes the close frame; `Read` errors → session ends normally. |

### 1.3 `POST /v1/relay/stream` — full-duplex length-prefixed stream (primary; HTTP/3, also HTTP/2 and HTTP/1.1)

Request:

| Item | Requirement |
|---|---|
| Method | `POST` |
| `Authorization` | `Bearer <access token>` (or `?access_token=`) |
| `Content-Type` | client sends `application/vnd.aether.frames`; **the server does not check it** |
| Body | open-ended stream of `[uint32 big-endian length][codec frame]` records; must stay open for the session's lifetime |

Server sequence (`serveStream`):

1. Build the stream conn. Response writer must support flushing; on HTTP/1.x call
   `http.NewResponseController(w).EnableFullDuplex()`. Failure → `505 HTTP Version Not Supported`, JSON
   `{"code":"no_duplex","message":"<err>"}` where `<err>` is `relay: response writer cannot flush` or
   `relay: full duplex unsupported: <cause>` (never happens on Go's own HTTP/1.1, HTTP/2 or HTTP/3 servers).
2. Set `Content-Type: application/vnd.aether.frames` and `Cache-Control: no-store`, `WriteHeader(200)` and **flush
   immediately**, before reading anything. Cronet's `CronetStreamConnector.connect` suspends until response headers
   arrive (it sends its own headers without waiting for a body flush) — the Rust server MUST send the 200 headers
   at once, not after the first frame. Non-200 → client error; 401 → client refreshes its token.
3. Run the session (§4). When it ends, the handler returns: the response body ends (HTTP/2/3: END_STREAM; HTTP/1.1:
   terminating chunk) and the request body is closed/abandoned.

Framing (both directions, `AppendFrame` / `ReadLengthPrefixed`):

```
+----------------------------+--------------------------+
| length: uint32 big-endian  | codec frame (length bytes)|
+----------------------------+--------------------------+
```

| Rule | Behaviour |
|---|---|
| Inbound `length == 0` or `length > 262144` | `ErrFrameTooLarge` (`relay: frame too large`) → read loop error → **session ends** (no error frame). |
| Inbound EOF (client half-closes request body) or EOF mid-record | session ends. |
| Outbound frame `> 262144` bytes | `WriteFrame` returns `ErrFrameTooLarge` → session ends. (WS has no such check.) |
| Each outbound frame | written as one `Write` of prefix+frame, then `Flush()`; writes serialized by a mutex. |
| Example | a 300-byte frame is prefixed `00 00 01 2C` (`TestStreamFramingIsFourByteBigEndian`). |

The Kotlin `LengthPrefixedReader` rejects `length <= 0 || length > 262144` (reads the prefix as signed int32) and
tolerates arbitrary chunking.

### 1.4 Transport timing (relevant to long-lived sessions)

| Setting | Value | Source |
|---|---|---|
| QUIC `MaxIdleTimeout` | 60 s | `server/http3.go` |
| QUIC `KeepAlivePeriod` | 20 s (server sends QUIC PINGs; keeps NAT + idle timer alive) | `server/http3.go` |
| QUIC `MaxIncomingStreams` | 256 ("Relay sessions hold one long-lived bidirectional stream each") | `server/http3.go` |
| QUIC `Allow0RTT` | false | `server/http3.go` |
| `http3.Server.IdleTimeout` | 120 s | `server/http3.go` |
| TCP `ReadHeaderTimeout` | 30 s (TLS handshake + request headers only) | `server/timeouts.go` |
| TCP read/write/idle timeouts | none (unset) | `cmd/gateway/main.go` |
| Relay session read/write timeout | none | `relay/*` |
| Graceful shutdown | 10 s for `h3.Shutdown` then `srv.Shutdown` | `cmd/gateway/main.go` |
| Client heartbeats (for reference) | application `Ping` every 25 s (Wi-Fi) / 55 s (cellular) / 110 s (2G or Doze), min 15 s, pong timeout 8–20 s | `HeartbeatPolicy.kt` |

The Rust server must not time out an idle session faster than ~120 s of silence on TCP/WS (Doze heartbeats are
110 s apart); prefer no session timeout at all, matching Go. Rate limits: **none** anywhere in the relay
(`RATE_LIMITED` is never sent).

---

## 2. Codec framing (every frame on both transports, both directions)

Both transports carry *codec frames*; inside each codec frame is exactly one serialized protobuf (`ClientFrame`
inbound, `ServerFrame` outbound).

### 2.1 Byte layout

```
+--------+---------------------------------------------+
| header | body                                        |
+--------+---------------------------------------------+
header = (codec << 4) | dictionary version
  codec 0 (raw):       body is the payload itself; version nibble is 0
  codec 1 (zstd+dict): body is a magicless zstd frame without dictionary id or checksum, compressed with
                       the static dictionary named by the version nibble (1 = chat_v1.zdict)
```

| Header byte | Meaning | Go produces it? | Go accepts it? |
|---|---|---|---|
| `0x00` | raw payload | yes | yes (payload may be empty) |
| `0x01`..`0x0F` | raw with dict nibble | never | **no** → `ErrUnknownDict` |
| `0x11` | zstd frame, dictionary `chat_v1` | yes | yes |
| `0x10`, `0x12`..`0x1F` | zstd with unknown/zero dictionary version | never | **no** → `ErrUnknownDict` |
| `0x20`..`0xFF` | codec 2..15 | never | **no** → `ErrUnknownCodec` |
| empty frame | — | never | **no** → `ErrEmpty` |

### 2.2 The zstd body ("magicless, no dict id, no checksum")

The body is an RFC 8878 zstd frame **minus** the 4-byte magic `28 B5 2F FD` and **minus** the
`Dictionary_ID` field, with the Frame Header Descriptor's `Dictionary_ID_flag` bits (`0x03`) cleared:

```
FHD(1) [Window_Descriptor(1) if !Single_Segment] [Frame_Content_Size(0/1/2/4/8)] Blocks... (no Content_Checksum)
```

Go encoder output always has `Single_Segment_flag` (0x20) set, `Content_Checksum_flag` (0x04) clear, dict-id bits
clear, and **Frame_Content_Size present** — FHD `0x20` (1-byte FCS) for payloads < 256 bytes, `0x60` (2-byte FCS,
stored as size−256) for larger ones, per RFC 8878. Example: `11 20 32 4d 00 00 ...` for a 50-byte payload: FHD
`0x20`, FCS `0x32`=50, then a compressed last-block header `4d 00 00`.

Encoder (Go, `klauspost/compress/zstd`): dictionary `chat_v1`, `SpeedBetterCompression`, CRC off, single segment,
then `stripFrame` removes magic + dict-id and clears the FHD dict-id bits. libzstd equivalent (what Android does,
`ZstdDictionaryCompressor.kt`): `ZSTD_c_format = ZSTD_f_zstd1_magicless`, `ZSTD_c_dictIDFlag = 0`,
`ZSTD_c_checksumFlag = 0`, `ZSTD_c_contentSizeFlag = 1`, dictionary loaded, level 19 on the client.

**Encode algorithm (must match exactly at the decision level):**

```
encode(payload):
  if len(payload) > 48:
      body = magicless_zstd_compress(payload, dict=chat_v1, content_size=yes, checksum=no, dict_id=no)
      if compression succeeded and len(body) < len(payload):          # body excludes the header byte
          return [0x11] ++ body
  return [0x00] ++ payload
```

Byte-identical compressed output with Go is **not** required and not achievable with libzstd (the Android test
`WireFrameCodecTest."decodes golden frames produced by the Go relay codec"` documents that libzstd and klauspost
differ in bytes). What is required:

- raw/compressed decision identical (payload ≤ 48 → raw; > 48 → compressed iff it shrinks);
- compressed frames are decodable by the Android decoder, which **requires** (`ZstdDictionaryCompressor.decompress`):
  body length ≥ 5 bytes; `Frame_Content_Size` **present** (`Zstd.getFrameContentSize` ≥ 0, else "frame without a
  valid content size"); content size ≤ 4 MiB; decoded length == content size; no dict id needed (magicless +
  `loadDict`). ⇒ the Rust encoder MUST set the content-size flag and MUST NOT write a dictionary id;
- compression ratio target: `TestChatBurstsRoundTripAndSave` requires ≥ 46 % savings over
  `testdata/chat_bursts_v1.bin` (Go reaches it at `SpeedBetterCompression`; Android reaches 55 % at level 19). A
  libzstd level in the 3..19 range with the dictionary meets this; pick by CPU budget.

**Decode algorithm (Go `Codec.Decode`, must match accept/reject decisions):**

```
decode(frame):
  if len(frame) == 0: ErrEmpty
  h = frame[0]
  switch h >> 4:
    0: if h & 0x0F != 0: ErrUnknownDict
       return copy(frame[1:])
    1: dict = dicts[h & 0x0F] or ErrUnknownDict          # only version 1 registered
       body = frame[1:]
       if len(body) < 1: ErrMalformed
       fhd = body[0]
       if fhd & 0x03 != 0: ErrMalformed                    # "Aether frames never carry a dictionary id."
       pos = 1 + (fhd & 0x20 == 0 ? 1 : 0)                 # skip Window_Descriptor if not single-segment
       if len(body) < pos: ErrMalformed
       full = LE32(0xFD2FB528) ++ [fhd | 1] ++ body[1:pos] ++ [0x01] ++ body[pos:]   # dict id 1 → 1-byte DID
       out = zstd_decode(full, dict) bounded by 4 MiB:
           window/size exceeded → ErrTooLarge; any other decoder error → ErrMalformed
       if len(out) > 4194304: ErrTooLarge
       return out
    else: ErrUnknownCodec
```

`restoreFrame` picks the DID width from the dictionary id: `<1<<8` → 1 byte (`fhd|=1`), `<1<<16` → 2 bytes LE
(`fhd|=2`), else 4 bytes LE (`fhd|=3`). chat_v1's id is 1, so always the 1-byte form. A Rust implementation may
instead decode with libzstd's magicless format directly; it must still (a) reject `fhd & 0x03 != 0` explicitly,
(b) bound output to 4 194 304 bytes even when FCS is absent (Go accepts FCS-less, non-single-segment frames),
(c) reject trailing garbage/truncated blocks as malformed.

Relay mapping of decode errors: **every** decode error → `ServerError{BAD_FRAME, "undecodable frame", ref_seq 0}`
and the session continues (§4.6). The error kinds only matter for codec unit tests.

### 2.3 Dictionary `chat_v1.zdict`

| Property | Value |
|---|---|
| Path (server) | `backend/internal/codec/chat_v1.zdict` (embedded with `//go:embed`) |
| Path (client) | `core/network/src/main/assets/zdict/chat_v1.zdict` — byte-identical |
| Size | 32 922 bytes |
| SHA-256 | `9727139e231459ecda8f5bd89282ac1abfc484cca9d699ebe5481cfc6ba8bb47` |
| Format | zstd dictionary: magic `37 A4 30 EC` (LE `0xEC30A437`), dictionary id (LE u32 at bytes 4..8) = **1** |
| Version nibble | 1 (`DictChatV1`) |

Copy the file verbatim into the Rust crate (`include_bytes!`). Registering a dictionary requires `1 ≤ version ≤ 15`
and `len(dict) ≥ 8`; the id used for `restoreFrame` is `LE32(dict[4:8])`.

---

## 3. Protobuf messages the relay reads or writes (`package aether.wire.v1`, proto3)

All binary protobuf; no JSON. IDs are raw 16-byte ULIDs in `bytes` fields; id lists are concatenations of 16-byte
ids in one `bytes` field.

### 3.1 Envelopes

`ClientFrame` (read):

| # | Field | Type | Relay use |
|---|---|---|---|
| 1 | `seq` | uint32 | echoed in `ServerFrame.ack_seq` of the first reply (0 = no ack wanted); also `ServerError.ref_seq` |
| 2 | `send` | EncryptedMessage | §5.1 / §5.2 |
| 3 | `ack` | AckBatch | §5.3 |
| 4 | `presence` | PresenceUpdate | §5.4 |
| 5 | `call` | CallSignal | §5.8 / §11 |
| 6 | `sync` | SyncCursor | §5.5 |
| 7 | `group` | GroupEvent | **rejected** → BAD_FRAME |
| 8 | `story` | StoryFrame | **rejected** → BAD_FRAME |
| 9 | `ping` | Ping | §5.6 |
| 10 | `prekey_request` | PreKeyBundleRequest | §5.7 |
| (none) | body unset | — | **rejected** → BAD_FRAME |

`ServerFrame` (written):

| # | Field | Type | Written when |
|---|---|---|---|
| 1 | `seq` | uint32 | every frame; per-connection counter (§4.2) |
| 2 | `deliver` | EncryptedMessage | routed messages (live + mailbox) |
| 3 | `ack` | AckBatch | end-to-end receipts routed from peers |
| 4 | `presence` | PresenceUpdate | typing/online, live only |
| 5 | `call` | CallSignal | call signalling, TURN credentials reply |
| 6 | `sync` | SyncCursor | reply to `ClientFrame.sync` |
| 7 | `group` | GroupEvent | **never** |
| 8 | `story` | StoryFrame | **never** |
| 9 | `pong` | Pong | reply to ping |
| 10 | `prekey_bundle` | PreKeyBundle | reply to prekey request (one frame per device) |
| 11 | `receipt` | ServerReceipt | reply to send |
| 12 | `error` | ServerError | errors |
| 13 | `ack_seq` | repeated uint32 **packed** | first reply to a `ClientFrame` with `seq != 0` (always exactly one element in practice) |

### 3.2 Leaf messages

| Message | Fields read by the relay | Fields written by the relay |
|---|---|---|
| `Ping` | 1 `client_ts` u64 | — |
| `Pong` | — | 1 `client_ts` (echo), 2 `server_ts` (now ms) |
| `ServerReceipt` | — | 1 `message_id` (= client's `EncryptedMessage.id`), 2 `server_ts`, 3 `delivered_devices`, 4 `queued_devices`, 5 `recipient_devices` (Rust gateway only: on a send to one device, the recipient's registered devices without the sending one; else 0) |
| `ServerError` | — | 1 `code` (enum), 2 `message` (string), 3 `ref_seq`; 4 `retry_after_ms` **never** |
| `EncryptedMessage` | 1 `id`, 4 `recipient`, 5 `recipient_device`, 6 `type`, 7 `ciphertext` (length only), 9 `flags`, 12 `deliver_at`, 13 `fanout_recipients`, 14 `expires_at` | overwrites 2 `sender_user`, 3 `sender_device`, 8 `server_ts`; fan-out: clears 13, sets 4. Everything else (incl. 10 `group_id`, 11 `group_epoch`, 9 `flags`, 12, 14, 5, 6, and unknown fields) is forwarded verbatim |
| `AckBatch` | 1 `kind`, 2 `message_ids`, 3 `chat_id`, 4 `sender_user` | 1 `kind`, 2 `message_ids`, 3 `chat_id` (verbatim), 4 `sender_user` (= reader), 5 `ts` (now ms) |
| `SyncCursor` | 2 `stream_pos` (decimal string), 3 `limit`; 1 `after_id`, 4, 5 **ignored** | 2 `stream_pos`, 4 `has_more`, 5 `server_ts` |
| `PresenceUpdate` | 2 `state`, 3 `chat_id`; 1 `user_id`, 4 `last_seen` ignored | 1 `user_id` (= sender), 2 `state` (verbatim, any int), 3 `chat_id` (verbatim), 4 `last_seen` (now ms) |
| `PreKeyBundleRequest` | 1 `user_id`, 2 `device_id` | — |
| `PreKeyBundle` | — | 1 `user_id`, 2 `device_id`, 3 `registration_id`, 4 `identity_key`, 5 `signed_prekey{1 key_id,2 public_key,3 signature}` (4 `created_at` not set), 6 `one_time_prekey{1 key_id,2 public_key}` (absent when exhausted), 7 `pq_prekey{1 key_id,2 public_key,3 signature,4 last_resort}`, 8 `identity_agreement_key`, 9 `identity_agreement_signature` (8/9 only if published) |
| `CallSignal` | 1 `call_id`, 4 `to_user`, 5 `to_device`, oneof `payload` 6..13 | overwrites 2 `from_user`, 3 `from_device`; rest of the clone forwarded verbatim |
| `CallSignal.SdpOffer` | 1 `sdp` (non-empty check); 2 `video` passthrough | — |
| `CallSignal.SdpAnswer` / `IceRestartOffer` | 1 `sdp` (non-empty check) | — |
| `CallSignal.IceCandidates` | 1 `candidates` (count > 0) | — |
| `CallSignal.HangupDetail` | 1 `reason` passthrough | synthesized: `reason = ANSWERED_ELSEWHERE (6)` |
| `TurnCredentials` | — | 1 `username`, 2 `password`, 3 `ttl_s`, 4 `uris` |

Enum values the relay interprets:

| Enum | Values used |
|---|---|
| `ServerError.Code` | `BAD_FRAME=1`, `UNAUTHORIZED=2`, `UNKNOWN_RECIPIENT=4`, `PAYLOAD_TOO_LARGE=6`, `INTERNAL=7`, `PREKEYS_EXHAUSTED=8` (never: `CODE_UNSPECIFIED=0`, `RATE_LIMITED=3`, `STALE_DEVICE_LIST=5`) |
| `EncryptedMessage.Type` | `SENDER_KEY=3` (fan-out), `UNIDENTIFIED_SENDER=5` (sealed sender); others pass through untouched |
| `EncryptedMessage.Flag` (bitmask in `flags`) | `EPHEMERAL=4` only. `SILENT=1`, `URGENT=2`, `SELF_SYNC=8` are **not** interpreted by the relay |
| `AckBatch.Kind` | `SERVER_DELIVERY=1` vs. everything else (0, 2..5, unknown) = end-to-end receipt |
| `CallSignal.HangupDetail.Reason` | writes `ANSWERED_ELSEWHERE=6` |

Unknown fields: Go `proto.Unmarshal` keeps unknown fields and `proto.Clone`/`proto.Marshal` re-emit them, so unknown
fields inside a client's `EncryptedMessage` or `CallSignal` reach the recipients. Prost drops them by default (see
§14 G-19). Go also rejects invalid UTF-8 in proto3 `string` fields at unmarshal (→ "malformed ClientFrame"); prost
does the same.

Cross-language golden encoding (`backend/internal/wire/wire_test.go`, mirrored in Kotlin `WireSchemaTest`):
`ClientFrame{seq:42, send:{id:01..10, sender_user:20..2f, sender_device:1, recipient:40..4f, type:CIPHERTEXT,
ciphertext:"sealed", flags:SILENT}}` encodes (deterministic) to

```
082a12440a100102030405060708090a0b0c0d0e0f101210202122232425262728292a2b2c2d2e2f18012210404142434445464748494a4b4c4d4e4f30013a067365616c65644801
```

---

## 4. Session state machine (`Relay.Serve`)

### 4.1 Lifecycle

```
Serve(ctx, principal p, conn):
  ctx' = child(ctx)                          # cancelled when the session ends
  online += 1 (decremented on return, whatever happens)
  s = session{seq=0, seen=set(cap 4096), ring=[], closed=false}
  live = bus.Subscribe(p.user, p.device)     # MUST complete before the drain starts (§6.5 ordering)
  if error: return error                     # NB: Go does not close conn here (§14 G-15)
  spawn A: drain(after=0, limit=500000, reply=false); on error → end(err); on success → nothing
  spawn B: for d in live: deliver(d) (error → end(err)); when channel closes → end(ctx'.err)
  spawn C: readLoop()                        # returns only with an error
  err = first of A/B/C errors
  cancel ctx'; lock write mutex; closed=true; unlock
  conn.Close("session closed")               # WS: close 1000 "session closed"; stream: close request body
  return nil if err is context.Canceled or errSessionRevoked, else err   # only used for logging
```

Session-ending conditions (any one): transport read error (client close, EOF, oversize frame, WS text message,
stream zero-length prefix); any write error (including writes after `closed`); bus channel closed (bus subscription
context ended); initial drain store error; revoke marker received (§10); parent context cancelled (server shutdown /
request context cancelled).

Concurrency: the three tasks run in parallel. The read loop handles client frames **strictly sequentially** — a
handler (including a Sync drain, store calls, prekey consumption, call routing) finishes and all its replies are
written before the next client frame is decoded. The initial drain and live deliveries interleave freely with
replies, so mailbox frames can arrive before or after the pong of the client's handshake ping
(`relay_test.go` `connect` collects such "early" frames).

Multiple concurrent sessions for the **same** `(user, device)` are allowed: each subscribes and receives every live
frame and each runs its own drain. Go never kicks the older session.

### 4.2 Outbound write path and `ServerFrame.seq`

```go
// writeRaw sends a serialized ServerFrame (without seq), stamping this connection's next sequence number by
// appending field 1 (protobuf merges concatenated messages, last scalar wins).
func (s *session) writeRaw(ctx context.Context, frame []byte) error {
	s.wmu.Lock()
	defer s.wmu.Unlock()
	if s.closed {
		return errSessionClosed
	}
	seq := s.seq.Add(1)
	b := protowire.AppendTag(append([]byte(nil), frame...), 1, protowire.VarintType)
	b = protowire.AppendVarint(b, uint64(seq))
	return s.conn.WriteFrame(ctx, s.r.cfg.Codec.Encode(b))
}
```

- One mutex serializes **all** writes of a connection (replies, drains, live deliveries); `seq` is taken inside it,
  so `ServerFrame.seq` is 1, 2, 3, … in wire order, starting at 1 per connection, no gaps in what the client sees
  (uint32; wraps after 2³²−1 — irrelevant in practice). `TestServerSequenceIsMonotonic` pins strict increase.
- Frames are built **without** `seq` (bus/mailbox payloads are stored without it) and `0x08 <varint seq>` is
  appended to the serialized bytes, then the whole thing is codec-encoded. Appending is the recommended Rust
  approach too (no re-decode of stored payloads). Field order in the bytes is irrelevant to protobuf parsers;
  byte-exact equality with Go is not required, parse-equivalence is.
- After the session is marked `closed`, every write fails with `relay: session closed` (stray goroutines never touch
  the transport).

Go reference bytes (generated from the Go types with `proto.Marshal` + the append above; note Go places the packed
`ack_seq` (field 13, tag `6a`) *before* the oneof body; prost will place it after — both parse identically):

| Frame | Serialized payload before codec |
|---|---|
| empty reply, `ack_seq=[5]`, seq 1 | `6a0105` `0801` |
| empty reply to a `seq=0` frame, seq 2 | `0802` |
| `Pong{client_ts:42, server_ts:1765000000000}`, `ack_seq=[1]`, seq 3 | `6a0101` `4a09082a1080e4ca91af33` `0803` |
| `ServerError{BAD_FRAME,"undecodable frame"}`, seq 4 | `621508011211756e6465636f6461626c65206672616d65` `0804` |
| `ServerError{UNKNOWN_RECIPIENT,"no such device",ref_seq:7}`, `ack_seq=[7]`, seq 300 | `6a0107` `62140804120e6e6f2073756368206465766963651807` `08ac02` |
| `SyncCursor{stream_pos:"17",has_more:true,server_ts:1765000000000}`, seq 5 | `320d1202313720012880e4ca91af33` `0805` |
| `ServerReceipt{message_id:01..10,server_ts:1765000000000,delivered:1,queued:1}`, `ack_seq=[2]`, seq 6 | `6a0102` `5a1d0a100102030405060708090a0b0c0d0e0f101080e4ca91af331801 2001` `0806` |
| `Deliver{id:01..10,sender_user:20..2f,sender_device:1,recipient:40..4f,type:CIPHERTEXT,ciphertext:"sealed",server_ts:1765000000000}` mailbox/bus payload | `12490a100102030405060708090a0b0c0d0e0f101210202122232425262728292a2b2c2d2e2f18012210404142434445464748494a4b4c4d4e4f30013a067365616c65644080e4ca91af33` |
| same on the wire, seq 7 | payload above `++ 0807` |

(Spaces only separate fields for readability.) After codec framing, payloads ≤ 48 bytes are `00 ++ payload`.

### 4.3 Per-connection de-duplication window

```go
// markSeen records a mailbox message id; it reports false if it was already sent on this connection.
func (s *session) markSeen(id ulid.ID) bool {
	if id.IsZero() { return true }
	... if already in seen: return false
	seen[id] = {}; ring = append(ring, id)
	if len(ring) > 4096 { delete(seen, ring[0]); ring = ring[1:] }   // FIFO eviction of the oldest
	return true
}
```

- Applies to **both** drained mailbox envelopes and live bus deliveries (`deliver()`); zero id (ephemeral/live-only
  frames) is never de-duplicated.
- Scope: one connection. A reconnect starts with an empty window (so un-acked mailbox rows are redelivered — by
  design).
- A skipped duplicate consumes no `ServerFrame.seq`.

### 4.4 Mailbox drain (initial catch-up and `SyncCursor`)

```go
// drain sends mailbox envelopes with seq > after, up to limit. With reply set it answers a SyncCursor.
func (s *session) drain(ctx context.Context, after int64, limit int, reply bool) error {
	sent := 0
	for sent < limit {
		page := min(drainPage, limit-sent)
		envs, err := Mailbox.Pending(ctx, user, device, after, Now(), page)   // §7: seq > after, deliverable, unexpired, by seq
		if err != nil { return err }
		for _, e := range envs {
			if err := s.deliver(ctx, Delivery{MessageID: e.MessageID, Frame: e.Payload}); err != nil { return err }
			after = e.Seq
			// (s.cursor = max(s.cursor, e.Seq) — internal, unused)
		}
		sent += len(envs)
		if len(envs) < page {
			if reply { send SyncCursor{StreamPos: decimal(after), HasMore: false, ServerTs: now ms} }
			return nil
		}
	}
	if reply { send SyncCursor{StreamPos: decimal(after), HasMore: true, ServerTs: now ms} }
	return nil
}
```

Exact semantics:

- `stream_pos` is the decimal (`strconv.FormatInt(after,10)`) of the **mailbox row `seq`** (PostgreSQL
  `GENERATED ALWAYS AS IDENTITY`, global across all devices — not contiguous per device), not a Redis id despite
  the proto comment. Clients persist it (`sync_state`) and send it back verbatim.
- De-duplicated (already-sent) envelopes still count toward `sent` and still advance `after`.
- `has_more == true` iff the loop stopped because `sent == limit` — even if nothing is actually left.
- If no envelope is found, `stream_pos` = the parsed input re-formatted (`"007"` → `"7"`, unparseable → `"0"`).
- `server_ts` is read when the cursor is built.
- The cursor frame is sent **without** `ack_seq` (it is not the handler's return value); the handler then returns one
  empty frame, which carries the `ack_seq` (§5.5).
- The initial drain (`after=0`, `limit=500000`, `reply=false`) sends **no** cursor; it only ends the session on a
  store error. It runs concurrently with explicit Sync drains; the dedupe window prevents double delivery.

### 4.5 Live delivery (`deliver`)

```go
func (s *session) deliver(ctx context.Context, d Delivery) error {
	if d.MessageID == revokeMarker && len(d.Frame) == 0 {
		_ = s.send(ctx, errorFrame(wire.ServerError_UNAUTHORIZED, "account deleted", 0))
		return errSessionRevoked
	}
	if !s.markSeen(d.MessageID) {
		return nil
	}
	return s.writeRaw(ctx, d.Frame)
}
```

`d.Frame` is the stored serialized `ServerFrame` (no seq); it is written as-is plus the appended seq.

### 4.6 Read loop

```
loop:
  raw = conn.ReadFrame()                       # error → session ends
  payload = codec.Decode(raw)
    error → send ServerError{BAD_FRAME, "undecodable frame", ref_seq 0}; continue      # no ack_seq
  cf = proto.Unmarshal(payload) as ClientFrame
    error → send ServerError{BAD_FRAME, "malformed ClientFrame", ref_seq 0}; continue  # no ack_seq
  replies, err = handle(cf)                     # §5
  if err != nil (store/bus/internal failure):
      log warn "relay frame failed"; replies = [ServerError{INTERNAL, "internal error", ref_seq cf.seq}]
  for i, f in replies:
      if i == 0 and cf.seq != 0: f.ack_seq += [cf.seq]
      send(f)                                   # error → session ends
```

Ack rules (the Android `RelaySession` completes the pending request with the **first frame whose `ack_seq`
contains its seq**; frames without a matching ack are routed by body type; frames with no body and no matching ack
are dropped):

- Exactly the **first** reply of a handled frame carries `ack_seq=[cf.seq]` (when `cf.seq != 0`). Later replies
  (extra prekey bundles) carry none.
- With `cf.seq == 0` the replies are still sent, including the **empty** `ServerFrame{}` replies (on the wire just
  `seq`). They consume server seq numbers. Keep this.
- Decode/parse failures never carry `ack_seq` (the seq is unknown) → the client's request times out.
- An empty payload (`00` codec frame) parses as an empty `ClientFrame` → BAD_FRAME
  "frame type not accepted by the relay" with `ref_seq 0`, no ack.
- `ClientFrame.seq` is never validated (duplicates/non-monotonic values are just echoed).

---

## 5. ClientFrame variants — exact server reactions

`now` below is one `Now()` read per handler unless stated. "→ E(code, msg)" means the reply list is exactly
`[ServerError{code, msg, ref_seq = cf.seq}]` (plus `ack_seq`), the session continues and nothing was stored. "→ ∅"
means the reply list is `[ServerFrame{}]` (empty body; carries the ack). Error message strings are part of the
contract (copy verbatim).

### 5.1 `send` — pairwise / addressed (`fanout_recipients` empty)

Checks in this exact order:

| # | Condition | Result |
|---|---|---|
| 1 | `len(id) != 16` | E(BAD_FRAME, `message id must be a 16-byte ULID`) |
| 2 | `len(recipient) != 16` | E(UNKNOWN_RECIPIENT, `recipient must be a 16-byte user id`) |
| 3 | `len(ciphertext) == 0` or `> 196608` | E(PAYLOAD_TOO_LARGE, `ciphertext empty or too large`) — note: empty also uses PAYLOAD_TOO_LARGE |
| 4 | `len(fanout_recipients) > 0` | go to §5.2 |
| 5 | expiry check `expiryOf` (§6.4) fails (`expires_at != 0` and `expires_at <= now`) | E(BAD_FRAME, `envelope already expired`) |
| 6 | `recipient_device > 6` | E(UNKNOWN_RECIPIENT, `no such device`) |
| 7 | `devices = devicesOf(recipient, only=recipient_device, exclude=sender principal)` (§6.1); store error | E(INTERNAL, `internal error`) |
| 8 | `devices` empty (unknown user, deleted account, device not found, or only the sending device) | E(UNKNOWN_RECIPIENT, `recipient has no such devices`) |

Then:

- `out = clone(message)`; if `type == UNIDENTIFIED_SENDER (5)`: `sender_user = empty`, `sender_device = 0` (sealed
  sender — identity only inside the ciphertext); else `sender_user = principal.user`, `sender_device = principal.device`
  (client-supplied values are always overwritten). `server_ts = now ms`. All other fields unchanged (including
  `deliver_at`, `expires_at`, `flags`, `recipient_device`, `group_id`, `group_epoch`).
- `deliverAt = deliver_at > 0 ? time.UnixMilli(deliver_at) : zero`.
- `msgID = id`; if `flags & EPHEMERAL (4)`: `msgID = zero` and `deliverAt = zero` (never stored, never scheduled).
- `(live, queued) = route(recipient, devices, msgID, ServerFrame{deliver: out}, deliverAt, expiresAt)` (§6.2); error →
  E(INTERNAL, `internal error`).
- Reply: `[ServerFrame{receipt: ServerReceipt{message_id: id, server_ts: out.server_ts, delivered_devices: live,
  queued_devices: queued}}]`.

Addressing summary: `recipient_device = 0` → every device of `recipient` except the sending device when sending to
oneself (self-sync, `TestSelfSyncSkipsSendingDevice`); `recipient_device = n` → only device `n` (if it exists and is
not the sender itself).

### 5.2 `send` with `fanout_recipients` — Sender-Key fan-out (Phase 110 / stories Phase 161)

After checks 1–3 of §5.1:

| # | Condition | Result |
|---|---|---|
| F1 | `type != SENDER_KEY (3)` | E(BAD_FRAME, `fan-out requires a SENDER_KEY envelope`) |
| F2 | `len(fanout_recipients) % 16 != 0` or `len/16 > 1024` | E(BAD_FRAME, `fanout_recipients must be at most 1024 16-byte ids`) |
| F3 | `recipient_device != 0` or `flags & EPHEMERAL` | E(BAD_FRAME, `fan-out envelopes address every device and are stored`) |
| F4 | expiry check fails | E(BAD_FRAME, `envelope already expired`) |

Then:

- `out = clone(message)`; `fanout_recipients = empty`; `recipient = recipient` (the distribution / group / story-audience
  id, already validated as 16 bytes); `sender_user/sender_device = principal` (**always**, no sealed-sender branch);
  `server_ts = now ms`. One shared `ServerFrame{deliver: out}` (identical bytes for every copy).
- `deliverAt` as in §5.1 (EPHEMERAL is impossible here).
- For each 16-byte user id in list order, skipping ids already seen in this list (dedupe):
  `devices = devicesOf(user, 0, exclude=sender principal)`; store error → E(INTERNAL); empty → skip silently (unknown
  user / no devices); else `route(user, devices, id, frame, deliverAt, expiresAt)` (error → E(INTERNAL), *after*
  earlier users were already enqueued/published — not atomic); accumulate `live`, `queued`.
- If `queued == 0` → E(UNKNOWN_RECIPIENT, `no fan-out recipient has a device`) (this can happen after live publishes
  if the message id was all-zero, §14 G-12).
- Reply: `ServerReceipt{message_id: id, server_ts, delivered_devices: Σlive, queued_devices: Σqueued}`.

The sender's own other devices receive the fan-out iff the sender's user id is in the list
(`TestSenderKeyFanOutCopiesOneCiphertextToEveryMemberDevice`: bob×2 + carol×1 + alice's 2nd device = 4 queued, 4
delivered; never the sending device; unknown account skipped; duplicate bob entry delivered once).

### 5.3 `ack` — `AckBatch`

| # | Condition | Result |
|---|---|---|
| A1 | `len(message_ids) % 16 != 0` or `len/16 > 1000` (checked for **every** kind, first) | E(BAD_FRAME, `message_ids must be concatenated 16-byte ids (max 1000)`) |
| A2 | `kind == SERVER_DELIVERY (1)` | `Mailbox.Ack(principal.user, principal.device, ids)` (delete those rows of **this device only**; unknown ids ignored; empty list OK); store error → E(INTERNAL); else → ∅ |
| A3 | any other kind (`0`, `DELIVERED 2`, `READ 3`, `PLAYED 4`, `STORY_VIEWED 5`, unknown numbers) and `len(sender_user) != 16` | E(BAD_FRAME, `receipt needs sender_user`) |
| A4 | otherwise | end-to-end receipt routing below → ∅ |

End-to-end receipt routing:

- `receipt = AckBatch{kind: kind (verbatim), message_ids: verbatim, chat_id: verbatim, sender_user: principal.user
  (the reader), ts: now ms}`; frame `ServerFrame{ack: receipt}`.
- Targets: `[sender_user]`, plus `principal.user` if `sender_user != principal.user` (the reader's other devices).
- For each target: `devices = devicesOf(target, 0, exclude=principal)` (exclusion only bites for the reader's own
  user); empty → skip; else `Route(target, devices, ulid.New(), frame, zero)` — **stored in the mailbox under a fresh
  server-generated ULID per target user** (same id for all of that user's devices) and published live. Errors →
  E(INTERNAL).
- No validation that the reader ever received those messages, and nothing else is checked.

### 5.4 `presence` — `PresenceUpdate`

- `chat_id` must be 16 bytes; otherwise → ∅ silently ("the server keeps no contact graph").
- `out = PresenceUpdate{user_id: principal.user, state: state (verbatim), chat_id: chat_id, last_seen: now ms}`.
- Recipients: `devicesOf(chat_id **interpreted as a user id**, 0, exclude=principal)`. A group id has no devices →
  nobody gets it. Store error → E(INTERNAL).
- `Route(chat_id, devices, zero id, ServerFrame{presence: out}, zero)` — live only, never stored
  (`TestTypingIsLiveOnly`). → ∅.

### 5.5 `sync` — `SyncCursor`

- `after = strconv.ParseInt(stream_pos, 10, 64)`; parse failure (including `""`) → `after = 0`. Negative values are
  accepted as-is. `after_id` is ignored.
- `limit = int(limit)`; if `limit <= 0 || limit > 500` → `500`.
- `drain(after, limit, reply=true)` (§4.4): writes the matching envelopes (deduped), then a `ServerFrame{sync:
  SyncCursor{stream_pos, has_more, server_ts}}` **without** ack; store/write error → E(INTERNAL) (some frames may
  already be out).
- Handler reply: ∅ (this empty frame carries the `ack_seq`). Client pattern: the cursor goes to the `sync` stream,
  the empty frame completes the request (`SyncEngine.catchUp`).

`TestSyncCursorPages`: 5 queued; fresh session drains all 5; `Sync{stream_pos: seq(pend[1]), limit 2}` → only the cursor
(ids already sent) with `has_more=true`, `stream_pos = seq(pend[3])`, then the ack frame; next page from there →
`has_more=false`, `stream_pos = seq(pend[4])`.

### 5.6 `ping` — `Ping`

Reply `[ServerFrame{pong: Pong{client_ts: ping.client_ts, server_ts: now ms}}]` (+ ack). No side effects. Used by
clients as connect handshake (proves the session is subscribed: the read loop only starts after `Subscribe`), as
heartbeat and as RTT probe.

### 5.7 `prekey_request` — `PreKeyBundleRequest`

| # | Step | Result |
|---|---|---|
| P1 | `len(user_id) != 16` (or bundle provider not configured) | E(UNKNOWN_RECIPIENT, `bad user id`) |
| P2 | `device_id != 0` | `devices = [uint8(device_id)]` (truncated to 8 bits; existence not checked) |
| P2' | `device_id == 0` | `devices = devicesOf(user, 0, exclude=none)` (requester's own device is **not** excluded); store error → E(INTERNAL) |
| P3 | for each device in ascending id order: `Bundles(user, d)` = `FetchBundle` → `KeyStore.TakeBundle` | `ErrNotFound` (no device row / no identity / no signed prekey) → skip; other error → E(INTERNAL) (bundles consumed so far are lost); else one `ServerFrame{prekey_bundle: b}` |
| P4 | no frames | E(PREKEYS_EXHAUSTED, `no bundles available`) |
| P5 | otherwise | reply all bundle frames; only the first carries `ack_seq` |

Single-use: each `TakeBundle` atomically **deletes** one one-time prekey (lowest `key_id`, `FOR UPDATE SKIP LOCKED`)
and one non-last-resort PQ prekey (lowest `key_id`); when no one-time PQ key is left the last-resort PQ key is
returned (not deleted) with `last_resort = true`; when no classical one-time key is left `one_time_prekey` is absent.
Signed prekey = newest by `(created_at DESC, key_id DESC)`. Identity agreement key/signature included only if the
account published one. (Shared with the HTTP keys API; see the keys contract document.)

### 5.8 `call` — `CallSignal`

If no call handler is installed → E(BAD_FRAME, `call signalling is not enabled`) (production always installs it).
Otherwise `frames, err = Signaler.Handle(principal, signal)` (§11):

- `err` carrying a ServerError code (`ErrBadSignal`, `ErrUnknownCallee`, `ErrTURNUnavailable`) → `[ServerError{code,
  message = err.Error() (e.g. "calls: malformed call signal"), ref_seq}]`;
- other `err` (store/route failure) → E(INTERNAL, `internal error`);
- `frames` empty → ∅; else `frames` (first gets the ack).

### 5.9 `group`, `story`, body unset, unknown oneof number

→ E(BAD_FRAME, `frame type not accepted by the relay`).

### 5.10 Complete ServerError catalogue

| Code | Message (verbatim) | `ref_seq` | `ack_seq` | Trigger |
|---|---|---|---|---|
| BAD_FRAME (1) | `undecodable frame` | 0 | none | codec decode failure |
| BAD_FRAME | `malformed ClientFrame` | 0 | none | protobuf unmarshal failure |
| BAD_FRAME | `frame type not accepted by the relay` | seq | if seq≠0 | group/story/no body |
| BAD_FRAME | `message id must be a 16-byte ULID` | seq | ✓ | §5.1 #1 |
| BAD_FRAME | `envelope already expired` | seq | ✓ | §5.1 #5, §5.2 F4 |
| BAD_FRAME | `fan-out requires a SENDER_KEY envelope` | seq | ✓ | F1 |
| BAD_FRAME | `fanout_recipients must be at most 1024 16-byte ids` | seq | ✓ | F2 |
| BAD_FRAME | `fan-out envelopes address every device and are stored` | seq | ✓ | F3 |
| BAD_FRAME | `message_ids must be concatenated 16-byte ids (max 1000)` | seq | ✓ | A1 |
| BAD_FRAME | `receipt needs sender_user` | seq | ✓ | A3 |
| BAD_FRAME | `call signalling is not enabled` | seq | ✓ | no call handler |
| BAD_FRAME | `calls: malformed call signal` | seq | ✓ | §11 |
| UNAUTHORIZED (2) | `account deleted` | 0 | none | revoke marker (§10), followed by session close |
| UNKNOWN_RECIPIENT (4) | `recipient must be a 16-byte user id` | seq | ✓ | §5.1 #2 |
| UNKNOWN_RECIPIENT | `no such device` | seq | ✓ | §5.1 #6 |
| UNKNOWN_RECIPIENT | `recipient has no such devices` | seq | ✓ | §5.1 #8 |
| UNKNOWN_RECIPIENT | `no fan-out recipient has a device` | seq | ✓ | §5.2 |
| UNKNOWN_RECIPIENT | `bad user id` | seq | ✓ | P1 |
| UNKNOWN_RECIPIENT | `calls: unknown callee or device` | seq | ✓ | §11 |
| PAYLOAD_TOO_LARGE (6) | `ciphertext empty or too large` | seq | ✓ | §5.1 #3 |
| INTERNAL (7) | `internal error` | seq | ✓ | any handler store/bus/marshal error |
| INTERNAL | `calls: TURN is not configured` | seq | ✓ | TURN request without TURN config |
| PREKEYS_EXHAUSTED (8) | `no bundles available` | seq | ✓ | P4 |

`retry_after_ms` is never set. `RATE_LIMITED` and `STALE_DEVICE_LIST` are never sent.

---

## 6. Routing (`Relay.Route` / `route`)

### 6.1 `devicesOf(user, only, exclude)`

```
devs = Accounts.ListDevices(user)            # ascending device_id; ErrNotFound → []; other error → error
out = [d.id for d in devs
       if (only == 0 or d.id == only)
       and not (exclude != nil and exclude.user == user and exclude.device == d.id)]
```

Unknown users and deleted accounts yield `[]` (Postgres returns no rows; memory store returns an empty list).

### 6.2 `route(user, devices, msgID, frame, deliverAt, expiresAt) → (live, queued)`

```
payload = proto.Marshal(frame)                     # no seq; shared by every device
now = Now()
queued = 0
if msgID != zero:
    Mailbox.Enqueue([Envelope{user, d, msgID, payload, server_ts: now, deliver_at: deliverAt, expires_at: expiresAt}
                     for d in devices])           # one batch; error → return error (nothing published)
    queued = len(devices)                         # counts attempted rows, NOT inserted rows
publish(ctx) = count of d in devices where Bus.Publish(user, d, Delivery{msgID, payload}) == nil
               (a publish error is logged "bus publish failed" and that device is not counted)
if deliverAt != zero and deliverAt > now:
    if deliverAt - now <= 24h: start timer(deliverAt - now) → publish(relay-lifetime ctx)  # result ignored
    return (0, queued)                             # scheduled: delivered_devices is always 0
return (publish(ctx), queued)
```

Required orderings:

1. **Persist before publish.** The mailbox row exists before any live copy is published, so a device that connects
   in between gets it from its drain and de-duplicates the live copy.
2. **Subscribe before drain** (§4.1). Together with (1) this guarantees no message is lost between the drain query and
   the subscription.
3. Per-user batch atomicity: `Enqueue` sends all rows of one `route` call in one pgx batch (implicit transaction).
   Fan-out across users is **not** atomic (one `route` per user).

`delivered_devices` therefore means "devices the bus accepted a publish for", **not** "devices online". With the
in-memory bus `Publish` never fails, so for immediate sends `delivered_devices == len(devices)` even if every
recipient is offline (`TestOfflineMailboxDrainAndAck` asserts `DeliveredDevices == 1` for an offline recipient).

### 6.3 Scheduled delivery (`deliver_at`)

| `deliver_at` | Mailbox row | Live publish | Receipt |
|---|---|---|---|
| 0 | `deliver_at NULL` | immediate | `delivered = publishes`, `queued = n` |
| ≤ now (past) | `deliver_at` = past value | immediate | as above |
| now < t ≤ now+24 h | `deliver_at = t` (hidden from drains until then) | in-process timer fires at `t`, publishes to all target devices | `delivered = 0`, `queued = n` |
| t > now+24 h | `deliver_at = t` | **never** live; only via a drain after `t` (next connect or explicit Sync) | `delivered = 0`, `queued = n` |
| any, with `EPHEMERAL` | not stored | immediate (`deliver_at` ignored) | `delivered = publishes`, `queued = 0` |

Timers live in process memory (`Relay.Close()` cancels them and waits); a restart loses them — the mailbox row still
delivers on the next drain. `deliver_at` values ≥ 2⁶³ ms wrap negative in Go → treated as past → immediate.
`TestScheduledDeliveryWaitsForDeliverAt`: `deliver_at = now+400 ms` → receipt `{delivered 0, queued 1}`, nothing
pending/visible at +200 ms, delivered live afterwards.

### 6.4 Expiry (`expires_at`, Phase 161)

```go
func expiryOf(m *wire.EncryptedMessage, now time.Time) (time.Time, bool) {
	if m.GetExpiresAt() == 0 { return time.Time{}, true }            // mailbox default (30 days)
	at := time.UnixMilli(int64(m.GetExpiresAt()))
	if !at.After(now) { return time.Time{}, false }                  // refused: "envelope already expired"
	if limit := now.Add(mailboxRetention); at.After(limit) { at = limit }   // clamp to now + 30 days
	return at, true
}
```

- The clamp applies only to the stored row's `expires_at`; the delivered `EncryptedMessage.expires_at` keeps the
  client's original value (`TestStoryFanOutExpiresFromTheMailbox` checks the live copy's `ExpiresAt == m.ExpiresAt`).
- Zero → row gets the 30-day default (`COALESCE($7, now() + interval '30 days')` in Postgres, i.e. DB clock).
- Validated for ephemeral sends too (an expired ephemeral send is refused).
- Expired rows are invisible to drains (`expires_at > now`); Postgres never purges them (the memory store deletes them
  lazily in `Pending`).

### 6.5 What gets stored vs. live-only

| Frame | Mailbox msg id | Stored? |
|---|---|---|
| `deliver` (non-ephemeral, id ≠ 0) | client's `EncryptedMessage.id` | yes, one row per target device |
| `deliver` with `EPHEMERAL` flag (or id all-zero) | zero | no |
| `ack` (end-to-end receipt) | fresh server ULID per target user | **yes** |
| `presence` | zero | no |
| `call` offer/answer/ice/ice_restart/ringing | zero | no |
| `call` hangup (client-sent) | fresh server ULID | **yes** |
| `call` hangup ANSWERED_ELSEWHERE (synthesized) | zero | no |

Message ids used for de-duplication must be non-zero and must never be the revoke marker *with an empty frame*
(routed frames are never empty, so a client id of `ff…ff` is harmless).

---

## 7. Storage contract used by the relay

Schema (`migrations/0001_core_schema.sql` + `0003_mailbox_sequence.sql`):

```sql
CREATE TABLE mailbox_queues (
    user_id     bytea NOT NULL,
    device_id   smallint NOT NULL,
    message_id  bytea NOT NULL CHECK (octet_length(message_id) = 16),
    envelope    bytea NOT NULL,                        -- serialized ServerFrame WITHOUT seq (despite the comment)
    server_ts   timestamptz NOT NULL DEFAULT now(),
    deliver_at  timestamptz,
    expires_at  timestamptz NOT NULL DEFAULT now() + interval '30 days',
    PRIMARY KEY (user_id, device_id, message_id),
    FOREIGN KEY (user_id, device_id) REFERENCES devices (user_id, device_id) ON DELETE CASCADE
);
CREATE INDEX mailbox_queues_expiry ON mailbox_queues (expires_at);
ALTER TABLE mailbox_queues ADD COLUMN seq bigint GENERATED ALWAYS AS IDENTITY;
CREATE UNIQUE INDEX mailbox_queues_device_seq ON mailbox_queues (user_id, device_id, seq);
```

Queries (verbatim semantics, `store/postgres/mailbox.go`):

| Operation | SQL / rule |
|---|---|
| Enqueue (per row, all rows in one batch) | `INSERT INTO mailbox_queues (user_id, device_id, message_id, envelope, server_ts, deliver_at, expires_at) SELECT $1,$2,$3,$4,$5,$6, COALESCE($7, now() + interval '30 days') WHERE EXISTS (SELECT 1 FROM devices WHERE user_id = $1 AND device_id = $2) ON CONFLICT (user_id, device_id, message_id) DO NOTHING` — devices removed meanwhile are skipped silently; duplicates ignored (first payload wins); zero `server_ts` → `time.Now()` |
| Pending | `SELECT message_id, envelope, server_ts, deliver_at, seq FROM mailbox_queues WHERE user_id = $1 AND device_id = $2 AND seq > $3 AND (deliver_at IS NULL OR deliver_at <= $4) AND expires_at > $4 ORDER BY seq LIMIT $5` |
| Ack | `DELETE FROM mailbox_queues WHERE user_id = $1 AND device_id = $2 AND message_id = ANY($3)` (empty list → no query) |

Existing rows written by the Go gateway are serialized `ServerFrame`s (`deliver`, `ack` or `call` bodies) without
field 1; the Rust relay must write and read the same representation and keep using the identity `seq` so cursors
already persisted on devices stay valid across the migration. Removing a device cascades its mailbox. Conformance
suite: `store/storetest.Mailbox` (order by seq, paging by cursor, scheduled release, ack count, cascade on device
removal, story expiry).

---

## 8. Bus (live fan-out between replicas)

```go
// Delivery is one server frame destined for a device, tagged with its mailbox message id (zero for ephemeral
// frames) so sessions can de-duplicate live deliveries against mailbox drains.
type Delivery struct {
	MessageID ulid.ID
	Frame     []byte // serialized wire.ServerFrame (seq is assigned per connection)
}
type Bus interface {
	Publish(ctx context.Context, user ulid.ID, device uint8, d Delivery) error
	// Subscribe streams deliveries published after the call returns, until ctx is cancelled.
	Subscribe(ctx context.Context, user ulid.ID, device uint8) (<-chan Delivery, error)
}
func streamKey(user ulid.ID, device uint8) string {
	return fmt.Sprintf("aether:dev:%s:%d", user, device)
}
```

Key example: `aether:dev:01J9ZQ4V6K3M8N2P5R7T9W1X3Y:1` (26-char upper-case Crockford base32 ULID, decimal device id).
Selection: `RedisBus` when `AETHER_REDIS_ADDR` is set, else `MemoryBus` (single replica only; warning logged).

### 8.1 MemoryBus (single process)

- Per key: a set of subscriber channels, each with capacity **256**.
- `Publish`: under a global mutex, non-blocking send to every subscriber of the key; a full channel **drops** the
  delivery ("Slow consumer: the mailbox still holds persisted frames; ephemeral ones are dropped"). Always returns
  `nil`, also when nobody is subscribed.
- `Subscribe`: registers the channel; when ctx ends the channel is unregistered and closed (which ends the session's
  live loop).

### 8.2 RedisBus (multi-replica contract)

| Operation | Redis commands |
|---|---|
| Publish | pipeline (not MULTI): `XADD <key> MAXLEN ~ 1000 * id <16 raw bytes> f <frame bytes>` then `EXPIRE <key> 86400`; error = first pipeline error. Field order is random (Go map); readers use names. Ephemeral deliveries carry `id` = 16 zero bytes. Revoke: `id` = 16×`0xff`, `f` = empty string. |
| Subscribe start | `XREVRANGE <key> + - COUNT 1`; `last` = that entry's id, or `0-0` if none (entries published before Subscribe returned are **not** replayed — the mailbox covers them) |
| Subscribe loop | `XREAD COUNT 100 BLOCK 5000 STREAMS <key> <last>`; nil reply (5 s timeout) → repeat; error → if ctx done return, else sleep 500 ms and retry; for each entry: `last = entry id`; `MessageID` = `id` field if exactly 16 bytes else zero; `Frame` = `f` field bytes (absent → empty); blocking send to an output channel of capacity 256 (backpressure, no drop); channel closed when ctx ends |

Multi-replica contract: any replica may publish to any `(user, device)`; whichever replica holds the session reads the
device's stream. Durability comes only from PostgreSQL; Redis streams are capped (~1000 entries, so a consumer more
than ~1000 entries behind loses live copies) and expire 24 h after the last publish. If Go and Rust replicas ever
share one Redis/Postgres, the key format, field names (`id`, `f`), payload representation (ServerFrame without seq)
and the revoke marker must match exactly (`TestIntegrationCrossReplicaFanOut`, `TestIntegrationRedisBusDelivers`).

---

## 9. Per-replica online counter

`Relay.Online()` = number of `Serve` calls currently running on this replica (incremented at entry, before
`Subscribe`; decremented on return). Not exposed on any HTTP endpoint or metric in Go (only asserted in
`TestServerSequenceIsMonotonic`: 2 sessions → 2). Optional gauge in Rust; no wire impact.

---

## 10. Session revocation (account deletion)

`Relay.RevokeSessions(ctx, user, devices []uint8)` (implements `auth.SessionRevoker`; called by account deletion after
the account rows are gone, with the device ids listed **before** deletion):

- For each device: `Bus.Publish(user, d, Delivery{MessageID: revokeMarker, Frame: empty})`; returns the first error
  but tries all devices. Goes through the bus, so it reaches sessions on every replica.
- A session receiving it (§4.5) writes `ServerFrame{error: ServerError{UNAUTHORIZED, "account deleted", ref_seq 0}}`
  (seq-stamped, best effort), then ends with `errSessionRevoked` → transport closed, `Serve` returns nil.
- Other accounts' sessions are unaffected (`TestRevokeSessionsEndsTheAccountsSessionsOnEveryReplica`: primary on
  replica A and companion on replica B both get UNAUTHORIZED and end; bystander still answers pings).
- Device unlinking (`RemoveDevice`) and token expiry do **not** revoke open sessions; they only fail the next connect
  with 401 (`TestStaleTokenAfterDeviceRemoval`).

---

## 11. Call signalling inside the relay (`calls.Signaler.Handle`)

Errors (verbatim):

```go
ErrBadSignal       error = &signalError{wire.ServerError_BAD_FRAME, "calls: malformed call signal"}
ErrUnknownCallee   error = &signalError{wire.ServerError_UNKNOWN_RECIPIENT, "calls: unknown callee or device"}
ErrTURNUnavailable error = &signalError{wire.ServerError_INTERNAL, "calls: TURN is not configured"}
```

Algorithm, in order:

1. `len(call_id)` must be 1..64 → else `ErrBadSignal`.
2. Payload `turn_request` (11): if TURN not enabled (`secret` empty or no URIs) → `ErrTURNUnavailable`; else reply
   `[ServerFrame{call: CallSignal{call_id: call_id, turn_credentials: creds}}]` (only those two fields; nothing routed;
   `to_user` not needed).
3. `to_user` must be 16 bytes → else `ErrBadSignal`.
4. `all = ListDevices(to_user)` (ErrNotFound → `ErrUnknownCallee`; other error → INTERNAL).
5. Targets: if `to_device == 0`: payload must be `offer` (6) or `hangup` (10) → `targets = all`, otherwise
   `ErrBadSignal`. If `to_device != 0`: `targets = [to_device]` if that device exists, else `[]`.
6. If `to_user == sender user`, remove the sending device from `targets` (calling one's own other device is allowed).
7. `targets` empty → `ErrUnknownCallee` (so "unknown callee" is reported before payload validation).
8. `out = clone(signal)`; `from_user = principal.user`, `from_device = principal.device` (forged values overwritten).
9. Payload validation / storage class:

| Payload (oneof #) | Validation | Mailbox id |
|---|---|---|
| `offer` (6) | `sdp != ""` | zero (live only — "a stale offer must never ring later") |
| `answer` (7) | `sdp != ""` | zero |
| `ice` (8) | `len(candidates) > 0` | zero |
| `ice_restart` (9) | `sdp != ""` | zero |
| `ringing` (13) | none | zero |
| `hangup` (10) | none | `ulid.New()` (stored so offline devices can record a missed call) |
| `turn_credentials` (12), none, unknown | — | `ErrBadSignal` |

10. `Route(to_user, targets, msgID, ServerFrame{call: out}, zero)`; error → INTERNAL.
11. If payload is `answer`: `mine = ListDevices(principal.user)` minus the answering device; if non-empty,
    `Route(principal.user, mine, zero, ServerFrame{call: CallSignal{call_id, from_user: principal.user, from_device:
    principal.device, to_user: principal.user, hangup: {reason: ANSWERED_ELSEWHERE}}}, zero)` — live only
    ("Stop the answering user's other devices from ringing").
12. Return `[ServerFrame{}]` → ∅ with ack.

TURN credentials (`calls/turn.go`, Coturn `use-auth-secret`): `expiry = now_unix_seconds + TTL_seconds`;
`username = "<expiry>:<26-char ULID of the requesting user>"`; `password = base64.StdEncoding (padded)` of
`HMAC-SHA1(secret, username)`; `ttl_s = TTL/1s`; `uris` = configured list (`AETHER_TURN_SECRET`, `AETHER_TURN_URIS`
comma list, `AETHER_TURN_TTL` default 24 h). Vector (`TestTURNCredentialsMatchCoturnRESTScheme`): secret
`aether-turn-secret`, now `1_800_000_000`, TTL 24 h, user `01J9ZQ4V6K3M8N2P5R7T9W1X3Y` → username
`1800086400:01J9ZQ4V6K3M8N2P5R7T9W1X3Y`, password `5UOcveF92H7kWtj1And+75JNYes=`, `ttl_s 86400`.

---

## 12. Test vectors and golden files

| File | Size / SHA-256 | Structure | Rust must |
|---|---|---|---|
| `backend/internal/codec/chat_v1.zdict` | 32 922 B / `9727139e231459ecda8f5bd89282ac1abfc484cca9d699ebe5481cfc6ba8bb47` | zstd dictionary, id 1 | embed verbatim; `TestEmbeddedDictionaryHeader` (magic `0xEC30A437`, id 1) |
| `backend/internal/codec/testdata/chat_bursts_v1.bin` | 65 842 B / `8404c0e3128afc4d59b05e680348320c31e900b6a9e8bce8237980745346e6e3` | 400 records `uvarint(len) ‖ payload`; payloads 47..393 B, 65 167 B total (also in `core/network/src/test/resources/zdict/`) | round-trip every payload; total framed size ≤ 54 % of raw (≥ 46 % saved) |
| `backend/internal/codec/testdata/go_frames_v1.bin` | 1 938 B / `68e0522b74d4c51c79882444996f9ade6d6ef43dcd4c799254d3e264a162d2a4` | 11 pairs `uvarint(len) ‖ payload ‖ uvarint(len) ‖ frame` (byte-identical copy at `core/network/src/test/resources/zdict/go_frames_v1.bin`) | decode each frame to its payload; header is `0x11` iff payload > 48 |
| `backend/internal/codec/testdata/libzstd_frame.bin` | 35 B / `4ffacad96f00afaf10d209af40c6ae614ead292d11d526f1c22df013b4c852ac` | `11 20 44 ed 00 00 …` — libzstd level 19, magicless, no dict id, no checksum | decodes to the 68-byte UTF-8 string `hey! running a bit late, be there in 10 min. sorry 😅 see you soon` |

`go_frames_v1.bin` contents (payloads: `"ping"`, 48×`0x2a`, `"ab"`×25, then the first 8 chat bursts):

| # | payload bytes | frame bytes | frame starts |
|---|---|---|---|
| 0 | 4 | 5 | `00 70696e67` (raw) |
| 1 | 48 | 49 | `00 2a2a…` (raw: exactly the threshold) |
| 2 | 50 | 15 | `11 20 32 4d0000 …` |
| 3 | 143 | 61 | `11 20 8f …` |
| 4 | 185 | 97 | `11 20 b9 …` |
| 5 | 246 | 80 | `11 20 f6 …` |
| 6 | 133 | 73 | `11 20 85 …` |
| 7 | 93 | 53 | `11 20 5d …` |
| 8 | 84 | 38 | `11 20 54 …` |
| 9 | 163 | 90 | `11 20 a3 …` |
| 10 | 134 | 66 | `11 20 86 …` |

Codec rejection vectors (`TestRejectsBadFrames`): `[]` → empty; `70 01 02` → unknown codec; `1F 20 00` → unknown
dict; `01 61` → raw-with-dict (unknown dict); `11` → malformed (truncated); `11 20 44 FF FF FF` → malformed;
`11 21 01 44` → malformed (dict id present). Size limit (`TestDecodedSizeLimit`): `"haha ok see you soon "`×500
(10 500 B) encoded by the 4 MiB codec must be rejected (too large or malformed) by a codec limited to 1 024 B.
Relay garbage vectors (`TestControlFramesAndErrors`): raw transport frame `7f 01 02 03` → BAD_FRAME;
`Encode(ff ff ff)` (valid codec, invalid protobuf) → BAD_FRAME.

Stream framing vector: 300×`0xAB` → prefix `00 00 01 2C`; `00 00 00 00` rejected; `7F FF FF FF` rejected.

Protobuf vectors: `wire_test.go` golden hex (§3), and the ServerFrame table in §4.2.

---

## 13. Go tests → Rust tests

`backend/internal/relay/relay_test.go` (in-process pipe transport; `connect` = start session, send `Ping{client_ts 1}`,
collect frames until the pong):

| Test | Pins down |
|---|---|
| `TestLiveFanOutToEveryRecipientDevice` | `recipient_device=0` reaches all 3 devices; receipt `{message_id = id, delivered 3, queued 3, server_ts ≠ 0}`; delivered copy has server-stamped `sender_user/sender_device` (forged values overwritten) and `server_ts == receipt.server_ts`; `recipient_device=2` reaches only device 2 (`queued 1`) |
| `TestSelfSyncSkipsSendingDevice` | sending to one's own user fans out to the other device only (`queued 1`); sender gets nothing |
| `TestOfflineMailboxDrainAndAck` | offline recipient: receipt `{delivered 1, queued 1}`; drain on connect in mailbox (seq) order; `SERVER_DELIVERY` ack of 2 ids → reply with `ack_seq` and no body, rows deleted; reconnect redelivers only the un-acked one |
| `TestEphemeralIsNeverPersisted` | `EPHEMERAL` → `queued 0`, nothing in the mailbox |
| `TestSealedSenderStripsIdentity` | `UNIDENTIFIED_SENDER` → delivered `sender_user` empty, `sender_device 0` |
| `TestScheduledDeliveryWaitsForDeliverAt` | `deliver_at = now+400ms` → `{delivered 0, queued 1}`, invisible to `Pending` before, delivered live after |
| `TestReceiptsRouteToSenderAndReaderDevices` | `READ` receipt reaches the original sender and the reader's other device with `sender_user = reader`, same kind/ids; reader's own device gets nothing; ragged `message_ids` → BAD_FRAME |
| `TestTypingIsLiveOnly` | presence `TYPING` with `chat_id = bob` reaches bob with `user_id` = real sender (forged ignored); not persisted |
| `TestSyncCursorPages` | cursor paging semantics of §5.5 (dedupe + `has_more` + `stream_pos` = row seq; cursor frame then ack frame); a new connection re-drains exactly the 5 rows |
| `TestControlFramesAndErrors` | ping echo; unknown recipient → UNKNOWN_RECIPIENT; 200 KiB ciphertext → PAYLOAD_TOO_LARGE; garbage codec frame → BAD_FRAME; bad protobuf → BAD_FRAME; `story` → BAD_FRAME; prekey request for all devices returns device 1's bundle with `ack_seq`, device without bundle skipped; call handler invoked and its frame returned |
| `TestServerSequenceIsMonotonic` | `ServerFrame.seq` strictly increasing over 20 deliveries; `Online() == 2` |
| `TestSenderKeyFanOutCopiesOneCiphertextToEveryMemberDevice` | fan-out semantics of §5.2 incl. dedupe of list, sender's other device, unknown account skipped, list stripped, `recipient` kept, mailbox for offline member, retry of the same id seen by nobody twice |
| `TestStoryFanOutExpiresFromTheMailbox` | `expires_at` kept on the live copy; row visible at +23 h, gone at +25 h; past expiry → BAD_FRAME; +90 d clamped (gone at +31 d) |
| `TestSenderKeyFanOutValidation` | pairwise type / ragged list / 1025 ids / `recipient_device=1` → BAD_FRAME; list of unknown users → UNKNOWN_RECIPIENT |
| `TestRevokeSessionsEndsTheAccountsSessionsOnEveryReplica` | §10 across two replicas sharing one bus; session returns nil; bystander alive |

`backend/internal/relay/transport_test.go` (real HTTP servers + auth middleware):

| Test | Pins down |
|---|---|
| `TestWebSocketAndHTTP2Stream` | unauthenticated WS upgrade → 401 before the handshake; WS with subprotocol negotiates `aether.relay.v1`; HTTP/2 `POST /v1/relay/stream` → 200 + `Content-Type: application/vnd.aether.frames`; message exchange both ways (receipt `ack_seq[0] == 2`, `delivered 1`); `SERVER_DELIVERY` ack over the transport clears the mailbox |
| `TestHTTP3Stream` | unauthenticated POST over HTTP/3 → 401 with proto 3; same exchange over two HTTP/3 streams; `Alt-Svc` header containing `h3=` on TCP responses |
| `TestStaleTokenAfterDeviceRemoval` | token of a removed device → 401 on WS connect |
| `TestStreamFramingIsFourByteBigEndian` | §1.3 framing vectors |

`backend/internal/relay/redis_it_test.go` (`AETHER_IT=1`, live Redis): `TestIntegrationRedisBusDelivers` (no replay
of pre-subscribe entries; 3 deliveries in order with id + frame intact; device 2 isolated);
`TestIntegrationCrossReplicaFanOut` (send on replica A reaches device on replica B; mailbox drain + live copy
de-duplicated).

`backend/internal/codec`: `TestSmallPayloadsAreRaw` (0/1/47/48 bytes → `0x00` raw, round-trip),
`TestIncompressiblePayloadFallsBackToRaw` (300 LCG bytes `x = x*1664525 + 1013904223`, byte = `x>>24` → raw),
`TestChatBurstsRoundTripAndSave` (≥ 46 % saving), `TestDecodesLibzstdFrame`, `TestFrameLayoutIsMagiclessWithoutDictID`
(first burst → header `0x11`, FHD dict-id bits 0, checksum bit 0, no magic), `TestRejectsBadFrames`,
`TestDecodedSizeLimit`, `TestConcurrentUse` (8 threads round-trip all bursts), `TestEmbeddedDictionaryHeader`,
`TestGoldenInteropFrames` (Go-only byte equality with `go_frames_v1.bin`; in Rust replace by "decode each golden
frame to its payload + same raw/compressed decision for the same payloads").

`backend/internal/wire/wire_test.go`: `TestGoldenEncodingMatchesKotlin` (golden hex §3), `TestRoundTripAllFrames`,
`TestAckBatchIsCompact` (50-id ack frame ≤ 812 bytes).

`backend/internal/calls`: `TestTURNCredentialsMatchCoturnRESTScheme` (§11 vector; TURN without secret or nil is
disabled), `TestSignalRouting` (offer to all 3 callee devices live-only and sender-stamped; untargeted ringing →
BadSignal; answer → caller device + ANSWERED_ELSEWHERE to the answerer's devices 1 and 3; ice/ice_restart targeted
live-only; hangup to all 3 with a mailbox id; TURN reply not routed; bad signals: no call id, 65-byte id, 1-byte
user, empty SDP, no candidates, server-only payload, empty payload; unknown callee: unknown user, device 6, answering
oneself; TURN disabled → ErrTURNUnavailable), `TestCallThroughRelay` (the same flow through a real relay, errors come
back as ServerError with `ref_seq` = the frame's seq).

Also: `internal/app/app_test.go` asserts `GET /v1/relay/ws` without token → 401; `internal/smoke` (WS **without**
subprotocol, ping/pong, E2EE message + `SERVER_DELIVERY` ack, offer/answer) is the conformance tool to run against
the Rust server.

---

## 14. Gotchas (easy to get wrong)

- **G-1 `ack_seq` placement.** Only the first reply frame carries it; the `SyncCursor` reply comes *before* and
  *without* it, followed by an empty ack frame. Extra prekey bundles carry none. Empty `ServerFrame{}` replies are
  sent even for `seq == 0` frames.
- **G-2 `seq` appended, not set.** Stored/bus payloads have no field 1; each connection appends `08 <varint>`. Never
  store a seq-stamped frame in the mailbox or bus.
- **G-3 `delivered_devices` ≠ online devices.** It counts successful bus publishes (all target devices with the
  in-memory bus), 0 for future-scheduled sends.
- **G-4 `queued_devices` counts attempted rows**, including duplicates ignored by `ON CONFLICT` and devices removed
  meanwhile.
- **G-5 Empty ciphertext → `PAYLOAD_TOO_LARGE`**, malformed recipient → `UNKNOWN_RECIPIENT`, malformed id → `BAD_FRAME`.
- **G-6 Validation order** matters for which error is reported (tables in §5.1/§5.2/§11); e.g. an expired message to a
  bad device reports `envelope already expired`; an offer with empty SDP to an unknown user reports unknown callee.
- **G-7 Sealed sender** applies only to pairwise sends; fan-out always stamps the sender.
- **G-8 Presence is routed to the user whose id equals `chat_id`**; group typing reaches nobody; a malformed `chat_id`
  is silently accepted.
- **G-9 Receipts and client hangups are mailboxed under server-generated ids the client never sees**, so the current
  Android client (which only acks `deliver` frames) never acks them: they are redelivered on every new connection
  until the 30-day expiry (per-connection dedupe only). Bug-compatible behaviour — see §15.
- **G-10 `stream_pos` is the Postgres identity `seq`** (global, non-contiguous), formatted in decimal; the proto
  comment about Redis stream ids is wrong. Unparseable input silently means 0. `has_more` can be true with nothing
  left.
- **G-11 Initial drain vs. Sync drain run concurrently**; the dedupe window (4096, FIFO) is what keeps frames unique
  per connection. Drained duplicates still advance the cursor.
- **G-12 All-zero message id** is accepted by `ulid.FromBytes`; `route` then treats it as ephemeral (no mailbox row,
  `queued 0`). For a fan-out this yields UNKNOWN_RECIPIENT *after* live copies were already published.
- **G-13 Retry of an already-acked id is stored again** (the mailbox unique key only dedupes while the row exists).
- **G-14 Stream vs. WS error handling differs:** a zero-length or > 256 KiB length prefix kills a stream session;
  on WS a zero-length message is a codec error (BAD_FRAME reply, session continues) and an oversize message closes
  with 1009. Text WS messages end the session. Outbound > 256 KiB kills a stream session but not a WS session.
- **G-15 Subscribe failure** returns from `Serve` without closing the transport (Go leaves the WS hijacked conn open
  until the peer gives up; the stream ends with an empty 200 body). Rust should close the transport.
- **G-16 Response headers must be flushed immediately** on `/v1/relay/stream` (Cronet waits for them).
- **G-17 WebSocket subprotocol is optional on the server side** (smoke tool sends none) but must be echoed when
  offered (OkHttp requires it). No permessage-deflate. Origin, if present, must match Host.
- **G-18 No server keepalive/timeout**: no WS pings, no idle timeout; QUIC keepalive 20 s / idle 60 s. Don't add
  aggressive timeouts (Doze heartbeats are 110 s apart).
- **G-19 Unknown protobuf fields are forwarded** by Go inside cloned `EncryptedMessage`/`CallSignal`. Use a prost
  setup that preserves unknown fields (or forward raw bytes) if forward compatibility with newer clients matters.
- **G-20 Device id truncation**: `PreKeyBundleRequest.device_id` is cast to `uint8` (256 → 0 → not found).
  `recipient_device` is range-checked (≤ 6) before the cast.
- **G-21 Prekey consumption is not rolled back** if a later device's fetch fails with an internal error.
- **G-22 Scheduled > 24 h is never delivered live**, only by a drain after `deliver_at` (reconnect or Sync); in-memory
  timers are lost on restart.
- **G-23 Auth only at connect**: device removal and token expiry don't end open sessions; only `RevokeSessions`
  (account deletion) does, via the bus, with `UNAUTHORIZED "account deleted"` (`ref_seq 0`).
- **G-24 Concurrent sessions per device** are allowed and both receive everything.
- **G-25 Mailbox expiry** is enforced at read time only; Postgres rows are never purged.
- **G-26 Codec**: compress only if `len > 48` *and* the magicless body is strictly shorter than the payload; the
  Android decoder needs Frame_Content_Size present; a frame carrying a dictionary id must be rejected; decompression
  bounded at 4 MiB even without FCS.
- **G-27 Close code race** on WS (1000 "session closed" vs. abrupt close); clients handle both.

---

## 15. Open questions for the port owner

1. **Un-ackable mailboxed receipts/hangups (G-9):** keep the bug-compatible replay-on-every-connect, or make them
   live-only / shorter-lived? Receipts are idempotent on the client; whether replayed hangups of long-ended calls are
   harmless on the client was not verified in this analysis. Changing it alters observable behaviour for offline
   devices (missed receipts / missed-call records).
2. **`delivered_devices` semantics (G-3):** keep "publishes accepted" (Go) or report truly online devices? Clients
   only display it; parity is the safe default.
3. **Scheduled delivery > 24 h (G-22)** and timer loss on restart: replicate, or add a persistent scheduler (wire
   compatible, behaviour-improving)?
4. **Unknown-field forwarding (G-19):** required for forward compatibility, or acceptable to drop with prost?
5. **Single vs. multi-replica:** if the Rust gateway runs as a single binary (EliteDesk deployment), the in-memory bus
   suffices; if it must coexist with Go replicas on shared Redis/Postgres, §8.2 must be byte-exact.
6. **Expired-row purge (G-25):** adding a periodic `DELETE … WHERE expires_at <= now()` is invisible on the wire;
   confirm it is wanted.
