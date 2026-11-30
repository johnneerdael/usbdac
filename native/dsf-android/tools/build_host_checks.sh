#!/bin/bash
set -euo pipefail
root=$(cd "$(dirname "$0")/../../.." && pwd)
out=${1:?fresh external output directory required}
corpus=${2:?accepted DSF corpus directory required}
case "$out" in /*) ;; *) exit 2;; esac
out=$(python3 -c 'import pathlib,sys; print(pathlib.Path(sys.argv[1]).resolve())' "$out")
case "$out/" in "$root/"*) echo 'output must be outside repository' >&2; exit 2;; esac
[ ! -e "$out" ] || { echo 'output already exists' >&2; exit 2; }
mkdir -p "$out"
archive="$root/native/ffmpeg/vendor/ffmpeg-9.1.tar.xz"
signature="$archive.asc"
key="$root/native/ffmpeg/vendor/ffmpeg-devel.asc"
patchfile="$root/native/dsd/patches/0001-dsf-ceil-valid-bytes-and-type5.patch"
printf '%s  %s\n' 1a4d394ae63d190a526cd052eb4415c156b5c5e2df37efab41a7de0b8fde2433 "$archive" | shasum -a 256 -c -
printf '%s  %s\n' 8c0bf6017492434e11766c6cc841b30e4a6b31e896eaf813de0acd05757fd50e "$signature" | shasum -a 256 -c -
printf '%s  %s\n' 397b3becedcd5a98769967ff1ff8501ddc89f8368b8f766e4701377d7dbaabe5 "$key" | shasum -a 256 -c -
printf '%s  %s\n' 6c4ab92a8665cfa70e344ba910b6d7bec20e7dd61eb0c84740c41b432655cc19 "$patchfile" | shasum -a 256 -c -
gpg_home=$(mktemp -d /tmp/usbdac-dsf-host-gpg.XXXXXX)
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
sdk=$(xcrun --sdk macosx --show-sdk-path)
cc=$(xcrun --find clang)
ar=$(xcrun --find ar)
ranlib=$(xcrun --find ranlib)
mkdir "$out/ffmpeg-build"
(cd "$out/ffmpeg-build"; "$src/configure" --cc="$cc" --ar="$ar" --ranlib="$ranlib" --host-cc="$cc" \
  --extra-cflags="-isysroot $sdk" --extra-ldflags="-isysroot $sdk" --host-cflags="-isysroot $sdk" --host-ldflags="-isysroot $sdk" \
  --disable-everything --disable-programs --disable-doc --disable-network --disable-autodetect --disable-x86asm \
  --disable-avdevice --disable-avfilter --disable-swscale --disable-swresample --disable-shared --enable-static \
  --enable-pic --enable-version3 --enable-avformat --enable-avcodec --enable-avutil --enable-demuxer=dsf \
  --enable-decoder=dsd_lsbf_planar,dsd_msbf_planar > configure.log 2>&1; make -j"${USBDAC_DSF_JOBS:-4}" > build.log 2>&1)
cmake -S "$root/native/dsf-android/tests" -B "$out/host" -DCMAKE_C_COMPILER="$cc" -DCMAKE_OSX_SYSROOT="$sdk" \
  -DFFMPEG_SOURCE="$src" -DFFMPEG_BUILD="$out/ffmpeg-build" -DDSF_CORPUS="$corpus" -DBUILD_TESTING=ON > "$out/cmake.log" 2>&1
cmake --build "$out/host" --parallel "${USBDAC_DSF_JOBS:-4}" > "$out/host-build.log" 2>&1
ctest --test-dir "$out/host" --verbose > "$out/ctest.log" 2>&1
