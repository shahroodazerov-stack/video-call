#!/usr/bin/env bash
set -euo pipefail
cd "$(dirname "$0")/.."
sha256sum -c tools/320bps/contract.sha256
case "${1:-}" in
  doctor) for tool in java adb emulator cargo go python3; do command -v "$tool" || echo "missing $tool"; done ;;
  quick) python3 -m unittest discover -s tools/320bps -v ;;
  calibrate) python3 tools/320bps/calibrate.py ;;
  voice) python3 tools/320bps/voice.py ;;
  audit-pair) shift; python3 tools/320bps/audit_pair.py "$@" ;;
  score) python3 tools/320bps/score.py "${2:?artifact directory}" "${3:-$(git rev-parse HEAD)}" ;;
  paired)
    [[ "${GITHUB_ACTIONS:-}" == true && "${S320_DISPOSABLE:-}" == yes ]] || { echo 'requires the disposable emulator job' >&2; exit 2; }
    for phone in emulator-5554 emulator-5556; do
      [[ "$(adb -s "$phone" shell getprop ro.kernel.qemu | tr -d '\r')" == 1 ]] || exit 2
    done
    bash scripts/run_two_phones.sh emulator-5554 emulator-5556 ;;
  bundle) python3 tools/320bps/bundle.py "$2" "$3" "$(git rev-parse HEAD)" ;;
  verify) python3 tools/320bps/verify.py "$2" "$(git rev-parse HEAD)" ;;
  *) echo "usage: bash scripts/verify_320.sh doctor|quick|calibrate|voice|paired|score|audit-pair|bundle|verify [manifest.json]" >&2; exit 2 ;;
esac
