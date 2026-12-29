#!/usr/bin/env bash
# Build one explicitly chosen ABI outside the source tree. No signing or publication.
set -euo pipefail
cd "$(dirname "$0")"
out="${1:?absolute output directory}"
case "${2:?ABI}" in
  x86_64) target=x86_64-linux-android ;;
  arm64-v8a) target=aarch64-linux-android ;;
  *) echo "Unsupported ABI" >&2; exit 2 ;;
esac
[[ "$out" == /* ]]
bin="${ANDROID_NDK_HOME:?}/toolchains/llvm/prebuilt/linux-x86_64/bin"
cc="$bin/${target}26-clang"
test -x "$cc"
export ANDROID_NDK_ROOT="$ANDROID_NDK_HOME" ANDROID_NDK="$ANDROID_NDK_HOME"
export "CXX_${target//-/_}=$bin/${target}26-clang++"
export "CMAKE_TOOLCHAIN_FILE_${target//-/_}=$ANDROID_NDK_HOME/build/cmake/android.toolchain.cmake"
export ANDROID_ABI="$2" ANDROID_PLATFORM=android-26
rustup target add "$target"
key="${target//-/_}"
export "CC_$key=$cc" "AR_$key=$bin/llvm-ar"
export "CARGO_TARGET_${key^^}_LINKER=$cc"
export "CARGO_TARGET_${key^^}_RUSTFLAGS=-C link-arg=-Wl,-z,max-page-size=16384"
export CARGO_TARGET_DIR="$out/../h3-target"
features=()
if [[ "${AETHER_H3_CONTACT_PROBES:-false}" == true ]]; then
  features=(--features contact-probes)
fi
if [[ "${AETHER_RECORDS:-false}" == true ]]; then
  features+=(--features records)
fi
if [[ "${AETHER_NATIVE_WS:-false}" == true ]]; then
  features+=(--features native-ws)
fi
cargo build --locked --release "${features[@]}" --target "$target"
mkdir -p "$out/$2"
cp "$CARGO_TARGET_DIR/$target/release/libaether_h3.so" "$out/$2/"
"$bin/llvm-readelf" --dyn-syms --wide "$out/$2/libaether_h3.so" > "$out/../h3-exports"
for symbol in run stop write; do
  grep -F "Java_com_aether_core_network_transport_QuinnBridge_$symbol" "$out/../h3-exports"
done
