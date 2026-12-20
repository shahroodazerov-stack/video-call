#!/usr/bin/env bash
# Builds aether-server for the HP EliteDesk 705 G4 (AMD Ryzen 5 PRO 2400G, Zen 1).
#
# target-cpu=znver1 turns on AVX2, BMI1/2, ADX, AES-NI, PCLMULQDQ and SHA-NI for the whole dependency graph, on
# top of the release profile in Cargo.toml (fat LTO, one codegen unit, panic=abort, stripped). The binary will
# not start on CPUs without these features; use a plain `cargo build --release` for portable builds.
set -euo pipefail
cd "$(dirname "$0")/.."
export RUSTFLAGS="${RUSTFLAGS:-} -C target-cpu=znver1"
cargo build --release --locked -p aether-server "$@"
ls -l target/release/aether-server
