#!/usr/bin/env python3
"""Check retained eager pathname normalization after the borrowed seam change."""
from pathlib import Path
import subprocess
import sys
import tempfile

exe, source, reference = map(Path, sys.argv[1:])
with tempfile.TemporaryDirectory(prefix="usbdac-dsf-path-") as tmp:
    output = Path(tmp) / "normal.raw"
    run = subprocess.run([str(exe), str(source), "-", str(output), "decode"], capture_output=True, text=True, timeout=30)
    if run.returncode or output.read_bytes() != reference.read_bytes():
        print(run.stdout, run.stderr, file=sys.stderr)
        sys.exit(1)
