#!/usr/bin/env python3
"""Run the named borrowed grant-offset control with a disposable local file."""
from pathlib import Path
import subprocess
import sys
import tempfile

exe, source, reference = map(Path, sys.argv[1:])
with tempfile.TemporaryDirectory(prefix="usbdac-dsf-subrange-") as tmp:
    image = Path(tmp) / "prefixed.dsf"
    image.write_bytes(bytes(range(16)) + source.read_bytes())
    result = subprocess.run([str(exe), str(image), str(reference), "1", "subrange"], check=False, timeout=30)
    sys.exit(result.returncode)
