#!/usr/bin/env bash
# Texts' way in, tried on the real Tor network: an onion service on this machine, and a client that reaches the
# network only through the Snowflake bridges the app ships (TorBridges.kt), restarted again and again with its state
# kept, as a phone's app is. Prints how long each start took to get an answer. Says nothing about filtering: this
# machine is not in Iran.
#
#   scripts/tor_real_check.sh <work dir> <snowflake client binary> [starts]
set -euo pipefail
work=$1
snowflake=$2
starts=${3:-20}
root="$(cd "$(dirname "$0")/.." && pwd)"
mkdir -p "$work/service" "$work/www"
chmod 700 "$work/service"
echo ok > "$work/www/index.html"
python3 -m http.server 18080 --bind 127.0.0.1 --directory "$work/www" > "$work/http.log" 2>&1 &
http=$!
printf 'DataDirectory %s\nHiddenServiceDir %s\nHiddenServicePort 80 127.0.0.1:18080\nSocksPort 0\n' \
  "$work/service-data" "$work/service" > "$work/service.torrc"
tor -f "$work/service.torrc" > "$work/service.log" 2>&1 &
service=$!
client=""
trap 'kill $http $service $client 2>/dev/null || true' EXIT
for _ in $(seq 1 180); do
  grep -q 'Bootstrapped 100%' "$work/service.log" && break
  sleep 1
done
grep -q 'Bootstrapped 100%' "$work/service.log" || { tail -20 "$work/service.log"; exit 1; }
sleep 60 # for the service's descriptor to reach the network
onion="$(cat "$work/service/hostname")"

# The app's own bridge lines: the Kotlin string pieces of each one, joined.
python3 -I - "$root/app/src/main/kotlin/com/aether/app/network/TorBridges.kt" > "$work/bridges" <<'PY'
import re, sys
block = re.search(r'listOf\((.*?)\n    \)', open(sys.argv[1]).read(), re.S).group(1)
for entry in re.split(r'",\s*\n\s*(?="snowflake )', block):
    print("Bridge " + "".join(re.findall(r'"([^"]*)"?', entry + '"')))
PY
{
  echo "SocksPort 19050"
  echo "DataDirectory $work/client-data"
  echo "UseBridges 1"
  echo "ClientTransportPlugin snowflake exec $snowflake"
  cat "$work/bridges"
} > "$work/client.torrc"

connected=0
for i in $(seq 1 "$starts"); do
  tor -f "$work/client.torrc" --Log "info file $work/client-$i.log" > /dev/null 2>&1 &
  client=$!
  begin=$(date +%s)
  result="no answer"
  while (($(date +%s) - begin < 240)); do
    if curl -sf -m 95 --socks5-hostname 127.0.0.1:19050 "http://$onion/" > /dev/null; then
      result="answered"
      connected=$((connected + 1))
      break
    fi
    sleep 2
  done
  echo "start $i: $result after $(($(date +%s) - begin)) s"
  [[ $result == answered ]] && rm "$work/client-$i.log"
  kill -9 "$client"
  wait "$client" 2>/dev/null || true
  sleep $((RANDOM % 15))
done
echo "answered on $connected of $starts starts"
((connected > 0))
