#!/usr/bin/env python3
"""Record actual FFmpeg component closure and reject unwanted compiled-in paths."""
import json
from pathlib import Path
import re
import sys

build, output, requested, abi = map(Path, sys.argv[1:5])
macros = {}
for name in ("config.h", "config_components.h"):
    for key, value in re.findall(r"^#define CONFIG_([A-Z0-9_]+) ([01])$", (build / name).read_text(), re.M):
        macros[key] = int(value)
enabled = sorted(key for key, value in macros.items() if value)
prohibited = [key for key in enabled if key.endswith(("_PROTOCOL", "_ENCODER", "_MUXER")) or key in {"GPL", "NONFREE"}]
if prohibited:
    raise SystemExit("Prohibited FFmpeg features: " + ", ".join(prohibited))
required = []
for line in requested.read_text().splitlines():
    kind, component = line.split()
    macro = f"{component}_{kind}".upper()
    if macros.get(macro) != 1:
        raise SystemExit(f"Required FFmpeg component absent: {kind} {component}")
    required.append(macro)
receipt = {"abi": str(abi), "requested_components": sorted(required), "resolved_enabled_config_macros": enabled,
           "resolved_extra_config_macros": sorted(set(enabled) - set(required)),
           "prohibited_enabled": prohibited, "qualification": "built component presence only; no playback qualification"}
output.write_text(json.dumps(receipt, indent=2) + "\n")
