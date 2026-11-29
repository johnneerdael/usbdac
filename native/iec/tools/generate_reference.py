#!/usr/bin/env python3
# SPDX-License-Identifier: GPL-3.0-only
"""Generate original quiet samples, independent FFmpeg-coded AUs, and FFmpeg SPDIF oracle bursts."""
import hashlib
import json
import pathlib
import struct
import subprocess
import sys

if len(sys.argv) != 3:
    raise SystemExit("usage: generate_reference.py /absolute/path/to/oracle-build-receipt.json /empty/staging-directory")
receipt_path = pathlib.Path(sys.argv[1]).resolve(strict=True)
build_receipt = json.loads(receipt_path.read_text())
ffmpeg = pathlib.Path(build_receipt['ffmpeg_executable']).resolve(strict=True)
if (build_receipt.get('schema') != 1 or build_receipt.get('source_release') != '9.1' or
    build_receipt.get('source_archive_sha256') != '1a4d394ae63d190a526cd052eb4415c156b5c5e2df37efab41a7de0b8fde2433' or
    build_receipt.get('verified_signing_fingerprint') != 'FCF986EA15E6E293A5644F10B4322F04D67658D8' or
    hashlib.sha256(ffmpeg.read_bytes()).hexdigest() != build_receipt.get('ffmpeg_sha256')):
    raise SystemExit('Oracle build receipt or executable mismatch')
out = pathlib.Path(sys.argv[2]).resolve()
out.mkdir(parents=True, exist_ok=True)
if any(out.iterdir()):
    raise SystemExit('Reference staging directory must be empty')
version = subprocess.check_output([str(ffmpeg), "-version"], text=True)
if not version.startswith("ffmpeg version 9.1"):
    raise SystemExit("reference must be built from FFmpeg 9.1")
commands = []
def run(args):
    command = [str(ffmpeg), "-hide_banner", "-loglevel", "error", "-y", *map(str, args)]
    commands.append(command)
    subprocess.run(command, check=True)
def sha(path):
    return hashlib.sha256(path.read_bytes()).hexdigest()
# Original analytical stereo PCM; deterministic integer samples, peak <= 511/32768.
raw = b"".join(struct.pack("<hh", ((i * 73) % 1023) - 511, ((i * 127 + 19) % 1023) - 511) for i in range(8192))
pcm = out / "analytical-48k-stereo-s16le.pcm"
pcm.write_bytes(raw)
for codec in ("ac3", "eac3"):
    full = out / f"{codec}-encoded-stream.bin"
    run(["-f", "s16le", "-ar", "48000", "-ac", "2", "-i", pcm, "-map", "0:a:0", "-threads", "1", "-flags", "+bitexact", "-c:a", codec, "-b:a", "192k", "-frames:a", "3", "-f", codec, full])
    data = full.read_bytes()
    if data[:2] != b"\x0b\x77" or len(data) < 8:
        raise SystemExit(f"{codec}: missing syncframe")
    if codec == "ac3":
        rates = [32,40,48,56,64,80,96,112,128,160,192,224,256,320,384,448,512,576,640]
        if data[4] >> 6 != 0 or (data[5] >> 3) > 8 or (data[4] & 63) > 37:
            raise SystemExit("unexpected AC3 reference profile")
        frame_size = rates[(data[4] & 63) >> 1] * 4
    else:
        frame_size = ((((data[2] & 7) << 8) | data[3]) + 1) * 2
        if data[2] >> 6 != 0 or (data[4] >> 4) & 3 != 3 or data[4] >> 6 != 0:
            raise SystemExit("unexpected EAC3 reference profile")
    au = out / f"{codec}-first-au.bin"
    au.write_bytes(data[:frame_size])
    if len(au.read_bytes()) != frame_size:
        raise SystemExit("truncated reference AU")
    burst = out / f"{codec}-ffmpeg-spdif.bin"
    run(["-f", codec, "-i", full, "-map", "0:a:0", "-frames:a", "1", "-c:a", "copy", "-f", "spdif", burst])
    if burst.stat().st_size != (6144 if codec == "ac3" else 24576):
        raise SystemExit(f"{codec}: unexpected oracle burst size")
    full.unlink()
files = sorted(p for p in out.iterdir() if p.is_file() and p.name != "manifest.json")
receipt = {"schema": 1, "license": "CC0-1.0", "pcm_algorithm": "stereo 8192 frames: L=((i*73)%1023)-511, R=((i*127+19)%1023)-511, signed16le 48000Hz",
           "ffmpeg_version": version, "ffmpeg_binary_sha256": sha(ffmpeg),
           "build_receipt": build_receipt, "build_receipt_sha256": sha(receipt_path),
           "ffmpeg_source_archive_sha256": "1a4d394ae63d190a526cd052eb4415c156b5c5e2df37efab41a7de0b8fde2433",
           "oracle": "FFmpeg 9.1 libavformat/spdifenc.c; independent of Kodi/Nuvio packer",
           "eac3_signaling_basis": "Pinned FFmpeg eac3enc.c writes addbsie=0; generated encoder output is base, not an arbitrary EAC3 profile.",
           "commands": commands,
           "files": [{"path": p.name, "bytes": p.stat().st_size, "sha256": sha(p)} for p in files],
           "unqualified": ["1/2/3 block EAC3", "dependent substreams", "JOC", "other sample rates"]}
(out / "manifest.json").write_text(json.dumps(receipt, indent=2, sort_keys=True) + "\n")
