#!/bin/bash
set -euo pipefail
root=$(cd "$(dirname "$0")/../../.." && pwd)
scratch=${1:?fresh absolute scratch directory outside repository}
case "$scratch" in /*) ;; *) echo 'scratch must be an absolute path' >&2; exit 2;; esac
scratch=$(python3 -c 'import pathlib,sys; print(pathlib.Path(sys.argv[1]).resolve())' "$scratch")
case "$scratch/" in "$root/"*) echo 'scratch must be outside repository' >&2;exit 2;;esac
[ ! -e "$scratch" ] || { echo 'refusing existing scratch' >&2; exit 2; }
mkdir -p "$scratch"
gpg_home=$(mktemp -d /tmp/usbdac-dsf-gpg.XXXXXX)
record_exit() {
  status=$?
  python3 "$root/native/dsd/tools/write_receipt.py" --scratch "$scratch" --root "$root" --exit "$status"
  python3 -c 'import pathlib,shutil,sys; p=pathlib.Path(sys.argv[1]); assert p.parent==pathlib.Path("/tmp") and p.name.startswith("usbdac-dsf-gpg."); shutil.rmtree(p)' "$gpg_home"
}
trap record_exit EXIT
archive="$root/native/ffmpeg/vendor/ffmpeg-9.1.tar.xz"
printf '%s  %s\n' 1a4d394ae63d190a526cd052eb4415c156b5c5e2df37efab41a7de0b8fde2433 "$archive" | shasum -a 256 -c -
chmod 700 "$gpg_home"
GNUPGHOME="$gpg_home" gpg --batch --import "$root/native/ffmpeg/vendor/ffmpeg-devel.asc" > "$scratch/key-import.log" 2>&1
GNUPGHOME="$gpg_home" gpg --batch --status-fd 1 --verify "$root/native/ffmpeg/vendor/ffmpeg-9.1.tar.xz.asc" "$archive" > "$scratch/signature-status.txt" 2> "$scratch/signature-stderr.log"
awk '$1=="[GNUPG:]" && $2=="VALIDSIG" && $3=="FCF986EA15E6E293A5644F10B4322F04D67658D8" {valid=1} END {exit !valid}' "$scratch/signature-status.txt"
tar -xf "$archive" -C "$scratch"
printf '%s  %s\n' 37cbfe4d1df4fb02c6b5c8d83923c7e4ecabeeb9beef1c6b46aae55185cc0cd0 "$scratch/ffmpeg-9.1/libavformat/dsfdec.c" | shasum -a 256 -c -
printf '%s  %s\n' 70ec39d32d77ee81001ce666c12aa3a9a8737a91c78362387a0afadc4c9ed12b "$scratch/ffmpeg-9.1/libavcodec/dsddec.c" | shasum -a 256 -c -
printf '%s  %s\n' 02b96f08ae94b165b740f034764ffbb6e25d065bd73e59c3fde3d5400490fbd5 "$scratch/ffmpeg-9.1/libavutil/samplefmt.h" | shasum -a 256 -c -
cp -R "$scratch/ffmpeg-9.1" "$scratch/ffmpeg-9.1-patched"
patch -d "$scratch/ffmpeg-9.1-patched" -p1 < "$root/native/dsd/patches/0001-dsf-ceil-valid-bytes-and-type5.patch"
python3 "$root/native/dsd/tools/generate_corpus.py" --output "$scratch/corpus"
sdk=$(xcrun --sdk macosx --show-sdk-path)
cc=$(xcrun --find clang)
ar=$(xcrun --find ar)
ranlib=$(xcrun --find ranlib)
for mode in baseline patched; do
  src="$scratch/ffmpeg-9.1"; [ "$mode" = patched ] && src="$scratch/ffmpeg-9.1-patched"
  mkdir "$scratch/$mode-ffmpeg" "$scratch/$mode-host"
  (cd "$scratch/$mode-ffmpeg"; "$src/configure" --cc="$cc" --ar="$ar" --ranlib="$ranlib" --host-cc="$cc" --extra-cflags="-isysroot $sdk" --extra-ldflags="-isysroot $sdk" --host-cflags="-isysroot $sdk" --host-ldflags="-isysroot $sdk" --disable-everything --disable-programs --disable-doc --disable-network --disable-autodetect --disable-x86asm --disable-avdevice --disable-avfilter --disable-swscale --disable-swresample --disable-shared --enable-static --enable-pic --enable-version3 --enable-avformat --enable-avcodec --enable-avutil --enable-demuxer=dsf --enable-decoder=dsd_lsbf_planar,dsd_msbf_planar > configure.log 2>&1; make -j "$(getconf _NPROCESSORS_ONLN)" > build.log 2>&1)
  cmake -S "$root/native/dsd" -B "$scratch/$mode-host" -DCMAKE_C_COMPILER="$cc" -DCMAKE_OSX_SYSROOT="$sdk" -DFFMPEG_SOURCE="$src" -DFFMPEG_BUILD="$scratch/$mode-ffmpeg" -DDSF_CORPUS="$scratch/corpus" -DDSF_MODE="$mode" -DBUILD_TESTING=ON > "$scratch/$mode-cmake.log" 2>&1
  cmake --build "$scratch/$mode-host" > "$scratch/$mode-host-build.log" 2>&1
  ctest --test-dir "$scratch/$mode-host" --output-on-failure > "$scratch/$mode-ctest.log" 2>&1
done
