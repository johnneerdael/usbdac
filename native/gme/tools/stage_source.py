#!/usr/bin/env python3
"""Stage only the verified release source; do not import upstream media fixtures."""
import hashlib
import json
import pathlib
import sys
import tarfile

archive, destination = map(pathlib.Path, sys.argv[1:])
expected = "a133f19278222136ba0d8c27b64a07987ba05fec9d2e6d293ccd8cabdd97ddbb"
if hashlib.sha256(archive.read_bytes()).hexdigest() != expected:
    raise SystemExit("GME release archive digest mismatch")
existing = destination.exists() and any(destination.iterdir())
destination.mkdir(parents=True, exist_ok=True)
excluded = {"test.nsf", "test.vgz", "test.m3u"}
nsfe_original = "194abdfe6db44fae07bde7cbaf6066c56712c131acc2a36d7d1a497108053b65"
nsfe_patched = "afb6a5d206569d3baacdc5d2550e9c638328b80dfbf364645a5747e49ffbf393"
anchor = b"\t// free previous info\n"
initialization = (
    b"\t// Reset derived auth fields: the base-header assignment does not initialize them.\n"
    b"\tmemset( info.game, 0, sizeof info.game );\n"
    b"\tmemset( info.author, 0, sizeof info.author );\n"
    b"\tmemset( info.copyright, 0, sizeof info.copyright );\n"
    b"\tmemset( info.dumper, 0, sizeof info.dumper );\n\n"
)
inventory = []
with tarfile.open(archive, "r:gz") as source:
    for member in source:
        parts = pathlib.PurePosixPath(member.name).parts
        if not parts or parts[0] != "libgme-0.6.5" or ".." in parts or member.issym() or member.islnk():
            raise SystemExit("unexpected source archive member")
        relative = pathlib.PurePosixPath(*parts[1:])
        if not relative.parts or member.isdir():
            continue
        if not member.isfile():
            raise SystemExit("non-regular source archive member")
        if relative.name in excluded:
            continue
        data = source.extractfile(member).read()
        if str(relative) == "gme/Nsfe_Emu.cpp":
            if hashlib.sha256(data).hexdigest() != nsfe_original or data.count(anchor) != 1:
                raise SystemExit("NSFE metadata initialization patch anchor mismatch")
            data = data.replace(anchor, initialization + anchor, 1)
            if hashlib.sha256(data).hexdigest() != nsfe_patched:
                raise SystemExit("NSFE metadata initialization patch digest mismatch")
        target = destination.joinpath(*relative.parts)
        if existing:
            if not target.is_file() or target.is_symlink() or target.read_bytes() != data:
                raise SystemExit("existing GME staged source differs from release")
        else:
            target.parent.mkdir(parents=True, exist_ok=True)
            target.write_bytes(data)
        inventory.append({"path": str(relative), "bytes": len(data), "sha256": hashlib.sha256(data).hexdigest()})
if existing:
    actual = {str(p.relative_to(destination)) for p in destination.rglob("*") if p.is_file() or p.is_symlink()}
    if actual != {item["path"] for item in inventory}:
        raise SystemExit("unexpected GME staged source member")
(destination.parent / "source-inventory.json").write_text(json.dumps({"archive_sha256": expected, "excluded": sorted(excluded), "patch": {"path":"gme/Nsfe_Emu.cpp", "purpose":"initialize all four derived auth arrays before partial auth parsing", "original_sha256":nsfe_original, "patched_sha256":nsfe_patched}, "files": sorted(inventory, key=lambda x: x["path"])}, indent=2) + "\n")
