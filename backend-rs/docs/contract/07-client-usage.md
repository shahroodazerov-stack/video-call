# 07 — The Android client's view of the server

This file describes how the Android client calls the gateway, as the client's code is written today.
It covers every HTTP call, the relay stream and WebSocket, and the exact bytes, headers, status codes and JSON
shapes the client produces or expects.

A Rust server that matches this file plus the server-side contract files (01–06) is a drop-in replacement for the
Go gateway. Nothing in `core/`, `feature/` or `app/` may change.

Wherever the client is stricter or looser than the Go server, both behaviours are listed and the Rust target is
named. The Go server's code is cited only to show what behaviour the client relies on today.

## Path key

| Abbrev | Absolute path |
|---|---|
| `N/` | `/home/user/video-call/core/network/src/main/kotlin/com/aether/core/network/` |
| `S/` | `/home/user/video-call/core/sync/src/main/kotlin/com/aether/core/sync/` |
| `M/` | `/home/user/video-call/core/media/src/main/kotlin/com/aether/core/media/` |
| `W/` | `/home/user/video-call/core/webrtc/src/main/kotlin/com/aether/core/webrtc/` |
| `C/` | `/home/user/video-call/core/crypto/src/main/kotlin/com/aether/core/crypto/` |
| `A/` | `/home/user/video-call/app/src/main/kotlin/com/aether/app/` |
| `P` | `/home/user/video-call/proto/aether_wire.proto` |
| `G/` | `/home/user/video-call/backend/internal/` (Go reference only) |

Client library versions (`gradle/libs.versions.toml`): OkHttp `5.1.0` (+ `okhttp-brotli`), Cronet API
`119.6045.31` (Play Services Cronet), protobuf-java(lite) `3.25.5`, zstd-jni `1.5.7-4`, BouncyCastle `1.80`.

---

## 1. Transport stack and connection-level behaviour

### 1.1 Base URL and URL building

- The base URL comes from `NetworkConfig` (`N/http/NetworkConfig.kt`).
  - `apiBaseUrl` must start with `https://`; any other scheme throws at construction.
  - Every HTTP call builds its URL as `url(path) = apiBaseUrl.trimEnd('/') + "/" + path.trimStart('/')`.
  - Client code passes paths without a leading slash, for example `"v1/auth/challenge"`. A few call sites pass
    `"/v1/keys"`; it makes no difference.
