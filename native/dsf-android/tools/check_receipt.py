#!/usr/bin/env python3
"""Fail if the private ELF closure or page alignment is not as requested."""
import hashlib
import json
import re
from pathlib import Path
import sys

root = Path(sys.argv[1])
repo = Path(sys.argv[2])


def digest(path):
    return hashlib.sha256(path.read_bytes()).hexdigest()


sources = ("native/ffmpeg/vendor/ffmpeg-9.1.tar.xz", "native/ffmpeg/vendor/ffmpeg-9.1.tar.xz.asc",
           "native/ffmpeg/vendor/ffmpeg-devel.asc", "native/dsd/patches/0001-dsf-ceil-valid-bytes-and-type5.patch",
           "native/dsd/src/dsf_host.c", "native/dsd/include/dsf_host.h", "native/dsf-android/src/dsf_jni.c",
           "native/dsf-android/exports.map", "native/dsf-android/CMakeLists.txt")
result = {"profile": "DSF Android isolated source only", "base_commit": "74e4393595cf2b5857f0da925c4e0dd74ea306e5",
          "signer": "FCF986EA15E6E293A5644F10B4322F04D67658D8", "runtime_qualification": "not established by build",
          "inputs_sha256": {name: digest(repo / name) for name in sources}, "abis": {}}
for abi in ("arm64-v8a", "armeabi-v7a", "x86_64", "x86"):
    p = root / abi
    elf = p / "jni/libusbdac_dsf_private.so"
    exports = (p / "exports.txt").read_text().splitlines()
    symbols = [line.split()[-1].split("@")[0] for line in exports if line.split()]
    if any(name != "JNI_OnLoad" and name != "USBDAC_DSF_PRIVATE_1" for name in symbols) or "JNI_OnLoad" not in symbols:
        raise SystemExit(f"{abi}: unexpected dynamic exports {symbols}")
    lines = (p / "elf.txt").read_text().splitlines()
    loads = [line.split() for line in lines if line.strip().startswith("LOAD ")]
    if not loads or any(int(line[-1], 16) < 16384 or
                        (int(line[2], 16) - int(line[1], 16)) % 16384 for line in loads):
        raise SystemExit(f"{abi}: insufficient LOAD alignment")
    configs = (p / "ffmpeg/config_components.h").read_text()
    wanted = {"CONFIG_DSF_DEMUXER", "CONFIG_DSD_LSBF_PLANAR_DECODER", "CONFIG_DSD_MSBF_PLANAR_DECODER"}
    for symbol in wanted:
        if f"#define {symbol} 1" not in configs:
            raise SystemExit(f"{abi}: missing {symbol}")
    components = set(re.findall(r"^#define (CONFIG_\w+_(?:DEMUXER|DECODER|ENCODER|MUXER|PARSER|BSF|PROTOCOL)) 1$", configs, re.M))
    if components != wanted:
        raise SystemExit(f"{abi}: unexpected enabled components {sorted(components - wanted)}")
    config = (p / "ffmpeg/config.h").read_text()
    for symbol in ("CONFIG_SWRESAMPLE", "CONFIG_NETWORK", "CONFIG_AVDEVICE", "CONFIG_AVFILTER", "CONFIG_SWSCALE"):
        if not re.search(rf"^#define {symbol} 0$", config, re.M):
            raise SystemExit(f"{abi}: {symbol} is not disabled")
    expected_machine = {"arm64-v8a": "AArch64", "armeabi-v7a": "ARM", "x86_64": "X86-64", "x86": "Intel 80386"}[abi]
    if not any("Machine:" in line and expected_machine.lower() in line.lower() for line in lines):
        raise SystemExit(f"{abi}: unexpected ELF machine")
    dynamic = (p / "dynamic.txt").read_text()
    needed = re.findall(r"\(NEEDED\).*?\[([^]]+)\]", dynamic)
    allowed = {"libc.so", "libm.so", "libdl.so"}
    if "libc.so" not in needed or set(needed) - allowed:
        raise SystemExit(f"{abi}: unexpected dynamic dependencies {needed}")
    artifacts = ("jni/libusbdac_dsf_private.so", "jni/CMakeCache.txt", "ffmpeg/config.h",
                 "ffmpeg/config_components.h", "ffmpeg/ffbuild/config.log", "ffmpeg/libavformat/libavformat.a",
                 "ffmpeg/libavcodec/libavcodec.a", "ffmpeg/libavutil/libavutil.a", "elf.txt", "exports.txt", "dynamic.txt")
    result["abis"][abi] = {"sha256": digest(elf), "exports": symbols,
        "load_alignments": [line[-1] for line in loads], "needed": needed,
        "artifact_sha256": {name: digest(p / name) for name in artifacts}}
(root / "receipt.json").write_text(json.dumps(result, indent=2) + "\n")
