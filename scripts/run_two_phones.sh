#!/usr/bin/env bash
# Two phones against the production gateway (backend-rs): sign-up, texting with ticks, calls both ways, a video
# call on a bad connection, a message and a call while one app is not running, a move to a new phone with a backup, a group, a photo and a
# linked device. The phones are two booted emulators or rooted test devices with Google APIs; the app and its test APK
# are the debug builds.
#
#   ./gradlew :app:assembleDebug :app:assembleDebugAndroidTest
#   (cd backend-rs && cargo build --release -p aether-server)
#   LIVEKIT_SERVER=path/to/livekit-server scripts/run_two_phones.sh emulator-5554 emulator-5556
#
# Also needs socat, which puts TLS in front of LiveKit: the app does not talk to anything without it.
# The gateway runs in a temporary directory with credentials made up for this run. Its certificate authority is
# installed on the two devices, which only debug builds of the app trust.
set -euo pipefail
[[ $# -eq 2 ]] || { echo "usage: $0 <serial> <serial>" >&2; exit 2; }
anna=$1
ben=$2
root="$(git rev-parse --show-toplevel)"
server="${AETHER_SERVER_BIN:-$root/backend-rs/target/release/aether-server}"
app="com.aether.messenger.debug"
work="$(mktemp -d)"
logs="${TWO_PHONES_LOGS:-$work/logs}"
mkdir -p "$logs" "$work/data"
if [[ "${S320_DISPOSABLE:-}" == yes && "${GITHUB_ACTIONS:-}" == true ]]; then
  export S320_OBSERVER="$work/mailbox.sock"
fi

livekit="${LIVEKIT_SERVER:-livekit-server}"
gateway_pid=""
livekit_pid=""
proxy_pid=""
udp_pid=""
finish() {
  local code=$?
  if [[ $code -ne 0 && "${S320_DISPOSABLE:-}" == yes ]]; then
    for phone in "$anna" "$ben"; do
      adb -s "$phone" shell dumpsys window windows | grep -E 'mCurrentFocus|mFocusedApp' | cut -c1-160 || true
      adb -s "$phone" shell cat "/data/data/$app/files/s320-window" 2>/dev/null | tr -cd 'a-zA-Z0-9._' || true
      echo
    done
  fi
  if [[ "${TOR:-}" == 1 ]]; then
    for phone in "$anna" "$ben"; do
      adb -s "$phone" shell cat "/data/data/$app/files/tor.log" > "$logs/tor-$phone.log" 2>/dev/null || true
    done
    cp "$work/tor/onion.log" "$logs/tor-onion.log" 2>/dev/null || true
  fi
  [[ "${TOR:-}" != 1 ]] || bash "$root/scripts/tor_test_net.sh" stop "$work/tor"
  for pid in "$gateway_pid" "$livekit_pid" "$proxy_pid" "$udp_pid"; do [[ -n "$pid" ]] && kill "$pid" 2>/dev/null || true; done
  for phone in "$anna" "$ben"; do "$root/scripts/collect_device_logs.sh" "$phone" "$logs"; done
  if [[ $code -eq 0 ]]; then echo "RESULT: PASS"; else echo "RESULT: FAIL (logs in $logs)"; fi
  exit "$code"
}
trap finish EXIT

# ---- gateway ----
code="$(printf '%06d' $((RANDOM * RANDOM % 1000000)))"
if [[ "${LAPTOP:-}" == 1 ]]; then
  # The server as it runs on someone's own laptop: its own certificate that the app pins from the connection code, the
  # access key, and calls relayed through the same port. No certificate authority or separate TURN port; the gateway
  # starts LiveKit itself.
  AETHER_HTTP_ADDR=0.0.0.0:8443 AETHER_METRICS_ADDR=127.0.0.1:9464 AETHER_DATA_DIR="$work/data" AETHER_PRIVATE=true \
    AETHER_DASHBOARD_OPEN=false AETHER_DEV_OTP="$code" AETHER_LIVEKIT_SERVER="$(command -v "$livekit")" \
    "$server" --no-host-setup > "$logs/gateway.log" 2>&1 &
  gateway_pid=$!
  server_code=""
  for _ in $(seq 1 50); do
    server_code="$(curl -sf http://127.0.0.1:9464/api/dashboard |
      python3 -c 'import sys, json; print(json.load(sys.stdin)["connect_code"] or "")')" && [[ -n "$server_code" ]] && break
    sleep 0.2
  done
  [[ -n "$server_code" ]] || { tail -40 "$logs/gateway.log"; exit 1; }
  # An emulator reaches this machine at 10.0.2.2, whatever its own addresses are.
  server_code="${server_code%/*}/10.0.2.2:8443"
  if [[ "${TOR:-}" == 1 ]]; then
    # Maximum privacy: the gateway is an onion service on a private Tor network of this machine.
    # Phones dial the gateway's own address on a port of its own, through a forwarder that logs each connection.
    # Tor reaches the gateway beside it, so every line of that log is a direct connection.
    socat -d -d TCP-LISTEN:8445,fork,reuseaddr TCP:127.0.0.1:8443 2>> "$logs/direct.log" &
    proxy_pid=$!
    # The same for datagrams: a call or a QUIC request straight to the gateway.
    socat -d -d UDP-LISTEN:8445,fork,reuseaddr UDP:127.0.0.1:8443 2>> "$logs/direct.log" &
    udp_pid=$!
    server_code="${server_code%:8443}:8445"
    bash "$root/scripts/tor_test_net.sh" start "$work/tor" 8445 8443
    server_code="$server_code,$(cat "$work/tor/onion"):8445"
  fi
else
host_ip="$(hostname -I | awk '{print $1}')"
openssl req -x509 -newkey ec -pkeyopt ec_paramgen_curve:P-256 -nodes -days 2 -subj "/CN=Aether two-phone test CA" \
  -addext "basicConstraints=critical,CA:TRUE" -keyout "$work/ca.key" -out "$work/ca.pem" 2>/dev/null
openssl req -newkey ec -pkeyopt ec_paramgen_curve:P-256 -nodes -subj "/CN=10.0.2.2" -keyout "$work/key.pem" -out "$work/csr.pem" 2>/dev/null
printf 'subjectAltName=IP:10.0.2.2,IP:127.0.0.1\nbasicConstraints=CA:FALSE\nextendedKeyUsage=serverAuth\n' > "$work/ext"
openssl x509 -req -in "$work/csr.pem" -CA "$work/ca.pem" -CAkey "$work/ca.key" -CAcreateserial -days 2 -extfile "$work/ext" \
  -out "$work/leaf.pem" 2>/dev/null
cat "$work/leaf.pem" "$work/ca.pem" > "$work/chain.pem"
gateway_chain="$work/chain.pem"
if [[ "${S320_DISPOSABLE:-}" == yes && "${GITHUB_ACTIONS:-}" == true ]]; then
  # Both endpoints already trust this root directly. There are no intermediates.
  # Keep the full historical control unchanged and verify the same two names.
  openssl verify -CAfile "$work/ca.pem" -purpose sslserver -verify_ip 10.0.2.2 "$work/leaf.pem"
  openssl verify -CAfile "$work/ca.pem" -purpose sslserver -verify_ip 127.0.0.1 "$work/leaf.pem"
  gateway_chain="$work/leaf.pem"
  export S320_GATEWAY_CHAIN=direct_leaf
  echo "Omitted trust anchor DER bytes: $(openssl x509 -in "$work/ca.pem" -outform DER | wc -c)"
fi

livekit_key="$(openssl rand -hex 8)"
livekit_secret="$(openssl rand -hex 24)"
LIVEKIT_KEYS="$livekit_key: $livekit_secret" "$livekit" --node-ip "$host_ip" > "$logs/livekit.log" 2>&1 &
livekit_pid=$!
socat "OPENSSL-LISTEN:7443,fork,reuseaddr,cert=$work/chain.pem,key=$work/key.pem,verify=0" TCP:127.0.0.1:7880 > "$logs/socat.log" 2>&1 &
proxy_pid=$!
for _ in $(seq 1 50); do curl -sf --cacert "$work/ca.pem" https://127.0.0.1:7443/ >/dev/null && break; sleep 0.2; done
curl -sf --cacert "$work/ca.pem" https://127.0.0.1:7443/ >/dev/null || { tail -40 "$logs/livekit.log" "$logs/socat.log"; exit 1; }

AETHER_HTTP_ADDR=127.0.0.1:8443 AETHER_PUBLIC_URL=https://10.0.2.2:8443 AETHER_DATA_DIR="$work/data" \
  AETHER_TLS_CERT="$gateway_chain" AETHER_TLS_KEY="$work/key.pem" AETHER_DEV_OTP="$code" \
  AETHER_TURN_SECRET="$(openssl rand -hex 24)" AETHER_TURN_LISTEN=0.0.0.0:3478 AETHER_TURN_EXTERNAL_IP="$host_ip" \
  AETHER_TURN_URIS="turn:10.0.2.2:3478?transport=udp,turn:10.0.2.2:3478?transport=tcp" \
  AETHER_LIVEKIT_URL=wss://10.0.2.2:7443 AETHER_LIVEKIT_API_KEY="$livekit_key" AETHER_LIVEKIT_API_SECRET="$livekit_secret" \
  "$server" > "$logs/gateway.log" 2>&1 &
gateway_pid=$!
for _ in $(seq 1 50); do curl -sf --cacert "$work/ca.pem" https://127.0.0.1:8443/healthz >/dev/null && break; sleep 0.2; done
curl -sf --cacert "$work/ca.pem" https://127.0.0.1:8443/healthz >/dev/null || { tail -40 "$logs/gateway.log"; exit 1; }
fi

# ---- phones ----
hash=""
[[ "${LAPTOP:-}" == 1 ]] || hash="$(openssl x509 -subject_hash_old -noout -in "$work/ca.pem")"
# Everything the app sends is rejected and counted, except to itself and to the relays of the private Tor network.
# The counters are read at the end: maximum privacy holds only if they are zero.
fence() {
  local phone=$1 uid=$2 data="/data/data/$app" host ports
  host="$(cat "$work/tor/host")"
  ports="$(cat "$work/tor/ports")"
  adb -s "$phone" shell mkdir -p "$data/files"
  adb -s "$phone" push "$work/tor/phone-torrc" "$data/files/test-torrc" >/dev/null
  # Tor's own account of each connection, kept with the logs. Without it a phone that cannot reach the onion
  # service shows only a timeout in the app's log.
  adb -s "$phone" shell "echo 'Log info file $data/files/tor.log' >> $data/files/test-torrc"
  adb -s "$phone" shell "chown -R $uid:$uid $data/files && chmod 660 $data/files/test-torrc && restorecon -R $data/files"
  for tables in iptables ip6tables; do
    adb -s "$phone" shell "$tables -N fence 2>/dev/null; $tables -F fence; $tables -D OUTPUT -m owner --uid-owner $uid -j fence 2>/dev/null; $tables -I OUTPUT -m owner --uid-owner $uid -j fence; $tables -A fence -o lo -j RETURN"
  done
  # multiport takes at most 15 ports.
  adb -s "$phone" shell "iptables -A fence -p tcp -d $host -m multiport --dports $ports -j RETURN"
  adb -s "$phone" shell "iptables -A fence -j REJECT && ip6tables -A fence -j REJECT"
  # The fence has to be seen to work: a connection made as the app, around Tor, must be counted.
  adb -s "$phone" shell "su $uid sh -c 'echo | timeout 5 nc 10.0.2.2 8443'" >/dev/null 2>&1 || true
  [[ "$(rejected "$phone")" -gt 0 ]] || { echo "the fence on $phone does not count a direct connection"; exit 1; }
  adb -s "$phone" shell "iptables -Z fence && ip6tables -Z fence"
}
rejected() {
  adb -s "$1" shell "iptables -nvxL fence; ip6tables -nvxL fence" | awk '$3 == "REJECT" { total += $1 } END { print total + 0 }'
}
# What scanning the dashboard's QR code stores, written before the app first starts.
connect_to_laptop() {
  local phone=$1 privacy=${2:-on} prefs="/data/data/$app/shared_prefs" owner
  owner="$(adb -s "$phone" shell stat -c %u "/data/data/$app" | tr -d '\r')"
  local private=""
  [[ "${TOR:-}" != 1 || $privacy != on ]] || private='<boolean name="max_privacy" value="true" />'
  printf '<?xml version="1.0" encoding="utf-8" standalone="yes" ?>\n<map><string name="code">%s</string>%s</map>\n' \
    "$server_code" "$private" > "$work/aether_server.xml"
  adb -s "$phone" shell mkdir -p "$prefs"
  adb -s "$phone" push "$work/aether_server.xml" "$prefs/aether_server.xml" >/dev/null
  adb -s "$phone" shell "chown -R $owner:$owner $prefs && chmod 771 $prefs && chmod 660 $prefs/aether_server.xml && restorecon -R $prefs"
  [[ "${TOR:-}" != 1 || $privacy != on ]] || fence "$phone" "$owner"
}
prepare() {
  local phone=$1 trusted=/data/misc/user/0/cacerts-added
  # A phone that has only just booted sometimes closes the connection instead of answering.
  for _ in 1 2 3 4 5; do
    adb -s "$phone" root >/dev/null || true
    timeout 60 adb -s "$phone" wait-for-device || true
    [[ "$(adb -s "$phone" shell id -u | tr -d '\r')" == 0 ]] && break
    sleep 2
  done
  if [[ "${LAPTOP:-}" != 1 ]]; then
    adb -s "$phone" shell mkdir -p "$trusted"
    adb -s "$phone" push "$work/ca.pem" "$trusted/$hash.0" >/dev/null
    adb -s "$phone" shell "chown -R system:system $trusted && chmod 755 $trusted && chmod 644 $trusted/$hash.0 && restorecon -R $trusted"
  fi
  adb -s "$phone" install -r -t "$root/app/build/outputs/apk/debug/app-debug.apk" >/dev/null
  adb -s "$phone" install -r -t "$root/app/build/outputs/apk/androidTest/debug/app-debug-androidTest.apk" >/dev/null
  adb -s "$phone" shell pm clear "$app" >/dev/null
  [[ "${LAPTOP:-}" != 1 ]] || connect_to_laptop "$phone"
  adb -s "$phone" logcat -G 16M || true
  adb -s "$phone" logcat -c || true
}
# Android's own interface may not answer while a busy emulator boots, and its error dialog then stays on the screen for good.
# The first press of HOME closes the dialog by ending that process, and until it is back nothing lights the screen for a
# call. So the dialog is closed here, between the stages, and not in the middle of one.
settle_screen() {
  local phone=$1 windows
  for _ in $(seq 1 45); do
    windows="$(timeout 20 adb -s "$phone" shell dumpsys window windows 2>/dev/null || true)"
    if grep -q "Application Not Responding: com.android.systemui" <<< "$windows"; then
      echo "$phone: closing the error dialog of Android's interface"
      adb -s "$phone" shell input keyevent KEYCODE_HOME || true
    elif grep -qE "Window\{[^}]* StatusBar\}" <<< "$windows"; then
      return 0
    fi
    sleep 2
  done
  echo "$phone: Android's interface did not come back"
}
prepare "$anna"
prepare "$ben"
settle_screen "$anna"
settle_screen "$ben"
if [[ "${S320_SPEECH_REVIEW:-}" == 1 ]]; then
  bash tools/320bps/codec/android/review.sh "$anna" en
  bash tools/320bps/codec/android/review.sh "$ben" fa
fi

# Optional diagnostic with no second radio to hand over to. Configure before
# account setup. Leave validation, DNS, app network selection and shaping intact.
if [[ "${GITHUB_ACTIONS:-}" == true && "${S320_DISPOSABLE:-}" == yes && "${S320_CELLULAR_ONLY:-}" == 1 ]]; then
  for phone in "$anna" "$ben"; do
    [[ "$(adb -s "$phone" shell getprop ro.kernel.qemu | tr -d '\r')" == 1 ]]
    adb -s "$phone" shell svc data enable
    adb -s "$phone" shell svc wifi disable
  done
fi

run_id="$(openssl rand -hex 4)"
alphabet=0123456789abcdefghjkmnpqrstvwxyz
recovery_key=""
for byte in $(openssl rand 64 | od -An -v -tu1); do recovery_key+="${alphabet:$((byte % 32)):1}"; done

# stage <test> <who> [phone] [extra arguments]: runs one half of a stage. `am instrument` exits with 0 whatever happens; its output tells.
stage() {
  local test=$1 who=$2 phone number out
  if [[ $who == anna ]]; then phone=$anna number=+12025550143; else phone=$ben number=+12025550178; fi
  phone="${3:-$phone}"
  out="$logs/$test-$who.txt"
  local limit=420 setup=""
  if [[ "$test" == s1_text && "${S320_DISPOSABLE:-}" == yes ]]; then setup='-e s320Setup 1'; fi
  if [[ "$test" == softwareLink || "$test" == softwareNote || "$test" == softwareDrain ]]; then limit=24000; fi
  timeout "$limit" adb -s "$phone" shell am instrument -w -e class "com.aether.app.e2e.TwoPhonesTest#$test" \
    -e e2eRole "$who" -e e2eRun "$run_id" -e e2eNumber "$number" -e e2eCode "$code" -e e2eRecoveryKey "$recovery_key" $setup ${4:-} \
    "$app.test/androidx.test.runner.AndroidJUnitRunner" > "$out" 2>&1 || true
  if grep -q '^OK (1 test)' "$out"; then echo "PASS $test ($who)"; else echo "FAIL $test ($who)"; sed 's/^/    /' "$out" | head -40; return 1; fi
}
# together <test of anna> <test of ben>
together() {
  local failed=0
  stage "$1" anna & local a=$!
  stage "$2" ben & local b=$!
  wait "$a" || failed=1
  wait "$b" || failed=1
  return "$failed"
}
# together_with <instrumentation arguments> <test of anna> <test of ben>
together_with() {
  local failed=0
  stage "$2" anna "" "$1" & local a=$!
  stage "$3" ben "" "$1" & local b=$!
  wait "$a" || failed=1
  wait "$b" || failed=1
  return "$failed"
}
# Play services updates itself soon after an emulator's first boot and restarts. Android then kills every app that has
# its provider open, ours included (Cronet comes from there). gms_kills counts that; once <command...> repeats a stage
# that was cut short this way, and no other failure.
gms_kills() {
  for phone in "$anna" "$ben"; do timeout 30 adb -s "$phone" logcat -d -b system 2>/dev/null || true; done |
    grep -acE "Killing [0-9]+:$app/.* depends on provider com\.google\.android\.gms/" || true
}
# A phone that is gone fails every later stage with a misleading reason, such as the other phone not ringing. Say what
# happened and stop instead. adb may lose a healthy phone for a moment, so it gets half a minute.
require_phones() {
  for phone in "$anna" "$ben"; do
    for _ in $(seq 1 15); do
      [[ "$(timeout 10 adb -s "$phone" get-state 2>/dev/null | tr -d '\r')" == device ]] && continue 2
      sleep 2
    done
    echo "PHONE GONE: $phone no longer answers adb. The device or emulator died; this is not a failure of the app."
    exit 1
  done
}
once() {
  local before
  before=$(gms_kills)
  "$@" && return 0
  require_phones
  [[ $(gms_kills) -gt $before ]] || return 1
  echo "Play services restarted and took the app with it: running this stage again"
  "$@"
}

# A slow runner makes Google's own services "stop responding"; that box would cover the screens the taps look for.
for phone in "$anna" "$ben"; do adb -s "$phone" shell settings put global hide_error_dialogs 1; done

once together s1_text s1_text
if [[ "${TOR:-}" == 1 ]]; then
  # Calls are off in this mode, so the later stages of the other routes do not apply. After each thing a person would
  # do, both phones must still have sent nothing around Tor.
  zero() {
    local phone count
    for phone in "$anna" "$ben"; do
      count="$(rejected "$phone")"
      echo "$1, $phone: $count packets tried to go around Tor"
      [[ "$count" == 0 ]] || { adb -s "$phone" shell "iptables -nvL fence; ip6tables -nvL fence"; exit 1; }
    done
  }
  say() { # <text> : anna writes it and ben reads it
    local failed=0
    stage tor_say anna "" "-e torText $1" & local a=$!
    stage tor_hear ben "" "-e torText $1" & local b=$!
    wait "$a" || failed=1
    wait "$b" || failed=1
    return "$failed"
  }
  # Maximum privacy off on one phone, as before the switch is turned on: texts still use Tor, calls go directly.
  open_up() {
    local uid
    adb -s "$1" shell am force-stop "$app"
    uid="$(adb -s "$1" shell stat -c %u "/data/data/$app" | tr -d '\r')"
    for tables in iptables ip6tables; do adb -s "$1" shell "$tables -D OUTPUT -m owner --uid-owner $uid -j fence"; done
    connect_to_laptop "$1" off
  }
  # What the switch does: saves the setting and ends the process.
  close_up() {
    adb -s "$1" shell am force-stop "$app"
    connect_to_laptop "$1" on
  }
  zero "sign-up and texts"
  # A large file waits while the link looks slow, which it does for a while after every connection through Tor.
  patient() { once together_with "-e e2ePatience 240000" "$@"; }
  patient s8_photo s8_photo
  zero "a photo"
  patient s8_voiceAndFile s8_voiceAndFile
  zero "a voice message and a file"
  for phone in "$anna" "$ben"; do adb -s "$phone" logcat -d -s TwoPhones:I MediaUploadWorker:I | grep -v '^-----' || true; done
  stage tor_preview anna
  zero "a link preview"
  once together s7_group s7_group
  zero "a group chat"
  patient s8_story s8_story
  patient s8_videoAndStories s8_videoAndStories
  zero "statuses and a video message"
  stage tor_callRefused anna
  zero "trying to call"
  open_up "$ben"
  together tor_notRung tor_isRefused
  count="$(rejected "$anna")"
  echo "being called: $count packets tried to go around Tor"
  [[ "$count" == 0 ]]
  close_up "$ben"

  # The app closed and opened again by itself, as a person does.
  adb -s "$anna" shell am force-stop "$app"
  adb -s "$anna" shell monkey -p "$app" -c android.intent.category.LAUNCHER 1 >/dev/null
  sleep 45
  zero "opening the app again"

  # The phone restarted. The rules do not survive that, so the app is held back until they are in place again: what
  # it would send by itself in the first seconds after booting is therefore not covered.
  adb -s "$anna" shell pm disable-user --user 0 "$app" >/dev/null
  adb -s "$anna" reboot
  sleep 10
  timeout 600 adb -s "$anna" wait-for-device
  timeout 600 bash -c "until [ \"\$(adb -s $anna shell getprop sys.boot_completed | tr -d '\r')\" = 1 ]; do sleep 3; done"
  adb -s "$anna" root >/dev/null || true
  timeout 60 adb -s "$anna" wait-for-device
  connect_to_laptop "$anna" on
  adb -s "$anna" shell pm enable "$app" >/dev/null
  adb -s "$anna" shell 'input keyevent KEYCODE_WAKEUP; wm dismiss-keyguard'
  settle_screen "$anna"
  say after-restart
  zero "after restarting the phone"

  # Restarted again with nothing holding the app back and no fence yet, which is what a person's phone does. Direct
  # connections to the gateway are counted on the laptop's side, outside the phone; the count is first shown to see
  # one. Traffic to anyone else cannot be told apart from Android's own and is not checked.
  direct() { grep -c 'accepting .*connection' "$logs/direct.log" || true; }
  for tables in iptables ip6tables; do
    adb -s "$anna" shell "$tables -D OUTPUT -m owner --uid-owner $(adb -s "$anna" shell stat -c %u "/data/data/$app" | tr -d '\r') -j fence"
  done
  before="$(direct)"
  adb -s "$anna" shell 'echo | nc -w 3 10.0.2.2 8445' >/dev/null || true
  sleep 2
  (( $(direct) > before )) || { echo "a direct connection is not counted"; exit 1; }
  before="$(direct)"
  adb -s "$anna" reboot
  sleep 10
  timeout 600 adb -s "$anna" wait-for-device
  timeout 600 bash -c "until [ \"\$(adb -s $anna shell getprop sys.boot_completed | tr -d '\r')\" = 1 ]; do sleep 3; done"
  sleep 120
  started="$(adb -s "$anna" shell pidof "$app" | tr -d '\r')"
  echo "after a restart the app was ${started:+running}${started:-not running} by itself"
  adb -s "$anna" shell 'input keyevent KEYCODE_WAKEUP; wm dismiss-keyguard'
  adb -s "$anna" shell monkey -p "$app" -c android.intent.category.LAUNCHER 1 >/dev/null
  sleep 60
  count=$(( $(direct) - before ))
  echo "restarted with nothing holding the app back: $count connections went straight to the gateway"
  [[ "$count" == 0 ]]
  adb -s "$anna" root >/dev/null || true
  timeout 60 adb -s "$anna" wait-for-device
  close_up "$anna"

  open_up "$anna"
  open_up "$ben"
  say before-the-switch
  close_up "$ben"
  # On the other phone a person turns it on, with the app open and connected. No fence there yet: direct
  # connections are counted on the laptop's side.
  before="$(direct)"
  stage tor_tapSwitch anna || true
  adb -s "$anna" shell "grep -q 'name=\"max_privacy\" value=\"true\"' /data/data/$app/shared_prefs/aether_server.xml" ||
    { echo "the switch did not turn maximum privacy on"; exit 1; }
  adb -s "$anna" shell monkey -p "$app" -c android.intent.category.LAUNCHER 1 >/dev/null
  sleep 30
  say after-the-switch
  count=$(( $(direct) - before ))
  echo "after tapping the switch: $count connections went straight to the gateway"
  [[ "$count" == 0 ]]
  close_up "$anna"
  zero "after turning the switch on"

  # Tor lost in the middle of a chat: the gateway can no longer be reached through it.
  bash "$root/scripts/tor_test_net.sh" cut "$work/tor"
  stage tor_held anna
  zero "while Tor is cut"
  bash "$root/scripts/tor_test_net.sh" restore "$work/tor"
  failed=0
  stage tor_flushed anna & a=$!
  stage tor_hear ben "" "-e torText held" & b=$!
  wait "$a" || failed=1
  wait "$b" || failed=1
  [[ $failed == 0 ]]
  zero "after Tor came back"
  exit 0
fi
if [[ "${S320_DISPOSABLE:-}" == yes ]]; then
  [[ "$anna" == emulator-5554 && "$ben" == emulator-5556 && "${GITHUB_ACTIONS:-}" == true ]]
  for phone in "$anna" "$ben"; do
    adb -s "$phone" shell 'input keyevent KEYCODE_WAKEUP; wm dismiss-keyguard; svc power stayon true'
  done
  if [[ "${S320_NOTE:-0}" == 1 ]]; then
    adb -s "$anna" shell -T "run-as $app sh -c 'cat > files/s320-speech.ogg'" < "$RUNNER_TEMP/voice.ogg"
    stage softwareNote anna > "$logs/note-send.txt" & first=$!
    stage softwareNote ben "$ben" "-e noteCache ${S320_NOTE_CACHE:-0}" > "$logs/note-before-stop.txt" & second=$!
    python3 -u tools/320bps/note.py "$logs/s320" & controller=$!
    while [[ ! -f "$logs/s320/replay" ]]; do
      kill -0 "$controller" && kill -0 "$first" || exit 1
      if ! kill -0 "$second" 2>/dev/null && [[ ! -f "$logs/s320/replay" ]]; then
        sleep 1
        if [[ ! -f "$logs/s320/replay" ]]; then
          touch "$logs/s320/replay-failed"
          wait "$controller" || true
          grep -E "Exception:|Error:" "$logs/note-before-stop.txt" | cut -d: -f1 | head || true
          exit 1
        fi
      fi
      sleep 1
    done
    wait "$second" || true  # recipient deliberately stopped after attachment commit
    if ! stage softwareNote ben "$ben" "-e noteReplay 1"; then
      touch "$logs/s320/replay-failed"
      wait "$controller" || true
      exit 1
    fi
    wait "$controller"
    wait "$first"
    [[ -f "$logs/s320/note.json" ]]
    exit 0
  fi
  if [[ "${S320_BACKLOG:-0}" == 1 ]]; then
    python3 -u tools/320bps/backlog.py "$logs/s320" & controller=$!
    for _ in $(seq 1 60); do
      [[ -f "$logs/s320/blocked" ]] && break
      kill -0 "$controller" || exit 1
      sleep 1
    done
    [[ -f "$logs/s320/blocked" ]]
    stage softwareQueue anna > "$logs/queue-stage.txt" & enqueue=$!
    for _ in $(seq 1 190); do
      [[ -f "$logs/s320/killed" ]] && break
      kill -0 "$controller" || exit 1
      sleep 1
    done
    [[ -f "$logs/s320/killed" ]]
    wait "$enqueue" || true  # deliberately force-stopped after the queue marker
    together softwareDrain softwareDrain & drain=$!
    controller_code=0
    wait "$controller" || controller_code=$?
    # The completed download summary implies both finish markers were posted.
    # Audit restart even if S320 was late, then propagate the original failure.
    [[ -f "$logs/s320/backlog.json" ]] || exit 1
    wait "$drain"
    together softwareHistory softwareHistory
    python3 tools/320bps/backlog.py "$logs/s320" history
    exit "$controller_code"
  fi
  count="${S320_COUNT:-2}"
  if [[ "${S320_COLD:-0}" == 1 ]]; then
    [[ "$count" == 2 ]]
    for phone in "$anna" "$ben"; do adb -s "$phone" shell am force-stop "$app"; done
    python3 -u tools/320bps/paired.py "$logs/s320" "${S320_ROLE:-0}" "${S320_SEED:-32001}" "${S320_ROTATION:-0}" 2 > "$logs/observations.jsonl" & controller=$!
    for _ in $(seq 1 60); do
      [[ -f "$logs/s320/armed" ]] && break
      kill -0 "$controller" || exit 1
      sleep 1
    done
    [[ -f "$logs/s320/armed" ]]
  fi
  stage softwareLink anna "$anna" "-e s320Count $count -e s320Cold ${S320_COLD:-0}" & first=$!
  stage softwareLink ben "$ben" "-e s320Count $count -e s320Cold ${S320_COLD:-0}" & second=$!
  if [[ "${S320_COLD:-0}" == 1 ]]; then
    wait "$controller"
  else
    python3 -u tools/320bps/paired.py "$logs/s320" "${S320_ROLE:-0}" "${S320_SEED:-32001}" "${S320_ROTATION:-0}" "$count" | tee "$logs/observations.jsonl"
  fi
  wait "$first"
  wait "$second"
  together softwareHistory softwareHistory
  python3 tools/320bps/paired.py history "$logs/s320"
  exit 0
fi
# The later stages need the texts of the first one, but no answered call: a calling bug must not hide what they find.
failed=0
once together s2_calls s2_calls || failed=1
once together s2_video s2_video || failed=1
if [[ "${LAPTOP:-}" == 1 ]]; then
  stage s2_weakLink anna "$anna" "-e e2eLaptop 1" & weak_anna=$!
  stage s2_weakLink ben "$ben" "-e e2eLaptop 1" & weak_ben=$!
  wait "$weak_anna" || failed=1
  wait "$weak_ben" || failed=1
else
  once together s2_weakLink s2_weakLink || failed=1
fi
# In case that stage was cut short with its network limit still on.
unlimit() { for device in wlan0 eth0; do adb -s "$anna" shell tc qdisc del dev "$device" root 2>/dev/null || true; done; }
unlimit
once together s2_weakVoice s2_weakVoice || failed=1
unlimit
adb -s "$anna" shell run-as "$app" cat files/s320-weaktcp | tr -d '\r' | sed "s/^/TCP ${LAPTOP:+laptop }/" | tee -a "$logs/quality.txt"  || true
for part in weakvoice weaklag; do
  echo "WEAK ${LAPTOP:+laptop }$(adb -s "$ben" shell run-as "$app" cat "files/s320-$part" | tr -d '\r')" | tee -a "$logs/quality.txt"
done
# The same video call measured on a clean link and on a poor one, to compare the two routes to the server.
measure() {
  local label=$1
  shift
  local arguments="$*" phone
  stage s2_quality anna "$anna" "$arguments" & local a=$!
  stage s2_quality ben "$ben" "$arguments" & local b=$!
  wait "$a" || failed=1
  wait "$b" || failed=1
  unlimit
  for phone in "$anna" "$ben"; do
    echo "QUALITY ${LAPTOP:+laptop }$label $phone: $(adb -s "$phone" shell run-as "$app" cat files/s320-quality | tr -d '\r')" |
      tee -a "$logs/quality.txt"
  done
}
measure clean
measure "delay 100 ms, loss 3%" -e e2eNetem delay_100ms_loss_3%
if [[ "${LAPTOP:-}" == 1 ]]; then
  # A third person moves the call into a LiveKit room, reached and relayed through the gateway's one port.
  once together s2_addPerson s2_addPerson || failed=1
  # Files too: their links come from a gateway that has no address of its own.
  once together s8_photo s8_photo || failed=1
  once together s8_voiceAndFile s8_voiceAndFile || failed=1
  once together s8_story s8_story || failed=1
  exit "$failed"
fi
once together s2_outage s2_outage || failed=1
unlimit
once together s2_shareScreen s2_shareScreen || failed=1
unlimit
adb -s "$anna" shell wm user-rotation free || true
once together s2_switchNetwork s2_switchNetwork || failed=1
adb -s "$anna" shell svc wifi enable
settle_screen "$ben"
once together s2_lockedRing s2_lockedRing || failed=1
adb -s "$ben" shell 'input keyevent KEYCODE_WAKEUP; wm dismiss-keyguard'
once together s2_addPerson s2_addPerson || failed=1
adb -s "$ben" shell am force-stop "$app"
once stage s3_whileAway anna
once stage s4_back ben
once stage s5_backUp ben
adb -s "$ben" shell pm clear "$app" >/dev/null
once together s6_oldFriend s6_newPhone
once together s7_group s7_group || failed=1
once together s7_joinLater s7_joinLater || failed=1
once together s7_shareScreen s7_shareScreen || failed=1
unlimit
once together s8_photo s8_photo || failed=1
once together s8_messages s8_messages || failed=1
once together s8_voiceAndFile s8_voiceAndFile || failed=1
once together s8_story s8_story || failed=1
once together s8_channel s8_channel || failed=1
once together s8_controls s8_controls || failed=1
once together s8_videoAndStories s8_videoAndStories || failed=1
once together s10_taps s10_taps || failed=1
once stage s10_lockAndSettings anna || failed=1

# Anna's second device takes over Ben's phone. The code it shows is carried to the first one, as a camera would.
adb -s "$ben" shell pm clear "$app" >/dev/null
stage s9_newDevice anna "$ben" & new_device=$!
qr=""
for _ in $(seq 1 120); do
  qr="$(adb -s "$ben" shell cat "/data/data/$app/files/qr.txt" 2>/dev/null | tr -d '\r\n')" || true
  [[ -n "$qr" ]] && break
  sleep 1
done
stage s9_oldDevice anna "$anna" "-e e2eQr $qr" || failed=1
wait "$new_device" || failed=1
exit "$failed"
