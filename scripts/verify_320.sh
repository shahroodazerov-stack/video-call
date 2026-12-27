#!/usr/bin/env bash
set -euo pipefail
cd "$(dirname "$0")/.."
sha256sum -c tools/320bps/contract.sha256
case "${1:-}" in
  doctor) for tool in java adb emulator cargo go python3; do command -v "$tool" || echo "missing $tool"; done ;;
  quick) python3 -m unittest discover -s tools/320bps -v ;;
  calibrate) python3 tools/320bps/link.py ;;
  verify) python3 tools/320bps/verify.py "$2" "$(git rev-parse HEAD)" ;;
  *) echo "usage: bash scripts/verify_320.sh doctor|quick|calibrate|verify [manifest.json]" >&2; exit 2 ;;
esac
