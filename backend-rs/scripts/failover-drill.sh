#!/usr/bin/env bash
# Kills the active gateway of a real pair and checks that the standby takes over by itself, with a witness.
# Needs `cargo build --release -p aether-server`, Go and openssl; uses ports 18451-18453 on loopback.
set -euo pipefail
root=$(cd "$(dirname "$0")/../.." && pwd)
bin=$root/backend-rs/target/release/aether-server
work=$(mktemp -d)
trap 'kill $(jobs -p) 2>/dev/null || true; rm -rf "$work"' EXIT

openssl req -x509 -newkey ec -pkeyopt ec_paramgen_curve:P-256 -nodes -days 2 -subj /CN=drill \
  -addext subjectAltName=IP:127.0.0.1 -addext basicConstraints=critical,CA:FALSE \
  -keyout "$work/key.pem" -out "$work/cert.pem" 2>/dev/null
export AETHER_TLS_CERT=$work/cert.pem AETHER_TLS_KEY=$work/key.pem AETHER_REPLICATION_CA=$work/cert.pem
AETHER_REPLICATION_SECRET=$(openssl rand -base64 32)
export AETHER_REPLICATION_SECRET AETHER_DEV_OTP=123456 AETHER_DB_MIN_FREE_MIB=0

# start <name> <port> [VAR=value]... : runs in the background, pid in $!
start() {
  local name=$1 port=$2
  shift 2
  env AETHER_DATA_DIR="$work/$name" AETHER_HTTP_ADDR="127.0.0.1:$port" AETHER_PUBLIC_URL="https://127.0.0.1:$port" \
    "$@" "$bin" >>"$work/$name.log" 2>&1 &
}
code() { curl -sk -o /dev/null -w '%{http_code}' "https://127.0.0.1:$1/readyz" || true; }
await() { # <port> <status> <seconds>
  local i
  for ((i = 0; i < $3 * 5; i++)); do
    [[ $(code "$1") == "$2" ]] && return
    sleep 0.2
  done
  echo "port $1 never answered $2" >&2
  tail -n 20 "$work"/*.log >&2
  return 1
}
smoke() { (cd "$root/backend" && go run ./cmd/smoke -url "https://127.0.0.1:$1" -otp 123456 -insecure-loopback-tls) | tail -n 1; }
pair=(AETHER_WITNESS=https://127.0.0.1:18453)
a=("${pair[@]}" AETHER_REPLICATION_PEER=https://127.0.0.1:18452)
b=("${pair[@]}" AETHER_REPLICATION_PEER=https://127.0.0.1:18451 AETHER_ROLE=standby)

start witness 18453 AETHER_ROLE=witness
await 18453 200 10
start a 18451 "${a[@]}"
pid_a=$!
await 18451 200 20
start b 18452 "${b[@]}"
await 18452 503 10
smoke 18451
sleep 5 # the standby finishes its copy
kill -9 "$pid_a"
killed=$(date +%s)
await 18452 200 60
echo "the standby took over $(($(date +%s) - killed)) s after the active gateway was killed"
smoke 18452

start a 18451 "${a[@]}"
await 18451 503 30
grep -q 'this box becomes its standby' "$work/a.log"
echo "the old gateway came back as the standby"
