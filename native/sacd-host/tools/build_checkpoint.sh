#!/bin/bash
set -euo pipefail
root=$(cd "$(dirname "$0")/../../.." && pwd)
scratch=${1:?fresh absolute external scratch path required}
cc0=${2:?path to the retained pinned CC0 fixture required}
jobs=${USBDAC_SACD_JOBS:-4}
case "$jobs" in 1|2|3|4|5|6|7|8) ;; *) echo 'USBDAC_SACD_JOBS must be between 1 and 8' >&2; exit 2;; esac
case "$scratch" in /*) ;; *) exit 2;; esac
scratch=$(python3 -c 'import pathlib,sys; print(pathlib.Path(sys.argv[1]).resolve())' "$scratch")
case "$scratch/" in "$root/"*) echo 'scratch must be outside the repository' >&2; exit 2;; esac
[ ! -e "$scratch" ] || { echo 'scratch already exists' >&2; exit 2; }
mkdir -p "$scratch"
gpg_home=$(mktemp -d /tmp/usbdac-sacd-gpg.XXXXXX)
record_exit() {
  status=$?
  python3 "$root/native/sacd-host/tools/write_receipt.py" "$root" "$scratch" "$cc0" "$status"
  rm -rf "$gpg_home"
}
trap record_exit EXIT
archive="$root/native/ffmpeg/vendor/ffmpeg-9.1.tar.xz"
signature="$archive.asc"
key="$root/native/ffmpeg/vendor/ffmpeg-devel.asc"
printf '%s  %s\n' 1a4d394ae63d190a526cd052eb4415c156b5c5e2df37efab41a7de0b8fde2433 "$archive" | shasum -a 256 -c -
printf '%s  %s\n' 8c0bf6017492434e11766c6cc841b30e4a6b31e896eaf813de0acd05757fd50e "$signature" | shasum -a 256 -c -
printf '%s  %s\n' 397b3becedcd5a98769967ff1ff8501ddc89f8368b8f766e4701377d7dbaabe5 "$key" | shasum -a 256 -c -
printf '%s  %s\n' ee7bf6a60acf97206fe30d12063d6e77e599a66252bac9697f190bdd36538fdf "$root/native/sacd-host/upstream/sacddec.c" | shasum -a 256 -c -
printf '%s  %s\n' 98094d073f9989696352cad8d387ccb49373fd568a2ab77fd199d47f365ae6a8 "$cc0" | shasum -a 256 -c -
chmod 700 "$gpg_home"
GNUPGHOME="$gpg_home" gpg --batch --import "$key" > "$scratch/key-import.log" 2>&1
GNUPGHOME="$gpg_home" gpg --batch --status-fd 1 --verify "$signature" "$archive" > "$scratch/signature-status.txt" 2> "$scratch/signature-stderr.log"
awk '$1=="[GNUPG:]" && $2=="VALIDSIG" && $3=="FCF986EA15E6E293A5644F10B4322F04D67658D8" {valid=1} END {exit !valid}' "$scratch/signature-status.txt"
tar -xf "$archive" -C "$scratch"
cp -R "$scratch/ffmpeg-9.1" "$scratch/baseline-source"
cp -R "$scratch/ffmpeg-9.1" "$scratch/patched-source"
python3 "$root/native/sacd-host/tools/register.py" "$scratch/baseline-source" "$root/native/sacd-host/upstream/sacddec.c"
python3 "$root/native/sacd-host/tools/register.py" "$scratch/patched-source" "$root/native/sacd-host/backport/sacddec.c" --helpers "$root/native/sacd-host/src"
python3 "$root/native/sacd-host/tests/generate_fixtures.py" --output "$scratch/corpus"
sdk=$(xcrun --sdk macosx --show-sdk-path)
cc=$(xcrun --find clang)
ar=$(xcrun --find ar)
ranlib=$(xcrun --find ranlib)
test_status=0
for mode in baseline patched; do
  src="$scratch/$mode-source"
  mkdir "$scratch/$mode-build"
  (cd "$scratch/$mode-build"; "$src/configure" --cc="$cc" --ar="$ar" --ranlib="$ranlib" --host-cc="$cc" --extra-cflags="-isysroot $sdk" --extra-ldflags="-isysroot $sdk" --host-cflags="-isysroot $sdk" --host-ldflags="-isysroot $sdk" --disable-everything --disable-programs --disable-doc --disable-network --disable-autodetect --disable-iconv --disable-x86asm --disable-avdevice --disable-avfilter --disable-swscale --disable-swresample --disable-shared --enable-static --enable-pic --enable-version3 --enable-avformat --enable-avcodec --enable-avutil --enable-demuxer=sacd --enable-decoder=dst,dsd_msbf > configure.log 2>&1; make -j "$jobs" > build.log 2>&1)
  cmake -S "$root/native/sacd-host" -B "$scratch/$mode-host" -DCMAKE_C_COMPILER="$cc" -DCMAKE_OSX_SYSROOT="$sdk" -DFFMPEG_SOURCE="$src" -DFFMPEG_BUILD="$scratch/$mode-build" -DSACD_CORPUS="$scratch/corpus" -DSACD_MODE="$mode" -DSACD_CC0="$cc0" -DBUILD_TESTING=ON > "$scratch/$mode-cmake.log" 2>&1
  cmake --build "$scratch/$mode-host" > "$scratch/$mode-host-build.log" 2>&1
  ctest --test-dir "$scratch/$mode-host" --verbose > "$scratch/$mode-ctest.log" 2>&1 || test_status=1
done
exit "$test_status"
