#!/usr/bin/env bash
# Uses the host JDK, Python with aioquic 1.3.0, OpenSSL and Cargo. Loopback only.
set -euo pipefail
cd "$(dirname "$0")/.."
cargo build --locked
work="$(mktemp -d)"
trap 'rm -rf "$work"' EXIT
cp tests-jni/QuinnBridge.java tests-jni/echo.py "$work/"
cp "${CARGO_TARGET_DIR:-target}/debug/libaether_h3.so" "$work/"
cd "$work"
openssl req -x509 -newkey ec -pkeyopt ec_paramgen_curve:P-256 -nodes -days 1 -keyout tmp.pem -out cert.pem -subj "/CN=localhost" -addext 'subjectAltName=DNS:localhost' -addext 'basicConstraints=critical,CA:FALSE'
openssl x509 -in cert.pem -outform der -out leaf.der
python3 echo.py
