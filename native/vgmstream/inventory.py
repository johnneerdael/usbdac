#!/usr/bin/env python3
"""Inventory the pinned private vgmstream archive without extracting it.

This is an inventory, not a source, security, or licence approval.
"""

import argparse
import hashlib
import json
from pathlib import PurePosixPath
import tarfile


COMMIT = "5bc6ae578876b1e75bec581c8eb264b2cc8a9c66"
ARCHIVE_SHA256 = "104b73e6c3bf1b815461e9a9047caccd6a71af5650178eab1e3281b0ee456bc2"
PREFIX = f"vgmstream-{COMMIT}/"
CORE_DIRS = ("src/", "ext_includes/")
BUILD_DIR = "cmake/"
BUILD_FILES = {"CMakeLists.txt", "version-make.sh"}
NOTICE_FILES = {"COPYING"}


def sha256_stream(stream):
    digest = hashlib.sha256()
    while chunk := stream.read(1024 * 1024):
        digest.update(chunk)
    return digest.hexdigest()


def classification(path):
    lower = path.lower()
    if lower.endswith((".dll", ".exe", ".lib", ".pdb", ".so", ".dylib", ".a")):
        return "excluded_binary"
    if path in NOTICE_FILES:
        return "notice_review_required"
    if path.startswith(CORE_DIRS):
        return "core_candidate_review_required"
    if path in BUILD_FILES or path.startswith(BUILD_DIR):
        return "build_candidate_review_required"
    return "excluded_out_of_scope"


def main():
    parser = argparse.ArgumentParser(description=__doc__)
    parser.add_argument("archive", help="private, intact pinned .tar.gz")
    parser.add_argument("output", help="inventory JSON output path")
    args = parser.parse_args()
    with open(args.archive, "rb") as source:
        actual = sha256_stream(source)
    if actual != ARCHIVE_SHA256:
        parser.error(f"archive SHA-256 mismatch: {actual}")
    entries = []
    seen = set()
    with tarfile.open(args.archive, "r:gz") as archive:
        for member in archive:
            if member.name == PREFIX[:-1] and member.isdir():
                continue
            if not member.name.startswith(PREFIX):
                raise ValueError(f"unexpected archive root: {member.name}")
            name = member.name[len(PREFIX):]
            if not name:
                continue
            parts = PurePosixPath(name).parts
            if name.startswith("/") or ".." in parts or "\\" in name:
                raise ValueError(f"unsafe archive path: {member.name}")
            if name in seen:
                raise ValueError(f"duplicate archive path: {name}")
            seen.add(name)
            if member.isdir():
                continue
            if not member.isfile():
                raise ValueError(f"unsupported archive member: {name}")
            fileobj = archive.extractfile(member)
            if fileobj is None:
                raise ValueError(f"unreadable archive member: {name}")
            entries.append({"path": name, "bytes": member.size,
                            "sha256": sha256_stream(fileobj),
                            "classification": classification(name)})
    entries.sort(key=lambda entry: entry["path"])
    result = {"commit": COMMIT, "archive_sha256": actual,
              "status": "inventory_only_no_source_security_or_license_approval",
              "distributable_closure": [], "members": entries}
    with open(args.output, "w", encoding="utf-8", newline="\n") as output:
        json.dump(result, output, indent=2, ensure_ascii=True)
        output.write("\n")


if __name__ == "__main__":
    main()
