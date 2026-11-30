#!/usr/bin/env python3
"""Compare the private prepared tree against a freshly pinned preparation."""
import filecmp
import os
from pathlib import Path
import stat
import subprocess
import sys
import tempfile

archive, actual = sys.argv[1:]
actual = Path(actual)
if actual.is_symlink():
    raise ValueError("prepared source root must not be a symlink")
actual = actual.resolve(strict=True)
def regular_files(root):
    result = set()
    for directory, dirs, files in os.walk(root, followlinks=False):
        for name in dirs + files:
            path = Path(directory) / name
            mode = path.lstat().st_mode
            if stat.S_ISLNK(mode) or not (stat.S_ISDIR(mode) or stat.S_ISREG(mode)):
                raise ValueError(f"unsupported filesystem member: {path}")
            if stat.S_ISREG(mode):
                result.add(path.relative_to(root))
    return result
with tempfile.TemporaryDirectory() as temp:
    expected = Path(temp) / "source"
    subprocess.run([sys.executable, str(Path(__file__).with_name("prepare_source.py")),
                    archive, str(expected)], check=True)
    left = regular_files(expected)
    right = regular_files(actual)
    if left != right or any(not filecmp.cmp(expected / p, actual / p, shallow=False) for p in left):
        raise SystemExit("prepared source differs from pinned private source")
