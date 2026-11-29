#!/usr/bin/env python3
"""Register one isolated candidate in an extracted FFmpeg 9.1 tree."""
import argparse
from pathlib import Path
import shutil

p = argparse.ArgumentParser()
p.add_argument("source", type=Path)
p.add_argument("candidate", type=Path)
p.add_argument("--helpers", type=Path)
a = p.parse_args()
fmt = a.source / "libavformat"
shutil.copyfile(a.candidate, fmt / "sacddec.c")
make = fmt / "Makefile"
content = make.read_text()
objects = "sacddec.o"
if a.helpers:
    for stem in ("area_inventory", "program_table", "access_list"):
        shutil.copyfile(a.helpers / (stem + ".c"), fmt / (stem + ".c"))
        shutil.copyfile(a.helpers / (stem + ".h"), fmt / (stem + ".h"))
        objects += " " + stem + ".o"
make.write_text(content + "\nOBJS-$(CONFIG_SACD_DEMUXER) += " + objects + "\n")
allformats = fmt / "allformats.c"
content = allformats.read_text()
marker = "extern const FFInputFormat  ff_aac_demuxer;"
if content.count(marker) != 1 or "ff_sacd_demuxer" in content:
    raise SystemExit("unexpected FFmpeg 9.1 registration shape")
allformats.write_text(content.replace(marker, "extern const FFInputFormat ff_sacd_demuxer;\n" + marker))
