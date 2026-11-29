#!/bin/bash
set -euo pipefail
root=$(cd "$(dirname "$0")/../../.." && pwd)
ndk=${1:?NDK path required}
out=${2:?fresh external output directory required}
case "$out" in /*) ;; *) echo 'output must be absolute' >&2; exit 2;; esac
out=$(python3 -c 'import pathlib,sys; print(pathlib.Path(sys.argv[1]).resolve())' "$out")
case "$out/" in "$root/"*) echo 'output must be outside the repository' >&2; exit 2;; esac
[ ! -e "$out" ] || { echo 'output already exists' >&2; exit 2; }
revision=$(sed -n 's/^Pkg.Revision *= *//p' "$ndk/source.properties")
[ "$revision" = 28.2.13676358 ] || { echo 'incorrect NDK' >&2; exit 1; }
case "$(uname -s)" in Darwin) host=darwin-x86_64;; Linux) host=linux-x86_64;; *) exit 2;; esac
mkdir -p "$out"
archive="$root/native/ffmpeg/vendor/ffmpeg-9.1.tar.xz"
signature="$archive.asc"
key="$root/native/ffmpeg/vendor/ffmpeg-devel.asc"
patchfile="$root/native/dsd/patches/0001-dsf-ceil-valid-bytes-and-type5.patch"
printf '%s  %s\n' 1a4d394ae63d190a526cd052eb4415c156b5c5e2df37efab41a7de0b8fde2433 "$archive" | shasum -a 256 -c -
printf '%s  %s\n' 8c0bf6017492434e11766c6cc841b30e4a6b31e896eaf813de0acd05757fd50e "$signature" | shasum -a 256 -c -
printf '%s  %s\n' 397b3becedcd5a98769967ff1ff8501ddc89f8368b8f766e4701377d7dbaabe5 "$key" | shasum -a 256 -c -
printf '%s  %s\n' 6c4ab92a8665cfa70e344ba910b6d7bec20e7dd61eb0c84740c41b432655cc19 "$patchfile" | shasum -a 256 -c -
gpg_home=$(mktemp -d /tmp/usbdac-dsf-android-gpg.XXXXXX)
trap 'rm -rf "$gpg_home"' EXIT
chmod 700 "$gpg_home"
GNUPGHOME="$gpg_home" gpg --batch --import "$key" > "$out/key-import.log" 2>&1
GNUPGHOME="$gpg_home" gpg --batch --status-fd 1 --verify "$signature" "$archive" > "$out/signature-status.txt" 2> "$out/signature-stderr.txt"
awk '$1=="[GNUPG:]" && $2=="VALIDSIG" && $3=="FCF986EA15E6E293A5644F10B4322F04D67658D8" {valid=1} END {exit !valid}' "$out/signature-status.txt"
tar -xf "$archive" -C "$out"
src="$out/ffmpeg-9.1"
printf '%s  %s\n' 37cbfe4d1df4fb02c6b5c8d83923c7e4ecabeeb9beef1c6b46aae55185cc0cd0 "$src/libavformat/dsfdec.c" | shasum -a 256 -c -
patch -d "$src" -p1 < "$patchfile" > "$out/patch.log"
printf '%s  %s\n' d193e286ffaa6fba078a071d0f95cb82a15a7b4d9c33d3dfdfbbe7ea32e96d2b "$src/libavformat/dsfdec.c" | shasum -a 256 -c -
tc="$ndk/toolchains/llvm/prebuilt/$host"
for abi in arm64-v8a armeabi-v7a x86_64 x86; do
  case "$abi" in
    arm64-v8a) arch=aarch64; target=aarch64-linux-android;;
    armeabi-v7a) arch=arm; target=armv7a-linux-androideabi;;
    x86_64) arch=x86_64; target=x86_64-linux-android;;
    x86) arch=x86; target=i686-linux-android;;
  esac
  build="$out/$abi/ffmpeg"
  mkdir -p "$build"
  (cd "$build"; "$src/configure" --target-os=android --enable-cross-compile --arch="$arch" \
    --cc="$tc/bin/${target}26-clang" --ar="$tc/bin/llvm-ar" --ranlib="$tc/bin/llvm-ranlib" \
    --sysroot="$tc/sysroot" --disable-everything --disable-programs --disable-doc --disable-network \
    --disable-autodetect --disable-protocols --disable-encoders --disable-muxers --disable-parsers --disable-bsfs \
    --disable-x86asm --disable-avdevice --disable-avfilter --disable-swscale \
    --disable-swresample --disable-shared --enable-static --enable-pic --enable-version3 \
    --enable-avformat --enable-avcodec --enable-avutil --enable-demuxer=dsf \
    --enable-decoder=dsd_lsbf_planar,dsd_msbf_planar > configure.log 2>&1; make -j"${USBDAC_DSF_JOBS:-4}" > build.log 2>&1)
  cmake -S "$root/native/dsf-android" -B "$out/$abi/jni" \
    -DCMAKE_TOOLCHAIN_FILE="$ndk/build/cmake/android.toolchain.cmake" -DANDROID_ABI="$abi" \
    -DANDROID_PLATFORM=26 -DFFMPEG_SOURCE="$src" -DFFMPEG_BUILD="$build" > "$out/$abi/cmake.log" 2>&1
  cmake --build "$out/$abi/jni" --parallel "${USBDAC_DSF_JOBS:-4}" > "$out/$abi/jni-build.log" 2>&1
  "$tc/bin/llvm-readelf" -h -l -W "$out/$abi/jni/libusbdac_dsf_private.so" > "$out/$abi/elf.txt"
  "$tc/bin/llvm-readelf" -d -W "$out/$abi/jni/libusbdac_dsf_private.so" > "$out/$abi/dynamic.txt"
  "$tc/bin/llvm-nm" -D --defined-only "$out/$abi/jni/libusbdac_dsf_private.so" > "$out/$abi/exports.txt"
done
python3 "$root/native/dsf-android/tools/check_receipt.py" "$out" "$root"
