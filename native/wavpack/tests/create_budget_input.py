#!/usr/bin/env python3
"""Write one disposable long-group WAV from the retained, hash-checked i32 source."""
import hashlib
import pathlib
import sys
import wave

if len(sys.argv) != 3:
    raise SystemExit("usage: create_budget_input.py retained-i32.wav new-output.wav")
source, output = map(pathlib.Path, sys.argv[1:])
if output.exists():
    raise SystemExit("refusing to replace an existing output")
if hashlib.sha256(source.read_bytes()).hexdigest() != "6f921cd0fa93a3a33bf016a17935c2356aa529a4a91055dac64104013bd616ad":
    raise SystemExit("retained i32 source identity mismatch")
with wave.open(str(source), "rb") as src:
    if (src.getnchannels(), src.getsampwidth(), src.getframerate(), src.getnframes()) != (2, 4, 48000, 4096):
        raise SystemExit("unexpected retained source geometry")
    frames = src.readframes(4096)
with wave.open(str(output), "wb") as dst:
    dst.setnchannels(2); dst.setsampwidth(4); dst.setframerate(48000)
    dst.writeframes(frames * 8)
