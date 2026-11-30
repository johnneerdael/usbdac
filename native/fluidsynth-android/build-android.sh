#!/bin/bash
set -euo pipefail
if [ "$#" -ne 4 ]; then
  printf 'Usage: %s ABI NDK_ROOT VERIFIED_STAGE OUTPUT_ROOT\n' "$0" >&2
  exit 2
fi
abi=$1
ndk=$2
stage=$3
output=$4
case "$abi" in arm64-v8a|armeabi-v7a|x86_64|x86) ;; *) printf 'Unsupported ABI: %s\n' "$abi" >&2; exit 2;; esac
[[ "$stage" = /* && "$output" = /* && "$ndk" = /* ]] || { printf 'Paths must be absolute\n' >&2; exit 2; }
script_dir=$(cd "$(dirname "$0")" && pwd)
cmake_bin=${USBDAC_CMAKE:?Set USBDAC_CMAKE to the SDK CMake 3.22.1 executable}
ninja_bin=${USBDAC_NINJA:?Set USBDAC_NINJA to the Ninja bundled with SDK CMake}
[[ "$ninja_bin" = /* && -x "$ninja_bin" ]] || { printf "USBDAC_NINJA must be an absolute executable path\n" >&2; exit 2; }
[[ "$cmake_bin" = /* && -x "$cmake_bin" ]] || { printf "USBDAC_CMAKE must be an absolute executable path\n" >&2; exit 2; }
cmake_package=$(dirname "$(dirname "$cmake_bin")")
[[ "$cmake_bin" = "$cmake_package/bin/cmake" && "$ninja_bin" = "$cmake_package/bin/ninja" ]] || { printf "CMake and Ninja must come from the same SDK package\n" >&2; exit 2; }
[[ -f "$cmake_package/source.properties" ]] || { printf "SDK CMake package metadata required\n" >&2; exit 2; }
python3 - "$cmake_package/source.properties" <<'PYMETA'
import pathlib, sys
properties = {}
for line in pathlib.Path(sys.argv[1]).read_text().splitlines():
    if '=' in line:
        key, value = line.split('=', 1)
        properties[key.strip()] = value.strip()
if properties.get('Pkg.Revision') != '3.22.1':
    raise SystemExit('SDK CMake package revision 3.22.1 required')
PYMETA
banner=$("$cmake_bin" --version | sed -n '1p')
[[ "$banner" = "cmake version 3.22.1" || "$banner" =~ ^cmake\ version\ 3\.22\.1-[A-Za-z0-9._-]+$ ]] || { printf "CMake 3.22.1 SDK executable required\n" >&2; exit 2; }
python3 - "$stage" <<'PY'
import hashlib, pathlib, sys
stage = pathlib.Path(sys.argv[1])
for name, expected in {
    'inputs/fluidsynth-cd8b576.tar.gz': '2a0ddb3563ae72830f0020923186e505260544031a285cc37699833eb9908813',
    'inputs/gcem-012ae73.zip': '28159274c54e9640354852e172d10d88eb159f4e7f2fea42edbcd20105ed3526',
    'patches/0001-private-scoped-loader.patch': 'd287c8faf25c0280efd8c11b795c82ee76d10a3edcc79702f6a2ec5d04c0ef2d',
}.items():
    h = hashlib.sha256()
    with (stage / name).open('rb') as f:
        for chunk in iter(lambda: f.read(1048576), b''): h.update(chunk)
    if h.hexdigest() != expected: raise SystemExit('input hash mismatch: ' + name)
PY
python3 - "$script_dir" "$output" "$abi" "${USBDAC_SCOPED_STOCK_PROBE:-0}" <<'PYOUTPUT'
import os
from pathlib import Path
import shutil
import sys

script_dir, output_arg, abi, stock = sys.argv[1:]
if stock not in ('0', '1'):
    raise SystemExit('Invalid scoped stock probe selector')
repo = Path(script_dir).resolve().parents[1]
root = repo / 'android/usbdac-formats-specialist-fluidsynth/build/fluidsynth'
expected = root / (abi + ('-stock' if stock == '1' else ''))
output = Path(os.path.abspath(output_arg))
if output != expected:
    raise SystemExit('Refusing output outside the ABI-owned Gradle directory')
for parent in [repo / 'android', repo / 'android/usbdac-formats-specialist-fluidsynth',
               repo / 'android/usbdac-formats-specialist-fluidsynth/build', root, output]:
    if parent.is_symlink():
        raise SystemExit('Refusing symlink in output path')
output.mkdir(parents=True, exist_ok=True)
marker = output / '.usbdac-fluidsynth-owned'
marker_content = f'usbdac-fluidsynth-v1:{abi}:{stock}\n'
if marker.is_symlink():
    raise SystemExit('Refusing symlinked ownership marker')
if marker.exists():
    if not marker.is_file() or marker.read_text() != marker_content:
        raise SystemExit('Refusing invalid ownership marker')
    for child in output.iterdir():
        if child.name not in ('.usbdac-fluidsynth-owned', 'source', 'build'):
            raise SystemExit('Refusing unexpected output outside owned source and build trees')
    for name in ('source', 'build'):
        owned = output / name
        if owned.is_symlink():
            raise SystemExit('Refusing symlinked owned output')
        if owned.exists():
            if not owned.is_dir():
                raise SystemExit('Refusing non-directory owned output')
            shutil.rmtree(owned)
else:
    # Gradle may create only these parents for the declared archive output.
    allowed = {Path('build'), Path('build/fluid'), Path('build/fluid/src')}
    for item in output.rglob('*'):
        if item.is_symlink() or not item.is_dir() or item.relative_to(output) not in allowed:
            raise SystemExit('Refusing unmarked source, files, symlinks or unexpected output')
    marker.write_text(marker_content)
(output / 'source').mkdir()
PYOUTPUT
tar -xzf "$stage/inputs/fluidsynth-cd8b576.tar.gz" -C "$output/source"
unzip -q "$stage/inputs/gcem-012ae73.zip" -d "$output/source"
fluid="$output/source/fluidsynth-cd8b576ae6d33b805378356e5b33ec9f9c5b2e1b"
gcem="$output/source/gcem-012ae73c6d0a2cb09ffe86475f5c6fba3926e200/include"
if [[ "${USBDAC_SCOPED_STOCK_PROBE:-0}" != 1 ]]; then
  patch -d "$fluid" -p1 -i "$stage/patches/0001-private-scoped-loader.patch"
fi
"$cmake_bin" -S "$script_dir" -B "$output/build" -G Ninja \
  -DCMAKE_TOOLCHAIN_FILE="$ndk/build/cmake/android.toolchain.cmake" \
  -DANDROID_ABI="$abi" -DANDROID_PLATFORM=android-26 -DANDROID_STL=c++_shared \
  -DCMAKE_BUILD_TYPE=Release -DCMAKE_EXPORT_COMPILE_COMMANDS=ON -DCMAKE_MAKE_PROGRAM="$ninja_bin" \
  -DFLUID_SOURCE="$fluid" -DGCEM_INCLUDE_DIR="$gcem" \
  -DUSBDAC_SCOPED_STOCK_PROBE="${USBDAC_SCOPED_STOCK_PROBE:-0}"
"$cmake_bin" --build "$output/build" --target libfluidsynth --verbose
