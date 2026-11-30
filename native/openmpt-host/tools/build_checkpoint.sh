#!/bin/bash
set -euo pipefail
root=$(cd "$(dirname "$0")/../../.." && pwd)
scratch=${1:?fresh absolute scratch path};archive=${2:?official pinned Makefile archive};source_receipt=${3:?approved source preparation receipt}
case "$scratch" in /*) ;; *) echo 'scratch must be absolute' >&2;exit 2;;esac
scratch=$(python3 -c 'import pathlib,sys;print(pathlib.Path(sys.argv[1]).resolve())' "$scratch")
case "$scratch/" in "$root/"*) echo 'scratch must be outside repository' >&2;exit 2;;esac
[ ! -e "$scratch" ] || { echo 'refusing existing scratch' >&2;exit 2; }
mkdir -p "$scratch"
record_exit() { status=$?; python3 "$root/native/openmpt-host/tools/write_receipt.py" --root "$root" --scratch "$scratch" --archive "$archive" --source-receipt "$source_receipt" --exit "$status"; }
trap record_exit EXIT
printf '%s  %s\n' a66b192efae0611c45a9b81ed71ea17c47eeb727891ccefe8407f5ccf4e7e2b0 "$source_receipt" | shasum -a 256 -c -
printf '%s  %s\n' 95073a10d33d0ed4352f41b68edccb9636002d2626f9fd2e00b191fcaabdd876 "$archive" | shasum -a 256 -c -
mkdir "$scratch/source"
tar -xf "$archive" -C "$scratch/source" --strip-components 1
printf '%s  %s\n' 2c999e99533c10a347916a72e075bacf10fcedeff793bd90d41d812b46161da2 "$scratch/source/LICENSE" | shasum -a 256 -c -
python3 "$root/native/openmpt-host/tools/generate_corpus.py" --output "$scratch/corpus"
cc=$(xcrun --find clang);cxx=$(xcrun --find clang++);ar=$(xcrun --find ar);ranlib=$(xcrun --find ranlib);sdk=$(xcrun --sdk macosx --show-sdk-path)
"$cc" --version > "$scratch/compiler.txt"
cmake -S "$root/native/openmpt-host" -B "$scratch/host" -DCMAKE_C_COMPILER="$cc" -DCMAKE_CXX_COMPILER="$cxx" -DCMAKE_AR="$ar" -DCMAKE_RANLIB="$ranlib" -DCMAKE_OSX_SYSROOT="$sdk" -DOPENMPT_SOURCE="$scratch/source" -DOPENMPT_ARCHIVE="$scratch/source/bin/libopenmpt.a" -DTRACKER_CORPUS="$scratch/corpus" -DBUILD_TESTING=ON > "$scratch/host-configure.log" 2>&1
cmake --build "$scratch/host" --verbose > "$scratch/host-build.log" 2>&1
rg -q -- '-fPIC' "$scratch/host-build.log"
rg -q -- '-std=c\+\+17' "$scratch/host-build.log"
rg -q -- '-isysroot' "$scratch/host-build.log"
if rg -n -- '-ffast-math|-march=native' "$scratch/host-build.log"; then
  echo 'unexpected fast-math or native CPU tuning' >&2; exit 1
fi
xcrun ar -t "$scratch/source/bin/libopenmpt.a" > "$scratch/archive-objects.txt"
xcrun nm -u "$scratch/source/bin/libopenmpt.a" > "$scratch/archive-undefined.txt"
if rg -n '(_inflate|_deflate|_ogg_|_vorbis_|_mpg123_|_stb_vorbis|miniz)' "$scratch/archive-undefined.txt" > "$scratch/forbidden-undefined.txt"; then
  echo 'optional codec symbol escaped the starter closure' >&2
  exit 1
fi
xcrun otool -L "$scratch/host/openmpt_case" > "$scratch/host-linkage.txt"
if rg -i 'libz\.|libogg|libvorbis|libmpg123' "$scratch/host-linkage.txt"; then
  echo 'optional codec library escaped the starter closure' >&2
  exit 1
fi
ctest --test-dir "$scratch/host" --output-on-failure > "$scratch/ctest.log" 2>&1
