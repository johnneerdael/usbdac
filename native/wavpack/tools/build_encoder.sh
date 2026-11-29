#!/bin/sh
# Host-only fixture encoder; run in the authorized checkpoint, never in player builds.
set -eu
archive=$1
scratch=$2
mkdir -p "$scratch/source" "$scratch/build"
actual=$(shasum -a 256 "$archive" | cut -d ' ' -f 1)
[ "$actual" = b5291bc4e6d69ebbd3da3800c5bf4a70f19bb92679b23e09b3b612c1e648d1ff ]
tar -xf "$archive" -C "$scratch/source"
cmake -S "$scratch/source/wavpack-5.9.0" -B "$scratch/build" -DWAVPACK_BUILD_PROGRAMS=ON -DWAVPACK_ENABLE_THREADS=OFF -DWAVPACK_ENABLE_ASM=OFF -DWAVPACK_ENABLE_LEGACY=OFF -DWAVPACK_ENABLE_DSD=ON -DBUILD_SHARED_LIBS=OFF
cmake --build "$scratch/build" --target wavpackapp wvunpack
