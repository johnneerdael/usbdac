#!/usr/bin/env python3
"""Generate docs/alsa-descriptor-quirks-<commit>.json from the pinned quirks-table.h.

Each literal USB match macro in an entry of the pinned
`references/linux/sound/usb/quirks-table.h` (USB_DEVICE, USB_DEVICE_VER,
USB_DEVICE_VENDOR_SPEC, USB_AUDIO_DEVICE with numeric arguments) is one source
fact: its identity, the macro and any extra match arguments, the QUIRK_* names
its entry uses, and its source line. Identities that a macro builds from a
parameter (inside a #define, or with a non-numeric argument) stay in the
pinned source. Every fact is reference-only: matching it activates nothing.

Usage: generate_descriptor_quirks.py [--check]
  --check  exit 1 if the committed JSON differs from what this generates.
"""

from __future__ import annotations

import json
import re
import sys
from pathlib import Path

ROOT = Path(__file__).resolve().parents[2]
HEADER = ROOT / "references/linux/sound/usb/quirks-table.h"
README = ROOT / "references/linux/README.md"
SOURCE_PATH = "sound/usb/quirks-table.h"

MACROS = ("USB_DEVICE_VENDOR_SPEC", "USB_DEVICE_VER", "USB_AUDIO_DEVICE", "USB_DEVICE")
MATCH = re.compile(r"\b(" + "|".join(MACROS) + r")\(\s*(0x[0-9a-fA-F]+)\s*,\s*(0x[0-9a-fA-F]+)\s*(?:,\s*([^)]*?))?\s*\)")
QUIRK = re.compile(r"\bQUIRK_[A-Z0-9_]+\b")
# An entry is MIDI-only when every QUIRK_* name it uses, apart from these
# framing names, is a MIDI one; any audio, mixer, composite or ignore entry
# makes it a descriptor/registration plan. (This reproduces the classification
# of the earlier v7.3 file entry for entry.)
FRAMING = {"QUIRK_DRIVER_INFO", "QUIRK_ANY_INTERFACE", "QUIRK_AUTODETECT"}
REASON_MIDI = "MIDI-only registration: outside this audio stream/control driver"
REASON_PLAN = (
    "Reference-only descriptor/registration plan; exact interface layout, ranges and "
    "ownership are not independently implemented"
)
SCOPE = (
    "Each literal USB match macro is a source fact; matching alone does not activate "
    "descriptor changes. Nonliteral macro-generated identities remain in the pinned source."
)


def pinned_commit() -> str:
    match = re.search(r"\*\*Commit:\*\* `([0-9a-f]{40})`", README.read_text())
    if not match:
        raise SystemExit("references/linux/README.md names no pinned commit")
    return match.group(1)


def strip_comments(text: str) -> str:
    """Blank out comments, keeping every newline so line numbers stay true."""
    out = []
    i = 0
    while i < len(text):
        if text.startswith("/*", i):
            end = text.find("*/", i + 2)
            end = len(text) if end < 0 else end + 2
            out.append(re.sub(r"[^\n]", " ", text[i:end]))
            i = end
        elif text.startswith("//", i):
            end = text.find("\n", i)
            end = len(text) if end < 0 else end
            out.append(" " * (end - i))
            i = end
        else:
            out.append(text[i])
            i += 1
    return "".join(out)


def entries(text: str):
    """Yield (start line, body) for each top-level `{ ... }` entry after the
    "Here we go" marker, skipping preprocessor definitions."""
    start = text.index("Here we go")
    lines = strip_comments(text).split("\n")
    # Lines that end inside a block comment: the comment, newlines included,
    # is one space, so a #define continues across it without a backslash.
    in_comment = set()
    line = 0
    i = 0
    while i < len(text):
        if text.startswith("/*", i):
            end = text.find("*/", i + 2)
            end = len(text) if end < 0 else end + 2
            for _ in range(text.count("\n", i, end)):
                in_comment.add(line)
                line += 1
            i = end
        else:
            line += text[i] == "\n"
            i += 1
    # Drop preprocessor lines and #define bodies with their continuations:
    # their identities are parameters, not literal facts.
    in_define = False
    for index, raw in enumerate(text.split("\n")):
        if in_define or raw.lstrip().startswith("#"):
            in_define = raw.rstrip().endswith("\\") or index in in_comment
            lines[index] = " " * len(lines[index])
    code = "\n".join(lines)
    depth = 0
    begin = None
    for offset in range(start, len(code)):
        char = code[offset]
        if char == "{":
            if depth == 0:
                begin = offset
            depth += 1
        elif char == "}":
            depth -= 1
            if depth == 0 and begin is not None:
                yield code.count("\n", 0, begin) + 1, begin, code[begin : offset + 1]
                begin = None


def generate() -> dict:
    text = HEADER.read_text()
    commit = pinned_commit()
    facts = []
    for _, begin, body in entries(text):
        quirks = sorted(set(QUIRK.findall(body)))
        for match in MATCH.finditer(body):
            line = text.count("\n", 0, begin + match.start()) + 1
            meaningful = [name for name in quirks if name not in FRAMING]
            midi_only = bool(meaningful) and all("MIDI" in name for name in meaningful)
            extra = match.group(4)
            facts.append(
                {
                    "vendor_id": int(match.group(2), 16),
                    "product_id": int(match.group(3), 16),
                    "match_macro": match.group(1),
                    "extra_match_arguments": extra.strip() if extra else None,
                    "quirk_types": quirks,
                    "source_line": line,
                    "status": "reference_only",
                    "reason": REASON_MIDI if midi_only else REASON_PLAN,
                    "source_url": f"https://github.com/torvalds/linux/blob/{commit}/{SOURCE_PATH}#L{line}",
                }
            )
    return {
        "source_commit": commit,
        "source_path": SOURCE_PATH,
        "scope": SCOPE,
        "entries": facts,
    }


def main() -> int:
    data = generate()
    out = ROOT / "docs" / f"alsa-descriptor-quirks-{data['source_commit'][:8]}.json"
    rendered = json.dumps(data, indent=2) + "\n"
    if "--check" in sys.argv[1:]:
        if not out.exists() or out.read_text() != rendered:
            print(f"{out.relative_to(ROOT)} is stale; run {Path(__file__).name}", file=sys.stderr)
            return 1
        return 0
    out.write_text(rendered)
    print(f"wrote {out.relative_to(ROOT)}: {len(data['entries'])} facts")
    return 0


if __name__ == "__main__":
    sys.exit(main())
