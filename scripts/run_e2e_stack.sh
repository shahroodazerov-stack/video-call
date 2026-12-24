#!/usr/bin/env bash
# Phase 195: bring up the complete companion backend (PostgreSQL, Redis, MinIO, Coturn, LiveKit, gateway) with
# docker compose, check that every migration was applied, then run the multi-client smoke test
# (backend/cmd/smoke: registration, device auth, prekeys, E2EE relay messaging, chunked/resumed media, TURN,
# call signalling, SFU room grant) and print a pass/fail summary.
#
#   scripts/run_e2e_stack.sh            # up, smoke, down (volumes removed)
#   KEEP_STACK=1 scripts/run_e2e_stack.sh   # leave the stack running afterwards
#   AETHER_E2E_NO_BUILD=1 ...           # reuse an existing aether/gateway:dev image instead of building it
#
# Every credential is a throwaway generated for this run; nothing is read from or written to the repository.
set -euo pipefail
root="$(git rev-parse --show-toplevel)"
cd "$root/backend"

export COMPOSE_PROJECT_NAME="${COMPOSE_PROJECT_NAME:-aether-e2e}"
export AETHER_DEV_OTP="${AETHER_DEV_OTP:-$(printf '%06d' $((RANDOM * RANDOM % 1000000)))}"
export AETHER_TURN_SECRET="${AETHER_TURN_SECRET:-$(openssl rand -hex 24)}"
export AETHER_LIVEKIT_API_SECRET="${AETHER_LIVEKIT_API_SECRET:-$(openssl rand -hex 24)}"
export AETHER_PG_PASSWORD="${AETHER_PG_PASSWORD:-$(openssl rand -hex 16)}"
export AETHER_S3_SECRET_KEY="${AETHER_S3_SECRET_KEY:-$(openssl rand -hex 16)}"
# 443 may be taken on the machine that runs this.
export AETHER_TURN_TLS_PORT="${AETHER_TURN_TLS_PORT:-5349}"
gateway="${AETHER_SMOKE_URL:-https://localhost:8443}"
ready_timeout="${READY_TIMEOUT_S:-240}"

results=()
record() { results+=("$(printf '%-4s %s' "$1" "$2")"); }
summary() {
  echo
  echo "==== e2e stack summary ===="
  printf '%s\n' "${results[@]}"
}
teardown() {
  local code=$?
  if [[ $code -ne 0 ]]; then
    docker compose logs --no-color --tail=80 gateway 2>/dev/null || true
  fi
  summary
  if [[ "${KEEP_STACK:-0}" != "1" ]]; then
    docker compose down -v --remove-orphans >/dev/null 2>&1 || true
  fi
  if [[ $code -eq 0 ]]; then echo "RESULT: PASS"; else echo "RESULT: FAIL"; fi
  exit $code
}
trap teardown EXIT

docker compose config -q
if [[ "${AETHER_E2E_NO_BUILD:-0}" == "1" ]]; then docker compose up -d --no-build; else docker compose up -d --build; fi
record PASS "docker compose up (postgres, redis, minio, coturn, livekit, gateway)"

deadline=$((SECONDS + ready_timeout))
until curl -ksf "$gateway/readyz" >/dev/null; do
  if (( SECONDS > deadline )); then record FAIL "gateway /readyz within ${ready_timeout}s"; exit 1; fi
  sleep 3
done
record PASS "gateway ready (postgres, redis and minio checks green)"

expected=$(find migrations -name '[0-9][0-9][0-9][0-9]_*.sql' | wc -l | tr -d ' ')
applied=$(docker compose exec -T postgres sh -c 'psql -tA -U "$POSTGRES_USER" -d "$POSTGRES_DB" -c "SELECT count(*) FROM schema_migrations"')
if [[ "$applied" != "$expected" ]]; then record FAIL "migrations applied: $applied of $expected"; exit 1; fi
record PASS "database migrations applied: $applied of $expected"

if ! curl -sf http://localhost:7880 >/dev/null; then record FAIL "livekit http on :7880"; exit 1; fi
record PASS "livekit SFU answering on :7880"
if ! timeout 5 bash -c 'exec 3<>/dev/tcp/127.0.0.1/3478'; then record FAIL "coturn listening on :3478/tcp"; exit 1; fi
record PASS "coturn listening on :3478"

if go run ./cmd/smoke -url "$gateway" -otp "$AETHER_DEV_OTP" -insecure-loopback-tls -require-turn -require-sfu; then
  record PASS "multi-client smoke (E2EE messaging, chunked media, call signalling)"
else
  record FAIL "multi-client smoke (see table above)"
  exit 1
fi
