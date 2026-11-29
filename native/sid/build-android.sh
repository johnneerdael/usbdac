#!/bin/sh
# Out-of-tree upstream Autotools builds. One fresh output directory per ABI/job.
set -eu
abi=$1
ndk=$2
out=$3
player_archive=$4
resid_archive=$5
root=$(CDPATH= cd -- "$(dirname "$0")" && pwd)
case "$abi" in
 arm64-v8a) host=aarch64-linux-android; compiler=aarch64-linux-android26;;
 armeabi-v7a) host=arm-linux-androideabi; compiler=armv7a-linux-androideabi26;;
 x86_64) host=x86_64-linux-android; compiler=x86_64-linux-android26;;
 x86) host=i686-linux-android; compiler=i686-linux-android26;;
 *) echo 'unsupported ABI' >&2; exit 2;;
esac
case "$(uname -s)-$(uname -m)" in Darwin-*) prebuilt=darwin-x86_64;; Linux-x86_64) prebuilt=linux-x86_64;; *) echo 'unsupported NDK host' >&2; exit 2;; esac
toolchain="$ndk/toolchains/llvm/prebuilt/$prebuilt/bin"
test -x "$toolchain/$compiler-clang"
test "$(sed -n 's/^Pkg.Revision *= *//p' "$ndk/source.properties")" = 28.2.13676358
if test -e "$out"; then echo "refusing existing SID build directory: $out" >&2; exit 2; fi
mkdir -p "$out"
out=$(CDPATH= cd -- "$out" && pwd)
mkdir -p "$out/source" "$out/residfp" "$out/sidplayfp" "$out/stage/lib/pkgconfig"
printf '%s  %s\n' 337232064cfc098309237008eb16f583276d741bfc32bdc4d4f09409a8b042ff "$player_archive" 6de8880dcfc11b993107f71b538262f08ae07fd0e595297ce776f641b5435b38 "$resid_archive" | shasum -a 256 -c -
tar -xf "$resid_archive" -C "$out/source"
tar -xf "$player_archive" -C "$out/source"
export CC="$toolchain/$compiler-clang" CXX="$toolchain/$compiler-clang++" AR="$toolchain/llvm-ar" RANLIB="$toolchain/llvm-ranlib" STRIP="$toolchain/llvm-strip"
unset CPPFLAGS CFLAGS CXXFLAGS LDFLAGS LIBS PKG_CONFIG_SYSTEM_LIBRARY_PATH PKG_CONFIG_SYSTEM_INCLUDE_PATH MAKEFLAGS MAKEOVERRIDES GNUMAKEFLAGS ACLOCAL_PATH
export LIBGCRYPT_CFLAGS= LIBGCRYPT_LIBS=
export PKG_CONFIG_LIBDIR="$out/stage/lib/pkgconfig" PKG_CONFIG_PATH= PKG_CONFIG_SYSROOT_DIR=
cd "$out/residfp"
"$out/source/libresidfp-1.3.0/configure" --host="$host" --prefix="$out/stage" --disable-shared --enable-static --with-pic --disable-tests --with-simd=none --disable-lto --disable-debug
make V=1 src/libresidfp.la > "$out/residfp-build.log" 2>&1
mkdir -p "$out/stage/lib" "$out/stage/include/residfp"
cp src/.libs/libresidfp.a "$out/stage/lib/"
cp "$out/source/libresidfp-1.3.0/src/residfp/"*.h "$out/stage/include/residfp/"
cp src/residfp/*.h "$out/stage/include/residfp/"
cp libresidfp.pc "$out/stage/lib/pkgconfig/"
test "$(pkg-config --modversion libresidfp)" = 1.3.0
test "$(pkg-config --variable=libdir libresidfp)" = "$out/stage/lib"
cd "$out/sidplayfp"
"$out/source/libsidplayfp-3.1.2/configure" --host="$host" --prefix="$out/stage" --disable-shared --enable-static --with-pic --disable-tests --disable-testsuite --with-exsid=no --with-usbsid=no --disable-lto --disable-debug
if grep -Eq '^[[:space:]]*LIBGCRYPT_(CFLAGS|LIBS)[[:space:]]*[:?+]?=[[:space:]]*[^[:space:]#]' Makefile; then echo "nonempty crypto configuration" >&2; exit 1; fi
if ! grep -q '^#define HAVE_RESIDFP 1' src/config.h; then echo 'reSIDfp was not enabled' >&2; exit 1; fi
if grep -Eq '^#define (HAVE_LIBGCRYPT|HAVE_EXSID|HAVE_USBSID|HAVE_LIBUSB|HAVE_FTDI|HAVE_FTD2XX) 1' src/config.h; then echo 'forbidden dependency enabled' >&2; exit 1; fi
make V=1 src/libsidplayfp.la > "$out/player-build.log" 2>&1
if grep -Ei -- "(^|[[:space:]])(-l(gcrypt|gpg-error|usb-1\.0|ftdi1|ftd2xx|exsid)|-I[^ ]*gcrypt|/[^ ]*lib(gcrypt|gpg-error)[^ ]*)" "$out/player-build.log" "$out/residfp-build.log"; then echo "forbidden native dependency in commands" >&2; exit 1; fi
mkdir -p "$out/stage/include/sidplayfp/builders"
cp src/.libs/libsidplayfp.a "$out/stage/lib/"
cp "$out/source/libsidplayfp-3.1.2/src/sidplayfp/"*.h "$out/stage/include/sidplayfp/"
cp src/sidplayfp/*.h "$out/stage/include/sidplayfp/"
cp "$out/source/libsidplayfp-3.1.2/src/builders/residfp-builder/residfp.h" "$out/stage/include/sidplayfp/builders/"
"$AR" t "$out/stage/lib/libsidplayfp.a" > "$out/stage/player-archive-members.txt"
"$toolchain/llvm-nm" -C -A "$out/stage/lib/libsidplayfp.a" "$out/stage/lib/libresidfp.a" > "$out/stage/native-symbols.txt"
if grep -Ei "MUS::|gcry_|gpg_error|exsid|usbsid|libusb|ftdi" "$out/stage/native-symbols.txt"; then echo "forbidden native symbols" >&2; exit 1; fi
cp config.log "$out/stage/player-config.log"
cp "$out/residfp/config.log" "$out/stage/residfp-config.log"
cp src/config.h "$out/stage/player-config.h"
cp src/sidplayfp/sidversion.h "$out/stage/player-sidversion.h"
cp "$out/residfp/src/residfp/sidversion.h" "$out/stage/residfp-sidversion.h"
cp "$out/residfp/Makefile" "$out/stage/residfp-Makefile"
cp Makefile "$out/stage/player-Makefile"
cp "$out/residfp-build.log" "$out/stage/"
cp "$out/player-build.log" "$out/stage/"
printf 'player_source_sha256=337232064cfc098309237008eb16f583276d741bfc32bdc4d4f09409a8b042ff\ncrypto=disabled\nhardware=disabled\nabi=%s\nndk=28.2.13676358\nhost=%s\ncompiler=%s\n' "$abi" "$host" "$compiler" > "$out/stage/build-receipt.txt"
