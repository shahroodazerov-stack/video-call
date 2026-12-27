#!/usr/bin/env bash
# Build from a separate, pinned upstream checkout. No implicit network access.
set -euo pipefail
src="$(realpath "${1:?path to codec2 checkout}")"
out="$(realpath -m "${2:?empty output directory}")"
here="$(cd "$(dirname "$0")" && pwd)"
test "$(git -C "$src" rev-parse HEAD)" = 06d4c11e699b0351765f10398abb4f663a984f36
test -z "$(git -C "$src" status --porcelain)"
mkdir -p "$out"
test -z "$(ls -A "$out")"
cp "$src/COPYING" "$out/COPYING.codec2"
for abi in x86_64 arm64-v8a armeabi-v7a; do
  case "$abi" in
    x86_64) triple=x86_64-linux-android ;;
    arm64-v8a) triple=aarch64-linux-android ;;
    armeabi-v7a) triple=armv7a-linux-androideabi ;;
  esac
  build="$out/build-$abi"
  dest="$out/jniLibs/$abi"
  mkdir -p "$dest"
  cmake -S "$src" -B "$build" -DCMAKE_BUILD_TYPE=Release -DBUILD_SHARED_LIBS=ON \
    -DCMAKE_TOOLCHAIN_FILE="${ANDROID_NDK_HOME:?}/build/cmake/android.toolchain.cmake" \
    -DANDROID_PLATFORM=android-26 -DANDROID_ABI="$abi" -DANDROID_SUPPORT_FLEXIBLE_PAGE_SIZES=ON \
    -DCMAKE_SHARED_LINKER_FLAGS=-Wl,-z,max-page-size=16384
  cmake --build "$build" --target codec2 --parallel 2
  cp -L "$build/src/libcodec2.so" "$dest/"
  bin="$ANDROID_NDK_HOME/toolchains/llvm/prebuilt/linux-x86_64/bin"
  "$bin/${triple}26-clang" -shared -fPIC -O2 -Wall -Werror -I"$src/src" -I"$build" "$here/note.c" \
    -L"$dest" -lcodec2 -Wl,-z,max-page-size=16384 -Wl,--no-undefined -o "$dest/libaether_note.so"
  "$bin/llvm-readelf" -d "$dest/libaether_note.so" | grep -F '[libcodec2.so]'
  for so in "$dest"/*.so; do
    "$bin/llvm-readelf" -lW "$so" | awk '$1=="LOAD" {seen++; if ($NF!="0x4000" && $NF!="0x10000") exit 1} END {if (!seen) exit 1}'
  done
done