- `:app` wiring (`A/di/IntegrationModule.kt`):
  `NetworkConfig(apiBaseUrl = BuildConfig.AETHER_API_URL, userAgent = "Aether-Android/${BuildConfig.VERSION_NAME}")`.
  - It passes no `pins` and no `quicHosts`.
  - In development, `gradle.properties` has `aether.apiUrl=https://10.0.2.2:8443`, so the server is a TLS listener
    on port 8443 (10.0.2.2 is the emulator's alias for the host).
  - The release `versionName` is `1.0.0-rc1`.
- The client assumes the API is mounted at the origin root. If `apiBaseUrl` carries a path prefix, every route,
  including `/v1/relay/*` and the tus `Location`, would have to live under that prefix.

### 1.2 HTTP clients

There are two HTTP stacks, and both must work.

| Stack | File | Protocols | Notes |
|---|---|---|---|
| Cronet (primary) | `N/http/CronetEngineFactory.kt`, `N/http/CronetAetherClient.kt` | HTTP/3 (QUIC), HTTP/2, HTTP/1.1 | See the setting list below this table. |
| OkHttp (fallback, also tus/media/WebSocket) | `N/http/OkHttpAetherClient.kt` (`OkHttpClientFactory`) | HTTP/2 + HTTP/1.1 | See the setting list below this table. |

Cronet settings:
- `enableQuic(true)` and TLS 0-RTT enabled.
- `idleConnectionTimeout` 300 s; retransmittable-on-wire timeout 200 ms; `retryWithoutAltSvcOnQuicErrors`.
- `addQuicHint(host, quicPort, quicPort)` for `apiHost` plus `quicHosts`, with `quicPort` defaulting to `443`.
- HTTP/2 and Brotli enabled; connection-migration options enabled.
- User agent from `NetworkConfig.userAgent`; install timeout 3 s.

OkHttp settings:
- `ConnectionSpec.MODERN_TLS` restricted to TLS 1.3 and TLS 1.2.
- Connect timeout 20 s; read and write timeouts 45 s.
- `BrotliInterceptor` and `retryOnConnectionFailure(true)`.
- No custom User-Agent, so OkHttp sends `okhttp/5.1.0`.

Behaviours the server must accommodate:

- **No redirects, ever.**
  - Cronet cancels the request on any redirect (`onRedirectReceived` → cancel; the comment says "gateway never
    redirects").
  - The app's tus/media OkHttp client is built with `followRedirects(false)` (`A/net/AppMediaTransferApi.kt`).
  - A 3xx (for example a trailing-slash redirect) therefore fails the request.
- **Content-Type on requests.**
  - The Cronet path sends `request.contentType ?: "application/octet-stream"` whenever there is a body.
  - Each caller sets one of `application/json`, `application/x-protobuf` or `application/octet-stream`.
  - GET requests carry no body.
- **Response size cap.** The default is `HttpRequest.DEFAULT_MAX_RESPONSE = 8 shl 20` (8 MiB). Some calls set
  their own: link preview 16 KiB, backup GET 5 MiB.
- **Response headers** are lower-cased in `HttpResponse.headers` (Cronet path). Any header casing from the server
  is fine.
- **Content-Encoding.**
  - Cronet 119 accepts `gzip`, `deflate` and `br`. OkHttp with `BrotliInterceptor` accepts `br` and `gzip`.
  - The Go server never compresses responses.
  - Rust target: send identity responses, or gzip/br only. Never `zstd` or any other Content-Encoding.
- **User-Agent.** Cronet sends `Aether-Android/1.0.0-rc1`; OkHttp sends `okhttp/5.1.0`. The server must not
  branch on User-Agent.

### 1.3 TLS, HTTP/3 and Alt-Svc

| Item | Client behaviour | Go server today | Rust target |
|---|---|---|---|
| TLS version | OkHttp: TLS 1.3 or 1.2. Cronet: BoringSSL defaults. | `MinVersion: tls.VersionTLS13` | TLS 1.3 only is fine. |
| ALPN (TCP) | `h2`, `http/1.1` | `h2`, `http/1.1` | Same. HTTP/1.1 must stay, for the OkHttp WebSocket upgrade. |
| HTTP/3 discovery | `addQuicHint` only for port `quicPort` (443). On any other port (dev 8443) Cronet learns h3 only from `Alt-Svc`. | quic-go `SetQUICHeaders` on every TCP response: `Alt-Svc: h3=":<port>"; ma=2592000` | Emit `Alt-Svc: h3=":<udp port>"; ma=2592000` on every TCP response. |
| 0-RTT | Cronet offers TLS 0-RTT | `Allow0RTT: false` | Keep 0-RTT disabled. Some POSTs are not replay-safe. |
| QUIC idle | Cronet `idleConnectionTimeout` 300 s; app-level relay ping as rare as every 110 s | quic `MaxIdleTimeout 60s`, `KeepAlivePeriod 20s`, `MaxIncomingStreams 256`; h3 `IdleTimeout 120s` | Keep a server-side keepalive of 20 s or less, and an idle timeout of 60 s or more. See section 7. |
| QUIC errors | `retryWithoutAltSvcOnQuicErrors` | n/a | A broken QUIC listener degrades to h2, not to an outage. |

### 1.4 Certificate pinning

- `N/http/CertificatePins.kt`:
  - `PinSet(pins, expiresAt)`. Each pin is `sha256/<std base64 of a 32-byte SPKI SHA-256>`.
  - A set needs at least 2 pins (primary plus backup).
  - An expired set is ignored and WebPKI is used instead.
  - Cronet uses `addPublicKeyPins(host, pins, includeSubdomains, expiry)` with
    `enablePublicKeyPinningBypassForLocalTrustAnchors(false)`; the same pins are applied to OkHttp's
    `CertificatePinner`.
- Today `:app` passes **no pins** (known gap G14). If pins are configured later, the Rust server's certificate key
  (SPKI) must match one of them. Rotating a key without rotating the pins bricks the clients until the pins expire.
- `app/src/main/res/xml/network_security_config.xml`: cleartext is disallowed; system CAs only, with user CAs
  trusted in debug builds. The dev server's self-signed or local CA works only in debug.

### 1.5 Non-API endpoints the client touches

| Endpoint | Client | Expectation |
|---|---|---|
| `GET /healthz` | `N/http/HttpRttProbe.kt`, `N/nqe/ActiveRttProber.kt` | Header `Cache-Control: no-store`, sent over the raw (unauthenticated) client. Any 2xx counts as success; the body is ignored. Go returns `{"status":"ok"}`. Probed every 30 s (timeout 5 s) only while there is no fresh passive RTT sample. Must not require auth. Must not be rate limited aggressively. |
| `GET /.well-known/assetlinks.json` | Android OS (App Links `autoVerify` for host `${rpId}`, path prefixes `/u/` and `/join/`; WebAuthn RP verification) | Go serves relations `delegate_permission/common.handle_all_urls` and `delegate_permission/common.get_login_creds`, with `Cache-Control: public, max-age=3600`, and 404 when no app is configured. Dev `aether.rpId=aether.local`. |

---

## 2. Common REST conventions as the client implements them

### 2.1 Authorization

- **Header.** Exactly `Authorization: Bearer <access_token>`, capitalised as written.
  - Added by `AuthenticatedHttp` (`N/http/AuthenticatedHttp.kt`) for core calls.
  - Added by `BearerTokenInterceptor` (`A/net/AppMediaTransferApi.kt`) for tus/media, and only when
    `request.url.host == config.apiHost`.
  - Go parses the scheme case-insensitively and also accepts an `access_token` query parameter. The client never
    uses the query form.
- **The token is opaque to the client.** It never decodes the JWT; it relies only on `expires_in` (section 3).
- **401 handling (REST).** `AuthenticatedHttp` replays the request exactly once with `token(forceRefresh = true)`.
  A second 401 surfaces as `ApiException(401)`. The OkHttp `BearerTokenRefresher` (an `Authenticator`) does the
  same for tus/media: one retry, and only for the gateway host.
  - OkHttp's `Authenticator` is triggered by the 401 status. It does not need `WWW-Authenticate`, but Go sends
    `WWW-Authenticate: Bearer realm="aether"`; keep it.
- **401 handling (relay).** A 401 on the stream or WebSocket handshake raises `TransportUnauthorizedException`.
  The next connect attempt fetches a token with `forceRefresh = true` (section 6.6).
- **Anonymous calls carry no `Authorization` header.** These are the auth bootstrap calls, phone/passkey
  registration and login, `GET v1/provisioning/{id}`, and `POST v1/devices/link`. They use the raw
  `http.client()` / `clientSource()`.

### 2.2 Error envelope and status handling

`ApiException(status, errorCode, retryAfterMillis)` is built in `N/http/AuthenticatedHttp.kt`; `HttpAccountApi`
has an equivalent for its anonymous calls.

| Input | Client handling |
|---|---|
| Any status 200..299 | Success (`isSuccessful`). JSON endpoints then parse the body. A 2xx with an empty or non-JSON body on an endpoint that returns data becomes an `IOException` ("malformed success body"). |
| Non-2xx | `errorCode` = the `code` string of a JSON body `{"code": "...", ...}`, parsed with `Json { ignoreUnknownKeys = true }`. A non-JSON or missing body gives `errorCode = null`. |
| `Retry-After` header | Read as integer **seconds**; `retryAfterMillis = seconds * 1000`. Missing or unparseable gives null. |
| `ApiException.retryable` | `status >= 500 \|\| status == 408 \|\| status == 429` |
| `executeOrNull` | Maps **only 404** to `null`. Every other non-2xx throws. |

- Go writes errors as `{"code":"<snake_or_UPPER>","message":"..."}` with `Content-Type: application/json` and
  `Cache-Control: no-store` (`G/httpx`). Rust must use the same envelope and the same `code` strings, because the
  client branches on some of them (section 8).
- Go **never sets `Retry-After`**. The client already reads it, so Rust may add it on 429 (open question Q1).

### 2.3 JSON encoding rules (client side)

- kotlinx.serialization with default `encodeDefaults = false`. A property equal to its declared default is
  **omitted** from the request body.
  - `HttpAccountApi` and `GroupCallRooms` also set `explicitNulls = false`, so null optionals are omitted rather
    than sent as `null`.
  - Every optional request field the client has is therefore either present with a real value or absent.
- Decoders use `ignoreUnknownKeys = true` everywhere the client parses gateway JSON. The server may add response
  fields freely.
  - `HttpAccountApi`, `LinkPreviewClient`, `DiscoveryApi`, `GroupCallRooms`, `DeviceTokenAuthenticator` and the
    prekey count all have this setting.
  - `TusClient.signDownloadUrl` does not use kotlinx; it uses `FlatJson` regexes, which also tolerate extra keys.
- **No `coerceInputValues`.** A JSON `null` for a non-nullable field with a default (for example `"devices": null`)
  **throws**. Lists must always be `[]`, never `null` or absent-then-null.
- **The Go server decodes with `DisallowUnknownFields` and a 64 KiB body limit** (`httpx.DecodeJSON`). The client
  never sends unknown fields today. Rust should keep rejecting unknown fields to stay identical; this is not
  required for client compatibility.
- **Number types.** The client sends integers as JSON numbers (`device_id`, `registration_id`, `b`). It expects
  integers for `expires_in`, `expires_at`, `image_width`/`image_height`, `one_time`/`pq`, `participants`,
  `max_participants`, `device_id` and `registration_id`. **Never emit a float or a quoted number.**

### 2.4 Base64 and ID encodings

| Context | Client encodes as | Client decodes with | Rust must emit |
|---|---|---|---|
| JSON byte fields (keys, signatures, nonces, envelopes, WebAuthn blobs) | std alphabet **with** padding (`java.util.Base64.getEncoder()`) | `HttpAccountApi.b64`: std first, then url-safe with `=` trimmed. Other clients: `Base64.getDecoder()` (std; padding optional; rejects `-`/`_`). | std alphabet, padded (Go `httpx.Bytes` marshal). Accept std or url, padded or unpadded, on input (Go `httpx.Bytes` unmarshal). |
| Passkey `challenge`, `user_handle` (register/start, login/start) | n/a | `HttpAccountApi.b64` (std, then url) | Go emits these as base64url without padding. Either flavour works for this client. Keep Go's. |
| Path ULIDs (`user`, `room`, media id) | `Ulid.toString()`: 26-char Crockford base32, uppercase | — | Accept uppercase. Emit uppercase. |
| Path binary ids (provisioning id, history transfer id, passkey credential id) | base64url **without** padding | — | Decode base64url without padding. |
| `Upload-Checksum` | `sha256 <std b64, padded>` | — | Accept std padded. |
| Link-preview `thumb_hash` | — | `Base64.getDecoder()` | std padded. |
| Discovery `p`, `evaluated[]`, `t` | std padded (`p`) | `Base64.getDecoder()` (`evaluated[]`, `t`) | std padded. Go decodes `p` with strict `base64.StdEncoding`. `u` is a ULID **string**, not base64. |

### 2.5 Timestamps in JSON

- The client parses `created_at` and `last_seen_at` (devices) and `created_at` and `last_used_at` (passkeys) with
  `java.time.Instant.parse`.
- Go marshals `time.Time` as RFC 3339 with nanoseconds.
- **Rust target:** RFC 3339 in UTC with a `Z` suffix and 0–9 fractional digits, for example
  `2026-12-20T10:15:30.123456Z`. Avoid numeric offsets: older Android `java.time` builds reject offsets in
  `Instant.parse`.
- Empty string `""` is the client default if the field is absent. Prefer always sending the field.

---

## 3. Device authentication (challenge → token)

Implemented by `DeviceTokenAuthenticator` in `N/relay/AuthTokenProvider.kt`. Its HTTP calls go through the raw
client with no Authorization header, and every non-2xx becomes `AuthenticationException` (an `IOException`).

### 3.1 Requests

1. `POST v1/auth/challenge`, `Content-Type: application/json`
   - Request: `{"user_id":"<ULID>","device_id":<1..255>}`
   - Response DTO `Challenge`:
     - `nonce: String` (required): std base64 of 32 random bytes (Go `nonceSize = 32`)
     - `expires_in: Int = 0`
   - Go sends `{"nonce":<std b64>,"expires_in":120}` (`challengeTTL = 2 * time.Minute`).
2. `POST v1/auth/token`, `Content-Type: application/json`
   - Request: `{"user_id":"<ULID>","device_id":<n>,"nonce":"<the nonce string exactly as received>","signature":"<std b64 of 64 bytes>"}`
   - Response DTO `TokenResponse`:
     - `access_token: String` (required)
     - `expires_in: Long` (required, seconds)
   - Go sends `{"access_token":..., "token_type":"Bearer", "expires_in": <int seconds>}`. `token_type` is ignored.
   - Default `AETHER_ACCESS_TTL` is `24h`.

### 3.2 Signed bytes (client side, verbatim)

```kotlin
// N/relay/AuthTokenProvider.kt
fun authMessage(nonce: ByteArray, user: Ulid, deviceId: Int): ByteArray {
    require(deviceId in 1..MAX_DEVICE_ID)
    return DOMAIN + nonce + user.toBytes() + byteArrayOf(deviceId.toByte())   // DOMAIN = "AETHER-AUTH-V1".encodeToByteArray()
}
```

The message is the following bytes, concatenated:

| Offset | Length | Content |
|---|---|---|
| 0 | 14 | ASCII `AETHER-AUTH-V1` |
| 14 | 32 | Nonce: the base64-decoded challenge `nonce` |
| 46 | 16 | User ULID as 16 raw bytes, big-endian (48-bit ms timestamp followed by 80 random bits) |
| 62 | 1 | Device id as an unsigned byte |

Total length is 63 bytes. This matches Go `auth.DeviceAuthMessage` in `G/auth/service.go`.

- **Signature.** Pure Ed25519 (RFC 8032, no prehash, no context), computed with BouncyCastle `Ed25519Signer`.
  It is 64 bytes, sent as std padded base64.
- **The verifying key** is the device's `auth_key`, a 32-byte Ed25519 public key registered at phone or passkey
  verify, or at device link.
- **Account deletion** uses the same layout with domain `AETHER-DELETE-V1` (`S/account/AccountModels.kt`,
  `AccountDeletionProof`; Go `auth.AccountDeletionMessage`), signed with the same device auth key.

### 3.3 Token caching

- The token is held until `now + expires_in*1000 - 60_000` ms.
  - **`expires_in` must be at least 61 s**, otherwise the cached token is born stale and every call refetches it.
  - It must be an integer.
- The token is persisted per (user, device). A token stored for one registration is never reused for another.
- **No server endpoint revokes tokens explicitly.** A revoked device is detected by 401 on the next call; the
  client then refreshes, and the challenge or token step fails.

### 3.4 Test vector (from `DeviceTokenAuthenticatorTest`)

- user `01HZY3M8K4V6Q2W9R5T7X1C0BA`, device `2`, nonce = 32 × `0x01`.
- With a fake signer the signature is 64 × `0x05`, so the posted `"signature"` starts with `BQUF`.
- Signed message = `"AETHER-AUTH-V1" ‖ 01×32 ‖ Ulid("01HZY3M8K4V6Q2W9R5T7X1C0BA").toBytes() ‖ 0x02`.

---

## 4. REST endpoint table (endpoint → client file → fields → strictness)

Notation:
- "Auth" column: **B** = Bearer required, **A** = anonymous.
- "2xx" column: what the client accepts. "any 2xx" means `isSuccessful`.
- Request fields marked `?` are omitted when null or default. Response fields marked *req* must be present.
  Fields with a default (shown `=x`) may be absent, but never `null` unless marked nullable (`?`).

### 4.1 Auth, registration, account (`S/account/AccountApi.kt` = `HttpAccountApi`; callers `S/account/AccountManager.kt`, `S/account/DeviceLinking.kt`, `S/account/AccountPushEndpointRegistry.kt`)

| Endpoint | Auth | Request JSON (client) | Response fields used | 2xx | Strictness notes |
|---|---|---|---|---|---|
| `POST v1/auth/challenge` | A | `user_id`, `device_id` | `nonce` *req*, `expires_in`=0 | any 2xx | File `N/relay/AuthTokenProvider.kt`. Non-2xx → `AuthenticationException`. |
| `POST v1/auth/token` | A | `user_id`, `device_id`, `nonce`, `signature` | `access_token` *req*, `expires_in` *req* (Long) | any 2xx | 401 is expected on a bad signature or a revoked device. |
| `POST v1/auth/phone/start` | A | `phone` (E.164 string) | `session_id` *req* (ULID string), `expires_in`=0 | any 2xx | 429 → `ApiException` with `Retry-After`. 503 `otp_unavailable`. |
| `POST v1/auth/phone/verify` | A | `session_id`, `code`, `identity_key`, `identity_agreement_key`, `identity_agreement_signature`, `auth_key`, `registration_id`, `registration_lock?` | `user_id` *req*, `device_id` *req* | any 2xx | 423 → RegistrationLockRequired. 401 `bad_code`. Rust must accept the absent `registration_lock`. |
| `POST v1/auth/passkey/register/start` | A | `{}` | `challenge`, `rp_id`, `user_id`, `user_handle`, all *req* | any 2xx | `challenge`/`user_handle` are base64 (either flavour). `user_id` is a ULID string. |
| `POST v1/auth/passkey/register/finish` | A | `challenge`, `credential_id`, `client_data_json`, `attestation_object`, plus `identity_key`, `identity_agreement_key`, `identity_agreement_signature`, `auth_key`, `registration_id` | `user_id`, `device_id` *req* | any 2xx | All bytes are std b64. |
| `POST v1/auth/passkey/login/start` | A | `{}` | `challenge`, `rp_id` *req* | any 2xx | |
| `POST v1/auth/passkey/login/finish` | A | `challenge`, `credential_id`, `client_data_json`, `authenticator_data`, `signature`, plus the 5 registration fields | `user_id`, `device_id` *req* | any 2xx | 423 is possible (registration lock). |
| `GET v1/devices` | B | — | `devices` (list, default `[]`). Items: `device_id` *req*, `registration_id` *req*, `created_at`="", `last_seen_at`="", `encrypted_name?` | any 2xx | `devices` must be `[]`, never `null`. Timestamps per section 2.5. |
| `DELETE v1/devices/{deviceId}` | B | — | — | any 2xx | Go 204. Used by the primary to remove a companion, and by a companion to remove itself on sign-out. |
| `PUT v1/devices/self/push` | B | `kind` (`"fcm"` or `"unifiedpush"`), `address` | — | any 2xx | `address` is the FCM token or the UnifiedPush endpoint URL. |
| `DELETE v1/devices/self/push` | B | — | — | any 2xx | Called on sign-out and when push is withdrawn. |
| `PUT v1/account/registration-lock` | B | `token` (std b64) | — | any 2xx | 403 if not primary. |
| `DELETE v1/account/registration-lock` | B | — | — | any 2xx | |
| `POST v1/account/delete/challenge` | B | `{}` | `nonce` *req* | any 2xx | 403 → NotPrimary. |
| `DELETE v1/account` (JSON **body** on DELETE) | B | `nonce`, `signature`, `registration_lock?` | — | any 2xx | 403 → NotPrimary, 423 → RegistrationLockRequired, 429 → RateLimited. Go: this route is not behind the auth middleware, and it returns 204 when the token's account is already gone. The client retries after network failures, so that idempotence matters. |
| `POST v1/account/passkeys/start` | B | `{}` | `challenge`, `rp_id`, `user_id`, `user_handle` *req* | any 2xx | Same DTO as register/start. |
| `POST v1/account/passkeys/finish` | B | `challenge`, `credential_id`, `client_data_json`, `attestation_object` | — | any 2xx | Go returns 201. |
| `GET v1/account/passkeys` | B | — | `passkeys` (list, default `[]`). Items: `credential_id` *req*, `created_at`="", `last_used_at?` | any 2xx | `passkeys` must be `[]`, never `null`. |
| `DELETE v1/account/passkeys/{credentialId}` | B | — | — | any 2xx | `credentialId` is base64url **without padding**. |
| `PUT v1/account/username` | B | `username` | `username` *req* (the server's normalised form) | any 2xx | 400 `invalid_username`, 409 `username_taken` (branched on in UI). |
| `DELETE v1/account/username` | B | — | — | any 2xx | |
| `GET v1/usernames/{name}` | B | — (the name is `URLEncoder`-encoded in the path) | `user_id` *req* | any 2xx | **404 → null ("unclaimed")**. Go returns 404 for an invalid name too. Go also returns `username` (ignored). Rate limit 30/min. |
| `POST v1/devices/link-code` | B | `{}` | `code` *req* (string, passed through opaquely) | any 2xx | Go returns `{"code":<std b64>,"expires_in":600}`. |
| `PUT v1/provisioning/{id}` | B | `envelope` (std b64, max 16 KiB decoded) | — | any 2xx | `id` = base64url without padding of 16 random bytes. |
| `GET v1/provisioning/{id}` | **A** | — | `envelope` *req* | any 2xx | **404 → null (not yet)**. Polled every `POLL_MILLIS = 1_500` for up to `LINK_TIMEOUT_MILLIS = 10*60_000`. Must not be rate limited below about 1 request per 1.5 s per id. |
| `POST v1/devices/link` | **A** | `code`, `identity_key`, `identity_agreement_key`, `identity_agreement_signature`, `auth_key`, `registration_id`, `encrypted_name?` | `user_id`, `device_id` *req* | any 2xx | Go returns 201. 409 `device_limit`. |

Registration field semantics, as the client builds them (`S/account/AccountManager.kt`):

| Field | Content |
|---|---|
| `identity_key` | 32-byte Ed25519 identity public key |
| `identity_agreement_key` | 32-byte X25519 identity agreement key |
| `identity_agreement_signature` | 64 bytes: `Ed25519(identity, 0x05 ‖ agreement_key)` |
| `auth_key` | A fresh 32-byte Ed25519 public key used only for device auth |
| `registration_id` | JSON integer from `identityStore.getLocalRegistrationId()` (Go `uint32`); the client never sends a negative value |
| Primary device id | `PRIMARY_DEVICE = 1` |

After registration the client immediately does the initial prekey upload (section 4.2).

### 4.2 Prekeys (`S/prekey/HttpPreKeyServerApi.kt`, `S/prekey/PreKeyBundles.kt`, `S/prekey/PreKeyReplenisher.kt`)

| Endpoint | Auth | Request | Response | 2xx | Strictness notes |
|---|---|---|---|---|---|
| `PUT /v1/keys` | B | protobuf `PreKeyUpload`, `Content-Type: application/x-protobuf` | ignored | any 2xx | See the chunking rules below this table. |
| `GET /v1/keys/count` | B | — | JSON `{"one_time":<int>,"pq":<int>}`, both *req* | any 2xx | The replenisher tops up when the count is below `minOneTimeKeys = 25`. |
| `GET /v1/keys/{user}/*` | B | literal `*` path segment (not percent-encoded) | protobuf `PreKeyBundles` (`bundles` = field 1) | any 2xx | **404 → empty list.** The server must route the literal `*`. |
| `GET /v1/keys/{user}/{device}` | B | device 1..255 | protobuf `PreKeyBundle` (single, not wrapped) | any 2xx | 404 → empty. Response Content-Type is ignored. |

Chunking rules for `PUT /v1/keys`:
- At most `MAX_KEYS_PER_UPLOAD = 200` one-time keys and 200 PQ keys per request; larger sets are split.
- `identity_key` (32 bytes) is set on **every** chunk.
- Chunk 0 also carries `identity_agreement_key`, `identity_agreement_signature`, `signed_prekey` and
  `last_resort_pq_prekey`.
- **The signed prekey is re-uploaded once per process start with the same `key_id`**, so the server must accept an
  idempotent re-upload of an identical SPK.

Client-side bundle validation (rejects the bundle; does not error the HTTP call):
- The agreement binding `Ed25519(identity, 0x05 ‖ identity_agreement_key)` must verify.
- `signed_prekey` must be present, and its signature must be `Ed25519(identity, 0x05 ‖ public_key)`.
- `pq_prekey` must be present with a **1184-byte** ML-KEM-768 key, signed as `Ed25519(identity, 0x0A ‖ public_key)`.
- `one_time_prekey` is optional.
- Rotation: the SPK maximum age is 7 days.

### 4.3 Other core JSON / binary endpoints

| Endpoint | Auth | Client file | Request | Response used | 2xx | Strictness notes |
|---|---|---|---|---|---|---|
| `POST v1/discovery` | B | `S/discovery/DiscoveryApi.kt` (+ `C/discovery/DiscoveryOprf.kt`) | `{"items":[{"b":<0..65535>,"p":"<std b64 33-byte SEC1-compressed P-256 point>"}]}`, 1..500 items | `evaluated` (list of std b64 **32-byte affine x-coordinates** of `k·P`, default `[]`), `entries` (list of `{"b":int,"t":<std b64 32-byte tag>,"u":<ULID string>}`, default `[]`) | any 2xx | **`evaluated.size` must equal `items.size`**, otherwise the reply is rejected. `evaluated[i]` answers `items[i]`. Each evaluation must be exactly 32 bytes (`DiscoveryOprf`: "evaluation must be a 32-byte x-coordinate"). Lists never `null`. Go excludes the caller's own entry, rejects a bad bucket or point with 400 `invalid`, and has `MaxDiscoveryBatch = 500` and a 5000/day quota → 429. |
| `PUT /v1/history/{transfer}/{index}` | B | `S/history/HistoryTransports.kt` | raw bytes, `application/octet-stream`, at most 1 MiB | — | any 2xx | `transfer` = base64url without padding of 16 bytes. `index` is a decimal string. |
| `PUT /v1/history/{transfer}/manifest` | B | same | raw bytes | — | any 2xx | The literal segment `manifest`. |
| `GET /v1/history/{transfer}/{index\|manifest}` | B | same | — | raw body | any 2xx | **404 → null.** Go: `maxHistoryChunk 1<<20`, `maxHistoryChunks 4096`, TTL 24h. |
| `DELETE /v1/history/{transfer}` | B | same | — | — | any 2xx | |
| `HEAD /v1/backup/objects/{name}` | B | `S/backup/HttpBackupBlobStore.kt` | — | status only | 200 = exists, 404 = absent | Any other status is an error. |
| `PUT /v1/backup/objects/{name}` | B | same | raw bytes, `application/octet-stream`, at most 5 MiB | — | any 2xx | Go 204. `name` may contain `/` (multi-segment path). |
| `GET /v1/backup/objects/{name}` | B | same | — | raw body (cap `MAX_OBJECT = 5 shl 20`) | any 2xx | 404 → null. |
| `GET /v1/backup/list?prefix=<p>` | B | same | — | `{"names":[...]}` (default `[]`) | any 2xx | `names` must never be `null`. |
| `POST v1/calls/rooms` | B | `S/calls/GroupCallRooms.kt`; `A/calls/CallTransportAdapters.kt` (`GatewayGroupCallTokens`) | `{"room":"<ULID>"}` | `room` *req*, `url` *req*, `token` *req*, `expires_at`=0, `participants`=0, `max_participants`=0 | any 2xx | **`room` in the reply must equal the request** (the client rejects a foreign room). Go 201. 503 `livekit_unavailable`, 409 `room_full` (64). |
| `DELETE v1/calls/rooms/{room}/participant` | B | same | — | — | any 2xx | **404 and 503 are swallowed** (treated as done). |
| `GET /v1/preview?url=<form-encoded>` | B | `N/preview/LinkPreviewClient.kt` | query `url` encoded with `URLEncoder` (space → `+`) | `url`="", `title?`, `description?`, `site_name?`, `thumb_hash?` (std b64), `image_width`=0, `image_height`=0 | any 2xx | Response cap `MAX_RESPONSE = 16*1024`. Error `code` mapping is in section 8. The query must be form-decoded (`+` → space). |

Notes on these endpoints:
- **Discovery (OPRF).** P-256 OPRF details as the client computes them (`C/discovery/DiscoveryOprf.kt`):
  - Domains: `H2C_DOMAIN = "Aether_Discovery_H2C_v1"`, `TAG_DOMAIN = "Aether_Discovery_Tag_v1"`,
    `BUCKET_DOMAIN = "Aether_Discovery_Bucket_v1"`.
  - `b` = the first 2 bytes, big-endian, of `SHA-256(BUCKET_DOMAIN ‖ e164)`.
  - Hash to curve: `x = SHA-256(H2C_DOMAIN ‖ ctr(1 byte) ‖ e164) mod p` for ctr = 0..255, taking the first x on
    the curve, with even y.
  - `t = SHA-256(TAG_DOMAIN ‖ x(k·H(e164)))`, where `x(...)` is the 32-byte big-endian affine x-coordinate.
  - Each `entries[]` item `u` is the matching user's ULID string (Go `e.UserID.String()`).
  - The server evaluates `p` (33-byte SEC1-compressed point) by multiplying by its OPRF secret `k` and returns only
    the 32-byte x-coordinate. The client unblinds by multiplying by `r⁻¹`, which works because only x is needed.
- **Group calls.** The room id is derived as
  `roomFor(groupId) = Ulid.fromBytes(SHA-256("Aether_GroupCallRoom_v1" ‖ groupId)[0..16])`.
- **Backup.** `name` must match `^[a-z0-9]+(/[A-Za-z0-9._-]+)*$` on the client. Names actually used are
  `chunk/<hex>`, `manifest/<hex>` and `latest`. The client regex allows `.` and `..` segments; Go rejects them
  (400 `invalid_path`, and the backup key check rejects `..` and names longer than 256).

---

## 5. Media (tus 1.0.0) and signed downloads

Files:
- `M/transfer/tus/TusClient.kt`
- `M/transfer/upload/ResumableMediaUploader.kt`
- `M/transfer/MediaChunking.kt`
- `M/profile/EncryptedBlobUploader.kt`
- `M/transfer/download/ChunkFetcher.kt`
- `A/net/AppMediaTransferApi.kt`

These calls all go through OkHttp. `authenticatedClient` adds Bearer for the gateway host and does a one-shot 401
refresh, with `followRedirects(false)`. `downloadClient` is plain OkHttp with no auth.

### 5.1 Constants

| Constant | Value | Meaning |
|---|---|---|
| `WIRE_CHUNK` | `64 * 1024` | Every PATCH body is exactly one wire chunk. Only the last chunk may be shorter. |
| `GCM_TAG` | `16` | |
| `PLAINTEXT_CHUNK` | `65520` | `WIRE_CHUNK - GCM_TAG` |
| `MAX_CIPHERTEXT_BYTES` | `2L shl 30` | Matches Go `MaxUploadSize = 2<<30`. |
| `TUS_RESUMABLE` / `TUS_VERSION` | `"Tus-Resumable"` / `"1.0.0"` | |
| `STATUS_CHECKSUM_MISMATCH` | `460` | |
| Profile blob max | 1 MiB | Refused client-side. |

### 5.2 Requests (exact)

| Op | Request | Required response | Client reads |
|---|---|---|---|
| create | `POST {base}/v1/media/uploads`; headers `Tus-Resumable: 1.0.0`, `Upload-Length: <n>`; **empty body, no Content-Type** (OkHttp sends `Content-Length: 0`) | **exactly 201** + `Location` | `Location`, resolved relative to `{base}/v1/media/uploads`. Absolute or relative are both accepted. |
| head | `HEAD <uploadUrl>`; `Tus-Resumable: 1.0.0` | **exactly 200** | `Upload-Offset` and `Upload-Length` (both required, decimal) |
| patch | `PATCH <uploadUrl>`; `Tus-Resumable: 1.0.0`, `Upload-Offset: <n>`, `Upload-Checksum: sha256 <std b64>`, `Content-Type: application/offset+octet-stream`; body = one chunk | **exactly 204** | `Upload-Offset` (required) |
| terminate | `DELETE <uploadUrl>`; `Tus-Resumable: 1.0.0` | 204 **or** 404 | — |
| sign | `POST {base}/v1/media/{mediaId}/url`; **empty body, no `Tus-Resumable`**, Bearer | **exactly 200**, JSON | `url` (string), `expires_at` (integer Unix seconds; missing gives 0, meaning never expires) |
| download | `GET <signed url>`; `Range: bytes=<a>-<b>`; **no Authorization** (`downloadClient`) | 206 (exact length) or 200 (full body, sliced client-side) | body |

Details for create, patch and sign:
- **Create, Location constraints.**
  - `ResumableMediaUploader` computes `mediaId = url.substringAfterLast('/').substringBefore('?')`, so the last path
    segment of `Location` **must equal the media ULID** used later in `/v1/media/{id}/url` and in the signed URL.
  - `TusClient.isUploadUrl` requires the same scheme, host and port as `{base}`, with a path strictly below
    `/v1/media/uploads/`.
  - `BearerTokenInterceptor` only attaches the token if the host equals `apiHost`.
  - **So `PublicURL` (Go) must be exactly the client's `apiBaseUrl` origin.**
- **PATCH checksum.** SHA-256 over the chunk bytes. A mismatch gives 460 with no state change.
- **`EncryptedBlobUploader`** additionally requires the returned `Upload-Offset == offset + chunk.size` exactly.
- **Error responses.** `TusException.code` comes from the JSON `code` via `FlatJson`. `serverOffset` comes from the
  `Upload-Offset` header if present; Go includes upload headers on 409 so the client can reconcile.
- **Sign, `\u0026`.** Go's `encoding/json` escapes `&` in the URL as `\u0026`. `FlatJson.string` unescapes `\u0026`
  and also accepts a literal `&`.
- **Sign, URL shape.** Go builds `PublicURL + "/v1/media/" + id + "?exp=<unix>&sig=<...>"`. The client treats the
  URL as opaque.

### 5.3 Status branching

`TusException` and `ResumableMediaUploader`:

| Status | Client meaning | Action |
|---|---|---|
| 460 | `isChecksumMismatch` | Re-send **only that chunk** |
| 409 | `isOffsetConflict` | RECONCILE: HEAD, then resume at the HEAD offset rounded **up** to a whole chunk |
| 404, 410 | `isGone` | RESTART: create a new upload |
| 408, 429, 5xx | transient | Retry with backoff |
| other 4xx | `isPermanent` | Fail the transfer |
| 412 | (Go: missing/wrong `Tus-Resumable`) | permanent; the client always sends the header, so this never happens |
| 415 | (Go: wrong PATCH Content-Type) | permanent; never happens |

### 5.4 Download (`ChunkFetcher`)

- The signed URL is cached and reused until 30 s before `expires_at`. 0 means the URL never expires.
- Responses:
  - **206**: the body length must equal the requested range length exactly.
  - **200**: the full object; the client slices it.
  - **403 or 410**: the client re-mints the URL **once** via `POST /v1/media/{id}/url`, then retries.
  - Anything else is an error.
- Go serves this with `http.ServeContent` (Range, `Accept-Ranges`, `Content-Range`, `Last-Modified`) and the headers
  `Content-Type: application/octet-stream` and `Cache-Control: private, max-age=0, no-transform`.
- Go download errors: 410 `expired`, 403 `bad_signature`, 404 `not_found`, 409 `incomplete`.

---

## 6. Relay: transports, framing, codec, session semantics

### 6.1 Endpoints and handshakes

Constants are in `N/transport/FrameConnection.kt` (`RelayProtocol`):

```
WEBSOCKET_PATH      = "v1/relay/ws"
STREAM_PATH         = "v1/relay/stream"
SUBPROTOCOL         = "aether.relay.v1"
STREAM_CONTENT_TYPE = "application/vnd.aether.frames"
MAX_FRAME_SIZE      = 256 shl 10      // 262144, codec frame = header byte + body
```

| | HTTP/3 or h2 bidi stream (primary) | WebSocket (fallback) |
|---|---|---|
| Client file | `N/transport/CronetStreamConnector.kt` | `N/transport/OkHttpWebSocketConnector.kt` |
| Request | `POST {base}/v1/relay/stream`; `Authorization: Bearer <t>`; `Content-Type: application/vnd.aether.frames`; priority `STREAM_PRIORITY_HIGHEST`; `delayRequestHeadersUntilFirstFlush(false)` (headers leave before any frame) | `GET wss://{host}[:port]/v1/relay/ws` (`https` → `wss`); `Authorization: Bearer <t>`; `Sec-WebSocket-Protocol: aether.relay.v1`; OkHttp also sends `Sec-WebSocket-Extensions: permessage-deflate` |
| Open condition | Response **headers** with status **200**. The server must flush headers immediately, before sending or receiving any frame (Go flushes 200 with `Content-Type: application/vnd.aether.frames`). | 101, and the response `Sec-WebSocket-Protocol` **must equal `aether.relay.v1`** exactly. Otherwise the client cancels with `TransportException`. |
| 401 | `TransportUnauthorizedException` → token refresh | `TransportUnauthorizedException` → token refresh |
| Other status | `TransportException` (backoff) | `TransportException` (backoff) |
| Framing | Each codec frame is prefixed with a **4-byte big-endian unsigned length** (`WireFrameCodec.lengthPrefix`, `LENGTH_PREFIX_BYTES = 4`). Reads go through `LengthPrefixedReader`, which rejects length 0, negative, or greater than `MAX_FRAME_SIZE`. Frames may be split or coalesced arbitrarily across DATA frames. | **One binary message = one codec frame.** A **text** message fails the connection. Messages larger than `MAX_FRAME_SIZE` are rejected. |
| Compression | none at the transport level | Must decline `permessage-deflate` (Go disables it); frames are already zstd. |
| Close | Request-stream EOF or a server stream end means an orderly close (`cause == null`). A reset or error means failure. | Close code **1000** means orderly. **Any other code** means a failure (`"closed by server (<code>)"`). The client closes with 1000 and a reason truncated to 100 chars. |
| HTTP/1.1 | n/a: Cronet uses h3 or h2. Go answers 505 `no_duplex` if full duplex is impossible. | Standard upgrade |

- The KDoc in `FrameConnection.kt` and `CronetStreamConnector.kt` still says "uvarint length prefix". **That is
  stale.** The implementation and the golden test use a 4-byte big-endian prefix. Go:
  `TestStreamFramingIsFourByteBigEndian`; client: `relay stream framing matches the gateway's relay_AppendFrame bytes`.
  A 300-byte frame has the prefix `00 00 01 2C`.
- Go applies `MaxFrameSize = 256 << 10` both ways (`G/relay/conn.go`), with `ws.SetReadLimit(MaxFrameSize)`.
- **Race policy** (`N/transport/AetherTransportSocket.kt`):
  - QUIC (Cronet stream) starts first; WebSocket starts after `DEFAULT_FALLBACK_DELAY_MS = 1_500` unless QUIC has
    already won.
  - A QUIC failure starts the WebSocket immediately, and penalises QUIC on that network for
    `DEFAULT_QUIC_PENALTY_MS = 5*60_000`.
  - **Unauthorized is never masked by the fallback.** If either leg gets 401, the attempt reports unauthorized.
  - The losing connection is cancelled. The server therefore regularly sees a connection that is closed right
    after the handshake, before or after the initial mailbox drain started. That must not lose envelopes: they are
    only deleted on `AckBatch SERVER_DELIVERY`.

### 6.2 Codec frame (`N/codec/FrameHeader.kt`, `N/codec/WireFrameCodec.kt`, `N/codec/ZstdDictionaryCompressor.kt`, `N/codec/ZstdDictionarySource.kt`)

Header byte = `(codec << 4) | dictVersion`.

| Constant | Value |
|---|---|
| `CODEC_RAW` | `0x0` → header `0x00` (version nibble **must be 0**, or the frame is an error) |
| `CODEC_ZSTD_DICT` | `0x1` |
| `DICT_CHAT_V1` | `1` → header `0x11` |
| `MIN_COMPRESS_SIZE` | `48`: payloads of 48 bytes or less are always sent raw |
| `DEFAULT_LEVEL` | `19` |
| `DEFAULT_MAX_DECODED` | `4 shl 20` (4 MiB) |
| `MIN_FRAME_BODY` | `5` |
| Dictionary | asset `zdict/chat_v1.zdict` (identical bytes to Go `G/codec/chat_v1.zdict`) |

The zstd frame as the client produces and accepts it:
- A **magicless** zstd frame (`ZSTD_f_zstd1_magicless`).
- No dictionary id in the frame header.
- No content checksum.
- Content size present.
- Compressed with the `chat_v1` dictionary.

Client encode rule: compress only if `payload.size > 48`, and keep the result only if it is **strictly smaller**
than raw; otherwise send raw.

Client decode rules:
- Raw → the body is the protobuf.
- `0x11` → zstd-decompress with dictionary v1, with the decoded size capped at 4 MiB.
- An unknown codec or dictionary version, a nonzero version on raw, or a corrupt or oversized frame →
  `TransportException`, which tears the connection down. `RelaySession` drops (and logs) frames that decode but fail
  protobuf parsing.

The server must decode both raw and `0x11` client frames, and may send either. Go compresses with the same rule.

### 6.3 Protobuf frames (`P`)

- `ClientFrame { uint32 seq = 1; oneof body { send=2, ack=3, presence=4, call=5, sync=6, group=7, story=8, ping=9, prekey_request=10 } }`
- `ServerFrame { uint32 seq = 1; oneof body { deliver=2, ack=3, presence=4, call=5, sync=6, group=7, story=8, pong=9, prekey_bundle=10, receipt=11, error=12 }; repeated uint32 ack_seq = 13 [packed = true]; }`

Which bodies the client uses:
- It **sends only** `send`, `ack`, `presence`, `call`, `sync` and `ping`. It never sends `group`, `story` or
  `prekey_request`; prekeys go over HTTP.
- It **reads** `deliver`, `ack`, `presence`, `call`, `sync`, `pong`, `receipt` and `error`.
- It ignores `ServerFrame.seq` entirely.
- A `ServerFrame` with any other body and no matching `ack_seq` goes to the `control` stream, which nothing
  consumes for protocol decisions.

### 6.4 Session semantics (`N/transport/RelaySession.kt`); critical for wire compatibility

- **Sequence numbers.**
  - `seq` is connection-scoped, taken from an `AtomicInteger` and skipping 0; it restarts on every connection.
  - `dispatch`/`request` set `seq > 0` and register a waiter.
  - **`post` sends `seq = 0`**, meaning "no acknowledgement wanted".
- **Incoming frame algorithm** (verbatim logic):
  ```kotlin
  var answered = false
  for (ackSeq in frame.ackSeqList) {
      val waiter = pending.remove(ackSeq) ?: continue
      waiter.reply.complete(frame); answered = true
  }
  if (!answered && frame.bodyCase != BODY_NOT_SET) streams.route(frame)
  ```
- Consequences for the server:
  1. A frame whose `ack_seq` matches a pending request is **consumed as that request's reply and NOT routed**.
     Never attach `ack_seq` to a `deliver`, `sync`, `call` or `presence` frame that the client must also process
     as an event.
  2. A frame with **no body and no matching `ack_seq` is dropped silently**, so an empty frame is only useful as an
     acknowledgement.
  3. One frame may acknowledge several seqs; each waiter receives the same frame.
  4. An `ack_seq` that matches no waiter (stale or duplicate) is ignored. The frame is then routed by body.
- Routing by body:

  | Body | Stream | Buffer |
  |---|---|---|
  | DELIVER | `deliveries` | `DELIVERY_BUFFER = 256` (suspends the reader; backpressure) |
  | ACK | `receipts` | |
  | CALL | `calls` | `SIGNAL_BUFFER = 64` |
  | PRESENCE | `presence` | 64, `DROP_OLDEST` |
  | SYNC | `sync` | `Channel.UNLIMITED` |
  | anything else | `control` | |

### 6.5 Expected reply per client frame (what the client actually waits for)

| Client body | How sent | seq | Server must reply | Client reads from the reply | Source |
|---|---|---|---|---|---|
| `send` (EncryptedMessage) | `dispatch` (scheduler P1, coalesced up to 64 per burst) | >0 | **One** frame with `ack_seq=[seq]` and body `receipt` (ServerReceipt) or `error` (ServerError) | `receipt.server_ts` (used if > 0, otherwise the local clock). `error.code`, `error.retry_after_ms` | `S/outbox/OutboxProcessor.kt` |
| `ack` (AckBatch) | `dispatch`/`request` (scheduler P2) | >0 | A frame with `ack_seq=[seq]`; Go sends an empty `{ack_seq}` | completion only; `error.code == RATE_LIMITED` trips the breaker | `N/scheduler/PriorityFrameScheduler.kt` |
| `presence` | `post` | 0 | nothing | — | scheduler (newest per chat only) |
| `call` (CallSignal) | `post` | 0 | nothing to the sender. For `turn_request`: an **unsolicited** `ServerFrame{call: CallSignal{turn_credentials}}` with no `ack_seq` | `turn_credentials.username`, `.password`, `.ttl_s`, `.uris` | `A/calls/CallTransportAdapters.kt`, `W/ice/TurnCredentialProvider.kt` |
| `sync` (SyncCursor) | `request` | >0 | **Ordered:** (1) zero or more `deliver` frames **without** ack_seq; (2) one `sync` frame `SyncCursor{stream_pos, has_more, server_ts}` **without** ack_seq; (3) an **empty** frame with `ack_seq=[seq]` | `sync.stream_pos` (opaque string, stored and echoed), `sync.has_more` | `S/engine/SyncEngine.kt`, `S/push/PushWakeHandler.kt` |
| `ping` (Ping) | `request` | >0 | `pong` **in the same frame as** `ack_seq=[seq]` | `hasPong()` must be true; `Pong.client_ts` echo, `Pong.server_ts` | `N/relay/RelayClient.kt` (heartbeat, migration probe) |

Details per frame type:
- **`send` fields set by the client** (`S/outbox/OutboundEnvelopeSealer.kt`, `S/fanout/SenderKeyFanOutSealer.kt`):
  - Set: `id` (16-byte ULID), `recipient` (16 bytes), `recipient_device`, `type` (PREKEY=2 / CIPHERTEXT=1 /
    SENDER_KEY=3 / SENDER_KEY_DISTRIBUTION=4), `ciphertext`, `flags`, `group_id?`, `group_epoch?`
    (SENDER_KEY), `deliver_at` (0 = now), `expires_at`.
  - For SENDER_KEY, `fanout_recipients` is a concatenation of **16-byte user ids** (no device bytes), at most
    `MAX_FANOUT = 1_024` per frame. `recipient` names the group, and every chunk **reuses the same `id`**. The relay
    copies the ciphertext to every device of every listed user except the sending device, and strips the list from
    delivered copies (`P` comment on field 13).
  - **The client never sets `sender_user`/`sender_device`/`server_ts`**; the server fills them from the
    authenticated connection.
  - **The same `id` is sent to every target device**, and again on every retry, so dedup must be keyed on
    `(recipient user, recipient device, message id)`. Go uses `ON CONFLICT (user_id, device_id, message_id) DO
    NOTHING`.
  - A replayed `send` with the same id must still produce a `receipt`, not an error.
- **`sync` request.** The client sends `SyncCursor{stream_pos = <stored cursor or "">, limit = 500}`, and never
  `after_id`.
  - `SyncEngine.catchUp` loops while `has_more`, with a 60 s timeout per page waiting on the `sync` stream.
  - If the `SyncCursor` reply carried the `ack_seq`, it would be consumed as the request reply and never reach the
    `sync` stream. **catchUp would then time out after 60 s on every reconnect.**
- **`ping` request.** `Ping.client_ts` is in epoch milliseconds. If `pong` and `ack_seq` are split across two
  frames, `hasPong()` is false and the heartbeat declares the connection dead.
- **Error replies** to a seq'd frame carry `ack_seq=[seq]` and `ServerError{code, message, ref_seq, retry_after_ms}`.
- **Unsolicited server frames** (no ack_seq):
  - `deliver` (new envelopes): the client acks with `AckBatch{kind = SERVER_DELIVERY, message_ids = concatenated
    16-byte ids}`, with **empty `chat_id`/`sender_user`**. The batch holds up to `MAX_IDS_PER_BATCH = 1_000` ids.
  - `ack` (peer receipts: DELIVERED/READ/PLAYED/STORY_VIEWED, routed to the original sender), `presence`, and
    `call`.
  - `error` (for example `UNAUTHORIZED` on account deletion; Go then closes normally).
- **Receipts the client sends** (P2): `AckBatch{kind, message_ids, chat_id, sender_user, ts = now}`. The scheduler
  merges them per (kind, chat, sender).

### 6.6 Connection lifecycle (`N/relay/RelayClient.kt`)

- **On connect** the client:
  1. Starts the heartbeat.
  2. Runs `ReattachCoordinator`: `outbox.expedite()`, then `SyncEngine.catchUp()` (`S/engine/ReattachCoordinator.kt`).
- The Go server concurrently performs an initial mailbox drain of up to 500 × 1000 envelopes, pushed as
  unsolicited `deliver` frames.
  - Deliveries pushed by the drain and returned by `catchUp` may overlap.
  - The client dedups by message id and acks both.
- **Unacked `dispatch`/`request` frames** are re-sent on the next connection with a new seq ("exactly once"
  semantics rely on server-side dedup by message id).
- **Orderly close.** A server close with no error (WS 1000, or clean stream EOF) triggers an **immediate reconnect
  with no backoff**. A server that closes connections cleanly in a loop (for example a "too many connections"
  close) therefore causes a tight reconnect loop. Use a non-1000 code, or an HTTP error, for rejections.
- **Graceful server shutdown.** The Rust gateway sends every live session an unsolicited `SERVER_RESTARTING`
  with `retry_after_ms` = `AETHER_RESTART_RECONNECT_SPREAD_SECS` (default 30 s), then closes with WS 1012 (or ends
  the HTTP/3 stream). `RelaySession.restartSpreadMillis` records it, and `RelayClient` waits a uniformly random
  delay within that window (capped at 10 min) before reconnecting; a network change does not cut the wait short,
  but a phone in the foreground (or opened during the wait) draws again from a 3 s window (`AppVisibility`).
  A restart of a single gateway therefore brings the fleet's TLS handshakes back over the window, not in one
  second. The Go gateway still closes with 1000 and no notice.
- **401 on the handshake.** The next attempt uses `forceRefresh = true`.

---

## 7. Reconnect, backoff and keepalive (client constants)

| Component | File | Constants |
|---|---|---|
| Decorrelated jitter backoff | `N/retry/DecorrelatedJitterBackoff.kt` | `base = 500` ms, `cap = 60_000` ms, growth ×3 (`sleep = min(cap, random(base, prev*3))`); reset on success |
| Circuit breaker | `N/retry/CircuitBreaker.kt` | `threshold = 5` consecutive failures; open `30_000` ms, doubling to at most `5*60_000`; half-open admits one trial. `trip(retryAfterMs)` opens for `retryAfterMs` coerced into `30_000..300_000`. |
| Breaker poll | `N/relay/RelayClient.kt` | `MIN_BREAKER_POLL_MS = 1000` |
| Network change | `RelayClient` | A WebSocket connection is closed on network loss or a default-network change. A QUIC stream is kept and probed with a Ping within `MIGRATION_PROBE_MS = 5000`, and re-attached if the probe fails. `onAvailable` cuts a backoff wait short. |
| Heartbeat interval | `N/heartbeat/HeartbeatPolicy.kt` | `WIFI_MILLIS = 25_000`, `CELLULAR_MILLIS = 55_000`, `SURVIVAL_OR_DOZE_MILLIS = 110_000`, `MIN_MILLIS = 15_000` |
| Pong timeout | `N/heartbeat/HeartbeatController.kt` | `interval / 3` clamped to `8_000..20_000` ms; no pong means dead and the connection is closed |
| Ping cadence | `HeartbeatController` | Pings are sent **only after idle**: any inbound or outbound activity resets the timer |
| NAT prober | `HeartbeatController` (prober) | `SHRINK = 0.8`, `GROWTH = 1.1`, `SAFETY = 0.9`, `growAfter = 3` healthy idle cycles |
| Active RTT probe | `N/nqe/ActiveRttProber.kt` | `GET /healthz` every 30 s (5 s timeout), only without a fresh passive sample |

Server implications:
- **Do not time out idle relay connections at the application level faster than about 130 s.** Go has **no**
  relay idle timeout; QUIC idle is handled by QUIC keepalives (20 s).
- WebSocket over TCP may be idle for up to 110 s in doze. Any reverse-proxy idle timeout must exceed that.
- OkHttp has no WebSocket `pingInterval` configured, so the client never sends WS-level pings. OkHttp does
  auto-answer server WS pings, so a server may send WS pings for its own liveness detection.

### 7.1 Outbox retry (`S/outbox/OutboxProcessor.kt`)

| Reply | Client action |
|---|---|
| `receipt` (no error) | Sent; uses `receipt.server_ts` if > 0 |
| error `BAD_FRAME`, `UNKNOWN_RECIPIENT`, `PAYLOAD_TOO_LARGE` | **Permanent**: the message bubble is marked failed |
| error `RATE_LIMITED` with `retry_after_ms > 0` | Retry after exactly that delay (also trips the relay breaker) |
| any other error code, or a connection loss | Transient: retry starting at 1 s and doubling, capped at 5 min with jitter, **same envelope id** |

Other outbox constants: `MAX_IDS_PER_ACK = 1000`.

### 7.2 Push-woken fetch (`S/push/PushWakeHandler.kt`, `PendingEnvelopeFetcher`)

- Any FCM or UnifiedPush message triggers a fetch. **The payload is ignored** (`S/push/AetherPushServices.kt`).
- The fetch opens a **second, short-lived relay connection** while the main one may also be open, so the server
  must allow two concurrent connections for the same (user, device). Go allows this.
- The fetch pages with `SyncCursor` (limit 500) and acks `SERVER_DELIVERY` in chunks of 1000 on the same socket,
  then closes. Wakelock 3 s, fetch timeout 15 s.
- UnifiedPush registration is with `vapid = null`; only `endpoint.url` is reported as `address`.
- Push sending is not implemented server-side yet (gap G12).

---

## 8. Server status codes and error codes the client branches on

### 8.1 HTTP status (all paths)

| Status | Where | Client behaviour |
|---|---|---|
| 401 | any Bearer REST call; relay handshake | One forced token refresh and replay (REST). Forced refresh on the next connect (relay). |
| 401 | `v1/auth/challenge`, `v1/auth/token` | `AuthenticationException`; the relay backs off |
| 403 | `POST v1/account/delete/challenge`, `DELETE v1/account` | `NotPrimary` |
| 403, 410 | signed media download | Re-mint the URL once |
| 404 | `executeOrNull` callers: provisioning GET, usernames GET, keys GET, history GET, backup GET/HEAD | null / empty / unclaimed / absent |
| 404 | tus HEAD/PATCH | gone → restart the upload |
| 404, 503 | `DELETE v1/calls/rooms/{room}/participant` | swallowed |
| 404 | tus DELETE | success |
| 408, 429, ≥500 | `ApiException.retryable` | Caller retries; `Retry-After` honoured if present |
| 409 | tus PATCH | Reconcile via HEAD |
| 409 + `code = "username_taken"` | `PUT v1/account/username` | "taken" UI |
| 423 | `phone/verify`, passkey finish, `DELETE v1/account` | `RegistrationLockRequired` |
| 429 | `DELETE v1/account` | `RateLimited` |
| 460 | tus PATCH | Re-send the chunk |
| exact 200/201/204 | tus create (201), head (200), patch (204), sign (200) | **Any other 2xx is treated as an error** |
| 200 (headers only, flushed) | `POST /v1/relay/stream` | Opens the stream; any non-200 fails |
| 101 + subprotocol echo | `GET /v1/relay/ws` | Opens; a missing or different subprotocol fails |

### 8.2 JSON `code` strings the client inspects

| Code | Endpoint | Mapping |
|---|---|---|
| `BAD_URL` | `/v1/preview` (Go 400) | `INVALID_URL` |
| `NOT_HTML` | `/v1/preview` (Go 422) | `NOT_A_PAGE` |
| `BLOCKED_DESTINATION` | `/v1/preview` (Go 422) | `BLOCKED` |
| any other, or none | `/v1/preview` (Go `UPSTREAM` 502) | `UPSTREAM` |
| `username_taken` | `PUT v1/account/username` (409) | taken |

- Link-preview codes are **UPPERCASE**; the account codes are **snake_case**. Keep Go's exact strings.
- Every other `code` is carried in `ApiException.errorCode` for logs and UI, and is not branched on.
- Go's `auth.WriteServiceError` mapping:

  | Code | Status |
  |---|---|
  | `invalid` | 400 |
  | `bad_code` | 401 |
  | `unauthorized` | 401 |
  | `identity_mismatch` | 409 |
  | `registration_locked` | 423 |
  | `forbidden` | 403 |
  | `rate_limited` | 429 |
  | `otp_unavailable` | 503 |
  | `not_found` | 404 |
  | `conflict` | 409 |
  | `device_limit` | 409 |
  | `internal` | 500 |

  Rust should keep this table verbatim (contract 02).

### 8.3 Relay `ServerError.Code`

| Code | Value | Client behaviour |
|---|---|---|
| `CODE_UNSPECIFIED` | 0 | transient (outbox retry) |
| `BAD_FRAME` | 1 | **permanent** (outbox) |
| `UNAUTHORIZED` | 2 | not branched on. As an unsolicited frame it goes to `control`; the connection close that follows drives a reconnect, which then fails auth. |
| `RATE_LIMITED` | 3 | **breaker `trip(retry_after_ms)`** in `RelayClient.request`/`dispatch`; outbox retries after `retry_after_ms` |
| `UNKNOWN_RECIPIENT` | 4 | **permanent** (outbox) |
| `STALE_DEVICE_LIST` | 5 | transient (not specially handled) |
| `PAYLOAD_TOO_LARGE` | 6 | **permanent** (outbox). Go `maxCiphertext = 192<<10`. |
| `INTERNAL` | 7 | transient |
| `PREKEYS_EXHAUSTED` | 8 | transient (not used by the client; prekeys go over HTTP) |
| `MAILBOX_FULL` | 9 | outbox retries after `retry_after_ms` (the recipient's offline queue is full) |
| `SERVER_RESTARTING` | 10 | unsolicited before a shutdown close; reconnect after a random delay within `retry_after_ms` |

---

## 9. TURN, LiveKit, push, deep links

- **TURN credentials go over the relay, not HTTP.**
  - `TurnCredentialProvider` posts `CallSignal{call_id, turn_request = TurnCredentialsRequest{}}` with seq 0.
  - It waits up to `DEFAULT_TIMEOUT_MS = 4_000` for the first incoming `CallSignal` that `hasTurnCredentials()`.
    It does **not** match `call_id`.
  - **Expiry parsing.** The expiry is parsed from the username as `username.substringBefore(':').toLongOrNull()`
    (Unix seconds), falling back to `now + ttl_s`. The credentials are refreshed 5 minutes before expiry.
  - **Username format.** The Go format is `<expiry unix>:<ULID>`. **Keep the `<unix>:` prefix.**
  - **URIs.** `IceServerPlanner` derives `stun:host:3478`, `turn:host:3478?transport=udp`,
    `turn:host:3478?transport=tcp` and `turns:host:443?transport=tcp` from the hosts in `uris`. Any listed
    `turn:`/`turns:` URIs are kept and ordered UDP → TCP → TLS.
  - No reply within 4 s → STUN-only.
- **LiveKit group calls.** The grant comes from `POST v1/calls/rooms` (section 4.3). The client passes `url` and
  `token` to the LiveKit SDK. Go `TokenTTL = 6h`, `RoomTTL = 24h`.
- **Participant identity.** Lowercase hex of the 16-byte user id + `":"` + device id (`A/calls/CallParticipants.kt`).
  It must match the identity the server writes into the LiveKit token (Go `calls.Identity`).
- **Push kinds.** `"fcm"` and `"unifiedpush"` (`S/account/AccountPushEndpointRegistry.kt`). Any other kind is
  rejected by the server; the client never sends one.
- **App Links and WebAuthn** (`S/account/WebAuthnJson.kt`):
  - The RP id is `${rpId}` (dev `aether.local`). `pubKeyCredParams` are ES256 (-7) and EdDSA (-8).
  - `attestation = "none"`, `residentKey = "required"`, `userVerification = "required"`, `timeout = 120000`,
    RP name `"Aether"`.
  - Credential bytes are base64url without padding inside the WebAuthn JSON, and std padded base64 in the gateway
    JSON.
  - The server must accept an origin of `android:apk-key-hash:<b64url sha256 of the signing cert>` and require the
    UP and UV flags.
- **Not gateway traffic.** GIF search talks to a separate Tenor-v2-compatible proxy (`/v2/search`, `/v2/featured`;
  `M/sticker/GifSearchClient.kt`). Speech models download from alphacephei.com. Neither needs gateway routes.

---

## 10. Golden files and test vectors (shared with Go; reuse them in Rust tests)

| File | Purpose | Fingerprint |
|---|---|---|
| `/home/user/video-call/core/network/src/test/resources/zdict/go_frames_v1.bin` == `/home/user/video-call/backend/internal/codec/testdata/go_frames_v1.bin` | 11 (payload, frame) pairs, each uvarint-length-prefixed, produced by the Go codec; the client must decode every frame to its payload | sha256 `68e0522b74d4c51c79882444996f9ade6d6ef43dcd4c799254d3e264a162d2a4` |
| `chat_v1.zdict` (client `assets/zdict/chat_v1.zdict`, Go `backend/internal/codec/chat_v1.zdict`) | zstd dictionary v1 | sha256 `9727139e231459ecda8f5bd89282ac1abfc484cca9d699ebe5481cfc6ba8bb47` |
| `/home/user/video-call/core/network/src/test/resources/zdict/chat_bursts_v1.bin` | Realistic serialized `Content` bursts used for the 55% savings test | — |
| Hex frame in `ZstdDictionaryCompressorTest` | `11205145010058213f206866756e206c61730800e40503479e067c0d9fd9080a4000670c416001d6778e539c0a02` decodes to `good morning! did you get home safe? had so much fun last night 😂 see you soon` | — |
| Stream framing | A 300-byte frame has the prefix `00 00 01 2C` (Go `TestStreamFramingIsFourByteBigEndian`) | — |
| Device auth | user `01HZY3M8K4V6Q2W9R5T7X1C0BA`, device 2, nonce 32×`0x01`; fake signature 64×`0x05` → base64 `BQUF…` | — |

### 10.1 Client tests that pin server behaviour (one line each)

`core/network` (`/home/user/video-call/core/network/src/test/kotlin/com/aether/core/network/`):

`codec/WireFrameCodecTest`:
- `decodes golden frames produced by the Go relay codec`: every pair in `go_frames_v1.bin` decodes.
- `client frames round-trip and stats count raw versus wire bytes`: encode then decode is the identity.
- `length prefixed streams use a 4 byte big endian prefix and survive arbitrary chunking`: stream reader.
- `relay stream framing matches the gateway's relay_AppendFrame bytes`: byte-exact prefix.
- `corrupt frames surface as transport exceptions`: bad header, zstd or length.

`codec/ZstdDictionaryCompressorTest`:
- `short chat bursts save at least 55 percent versus raw protobuf`
- `payloads of 48 bytes or less are sent raw with a one byte header`
- `compressed frames carry codec and dictionary version in one header byte`: `0x11`.
- `incompressible ciphertext falls back to raw`
- `serialized Content bursts built on device round trip and shrink`
- `decodes frames produced by the Go relay`: the hex vector above.
- `rejects malformed frames`
- `enforces decoded size limit`: 4 MiB.
- `dictionary is loaded lazily and only once`

`relay/DeviceTokenAuthenticatorTest`:
- `signs the gateway's device auth message and caches the token until near expiry`: byte layout and the
  `expires_in - 60 s` cache window.
- `a persisted token survives a restart but never crosses registrations`

`http/AuthenticatedHttpTest`:
- `a 401 refreshes the token once and replays the request`
- `errors carry the backend code and retry-after`: JSON `code` and `Retry-After` seconds converted to ms.
- `executeOrNull maps only 404 to null`
- `the RTT probe hits healthz without caching`: `GET healthz`, `Cache-Control: no-store`.

`http/HttpStackTest`:
- `pin sets need a backup pin and valid sha256 digests`
- `matching primary or backup pin connects and returns the body`
- `mismatched pins are rejected but expired pin sets fall back to WebPKI`
- `oversized responses fail and request bodies are sent`: 8 MiB cap.
- `network config derives host and urls`

`transport/OkHttpWebSocketConnectorTest`:
- `binary frames round-trip with bearer auth and the relay subprotocol`
- `401 surfaces as unauthorized and a missing subprotocol is refused`

`transport/RelaySessionTest`:
- `requests are matched by ack_seq while unsolicited frames go to their logical stream`
- `a dropped connection fails pending requests with ConnectionLostException`
- `empty acknowledgement frames are not routed and post sends seq zero`

`transport/AetherTransportSocketTest`:
- `fast quic wins without starting the websocket`
- `slow quic is raced by the websocket after 1500 ms and the loser is cancelled`
- `quic that connects during the race still wins and the websocket is discarded`
- `quic failure falls back immediately and unauthorized is never masked`
- `both failing reports the last error and no primary uses the fallback only`

`relay/RelayClientTest`:
- `waits for a network, connects, and answers requests`
- `unacknowledged frames are resent exactly once on the next connection after a reset`
- `backoff waits are cut short by onAvailable and 401 forces a token refresh`
- `circuit opens after repeated failures instead of hammering the gateway`
- `losing the network closes a websocket-class connection and re-attaches on the new one`
- `a dispatched frame lost with its connection is resent when its handle is awaited`
- `post is fire and forget and reconnect re-attaches with a new connection`

`relay/NetworkMigrationTest`:
- `wifi lost mid-burst - unacked frames drain on cellular exactly once`
- `wifi joining while cellular stays up re-attaches the socket on wifi`
- `capability changes on the same network do not churn the connection`

`retry/BackoffAndBreakerTest`:
- `decorrelated jitter stays within 500ms and 60s, grows and resets`
- `jitter decorrelates clients`
- `breaker opens after the threshold, half-opens for one trial and doubles on failure`

`heartbeat/HeartbeatControllerTest`:
- `base intervals per transport profile and doze`
- `pings only when idle and stretches with the profile`
- `missing pong declares the connection dead`
- `nat prober shortens after idle deaths and grows back cautiously`
- `connection loss while idle on a live network teaches the prober`

`preview/LinkPreviewClientTest`:
- `fetches through the proxy and caches per URL`
- `survival 2G waits for a tap and offline never fetches`
- `server errors and bad links map to reasons`: the UPPERCASE codes.

`core/sync` (`/home/user/video-call/core/sync/src/test/kotlin/com/aether/core/sync/`):

`account/HttpAccountApiTest`:
- `startPhone posts the number anonymously and returns the session`
- `anonymous failures carry the error code and retry-after in millis`
- `anonymous failures with a non-json body have no error code`
- `malformed success bodies become IOException`
- `verifyPhone sends the key material and the registration lock`
- `verifyPhone omits the lock when none is given and maps 423`
- `passkey registration round trip decodes both base64 flavours`
- `passkey login round trip`
- `listDevices maps the registry and flags this device`
- `removeDevice, push endpoint and registration lock hit the right verbs`
- `authenticated calls refresh the token once on 401`
- `passkey management endpoints`
- `mintLinkCode and putProvisioning`
- `takeProvisioning is anonymous and maps 404 to null`
- `linkWithCode registers a companion with an optional encrypted name`

`account/UsernameApiTest`:
- `claim sends the handle and returns the server's normalized form`
- `a taken handle surfaces as 409 username_taken`
- `lookup returns the owner id and maps 404 to unclaimed`
- `release deletes the claim`

`account/AccountPushEndpointRegistryTest`:
- `nothing is published before registration`
- `registrations publish the wire kind and null withdraws`

`account/AccountDeletionTest`:
- `the API fetches a challenge and sends the signed proof with the lock token`
- `without a lock token the field is omitted and errors keep the gateway code`
- `deleting signs the challenge with the device key, forgets the account and wipes local data`
- `a registration lock or throttle answer keeps the account and the data`
- `network failures are thrown so the caller can retry`
- `a companion device cannot delete the account`

`calls/GroupCallRoomsTest`:
- `room ids are deterministic per group`
- `join posts the derived room and returns the grant`
- `join rejects malformed grants and foreign rooms`
- `leave tolerates missing rooms and an unavailable broker`

`discovery/HttpDiscoveryApiTest`:
- `sends buckets and points and decodes evaluations and entries`
- `a reply that does not answer every query is rejected`

`history/HttpHistoryRelayTest`:
- `chunks and the manifest round trip under the transfer path`

`prekey/HttpPreKeyServerApiTest`:
- `uploads are chunked to the server limit and carry the Ed25519 identity`
- `status reads counts and remembers the uploaded signed prekey`
- `401 refreshes the token once, 404 bundle fetch is empty, other errors are typed`

`prekey/ServerBundleSessionTest`:
- `a bundle in the server format establishes a PQXDH session both sides agree on`
- `a spliced agreement key or missing PQ prekey is unusable`

`engine/SyncEngineTest`:
- `tenThousandMessagesStreamInBatchesOfAHundredOffTheMainThread`
- `redeliveriesAreDeduplicatedAndStillAcknowledged`
- `catchUpPagesFromTheStoredCursorUntilNoMore`

`outbox/OutboxProcessorTest`:
- `messageIsPersistedBeforeSendingAndAcknowledgedOnce`
- `backlogIsSealedAsOneBurstInUlidOrder`
- `burstsSplitOnRecipientChange`
- `transientFailureRetriesWithTheSameEnvelopeId`
- `rateLimitHonoursRetryAfterAndPermanentErrorsFailTheBubble`
- `missingSessionsAreRequestedAndTheRowWaits`
- `operationsAreIdempotentAndReceiptsWaitForTheBatchWindow`
- `inFlightRowsFromACrashedProcessAreResent`

`core/media` (`/home/user/video-call/core/media/src/test/kotlin/com/aether/core/media/`):

Test double: `testing/FakeMediaServer.kt` is the client's model of the tus server. It is a useful spec of what the
client expects.

`transfer/ResumableMediaUploaderTest`:
- `uploadsEveryChunkAsOneExact64KiBPatch`
- `abortMidUploadThenResumesFromExactLastAckedChunk`
- `chunkStoredButAckLostIsNotResent`
- `checksumMismatchRetriesOnlyThatChunk`
- `expiredSessionRestartsCleanly`
- `identicalPlaintextIsDeduplicatedWithoutSendingBytes`
- `emptyFileUploadsOneTagOnlyChunk`: a 16-byte upload, so `Upload-Length: 16` must be accepted.

`profile/EncryptedBlobUploaderTest`:
- `a two-chunk avatar is stored as ciphertext that decrypts with the returned key`
- `oversized blobs are refused before anything is sent`

`core/crypto` (`/home/user/video-call/core/crypto/src/test/kotlin/com/aether/core/crypto/discovery/DiscoveryOprfTest.kt`):
- `hash to curve and bucket match the gateway`
- `a blinded evaluation unblinds to the gateway's stored tag`
- `blinding hides the number and differs on every query`
- `different numbers yield different tags`
- `malformed evaluations are rejected`

---

## 11. Gotchas: subtle server behaviour the client depends on

### Relay reply semantics

1. **The SyncCursor reply must not carry `ack_seq`.** Send deliveries, then `sync`, then an empty frame with
   `ack_seq`, in that order. Otherwise `SyncEngine.catchUp` times out (60 s) on every reconnect and push wake.
2. **Pong and its `ack_seq` must be in one frame.** Otherwise the heartbeat declares the connection dead, and the
   QUIC migration probe re-attaches.
3. **Only one frame per request may carry the request's `ack_seq`, and never a `deliver` frame.** A matched frame
   is swallowed as the reply and not routed.
4. **`seq = 0` frames (presence, call signals) get no acknowledgement.** The TURN reply is an unsolicited `call`
   frame without `ack_seq`.
5. **An empty frame without a matching `ack_seq` is dropped.** It carries no information for the client.

### Relay connection handling

6. **The stream endpoint must flush `200` response headers before reading or writing any frame.** The client waits
   for headers before it considers the stream open.
7. **The WebSocket must echo exactly `Sec-WebSocket-Protocol: aether.relay.v1`, and must not enable
   `permessage-deflate`.**
8. **An orderly close (WS 1000, or a clean stream end) means immediate reconnect with no backoff.** Reject
   connections with HTTP errors or non-1000 close codes, never with a clean close, or clients spin.
9. **Expect connections that are cancelled right after the handshake** (the QUIC/WebSocket race loser), and a
   second concurrent connection per device (push wake). Mailbox entries are deleted only on `SERVER_DELIVERY` acks.

### Envelopes and outbox

10. **Server-filled fields and dedup.**
    - The server fills `sender_user`/`sender_device`/`server_ts` on every delivered envelope. The receiver requires
      `sender_user` to be 16 bytes and `sender_device` to be in 1..255, or it drops the envelope.
    - Dedup is keyed on (recipient user, device, message id).
    - Retries and fan-out chunks reuse ids and still expect a `receipt`.
11. **Only `BAD_FRAME`, `UNKNOWN_RECIPIENT` and `PAYLOAD_TOO_LARGE` fail a message permanently.** Any new code is
    treated as transient and retried forever.
    - `RATE_LIMITED` must carry `retry_after_ms`. The breaker clamps it to 30 s..5 min, so a small value still
      stops the whole relay connect loop for at least 30 s.

### JSON

12. **Required JSON fields must always be present** (see the *req* markers in section 4). A missing field throws
    `SerializationException` → `IOException`. This includes token `expires_in`, challenge `nonce`, the keys count
    `one_time`/`pq`, the call grant `room`/`url`/`token`, and `Registered.user_id`/`device_id`.
13. **List fields must be `[]`, never `null`.** This covers `devices`, `passkeys`, `names`, `evaluated` and
    `entries`. In Rust, use `Vec` without `skip_serializing_if`, or default to an empty vec.
14. **Integers must be JSON integers**, and **timestamps must be RFC 3339 UTC `Z`** (`Instant.parse`).

### tus/media

15. **Exact status codes.** create 201, HEAD 200, PATCH 204, sign 200. The required headers are `Location` (create),
    `Upload-Offset` + `Upload-Length` (HEAD) and `Upload-Offset` (PATCH and 409).
16. **The `Location` last segment must be the media ULID**, and its origin must equal `apiBaseUrl` (scheme, host
    and port). Behind a reverse proxy, `PublicURL` must be the public origin, not the internal one.
17. **`expires_at` in the sign response is an integer of Unix seconds.** The URL may contain `&` literally or as
    `\u0026`.
18. **Ranged downloads should return 206 with exactly the requested length.** 403 or 410 trigger exactly one
    re-mint.
19. **The upload checksum is `sha256` with std base64.** A mismatch must answer **460**, not 400 or 409.

### Paths

20. **`/v1/keys/{user}/*` uses a literal `*`**, and must not be confused with a wildcard route or percent-decoding.
21. **History and provisioning path ids are base64url without padding.** Usernames are `URLEncoder`-encoded in the
    path (space is `+`, which in a path is a literal plus; usernames never contain spaces after normalisation).
22. **The link-preview query uses form encoding** (`+` is a space). Decode the query with form semantics.

### Status-code mappings

23. **404 is semantically meaningful** on `GET v1/provisioning/{id}` (not ready yet), `GET v1/usernames/{name}`
    (unclaimed), `GET /v1/keys/...` (no bundles), history GET, backup GET/HEAD, and call participant DELETE. Do not
    turn these into 400 or 410.
24. **`DELETE v1/account` must be idempotent** (204 when the account is already gone) and must accept a JSON body
    on DELETE.
25. **Link-preview error codes are UPPERCASE** (`BAD_URL`, `NOT_HTML`, `BLOCKED_DESTINATION`, `UPSTREAM`). Account
    codes are snake_case (`username_taken`).

### HTTP stack

26. **Never redirect.** Neither Cronet nor the app's media OkHttp client follows redirects. Do not normalise
    trailing slashes with a 3xx.
27. **Alt-Svc is the only way the dev client finds HTTP/3 on a non-443 port.** Keep `Alt-Svc: h3=":<port>";
    ma=2592000` on TCP responses. QUIC 0-RTT stays off.
28. **Content-Encoding.** Identity, gzip or br only.

### Auth and tokens

29. **Access token `expires_in` must be at least 61 s.** The client refreshes 60 s early.
30. **`Retry-After` is honoured if present** (integer seconds). Go never sends it today.
31. **The signed prekey is re-uploaded once per process start.** An identical SPK re-upload must be a 2xx.

---

## 12. Open questions for the port

- **Q1. `Retry-After`.** Should Rust add `Retry-After: <seconds>` on HTTP 429? The client already parses it, and it
  would improve backoff. Doing so is a deliberate divergence from Go; the bytes are otherwise compatible.
- **Q2. Graceful shutdown close code.** With 1000 the client reconnects instantly, which is harmless with more than
  one replica. On single-node deploys, 1001 (going away) or 1012 (service restart) would make clients back off
  (500 ms..60 s jitter) instead of hammering a restarting process.
- **Q3. Timestamp format.** Go emits the process-local zone (`time.Time` marshal). Rust should emit UTC `Z`.
  Confirm the store always returns UTC.
- **Q4. Backup name regex mismatch.** The client allows `.`/`..` segments that the server rejects with 400. This is
  harmless, because the client only ever uses `chunk/<hex>`, `manifest/<hex>` and `latest`, but the two
  definitions should agree.
- **Q5. `PublicURL` vs `apiBaseUrl`.** Media uploads silently fail if they differ (bearer not attached,
  `isUploadUrl` false). Consider deriving `Location` from the request's `Host` when `PublicURL` is unset.
- **Q6. Stale KDoc.** `FrameConnection.kt` and `CronetStreamConnector.kt` say "uvarint length prefix"; the
  implementation is a 4-byte big-endian prefix. This is a client documentation bug, not a wire question; it is
  listed so nobody "fixes" the server to match the comment.
- **Q7. Unsolicited `UNAUTHORIZED` frame.** The client does not branch on it. Rust should keep Go's sequence
  (error frame, then close) but must not rely on the client reacting to the frame itself.
