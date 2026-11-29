#!/bin/sh
# Private static/PIC OpenMPT; no system codec or decoder dependencies.
set -eu
abi=$1
ndk=$2
out=$3
archive=$(CDPATH= cd -- "$(dirname "$0")" && pwd)/vendor/libopenmpt-0.8.10+release.makefile.tar.gz
actual=$(shasum -a 256 "$archive" | cut -d ' ' -f 1)
[ "$actual" = 95073a10d33d0ed4352f41b68edccb9636002d2626f9fd2e00b191fcaabdd876 ]
case "$abi" in
  arm64-v8a) target=aarch64-linux-android ;;
  armeabi-v7a) target=armv7a-linux-androideabi ;;
  x86_64) target=x86_64-linux-android ;;
  x86) target=i686-linux-android ;;
  *) echo "unsupported ABI" >&2; exit 2 ;;
esac
case "$(uname -s)" in
  Darwin) host=darwin-x86_64 ;;
  Linux) host=linux-x86_64 ;;
  *) echo "unsupported NDK host" >&2; exit 2 ;;
esac
toolchain="$ndk/toolchains/llvm/prebuilt/$host"
sysroot="$toolchain/sysroot"
mkdir -p "$out/source" "$out/install/lib" "$out/install/include"
tar -xzf "$archive" -C "$out/source"
src="$out/source/libopenmpt-0.8.10+release"
CPPFLAGS="--sysroot=$sysroot" make -C "$src" -j 4 CONFIG=clang \
  CC="$toolchain/bin/${target}26-clang" CXX="$toolchain/bin/${target}26-clang++" AR="$toolchain/bin/llvm-ar" \
  STDCXX=c++17 STDC=c17 STATIC_LIB=1 SHARED_LIB=0 EXAMPLES=0 OPENMPT123=0 TEST=0 NATIVE=0 OPTIMIZE_FASTMATH=0 \
  NO_ZLIB=1 NO_MINIZ=1 NO_MPG123=1 NO_MINIMP3=1 NO_OGG=1 NO_VORBIS=1 NO_VORBISFILE=1 NO_STBVORBIS=1 \
  NO_PORTAUDIO=1 NO_PORTAUDIOCPP=1 NO_PULSEAUDIO=1 NO_SDL2=1 NO_FLAC=1 NO_SNDFILE=1 \
  LOCAL_ZLIB=0 LOCAL_MPG123=0 LOCAL_OGG=0 LOCAL_VORBIS=0 VERBOSE=2 bin/libopenmpt.a
cp "$src/bin/libopenmpt.a" "$out/install/lib/libopenmpt.a"
cp -R "$src/libopenmpt" "$out/install/include/"
printf 'archive_sha256=%s\nabi=%s\ntarget=%s\nndk=%s\n' "$actual" "$abi" "$target" "$ndk" > "$out/install/source-receipt.txt"
