#!/usr/bin/env python3
"""Create synthetic audio and source-bit oracles outside the repository.

Frame contents are an analytical per-lane byte function, independent of the
FFmpeg demuxer and decoder. Images contain no commercial audio.
"""
import argparse
import hashlib
import json
from pathlib import Path

S = 2048
FRAMES = 6
FRAME_BYTES = 4704
TOC = 520
AUDIO = 560


def u16(buf, off, n):
    buf[off:off+2] = n.to_bytes(2, "big")


def u32(buf, off, n):
    buf[off:off+4] = n.to_bytes(4, "big")


def original(frame):
    return bytes(((frame * 43 + (i // 2) * 17 + (i % 2) * 71) ^
                  ((i // 2) >> 3)) & 255 for i in range(FRAME_BYTES * 2))


def reference_bytes():
    # Reconstruct by chronological sample and lane, separately from the
    # packet writer's flattened-index traversal.
    out = bytearray()
    for frame in range(FRAMES):
        for sample in range(FRAME_BYTES):
            for lane in range(2):
                out.append(((43 * frame + 17 * sample + 71 * lane) ^
                            (sample >> 3)) & 0xff)
    return bytes(out)


def packet_sectors(frame, coded, short=False):
    data = original(frame)
    if coded:
        data = b"\x00" + (data[:-1] if short else data)
    packet_count = 1 + max(0, (len(data) - (S - (7 if coded else 6)) + (S-4)) // (S-3))
    sectors = []
    first = True
    while data:
        capacity = S - (7 if first and coded else 6 if first else 3)
        part, data = data[:capacity], data[capacity:]
        b = bytearray(S)
        b[0] = 0x20 | (4 if first else 0) | int(coded)
        info = (0x8000 if first else 0) | (2 << 11) | len(part)
        u16(b, 1, info)
        pos = 3
        if first:
            b[pos:pos+3] = bytes((0, 0, frame))
            if coded:
                b[pos+3] = packet_count << 2
            pos += 4 if coded else 3
        b[pos:pos+len(part)] = part
        sectors.append(b)
        first = False
    return sectors


def fixture(directory, name, coded, short=False, raw_geometry=False):
    frames = [packet_sectors(i, coded, short and i == 0) for i in range(FRAMES)]
    starts = []
    cursor = AUDIO
    for sectors in frames:
        starts.append(cursor)
        cursor += len(sectors)
    sectors = [bytearray(S) for _ in range(cursor + 1)]
    master = sectors[510]
    master[:8] = b"SACDMTOC"
    u32(master, 0x40, TOC)
    u16(master, 0x54, 37)
    toc = sectors[TOC]
    toc[:8] = b"TWOCHTOC"
    u16(toc, 10, 37)
    toc[0x14] = 4
    toc[0x15] = 0 if coded else 2
    toc[0x20] = 2
    toc[0x42] = FRAMES
    toc[0x45] = 2
    u32(toc, 0x48, AUDIO)
    u32(toc, 0x4c, cursor - 1)
    igl = sectors[TOC+1]
    igl[:8] = b"SACD_IGL"
    igl[8:32] = b"XXAUT2600001XXAUT2600002"
    trl1 = sectors[TOC+3]
    trl1[:8] = b"SACDTRL1"
    trl2 = sectors[TOC+4]
    trl2[:8] = b"SACDTRL2"
    for i, (start, end) in enumerate(((0, 2), (2, 6))):
        u32(trl1, 8+4*i, starts[start])
        u32(trl1, 1028+4*i, (starts[end] if end < FRAMES else cursor) - starts[start])
        trl2[8+4*i:11+4*i] = bytes((0, 0, start))
        trl2[1028+4*i:1031+4*i] = bytes((0, 0, end-start))
    access = sectors[TOC+5]
    access[:8] = b"SACD_ACC"
    u16(access, 8, FRAMES)
    access[10] = 1
    for i, lsn in enumerate(starts):
        access[16+5*i+2:16+5*i+5] = lsn.to_bytes(3, "big")
    for i, group in enumerate(frames):
        for j, sector in enumerate(group):
            sectors[starts[i]+j] = sector
    with (directory / (name + ".iso")).open("wb") as out:
        for sector in sectors:
            if raw_geometry:
                out.write(bytes(12))
            out.write(sector)
            if raw_geometry:
                out.write(bytes(4))
    expected = reference_bytes()
    (directory / (name + ".expected")).write_bytes(expected)
    return {"frames": FRAMES, "audio_start_lsn": AUDIO, "frame_lsns": starts,
            "expected_sha256": hashlib.sha256(expected).hexdigest(),
            "oracle_version": 1, "bit_order": "chronological MSB first",
            "oracle_formula": "byte(frame,sample,lane)=((43*frame+17*sample+71*lane) XOR (sample>>3)) AND 255",
            "provenance": "project-authored analytical input; generated locally without external recordings",
            "kind": "authored uncoded DST" if coded else "authored raw DSD"}


def main():
    parser = argparse.ArgumentParser()
    parser.add_argument("--output", required=True, type=Path)
    args = parser.parse_args()
    args.output.mkdir(parents=True, exist_ok=False)
    results = {name: fixture(args.output, name, coded, short, raw)
               for name, coded, short, raw in (
                   ("raw2048", False, False, False),
                   ("uncoded2064", True, False, True),
                   ("uncoded-short", True, True, False))}
    (args.output / "raw2048-prefixed.bin").write_bytes(
        bytes(range(16)) + (args.output / "raw2048.iso").read_bytes())
    raw = bytearray((args.output / "raw2048.iso").read_bytes())
    malformed = raw.copy()
    malformed[AUDIO*S+1:AUDIO*S+3] = b"\x80\x01"  # reserved packet type
    (args.output / "malformed-packet.iso").write_bytes(malformed)
    overlap = raw.copy()
    u32(overlap, TOC*S+0x48, TOC+1)
    u32(overlap, TOC*S+0x4c, TOC+2)
    (args.output / "overlap.iso").write_bytes(overlap)
    (args.output / "truncated.iso").write_bytes(raw[:-2*S])
    (args.output / "manifest.json").write_text(json.dumps(results, indent=2) + "\n")


if __name__ == "__main__":
    main()
