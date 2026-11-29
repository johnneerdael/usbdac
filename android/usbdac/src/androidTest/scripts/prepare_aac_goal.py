#!/usr/bin/env python3
"""Create private AAC goal inputs and independent PCM references in an empty job directory."""
import argparse
import hashlib
import json
import pathlib
import struct
import subprocess

def run(args, **kwargs):
    return subprocess.run(args, check=True, **kwargs)

def sha(path):
    return hashlib.sha256(path.read_bytes()).hexdigest()

def edit_lists(blob):
    """Extract actual MP4 edit-list payloads from bounded container traversal."""
    found = []
    times = {}
    def walk(start, end, depth):
        if depth > 8:
            raise ValueError("MP4 box nesting")
        while start < end:
            if end - start < 8:
                raise ValueError("truncated MP4 box")
            size, kind = struct.unpack_from(">I4s", blob, start)
            header = 8
            if size == 1:
                size = struct.unpack_from(">Q", blob, start + 8)[0]; header = 16
            if size == 0:
                size = end - start
            if size < header or size > end - start:
                raise ValueError("invalid MP4 box")
            if kind == b"elst":
                payload = blob[start + header:start + size]
                version = payload[0]
                count = struct.unpack_from(">I", payload, 4)[0]
                if version not in (0, 1) or count != 1:
                    raise ValueError("expected one bounded AAC edit")
                fmt = ">Ii hh" if version == 0 else ">Qq hh"
                duration, media_time, rate_integer, rate_fraction = struct.unpack_from(fmt, payload, 8)
                if media_time < 0 or (rate_integer, rate_fraction) != (1, 0):
                    raise ValueError("unsupported AAC edit")
                found.append({"payload_hex": payload.hex(), "duration_movie_ticks": duration,
                    "media_time_ticks": media_time, "rate": [rate_integer, rate_fraction]})
            elif kind in (b"mvhd", b"mdhd"):
                payload = blob[start + header:start + size]
                version = payload[0]
                if version not in (0, 1):
                    raise ValueError("unknown MP4 time header version")
                times[kind.decode()] = struct.unpack_from(">I", payload, 20 if version == 1 else 12)[0]
            elif kind in (b"moov", b"trak", b"edts", b"mdia", b"minf", b"stbl"):
                walk(start + header, start + size, depth + 1)
            start += size
    walk(0, len(blob), 0)
    return found, times

