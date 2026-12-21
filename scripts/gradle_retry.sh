#!/usr/bin/env bash
# Runs ./gradlew with the given arguments and retries it, up to three attempts in all, when the failure was only a
# dependency download (Maven Central and Google's repository answer CI bursts with 429 Too Many Requests). Any other
# failure ends at once with Gradle's exit code, so a failing test or check is never run twice.
#
#   scripts/gradle_retry.sh testDebugUnitTest --continue
set -uo pipefail

log="$(mktemp)"
trap 'rm -f "$log"' EXIT
attempts=3
for attempt in $(seq 1 "$attempts"); do
  ./gradlew "$@" 2>&1 | tee "$log"
  status=${PIPESTATUS[0]}
  [ "$status" -eq 0 ] && exit 0
  if ! grep -Eq "Could not (download|GET|HEAD) |Could not resolve all (files|dependencies) for configuration" "$log"; then
    exit "$status"
  fi
  [ "$attempt" -eq "$attempts" ] && exit "$status"
  echo "::warning::dependency download failed (attempt $attempt of $attempts); retrying in $((attempt * 60)) s"
  sleep $((attempt * 60))
done
