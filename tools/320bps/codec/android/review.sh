#!/usr/bin/env bash
set -euo pipefail
[[ "${GITHUB_ACTIONS:-}" == true && "${S320_DISPOSABLE:-}" == yes ]]
phone=$1
language=$2
app=com.aether.messenger.debug
device() { adb -s "$phone" "$@"; }
[[ "$(device shell getprop ro.kernel.qemu | tr -d '\r')" == 1 ]]
restore() {
  device shell cmd connectivity airplane-mode disable
  device shell svc wifi enable
  device shell svc data enable
}
trap restore EXIT
device shell cmd connectivity airplane-mode enable
device shell svc wifi disable
device shell svc data disable
device shell run-as "$app" mkdir -p files
(cd fixture && tar -cf - media/models/vosk-model-small-"$language"* "$language-quiet.ogg") |
  device shell -T run-as "$app" tar -C files -xf -
timeout 240 adb -s "$phone" shell am instrument -w -e language "$language" -e class com.aether.app.e2e.ReviewSpeechTest \
  "$app.test/androidx.test.runner.AndroidJUnitRunner" | grep -F 'OK (1 test)'
