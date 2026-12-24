#!/usr/bin/env bash
# Saves a test device's log, native crash traces (tombstones) and ANR traces: scripts/collect_device_logs.sh <serial> <directory>
# Needs a device that allows `adb root` for the traces, such as a google_apis emulator. Never fails, so that it cannot
# hide the result of the tests it follows.
set -uo pipefail
[[ $# -eq 2 ]] || { echo "usage: $0 <serial> <directory>" >&2; exit 2; }
serial=$1
out="$2/$serial"
mkdir -p "$out"
timeout 60 adb -s "$serial" logcat -d -b main,system,crash > "$out/logcat.txt" || echo "no log from $serial" >&2
timeout 60 adb -s "$serial" root > /dev/null && timeout 60 adb -s "$serial" wait-for-device
for traces in tombstones anr; do
  timeout 60 adb -s "$serial" pull "/data/$traces" "$out/" > /dev/null || echo "no $traces from $serial" >&2
done
exit 0
