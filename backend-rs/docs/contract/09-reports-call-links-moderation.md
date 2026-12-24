# 09 — User reports, moderation actions and call links

These routes exist only in the Rust gateway. The JSON, authentication and error conventions of contract 05 §1 apply:
unknown fields are refused, bodies are at most 64 KiB, errors are `{"code","message"}`. Times are Unix milliseconds
unless a name ends in `_s` or the text says seconds.

## 1. Reporting a user: `POST /v1/reports` (bearer token)

Messages are end-to-end encrypted, so the server cannot see what is being reported. The app attaches the messages the
reporter chose to share, in plaintext, after telling them so.

```json
{
  "id": "01J…",
  "reported_user": "01J…",
  "reason": "spam",
  "context": "direct",
  "group_id": "01J…",
  "note": "optional free text",
  "messages": [{"id": "01J…", "sent_at": 1798394101000, "kind": "text", "text": "…"}]
}
```

| Field | Rule |
|---|---|
| `id` | Required ULID chosen by the app. Retrying with the same `id` is safe. |
| `reported_user` | Required ULID of an existing account, not the caller. |
| `reason` | Required: `spam`, `scam`, `harassment`, `hate`, `violence`, `sexual`, `child_safety`, `self_harm`, `impersonation`, `illegal`, `other`. |
| `context` | Required: `direct`, `group`, `channel`, `story`, `call`, `profile`. |
| `group_id` | Optional ULID of the group, community or channel. |
| `note` | Optional, at most 1000 characters. |
| `messages` | Optional, at most 5. `id` ULID and `sent_at` > 0 are required. `kind` is one of `text`, `image`, `video`, `voice_note`, `audio`, `file`, `sticker`, `video_circle`, `gif`, `location`, `contact`, `poll`, `story`, `other`. `text` is optional (body or caption), at most 2000 characters. Media itself is never attached. |

Answers: `201 {"id":"01J…","received_at":1798394101000}`, also for a retry that is still queued. Errors: 400 `invalid`;
404 `not_found` (no such account); 409 `conflict` (the `id` belongs to another account's report); 429 `rate_limited`
(20 reports per account per day); 503 `storage_full`.

Blocking is separate and stays on the phone: the app offers "Report and block" and does both.

## 2. Handing a report to the moderation service

With `AETHER_REPORT_WEBHOOK_URL` and `AETHER_REPORT_WEBHOOK_SECRET` (standard base64, at least 32 bytes) set, the
gateway POSTs each report:

```
POST <url>
Content-Type: application/json
X-Aether-Signature: <lower-case hex HMAC-SHA256(secret, raw body)>
```

The body is the §1 object plus `"reporter"` (ULID) and `"received_at"`. `group_id` is omitted when absent; `note` is
`""` and `messages` is `[]` when absent.

- Answer 2xx only once the report is stored: the gateway then deletes its copy.
- Answer 400 for a body that can never be accepted: the gateway drops that report and logs an error.
- Anything else is retried, with a delay growing from 5 s to 10 min. Delivery is at least once, so de-duplicate on `id`.
- The report is queued in the gateway's database, so it survives restarts and an unreachable service. A report that
  could not be delivered for 90 days is deleted, with an error in the log.
- The signature proves the gateway sent it. The message texts are what the reporter's app claims, not proof.
- The URL must be `https`, or `http` to a loopback address (`127.0.0.1`, `[::1]`) for a service on the same box. The
  same holds for `AETHER_OTP_WEBHOOK_URL`.

## 3. Moderation actions: `POST /v1/moderation/actions` (signed, no bearer token)

```json
{"user": "01J…", "action": "suspend", "until": 0, "issued_at": 1798394101000}
```

`X-Aether-Signature` is the §2 HMAC with the same secret over the raw body. `action` is `suspend` or `reinstate`;
`until` is the end of the suspension, 0 meaning until reinstated (it must be 0 for `reinstate`). `issued_at` must be
within 5 minutes of the gateway's clock and later than the last action applied to that user, which makes a captured
request useless.

Answers: 204; 400 `invalid`; 401 `unauthorized` (bad signature or stale `issued_at`); 404 `not_found` (no such
account); 409 `conflict` (not newer than the last action); 503 `moderation_unavailable` (no secret configured).

A suspended account's sessions close at once, its access tokens stop working (401), and signing in answers
403 `account_suspended`. Its data stays, and messages sent to it queue as for an offline phone.

## 4. Call links (bearer token; 503 `livekit_unavailable` without LiveKit)

The link a person shares is `https://{app link host}/call/{token}#{key}`. The app makes `key`: 32 random bytes in
unpadded base64url, from which the call's media key derives. It sits in the URL fragment, which browsers and the app
never send, so **the app must never send it to the gateway**. Anyone holding the whole link can join and decrypt.

| Route | Answer |
|---|---|
| `POST /v1/calls/links` with `{"video": true}` | `201` link |
| `GET /v1/calls/links` | `200 {"links": [link, …]}`: the caller's own, newest first |
| `GET /v1/calls/links/{token}` | `200` link: for the screen shown before joining |
| `POST /v1/calls/links/{token}/join` (no body) | `200` grant |
| `DELETE /v1/calls/links/{token}` | `204`; only its creator (others get 404) |

- **link**: `{"token":"…","video":true,"creator":"01J…","created_at":…,"expires_at":…,"participants":0}`. `token` is
  22 base64url characters (16 random bytes). `participants` counts the seats taken now.
- **grant**: exactly the grant of `POST /v1/calls/rooms/{room}/token` (contract 05 §4): `room`, `url`, `token` (the
  LiveKit token), `expires_at` (**seconds**), `participants`, `max_participants`. Leave with
  `DELETE /v1/calls/rooms/{room}/participant`.
- A link works for 90 days and any number of calls. Deleting it stops new joins; people already in the call stay.
- Errors: 404 `not_found` (unknown, expired or deleted); 409 `room_full`; 409 `too_many_links` (100 live links per
  account); 503 `storage_full`.
