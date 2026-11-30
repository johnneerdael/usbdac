#!/usr/bin/env python3
"""Check accepted corpus identities before focused borrowed-source probes."""
import hashlib
import json
from pathlib import Path
import sys

root = Path(sys.argv[1])
manifest = root / "manifest.json"
assert hashlib.sha256(manifest.read_bytes()).hexdigest() == "d62ed12e65da39a8f1473a8bff05ecbacafe155892c6940f2dcc38534cfe5473"
data = json.loads(manifest.read_text())
cases = ("n32769-c2-o1", "n32769-c2-o8", "n32769-t4-o8", "n32769-t5-o8",
         "n1-c1-o1", "n7-c2-o8", "n8-c2-o1", "n9-c2-o8", "n32767-c2-o8",
         "n32768-c2-o8", "n65553-c2-o8")
for name in [f"{case}.{suffix}" for case in cases for suffix in ("dsf", "ref")] + ["bad-whole-padding.dsf"]:
    actual = hashlib.sha256((root / name).read_bytes()).hexdigest()
    if actual != data["files"][name]:
        raise SystemExit(f"oracle identity mismatch: {name}")
