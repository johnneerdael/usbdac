#!/bin/bash
# Build the isolated, pinned DSF decoder into an archive-owned Gradle directory.
set -euo pipefail
if [ "$#" -ne 4 ]; then echo 'usage: build_dsf_android.sh ABI NDK WORK_DIR JNI_DIR' >&2; exit 2; fi
abi=$1; ndk=$2; work=$3; jni=$4
root=$(cd "$(dirname "$0")/../../../../.." && pwd)
case "$abi" in
  arm64-v8a) arch=aarch64; target=aarch64-linux-android;;
  armeabi-v7a) arch=arm; target=armv7a-linux-androideabi;;
  x86_64) arch=x86_64; target=x86_64-linux-android;;
  x86) arch=x86; target=i686-linux-android;;
  *) exit 2;;
esac
case "$(uname -s)" in Darwin) host=darwin-x86_64;; Linux) host=linux-x86_64;; *) exit 2;; esac
[ "$(sed -n 's/^Pkg.Revision *= *//p' "$ndk/source.properties")" = 28.2.13676358 ] || exit 1
archive="$root/native/ffmpeg/vendor/ffmpeg-9.1.tar.xz"
signature="$archive.asc"; key="$root/native/ffmpeg/vendor/ffmpeg-devel.asc"
patchfile="$root/native/dsd/patches/0001-dsf-ceil-valid-bytes-and-type5.patch"
printf '%s  %s\n' 1a4d394ae63d190a526cd052eb4415c156b5c5e2df37efab41a7de0b8fde2433 "$archive" | shasum -a 256 -c -
printf '%s  %s\n' 6c4ab92a8665cfa70e344ba910b6d7bec20e7dd61eb0c84740c41b432655cc19 "$patchfile" | shasum -a 256 -c -
mkdir -p "$work" "$jni/$abi"
verify=$(mktemp -d "${TMPDIR:-/tmp}/usbdac-dsf-build.XXXXXXXX")
trap 'rm -rf "$verify"' EXIT
chmod 700 "$verify"
GNUPGHOME="$verify" gpg --batch --import "$key" > /dev/null
GNUPGHOME="$verify" gpg --batch --status-fd 1 --verify "$signature" "$archive" > "$verify/status"
awk '$1=="[GNUPG:]" && $2=="VALIDSIG" && $3=="FCF986EA15E6E293A5644F10B4322F04D67658D8" {valid=1} END {exit !valid}' "$verify/status"
rm -rf "$work/source" "$work/ffmpeg" "$work/jni"
mkdir -p "$work/source" "$work/ffmpeg"
tar -xf "$archive" --strip-components=1 -C "$work/source"
patch -d "$work/source" -p1 < "$patchfile"
python3 "$root/native/sacd-host/tools/register.py" "$work/source" "$root/native/sacd-host/backport/sacddec.c" --helpers "$root/native/sacd-host/src"
tc="$ndk/toolchains/llvm/prebuilt/$host"
(cd "$work/ffmpeg"; "$work/source/configure" --target-os=android --enable-cross-compile --arch="$arch" \
 --cc="$tc/bin/${target}26-clang" --ar="$tc/bin/llvm-ar" --ranlib="$tc/bin/llvm-ranlib" \
 --sysroot="$tc/sysroot" --disable-everything --disable-programs --disable-doc --disable-network \
 --disable-autodetect --disable-protocols --disable-encoders --disable-muxers --disable-parsers --disable-bsfs \
 --disable-x86asm --disable-avdevice --disable-avfilter --disable-swscale --disable-swresample \
 --disable-shared --enable-static --enable-pic --enable-version3 --enable-avformat --enable-avcodec --enable-avutil \
 --enable-demuxer=dsf,sacd --enable-decoder=dsd_lsbf_planar,dsd_msbf_planar,dsd_msbf,dst; make -j"${USBDAC_DSF_JOBS:-4}")
cmake -S "$root/native/dsf-android" -B "$work/jni" -DCMAKE_TOOLCHAIN_FILE="$ndk/build/cmake/android.toolchain.cmake" \
 -DANDROID_ABI="$abi" -DANDROID_PLATFORM=26 -DUSBDAC_DSD_EXTENDED=ON -DFFMPEG_SOURCE="$work/source" -DFFMPEG_BUILD="$work/ffmpeg"
cmake --build "$work/jni" --parallel "${USBDAC_DSF_JOBS:-4}"
cp "$work/jni/libusbdac_dsf_private.so" "$jni/$abi/libusbdac_dsf_private.so"
