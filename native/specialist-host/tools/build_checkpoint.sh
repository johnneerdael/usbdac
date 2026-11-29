#!/bin/bash
set -euo pipefail
root=$(cd "$(dirname "$0")/../../.." && pwd)
scratch=${1:?provide a fresh absolute scratch path outside the repository}
stage=${2:?provide verified source archive directory}
font=${3:?provide unchanged publisher SF2 path}
notices=${4:?provide directory with exact publisher notices}
stage=$(python3 -c 'import pathlib,sys;print(pathlib.Path(sys.argv[1]).resolve())' "$stage")
font=$(python3 -c 'import pathlib,sys;print(pathlib.Path(sys.argv[1]).resolve())' "$font")
notices=$(python3 -c 'import pathlib,sys;print(pathlib.Path(sys.argv[1]).resolve())' "$notices")
case "$scratch" in /*) ;; *) echo 'scratch must be absolute' >&2;exit 2;;esac
scratch=$(python3 -c 'import pathlib,sys;print(pathlib.Path(sys.argv[1]).resolve())' "$scratch")
case "$scratch/" in "$root/"*) echo 'scratch must be outside repository' >&2;exit 2;;esac
[ ! -e "$scratch" ] || { echo 'refusing existing scratch' >&2;exit 2; }
mkdir -p "$scratch"
record_exit() { status=$?; python3 "$root/native/specialist-host/tools/write_receipt.py" --root "$root" --scratch "$scratch" --stage "$stage" --font "$font" --notices "$notices" --exit "$status"; }
trap record_exit EXIT
printf '%s  %s\n' 5ad8d737e13c7f01f5b9674872a82a92b4ba253603e8ed14b9db12293550b4b9 "$notices/MuseScore_General_License.md" | shasum -a 256 -c -
printf '%s  %s\n' e4ee85d097cda49a7926ea73e59ea8b7bb90d6ad715f82d20c6bfddf5dcfeb4c "$notices/MuseScore_General_Readme.md" | shasum -a 256 -c -
printf '%s  %s\n' cbec757614fa47d2ba71a2f1276bf010918261d94987cfb678352e9755e9bdd4 "$notices/MuseScore_General_Sample_Sources.csv" | shasum -a 256 -c -
printf '%s  %s\n' 19fbda185cbe1492d2525b13ba882ad20fcdbbfa739622bc9edcaa899c46cdb4 "$notices/MuseScore_General_Changelog.md" | shasum -a 256 -c -
printf '%s  %s\n' 1f930dd1f133c1f97a94fe3acb8db34372cf4c01ffdb2b3ff4ca72f9494121e9 "$notices/VERSION" | shasum -a 256 -c -
printf '%s  %s\n' ee51d2c4b1525e70f19a45909c4fd7a2e26d91d115fa89dbf5a6bc413d8b9bf3 "$font" | shasum -a 256 -c -
printf '%s  %s\n' 2a0ddb3563ae72830f0020923186e505260544031a285cc37699833eb9908813 "$stage/fluidsynth-cd8b576.tar.gz" | shasum -a 256 -c -
printf '%s  %s\n' 28159274c54e9640354852e172d10d88eb159f4e7f2fea42edbcd20105ed3526 "$stage/gcem-012ae73.zip" | shasum -a 256 -c -
mkdir "$scratch/stock-src" "$scratch/private-src" "$scratch/gcem"
tar -xf "$stage/fluidsynth-cd8b576.tar.gz" -C "$scratch/stock-src" --strip-components 1
tar -xf "$stage/fluidsynth-cd8b576.tar.gz" -C "$scratch/private-src" --strip-components 1
unzip -q "$stage/gcem-012ae73.zip" -d "$scratch/gcem"
patch -d "$scratch/private-src" -p1 < "$root/native/specialist-host/patches/0001-private-scoped-loader.patch"
python3 "$root/native/specialist-host/tools/sf2_inventory.py" --sf2 "$font" --output "$scratch/inventory.json"
python3 "$root/native/specialist-host/tools/generate_smf.py" --output "$scratch/midi"
cc=$(xcrun --find clang);cxx=$(xcrun --find clang++);ar=$(xcrun --find ar);ranlib=$(xcrun --find ranlib);sdk=$(xcrun --sdk macosx --show-sdk-path)
for mode in stock private; do
 enabled=OFF;[ "$mode" = private ] && enabled=ON
 cmake -S "$root/native/specialist-host" -B "$scratch/$mode" -DCMAKE_C_COMPILER="$cc" -DCMAKE_CXX_COMPILER="$cxx" -DCMAKE_AR="$ar" -DCMAKE_RANLIB="$ranlib" -DCMAKE_OSX_SYSROOT="$sdk" -DFLUID_SOURCE="$scratch/$mode-src" -DGCEM_INCLUDE_DIR="$scratch/gcem/gcem-012ae73c6d0a2cb09ffe86475f5c6fba3926e200/include" -DSF2_PATH="$font" -DINVENTORY_PATH="$scratch/inventory.json" -DMIDI_PATH="$scratch/midi" -DHOST_MODE="$mode" -DUSBDAC_PRIVATE_RENDER_ONLY="$enabled" -DBUILD_TESTING=ON > "$scratch/$mode-configure.log" 2>&1
 cmake --build "$scratch/$mode" --target specialist_case smf0_test -j "$(getconf _NPROCESSORS_ONLN)" > "$scratch/$mode-build.log" 2>&1
 ctest --test-dir "$scratch/$mode" -R '^specialist_(real_sf2|smf0)$' --output-on-failure > "$scratch/$mode-ctest.log" 2>&1
done
