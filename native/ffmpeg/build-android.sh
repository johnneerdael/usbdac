#!/usr/bin/env bash
# Build pinned FFmpeg in a caller-supplied, disposable directory. No network access.
set -euo pipefail
if [ "$#" -ne 3 ]; then
  printf 'Usage: %s ABI ANDROID_NDK_ROOT OUTPUT_DIR\n' "$0" >&2
  exit 2
fi
abi=$1
ndk=$2
out=$3
script_dir=$(CDPATH= cd -- "$(dirname -- "$0")" && pwd)
archive="$script_dir/vendor/ffmpeg-9.1.tar.xz"
signature="$script_dir/vendor/ffmpeg-9.1.tar.xz.asc"
key="$script_dir/vendor/ffmpeg-devel.asc"
case "$abi" in
  arm64-v8a) arch=aarch64; target=aarch64-linux-android ;;
  armeabi-v7a) arch=arm; target=armv7a-linux-androideabi ;;
  x86_64) arch=x86_64; target=x86_64-linux-android ;;
  x86) arch=x86; target=i686-linux-android ;;
  *) printf 'Unsupported ABI: %s\n' "$abi" >&2; exit 2 ;;
esac
case "$(uname -s)" in Darwin) host=darwin-x86_64 ;; Linux) host=linux-x86_64 ;; *) printf 'Unsupported host\n' >&2; exit 2 ;; esac
actual_ndk=$(sed -n 's/^Pkg.Revision *= *//p' "$ndk/source.properties")
[ "$actual_ndk" = 28.2.13676358 ] || { printf 'Incorrect NDK: %s\n' "$actual_ndk" >&2; exit 1; }
toolchain="$ndk/toolchains/llvm/prebuilt/$host"
mkdir -p "$out"
out=$(CDPATH= cd -- "$out" && pwd)
verify_dir=$(mktemp -d "${TMPDIR:-/tmp}/usbdac-ffmpeg-verify.XXXXXXXX")
trap 'rm -rf "$verify_dir"' EXIT
chmod 700 "$verify_dir"
sha=$(python3 -c 'import hashlib,sys; print(hashlib.file_digest(open(sys.argv[1], "rb"), "sha256").hexdigest())' "$archive")
[ "$sha" = 1a4d394ae63d190a526cd052eb4415c156b5c5e2df37efab41a7de0b8fde2433 ] || { printf 'FFmpeg archive checksum mismatch\n' >&2; exit 1; }
GNUPGHOME="$verify_dir" gpg --batch --import "$key"
GNUPGHOME="$verify_dir" gpg --batch --status-fd 1 --verify "$signature" "$archive" > "$verify_dir/status"
awk '$1 == "[GNUPG:]" && $2 == "VALIDSIG" && $3 == "FCF986EA15E6E293A5644F10B4322F04D67658D8" { found=1 } END { exit !found }' "$verify_dir/status"
src="$out/source"
build="$out/build"
prefix="$out/install"
rm -rf "$src" "$build" "$prefix"
mkdir -p "$src" "$build" "$prefix"
tar -xJf "$archive" --strip-components=1 -C "$src"
patch_file="$script_dir/patches/ffmpeg-9.1-eac3-presentation.patch"
python3 - "$script_dir/manifest.json" "$patch_file" <<'PYPATCH'
import hashlib, json, pathlib, sys
manifest = json.loads(pathlib.Path(sys.argv[1]).read_text())
patch_file = pathlib.Path(sys.argv[2])
entries = [entry for entry in manifest['patches'] if entry['path'] == 'patches/ffmpeg-9.1-eac3-presentation.patch']
if len(entries) != 1 or hashlib.sha256(patch_file.read_bytes()).hexdigest() != entries[0]['sha256']:
    raise SystemExit('FFmpeg presentation patch checksum mismatch')
PYPATCH
# Refuse offset or fuzzy application: the patch is specific to the verified archive.
if ! patch --batch --fuzz=0 --dry-run -p1 -d "$src" < "$patch_file" > "$verify_dir/patch-dry-run" 2>&1; then
  cat "$verify_dir/patch-dry-run" >&2
  exit 1
fi
if grep -Eiq 'offset|fuzz|FAILED|reject' "$verify_dir/patch-dry-run"; then
  cat "$verify_dir/patch-dry-run" >&2
  exit 1
fi
patch --batch --fuzz=0 -p1 -d "$src" < "$patch_file" > "$verify_dir/patch-apply"
if grep -Eiq 'offset|fuzz|FAILED|reject' "$verify_dir/patch-apply"; then
  cat "$verify_dir/patch-apply" >&2
  exit 1
fi
python3 - "$archive" "$patch_file" "$src" "$out/presentation-source-receipt.json" <<'PYRECEIPT'
import hashlib, json, pathlib, sys
archive, patch_file, source, output = map(pathlib.Path, sys.argv[1:])
def sha(path):
    return hashlib.sha256(path.read_bytes()).hexdigest()
files = ['ac3dec.c', 'ac3dec.h', 'eac3dec.c', 'ac3_parser.c', 'ac3_parser_internal.h', 'usbdac_eac3_presentation.h']
receipt = {'base_archive_sha256': sha(archive), 'patch_sha256': sha(patch_file),
           'patched_source_sha256': {name: sha(source / 'libavcodec' / name) for name in files}}
output.write_text(json.dumps(receipt, indent=2, sort_keys=True) + '\n')
PYRECEIPT
components=()
while read -r kind name; do
  case "$kind" in demuxer|decoder|parser) components+=("--enable-$kind=$name") ;; *) printf 'Invalid component entry: %s\n' "$kind" >&2; exit 1 ;; esac
done < "$script_dir/essential-components.txt"
cd "$build"
"$src/configure" --target-os=android --enable-cross-compile --arch="$arch" \
  --cc="$toolchain/bin/${target}26-clang" --ar="$toolchain/bin/llvm-ar" \
  --ranlib="$toolchain/bin/llvm-ranlib" --strip="$toolchain/bin/llvm-strip" \
  --sysroot="$toolchain/sysroot" --prefix="$prefix" \
  --enable-static --disable-shared --enable-pic --enable-version3 --disable-programs --disable-doc \
  --disable-avdevice --disable-avfilter --disable-swscale --disable-network --disable-autodetect \
  --disable-everything --disable-x86asm --enable-avformat --enable-avcodec --enable-avutil \
  --enable-swresample --enable-zlib "${components[@]}"
python3 "$script_dir/component-receipt.py" "$build" "$out/components-resolved.json" "$script_dir/essential-components.txt" "$abi"
make -j"${USBDAC_FFMPEG_JOBS:-4}"
make install
# Private static-link include: this build prefix is not a public Android SDK header.
cp "$src/libavcodec/usbdac_eac3_presentation.h" "$prefix/include/libavcodec/"
cp ffbuild/config.log config.h config_components.h "$out/"
"$toolchain/bin/${target}26-clang" --version > "$out/clang-version.txt"
