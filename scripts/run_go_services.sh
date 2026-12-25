#!/usr/bin/env bash
# The Go services beside the production gateway (backend-rs): a user report travels to the moderation service and a
# suspension travels back, and a one-time code reaches the SMS sender. Nothing is sent to Twilio.
#
#   (cd backend-rs && cargo build --release -p aether-server)
#   scripts/run_go_services.sh
#
# Everything runs on loopback in a temporary directory with secrets made up for this run.
set -euo pipefail
root="$(git rev-parse --show-toplevel)"
server="${AETHER_SERVER_BIN:-$root/backend-rs/target/release/aether-server}"
work="$(mktemp -d)"
url=https://127.0.0.1:18443
pids=()
finish() {
  local code=$?
  for pid in "${pids[@]}"; do kill "$pid" 2>/dev/null || true; done
  if [[ $code -eq 0 ]]; then
    echo "RESULT: PASS"
  else
    tail -n 30 "$work"/*.log
    echo "RESULT: FAIL"
  fi
  rm -rf "$work"
  exit "$code"
}
trap finish EXIT
fail() { echo "$*" >&2; exit 1; }
# until_ok <command...>: waits up to 15 s for the command to succeed.
until_ok() { for _ in $(seq 1 75); do "$@" > /dev/null 2>&1 && return; sleep 0.2; done; fail "timed out: $*"; }

(cd "$root/backend" && go build -o "$work/bin/" ./cmd/sms ./cmd/moderation ./cmd/smoke)
openssl req -x509 -newkey ec -pkeyopt ec_paramgen_curve:P-256 -nodes -days 1 -subj /CN=127.0.0.1 \
  -addext subjectAltName=IP:127.0.0.1 -keyout "$work/key.pem" -out "$work/cert.pem" 2>/dev/null

AETHER_OTP_WEBHOOK_SECRET="$(openssl rand -base64 32)"
AETHER_REPORT_WEBHOOK_SECRET="$(openssl rand -base64 32)"
export AETHER_OTP_WEBHOOK_SECRET AETHER_REPORT_WEBHOOK_SECRET
export AETHER_MODERATION_DIR="$work/reports" AETHER_MODERATION_ADDR=127.0.0.1:18092 AETHER_GATEWAY_URL="$url"

# gateway [NAME=value...]
gateway() {
  env AETHER_HTTP_ADDR=127.0.0.1:18443 AETHER_PUBLIC_URL="$url" AETHER_DATA_DIR="$work/data" \
    AETHER_TLS_CERT="$work/cert.pem" AETHER_TLS_KEY="$work/key.pem" "$@" "$server" >> "$work/gateway.log" 2>&1 &
  pids+=($!)
  until_ok curl -sf --cacert "$work/cert.pem" "$url/healthz"
}

# ---- reports ----
"$work/bin/moderation" serve > "$work/moderation.log" 2>&1 &
pids+=($!)
gateway AETHER_DEV_OTP=246810 AETHER_REPORT_WEBHOOK_URL=http://127.0.0.1:18092/reports
"$work/bin/smoke" -url "$url" -otp 246810 -insecure-loopback-tls | tee "$work/smoke.txt"
report="$(sed -n 's/^PASS report a user .* report \([0-9A-Z]\{26\}\) accepted$/\1/p' "$work/smoke.txt")"
[[ -n "$report" ]] || fail "the gateway did not take the report"
until_ok "$work/bin/moderation" show "$report"
SSL_CERT_FILE="$work/cert.pem" "$work/bin/moderation" suspend -days 1 "$report"
"$work/bin/moderation" list | grep -qx '0 open' || fail "the report is still open"
kill "${pids[1]}" && wait "${pids[1]}" || true

# ---- one-time codes ----
# The proxy setting keeps the sender from reaching Twilio: getting as far as that attempt means it accepted the request.
HTTPS_PROXY=http://127.0.0.1:9 TWILIO_ACCOUNT_SID=none TWILIO_API_KEY=none TWILIO_API_SECRET=none AETHER_SMS_FROM=+15005550006 \
  AETHER_SMS_ADDR=127.0.0.1:18091 "$work/bin/sms" > "$work/sms.log" 2>&1 &
pids+=($!)
until_ok curl -sf http://127.0.0.1:18091/healthz
gateway AETHER_OTP_WEBHOOK_URL=http://127.0.0.1:18091/otp
curl -s --cacert "$work/cert.pem" -H 'Content-Type: application/json' -d '{"phone":"+12025550143"}' "$url/v1/auth/phone/start"
echo
grep -q 'code not sent.*proxyconnect' "$work/sms.log" || fail "the code did not reach the SMS sender"
