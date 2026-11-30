#!/usr/bin/env bash
# SPDX-License-Identifier: GPL-3.0-only
set -euo pipefail
if [ "$#" -ne 1 ]; then echo "Usage: $0 disposable-output-directory" >&2; exit 2; fi
script_dir=$(CDPATH= cd -- "$(dirname -- "$0")" && pwd)
archive="$script_dir/../../ffmpeg/vendor/ffmpeg-9.1.tar.xz"
out=$1
actual=$(shasum -a 256 "$archive" | awk '{print $1}')
[ "$actual" = 1a4d394ae63d190a526cd052eb4415c156b5c5e2df37efab41a7de0b8fde2433 ] || { echo 'FFmpeg source hash mismatch' >&2; exit 1; }
verify=$(mktemp -d "${TMPDIR:-/tmp}/usbdac-iec-verify.XXXXXXXX")
trap 'rm -rf "$verify"' EXIT
chmod 700 "$verify"
GNUPGHOME="$verify" gpg --batch --import "$script_dir/../../ffmpeg/vendor/ffmpeg-devel.asc"
GNUPGHOME="$verify" gpg --batch --status-fd 1 --verify "$archive.asc" "$archive" > "$verify/status"
awk '$1 == "[GNUPG:]" && $2 == "VALIDSIG" && $3 == "FCF986EA15E6E293A5644F10B4322F04D67658D8" { found=1 } END { exit !found }' "$verify/status"
mkdir -p "$out/source" "$out/build" "$out/install"
out=$(CDPATH= cd -- "$out" && pwd)
tar -xJf "$archive" --strip-components=1 -C "$out/source"
patch_file="$script_dir/../patches/ffmpeg9-pr24424-mat-only.patch"
[ "$(shasum -a 256 "$patch_file" | awk '{print $1}')" = 10babc8d4622b0be258306e5c5fcb05c2c49a2f24b8d0c73d31974dce5d54b76 ] || { echo 'MAT-only patch hash mismatch' >&2; exit 1; }
git -C "$out/source" apply --check "$patch_file"
git -C "$out/source" apply "$patch_file"
[ "$(shasum -a 256 "$out/source/libavformat/spdifenc.c" | awk '{print $1}')" = 3c34d120902054e34287a4b842caaac048a28e4c6571f5644c9dbbcdf0328d1d ] || { echo 'Patched SPDIF source hash mismatch' >&2; exit 1; }
cd "$out/build"
tools=()
if [ "$(uname -s)" = Darwin ]; then
  export SDKROOT="$(xcrun --sdk macosx --show-sdk-path)"
  export USBDAC_ORACLE_CC="$(xcrun -f clang)"
  tools+=("--cc=$USBDAC_ORACLE_CC" "--ar=$(xcrun -f ar)" "--ranlib=$(xcrun -f ranlib)" "--sysroot=$SDKROOT" "--host-cflags=-isysroot $SDKROOT" "--host-ldflags=-isysroot $SDKROOT")
fi
"$out/source/configure" "${tools[@]}" --prefix="$out/install" --disable-everything --disable-autodetect --disable-network --disable-doc --disable-debug --disable-shared --enable-static --disable-x86asm --enable-ffmpeg --enable-ffprobe --enable-avcodec --enable-avformat --enable-avutil --enable-avfilter --enable-swresample --enable-protocol=file --enable-demuxer=pcm_s16le,ac3,eac3,truehd,mlp --enable-muxer=ac3,eac3,truehd,mlp,pcm_s16le,spdif --enable-encoder=ac3,eac3,truehd,mlp,pcm_s16le --enable-decoder=pcm_s16le,truehd,mlp --enable-parser=ac3,mlp --enable-filter=aresample,aformat,anull
make -j"${USBDAC_ORACLE_JOBS:-4}"
make install

python3 "$script_dir/record_mat_tail_oracle.py" "$out"
