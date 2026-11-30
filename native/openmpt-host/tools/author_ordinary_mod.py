#!/usr/bin/env python3
"""Author one original CC0 plain MOD and an independent timing/energy ledger."""
import hashlib
import json
import pathlib
import struct
import sys

if len(sys.argv) != 2:
    raise SystemExit("usage: author_ordinary_mod.py NEW_OUTPUT_DIRECTORY")
out = pathlib.Path(sys.argv[1])
if out.exists() and any(out.iterdir()):
    raise SystemExit("refusing nonempty output")
out.mkdir(parents=True, exist_ok=True)
def fixed(value, size):
    return value[:size].ljust(size, b"\0")
def cell(instrument=0, period=0, effect=0, arg=0):
    return bytes([(instrument & 0xf0) | (period >> 8), period & 255, ((instrument & 15) << 4) | effect, arg])
samples = [bytes([12] * 8 + [36] * 8 + [244] * 8 + [220] * 8),
           bytes([8, 16, 24, 32, 40, 48, 56, 64] * 4)]
header = fixed(b"ID3 ordinary CC0", 20)
for i in range(31):
    if i < len(samples):
        header += fixed(("original-tone-%d" % i).encode(), 22) + struct.pack(">HBBHH", 16, 0, 48, 0, 16)
    else:
        header += bytes(30)
header += bytes([1, 127]) + bytes(128) + b"M.K."
events = {0: (0, "note", 1, 381), 8: (0, "cut", 0, 0), 20: (1, "note", 2, 339), 28: (1, "cut", 0, 0),
          40: (0, "note", 1, 381), 48: (0, "cut", 0, 0)}
pattern = bytearray()
for row in range(64):
    for channel in range(4):
        event = events.get(row)
        if event is None or event[0] != channel:
            pattern.extend(bytes(4))
        elif event[1] == "note":
            pattern.extend(cell(event[2], event[3]))
        else:
            pattern.extend(cell(effect=12, arg=0))
payload = header + pattern + b"".join(samples)
(out / "ordinary-mod.mod").write_bytes(payload)
ledger = {
    "schema": 1, "license": "CC0-1.0 original synthetic sample and event data",
    "media_sha256": hashlib.sha256(payload).hexdigest(), "format": "MOD", "tracks": 4,
    "sample_rate": 48000, "speed": 6, "bpm": 125, "frames_per_row": 5760,
    "expected_nominal_frames": 368640, "termination": "actual_engine_eos_required",
    "events": [{"row": row, "channel": event[0], "kind": event[1], "sample": event[2], "period": event[3],
                "frame": row * 5760} for row, event in sorted(events.items())],
    "sample_sha256": [hashlib.sha256(sample).hexdigest() for sample in samples],
    "energy_windows": [{"start_row": 0, "end_row": 8, "expected": "nonzero"},
                       {"start_row": 10, "end_row": 20, "expected": "silence"},
                       {"start_row": 20, "end_row": 28, "expected": "nonzero"},
                       {"start_row": 50, "end_row": 64, "expected": "silence"}],
}
(out / "ordinary-mod-ledger.json").write_text(json.dumps(ledger, indent=2, sort_keys=True) + "\n")
