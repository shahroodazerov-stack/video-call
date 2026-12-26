# Aether Go services

`backend-rs` is the production gateway: everything a phone talks to. This module holds the services beside it, the
reference gateway (`cmd/gateway`, used by the Docker stack) and the test tools (`cmd/smoke`, `cmd/chaos`, `cmd/loadgen`).

**The Go gateway is not supported for real users.** It has no wake-up push, sealed-sender certificates, key
transparency, user reports or call links. Run `backend-rs` for anything a person relies on.

| Service | Receives | Does |
|---|---|---|
| `cmd/sms` | `POST /otp` from the gateway's one-time-code webhook | sends the code through Twilio |
| `cmd/moderation` | `POST /reports` from the gateway's report webhook | keeps user reports; a moderator lists them and suspends or reinstates accounts |

Both check an HMAC-SHA256 signature on every request, answer `GET /healthz`, and serve plain HTTP only on a loopback
address. To run one on another machine, give it a certificate that a public authority issued: `AETHER_SMS_TLS_CERT` and
`AETHER_SMS_TLS_KEY`, or `AETHER_MODERATION_TLS_CERT` and `AETHER_MODERATION_TLS_KEY`. Restart it after a renewal.

## Install

```
CGO_ENABLED=0 go build -trimpath -o bin/ ./cmd/sms ./cmd/moderation
install -m 0755 bin/sms /usr/local/bin/aether-sms
install -m 0755 bin/moderation /usr/local/bin/aether-moderation
install -m 0644 deploy/aether-sms.service deploy/aether-moderation.service /etc/systemd/system/
install -m 0600 /dev/null /etc/aether/sms.env          # then fill in the variables below
install -m 0600 /dev/null /etc/aether/moderation.env
systemctl daemon-reload && systemctl enable --now aether-sms aether-moderation
```

Make each shared secret with `openssl rand -base64 32` and give the gateway the same value.

## SMS sender

| Variable | Notes |
|---|---|
| `AETHER_OTP_WEBHOOK_SECRET` | Same value as the gateway's. |
| `TWILIO_ACCOUNT_SID`, `TWILIO_API_KEY`, `TWILIO_API_SECRET` | An API key, not the account's auth token, so that it can be revoked alone. |
| `AETHER_SMS_FROM` | A Twilio number, short code, alphanumeric sender or Messaging Service SID (`MG…`). |
| `AETHER_SMS_ADDR` | Default `127.0.0.1:8091`. |

On the gateway, set `AETHER_OTP_WEBHOOK_URL=http://127.0.0.1:8091/otp`. In Twilio, allow only the countries you serve
(Messaging geographic permissions): it is the main protection against SMS fraud, next to the gateway's hourly limits.
Neither numbers nor codes are logged; a refusal is logged with Twilio's error code.

## Moderation

| Variable | Notes |
|---|---|
| `AETHER_REPORT_WEBHOOK_SECRET` | Same value as the gateway's. It also signs suspensions. |
| `AETHER_MODERATION_DIR` | Where reports are kept: `/var/lib/aether-moderation` with the systemd unit. Back it up. |
| `AETHER_GATEWAY_URL` | The gateway's public URL, for suspensions. |
| `AETHER_MODERATION_RETENTION` | How long closed reports are kept, default `2160h` (90 days). |
| `AETHER_MODERATION_ADDR` | Default `127.0.0.1:8092`. |

On the gateway, set `AETHER_REPORT_WEBHOOK_URL=http://127.0.0.1:8092/reports`. Moderators work on the server:

```
sudo sh -c 'set -a; . /etc/aether/moderation.env; aether-moderation list'
sudo sh -c 'set -a; . /etc/aether/moderation.env; aether-moderation show REPORT'
sudo sh -c 'set -a; . /etc/aether/moderation.env; aether-moderation suspend -days 7 -note "spam" REPORT'
```

`dismiss REPORT` closes a report without action and `reinstate USER` lifts a suspension. Every decision is appended to
`decisions.jsonl` with the moderator's login name. Child safety reports are listed first and are never deleted
automatically: the law may require you to report them and to keep them. Get legal advice for the countries you serve.
