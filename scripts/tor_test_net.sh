#!/usr/bin/env bash
# A private Tor network on this machine, for testing the phone's Tor route without the real one: relays (chutney)
# and an onion service that forwards to a port on the loopback. Needs tor 0.4.9 and tor-gencert.
#
#   scripts/tor_test_net.sh start <dir> <onion port> <local port>   writes <dir>/onion, <dir>/phone-torrc, <dir>/ports
#   scripts/tor_test_net.sh cut <dir> | restore <dir>                takes the onion service away and brings it back
#   scripts/tor_test_net.sh stop <dir>
set -euo pipefail
CHUTNEY_COMMIT=379b689e3b6cea2b43cb451c116c3c7b79a0e5c8

command=$1
dir=$2
chutney=("$dir/venv/bin/chutney" --data-dir "$dir/net")

# The onion service, once its torrc is written: returns when it is on the network.
onion_service() {
  tor -f "$dir/onion-torrc" > "$dir/onion.log" 2>&1 &
  echo $! > "$dir/onion.pid"
  for _ in $(seq 1 120); do
    grep -q 'Bootstrapped 100%' "$dir/onion.log" && [[ -s "$dir/onion-service/hostname" ]] && return 0
    sleep 1
  done
  tail -n 20 "$dir/onion.log"
  return 1
}

if [[ $command == cut ]]; then
  kill "$(cat "$dir/onion.pid")"
  exit 0
fi
if [[ $command == restore ]]; then
  onion_service
  exit 0
fi

if [[ $command == stop ]]; then
  [[ ! -f "$dir/onion.pid" ]] || kill "$(cat "$dir/onion.pid")" 2>/dev/null || true
  [[ ! -x "$dir/venv/bin/chutney" ]] || "${chutney[@]}" stop >/dev/null 2>&1 || true
  exit 0
fi

onion_port=$3
local_port=$4
mkdir -p "$dir"
git init -q "$dir/chutney"
git -C "$dir/chutney" fetch -q --depth 1 https://gitlab.torproject.org/tpo/core/chutney.git "$CHUTNEY_COMMIT"
git -C "$dir/chutney" checkout -q FETCH_HEAD
python3 -m venv "$dir/venv"
"$dir/venv/bin/pip" install -q "$dir/chutney"

# The relays listen where an emulator can reach them: this machine's own address, not the loopback.
host="$(hostname -I | awk '{print $1}')"
CHUTNEY_TOR="$(command -v tor)" CHUTNEY_TOR_GENCERT="$(command -v tor-gencert)" "${chutney[@]}" init --net hs-v3-min \
  --listen-address "$host" --tor-sandbox False --disable-ipv6 True > "$dir/chutney.log" 2>&1
for step in configure start wait_for_bootstrap; do
  timeout 400 "${chutney[@]}" "$step" >> "$dir/chutney.log" 2>&1 || { tail -n 40 "$dir/chutney.log"; exit 1; }
done

# What a Tor client needs to join this network and no other.
grep -hE '^(TestingTorNetwork|DirAuthority|DirAllowPrivateAddresses|ExtendAllowPrivateAddresses|ClientRejectInternalAddresses|ClientDNSRejectInternalAddresses) ' \
  "$dir"/net/nodes/*c/torrc | sort -u > "$dir/phone-torrc"
# Every relay port of the network: the only places a phone may connect to.
grep -hiE '^(OrPort|DirPort) ' "$dir"/net/nodes/*/torrc | grep -oE '[0-9]+$' | sort -un | paste -sd, > "$dir/ports"
echo "$host" > "$dir/host"

mkdir -p "$dir/onion-service"
chmod 700 "$dir/onion-service"
{
  cat "$dir/phone-torrc"
  printf 'DataDirectory %s\nHiddenServiceDir %s\nHiddenServicePort %s 127.0.0.1:%s\nSocksPort 0\n' \
    "$dir/onion-data" "$dir/onion-service" "$onion_port" "$local_port"
} > "$dir/onion-torrc"
onion_service
cp "$dir/onion-service/hostname" "$dir/onion"
