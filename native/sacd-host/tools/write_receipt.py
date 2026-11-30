#!/usr/bin/env python3
"""Preserve checkpoint evidence on success or failure; never infer a pass."""
import hashlib
import json
from pathlib import Path
import sys

root, scratch, cc0 = map(Path, sys.argv[1:4])
exit_status = int(sys.argv[4])


def digest(path):
    if not path.is_file():
        return None
    h = hashlib.sha256()
    with path.open("rb") as f:
        for chunk in iter(lambda: f.read(1024 * 1024), b""):
            h.update(chunk)
    return h.hexdigest()


paths = [p for p in (root / "native/sacd-host").rglob("*") if p.is_file()]
for mode in ("baseline", "patched"):
    paths += [scratch / f"{mode}-source/libavformat/sacddec.c",
              scratch / f"{mode}-source/libavformat/Makefile",
              scratch / f"{mode}-source/libavformat/allformats.c",
              scratch / f"{mode}-build/config.h",
              scratch / f"{mode}-build/ffbuild/config.log",
              scratch / f"{mode}-host/sacd_host_probe",
              scratch / f"{mode}-host/sacd_compressed_probe",
              scratch / f"{mode}-ctest.log"]
receipt = {
    "exit_status": exit_status,
    "base": "FFmpeg 9.1 signed archive, commit 74e4393595cf2b5857f0da925c4e0dd74ea306e5",
    "candidate": "unsigned b34f7f33f3ff4f1794cdacc9edaecc7979a3ca16; introduction 7791b7562bf4f5fd6893300a65e027998ecb8207",
    "license": "FFmpeg candidate LGPL-2.1-or-later; version3 static combination; project helpers GPL-3.0-only",
    "cc0_path": str(cc0), "cc0_sha256": digest(cc0),
    "cc0_scope": "published hashes are FFmpeg-lineage corroboration, not independently known original input bits",
    "open_gates": ["independent compressed original bits", "physical disc", "Android", "transport"],
    "files_sha256": {str(p): digest(p) for p in sorted(paths) if p.is_file()},
}
(scratch / "receipt.json").write_text(json.dumps(receipt, indent=2) + "\n")