def main():
    parser = argparse.ArgumentParser()
    parser.add_argument("output", type=pathlib.Path)
    parser.add_argument("--ffmpeg", required=True)
    parser.add_argument("--ffprobe", required=True)
    args = parser.parse_args()
    out = args.output.resolve()
    out.mkdir(parents=True, exist_ok=True)
    if any(out.iterdir()):
        raise SystemExit("output must be empty")
    ffmpeg = str(pathlib.Path(args.ffmpeg).resolve(strict=True))
    ffprobe = str(pathlib.Path(args.ffprobe).resolve(strict=True))
    version = run([ffmpeg, "-version"], capture_output=True, text=True).stdout
    if not version.startswith("ffmpeg version 9.0.2"):
        raise SystemExit("requires pinned FFmpeg 9.0.2")
    records = []
    commands = []
    for channels in (1, 2):
        raw = out / f"source-{channels}.s16le"
        with raw.open("wb") as f:
            for frame in range(98304):
                for lane in range(channels):
                    phase = (frame * (37 + lane * 16)) % 2048
                    triangle = phase if phase < 1024 else 2047 - phase
                    value = 0 if frame < 4096 or frame >= 94208 else (triangle - 512) * 15
                    if frame in (8192 + lane * 137, 51000 + lane * 211):
                        value = 14000 if lane == 0 else -14000
                    f.write(struct.pack("<h", value))
        for container, suffix in (("adts", "aac"), ("mp4", "m4a")):
            name = f"aac-lc-{channels}-{container}"
            encoded, reference = out / f"{name}.{suffix}", out / f"{name}.s16le"
            encode = [ffmpeg, "-nostdin", "-hide_banner", "-loglevel", "error", "-f", "s16le", "-ar", "48000", "-ac", str(channels), "-i", str(raw), "-map", "0:a:0", "-c:a", "aac", "-profile:a", "aac_low", "-threads", "1", "-b:a", "128k" if channels == 1 else "256k", "-aac_coder", "twoloop", "-aac_pns", "0", "-aac_is", "0", "-aac_ms", "0", "-f", container, str(encoded)]
            decode = [ffmpeg, "-nostdin", "-hide_banner", "-loglevel", "error", "-c:a", "aac", "-i", str(encoded), "-map", "0:a:0", "-af", "aresample=osf=s16:dither_method=none", "-c:a", "pcm_s16le", "-f", "s16le", str(reference)]
            run(encode); run(decode)
            unedited = None
            edits = []
            times = {}
            if container == "mp4":
                edits, times = edit_lists(encoded.read_bytes())
                if not edits:
                    raise SystemExit("MP4 has no explicit edit evidence")
                unedited = out / f"{name}.unedited.s16le"
                unedited_decode = [ffmpeg, "-nostdin", "-hide_banner", "-loglevel", "error", "-ignore_editlist", "1", "-c:a", "aac", "-i", str(encoded), "-map", "0:a:0", "-af", "aresample=osf=s16:dither_method=none", "-c:a", "pcm_s16le", "-f", "s16le", str(unedited)]
                run(unedited_decode); commands.append(unedited_decode)
            probe = [ffprobe, "-v", "error", "-show_format", "-show_streams", "-show_packets", "-of", "json", str(encoded)]
            metadata = json.loads(run(probe, capture_output=True, text=True).stdout)
            stream = metadata["streams"][0]
            assert stream["codec_name"] == "aac" and stream["profile"] == "LC" and int(stream["sample_rate"]) == 48000 and stream["channels"] == channels
            assert reference.stat().st_size % (2 * channels) == 0
            trim = None
            packets = metadata["packets"]
            if not packets:
                raise SystemExit("empty AAC access units")
            if unedited:
                time_num, time_den = map(int, stream["time_base"].split("/"))
                priming_numerator = edits[0]["media_time_ticks"] * time_num * 48000
                if priming_numerator % time_den:
                    raise SystemExit("nonintegral edit start")
                priming = priming_numerator // time_den
                decoded_frames = unedited.stat().st_size // (2 * channels)
                audible_frames = reference.stat().st_size // (2 * channels)
                padding = decoded_frames - priming - audible_frames
                if padding < 0:
                    raise SystemExit("edit interval exceeds decoded PCM")
                if times.get("mdhd") != time_den // time_num or not times.get("mvhd"):
                    raise SystemExit("MP4 time bases disagree")
                if edits[0]["duration_movie_ticks"] * 48000 != audible_frames * times["mvhd"]:
                    raise SystemExit("MP4 edit duration disagrees with audible frames")
                if unedited.read_bytes()[priming * channels * 2:(priming + audible_frames) * channels * 2] != reference.read_bytes():
                    raise SystemExit("unedited PCM does not reconcile with edit")
                skips = [s for packet in packets for s in packet.get("side_data_list", []) if s.get("side_data_type") == "Skip Samples"]
                if skips and int(skips[0].get("skip_samples", 0)) != priming:
                    raise SystemExit("packet skip disagrees with edit")
                trim = {"priming_frames": priming, "padding_frames": padding,
                    "audible_frames": audible_frames, "movie_timescale": times["mvhd"], "media_timescale": times["mdhd"],
                    "packet_skip_side_data": skips, "basis": "elst, packet side data and exact unedited PCM interval"}
            elif reference.stat().st_size // (2 * channels) != len(packets) * 1024:
                raise SystemExit("ADTS packet/frame count disagreement")
            commands.extend([encode, decode, probe])
            (out / f"{name}.ffprobe.json").write_text(json.dumps(metadata, sort_keys=True, indent=2) + "\n")
            records.append({"id": name, "channels": channels, "container": container, "input": encoded.name,
                "input_sha256": sha(encoded), "reference": reference.name, "reference_sha256": sha(reference),
                "frames": reference.stat().st_size // (2 * channels), "ffprobe": f"{name}.ffprobe.json",
                "ffprobe_sha256": sha(out / f"{name}.ffprobe.json"), "source_sha256": sha(raw),
                "mp4_elst_payloads_hex": edits,
                "unedited_reference": unedited.name if unedited else None,
                "unedited_sha256": sha(unedited) if unedited else None,
                "unedited_frames": unedited.stat().st_size // (2 * channels) if unedited else None,
                "trim_ledger": trim,
                "access_units": len(packets), "reference_scope": "independently encoded per container",
                "max_lsb": 8, "rms_lsb": 2})
    libraries = run(["otool", "-L", ffmpeg], capture_output=True, text=True).stdout
    fingerprints = {}
    for line in libraries.splitlines()[1:]:
        name = line.strip().split(" (", 1)[0]
        if not any(key in pathlib.Path(name).name for key in ("libavcodec", "libavformat", "libavutil", "libswresample")):
            continue
        candidates = [pathlib.Path(name)] if not name.startswith("@") else [
            pathlib.Path(ffmpeg).parent.parent / "lib" / pathlib.Path(name).name,
            pathlib.Path(ffmpeg).parent / pathlib.Path(name).name]
        resolved = next((candidate.resolve() for candidate in candidates if candidate.is_file()), None)
        if resolved is None:
            raise SystemExit(f"cannot fingerprint loaded library {name}")
        fingerprints[resolved.name] = {"path": str(resolved), "sha256": sha(resolved)}
    for required in ("libavcodec", "libavformat", "libavutil", "libswresample"):
        if not any(name.startswith(required) for name in fingerprints):
            raise SystemExit(f"missing loaded library {required}")
    (out / "manifest.json").write_text(json.dumps({"generator_sha256": sha(pathlib.Path(__file__)),
        "ffmpeg_sha256": sha(pathlib.Path(ffmpeg)), "ffprobe_sha256": sha(pathlib.Path(ffprobe)),
        "ffmpeg_version": version, "ffprobe_version": run([ffprobe, "-version"], capture_output=True, text=True).stdout,
        "ffmpeg_loaded_libraries": libraries, "loaded_library_sha256": fingerprints, "commands": commands, "cases": records}, sort_keys=True, indent=2) + "\n")

if __name__ == "__main__":
    main()
