#!/bin/sh
set -eu
abi=$1
ndk=$2
out=$3
archive=$4
case "$abi" in arm64-v8a|armeabi-v7a|x86_64|x86) ;; *) echo "unsupported ABI" >&2; exit 2;; esac
root=$(CDPATH= cd -- "$(dirname "$0")" && pwd)
build="$out/build-nsfe-init-v1"
cmake_bin=${CMAKE:-cmake}
case "$("$cmake_bin" --version | sed -n '1p')" in "cmake version 3.22.1"*) ;; *) echo "Android SDK CMake 3.22.1 required" >&2; exit 2;; esac
test -x "${NINJA:?SDK ninja required}"
"$cmake_bin" -S "$root" -B "$build" \
  -G Ninja -DCMAKE_MAKE_PROGRAM="$NINJA" \
  -DCMAKE_TOOLCHAIN_FILE="$ndk/build/cmake/android.toolchain.cmake" \
  -DANDROID_ABI="$abi" -DANDROID_PLATFORM=android-26 -DANDROID_STL=c++_shared \
  -DCMAKE_BUILD_TYPE=Release -DUSBDAC_GME_ARCHIVE="$archive" -DUSBDAC_GME_BUILD_GOAL_TESTS=OFF
"$cmake_bin" --build "$build" --target gme_static --parallel 4
mkdir -p "$out/install/lib" "$out/install/include/gme"
cp "$build/upstream/gme/libgme.a" "$out/install/lib/libgme.a"
cp "$build/gme-source/gme/gme.h" "$out/install/include/gme/gme.h"
cp "$build/source-inventory.json" "$out/install/source-inventory.json"
printf 'archive_sha256=%s\nabi=%s\nplatform=26\nndk=%s\nchip=Nuked\nzlib=required\n' \
  a133f19278222136ba0d8c27b64a07987ba05fec9d2e6d293ccd8cabdd97ddbb "$abi" "$ndk" > "$out/install/source-receipt.txt"
