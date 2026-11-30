#!/usr/bin/env python3
"""Create the review-only no-MUS source closure from the exact private release.

Requires GNU Autoconf 2.73, Automake/aclocal 1.18.1 and GNU Libtoolize.
Input is not redistributed by this script. Output has normalized tar metadata.
"""
import argparse
import gzip
import hashlib
import io
import json
import os
from pathlib import Path, PurePosixPath
import re
import shutil
import subprocess
import tarfile
import tempfile

RAW_SHA = "6d16c20e523ac4d3e385531dafe247a830b59bcb4eb73a557f15cf4e7ae6da84"
ROOT = "libsidplayfp-3.1.2"
REMOVE = {"src/sidtune/MUS.cpp", "src/sidtune/MUS.h", "src/sidtune/sidplayer1.a65", "src/sidtune/sidplayer2.a65", "src/sidtune/sidplayer1.bin", "src/sidtune/sidplayer2.bin", "tests/TestMUS.cpp"}
PREFIXES = ("src/builders/exsid-builder/", "src/builders/usbsid-builder/")
# One-based line spans identify removals in the hash-verified upstream text.
RANGES = {
 "src/sidtune/SidTuneBase.cpp": [(40,40), (250,250), (358,407)],
 "Makefile.am": [(28,29), (31,32), (53,59), (136,137), (144,145), (186,192), (251,314), (381,382)],
 "tests/Makefile.am": [(13,13), (24,27)],
 "Doxyfile.in": [(865,865)],
}

def digest(b): return hashlib.sha256(b).hexdigest()
def version(cmd): return subprocess.check_output(cmd, text=True).splitlines()[0]
def main():
 ap=argparse.ArgumentParser();ap.add_argument("raw");ap.add_argument("output");ap.add_argument("manifest");args=ap.parse_args()
 raw=Path(args.raw).read_bytes()
 if digest(raw)!=RAW_SHA: raise SystemExit("unexpected publisher archive")
 versions={"autoconf":version(["autoconf","--version"]),"automake":version(["automake","--version"]),"aclocal":version(["aclocal","--version"]),"libtoolize":version(["glibtoolize","--version"]),"autoreconf":version(["autoreconf","--version"])}
 if not versions["autoconf"].endswith("2.73") or not versions["automake"].endswith("1.18.1") or not versions["aclocal"].endswith("1.18.1") or not versions["autoreconf"].endswith("2.73") or not versions["libtoolize"].endswith("2.6.2"): raise SystemExit("expected Autoconf 2.73 and Automake/aclocal 1.18.1")
 with tempfile.TemporaryDirectory(prefix="sid-no-mus-") as tmp:
  base=Path(tmp)/ROOT;base.mkdir();original={}; seen=set()
  with tarfile.open(fileobj=io.BytesIO(raw),mode="r:gz") as tar:
   for m in tar:
    name=m.name.rstrip("/");p=PurePosixPath(name)
    if p.is_absolute() or str(p)!=name or any(part in ("", ".", "..") for part in p.parts) or not p.parts or p.parts[0]!=ROOT or str(p) in seen: raise SystemExit("unsafe or duplicate archive member")
    seen.add(str(p))
    if name==ROOT:
     if not m.isdir(): raise SystemExit("bad archive root")
     continue
    rel=PurePosixPath(*p.parts[1:]).as_posix()
    if not (m.isdir() or m.isfile()): raise SystemExit("links and special members prohibited")
    info={"kind":"directory" if m.isdir() else "file","original_size":m.size,"original_sha256":None,"action":"retain","reason":"upstream corresponding source", "result_size":None, "result_sha256":None}
    data=tar.extractfile(m).read() if m.isfile() else None
    if data is not None: info["original_sha256"]=digest(data)
    excluded=rel in REMOVE or any((rel+"/").startswith(prefix) for prefix in PREFIXES)
    if excluded: info.update(action="remove",reason="unverified Sidplayer rights or non-target hardware")
    else:
     target=base/rel
     if m.isdir():target.mkdir(parents=True,exist_ok=True)
     else:target.parent.mkdir(parents=True,exist_ok=True);target.write_bytes(data);target.chmod(0o755 if m.mode & 0o111 else 0o644)
    original[rel]=info
  for rel,spans in RANGES.items():
   target=base/rel;lines=target.read_text().splitlines(keepends=True)
   lines=[line for number,line in enumerate(lines,1) if not any(a<=number<=b for a,b in spans)]
   if rel=="Makefile.am":
    # Removing the two following items makes the driver the final continuation line.
    lines=[line.replace("src/psiddrv.bin \\\n","src/psiddrv.bin\n") if i and lines[i-1].strip()=="$(noinst_DATA:.dat=.h) \\" else line for i,line in enumerate(lines)]
   target.write_text("".join(lines));original[rel].update(action="modify",reason="remove unsupported loader/build/test references")
  config=base/"configure.ac";text=config.read_text();old="AC_CONFIG_MACRO_DIRS([m4 src/builders/exsid-builder/driver/m4])";new="AC_CONFIG_MACRO_DIRS([m4])"
  if text.count(old)!=1: raise SystemExit("unexpected configure macro directories")
  config.write_text(text.replace(old,new));original["configure.ac"].update(action="modify",reason="remove deleted hardware macro directory")
  env={"PATH":"/opt/homebrew/bin:/usr/bin:/bin:/usr/sbin:/sbin","LIBTOOLIZE":"/opt/homebrew/bin/glibtoolize","LC_ALL":"C","TZ":"UTC","SOURCE_DATE_EPOCH":"0"}
  subprocess.run(["autoreconf","--force","--install"],cwd=base,env=env,check=True)
  # Autoreconf may leave caches and backup files; they are not source artifacts.
  shutil.rmtree(base/"autom4te.cache",ignore_errors=True)
  for backup in base.rglob("*~"): backup.unlink()
  files={p.relative_to(base).as_posix():p for p in base.rglob("*") if p.is_file()}
  required={"src/psiddrv.a65","src/psiddrv.bin","src/psiddrv.cpp","src/psiddrv.h","src/sidtune/PSID.cpp","src/libs/hashlib/LICENSE","src/c64/Banks/SystemROMBanks.h"}
  if not required.issubset(files): raise SystemExit("required PSID/license source missing")
  if any(p in files for p in REMOVE) or any(p.startswith(x) for p in files for x in PREFIXES): raise SystemExit("excluded source remains")
  if digest(files["src/psiddrv.bin"].read_bytes())!="e3e9c53867a2af69ad0654aafe50a2a006fb77a98470598e6b1142f2acc088c7": raise SystemExit("PSID driver changed")
  manifest={"schema":1,"upstream_archive_sha256":RAW_SHA,"upstream_commit":"b1e8f1deedf41d343123319237c0d008d72cbea7","invocation":"python3 tools/sanitize-player.py PRIVATE_RELEASE OUTPUT_TAR OUTPUT_MANIFEST","tools":versions,"members":original,"generated":{},"retained_notice_files":[],"generated_payloads":{},"tree_sha256":None,"sanitized_archive_sha256":None}
  for rel,p in sorted(files.items()):
   data=p.read_bytes();entry=original.get(rel)
   if entry is None: manifest["generated"][rel]={"size":len(data),"sha256":digest(data),"reason":"autoreconf output"}
   else:
    entry["result_size"]=len(data);entry["result_sha256"]=digest(data)
    entry["classification"]=("generated payload" if rel.endswith((".bin", ".dat")) else "assembler source" if rel.endswith(".a65") else "source or retained support data")
    if entry["action"]=="retain" and entry["original_sha256"]!=entry["result_sha256"]: entry.update(action="modify",reason="regenerated Autotools output")
   if re.search(rb"(?i)copyright|licen[cs]e|SPDX|permission is hereby granted",data[:16384]) or re.search(r"(?i)(copying|licen[cs]e|authors|readme)",rel):manifest["retained_notice_files"].append(rel)
   if rel.endswith((".bin",".dat")) or rel in ("configure","Makefile.in","tests/Makefile.in","aclocal.m4") or rel.startswith("build-aux/") or rel.endswith((".a65", ".inc", ".tbl", ".png", ".ico")):manifest["generated_payloads"][rel]={"size":len(data),"sha256":digest(data)}
  psid=files["src/psiddrv.bin"].read_text();decoded=bytes(int(x,16) for x in re.findall(r"0x([0-9a-fA-F]{2})",psid));manifest["psid_driver"]={"initializer_bytes":len(psid.encode()),"initializer_sha256":digest(psid.encode()),"decoded_bytes":len(decoded),"decoded_sha256":digest(decoded),"regeneration":"upstream Makefile.am .a65.bin rule: xa -R -G; od -v -An -tx1; sed conversion; exact xa and sed versions not yet pinned"}
  records=[f"{rel}\0{digest(p.read_bytes())}\0{len(p.read_bytes())}\n" for rel,p in sorted(files.items())];manifest["tree_sha256"]=digest("".join(records).encode())
  buf=io.BytesIO()
  with tarfile.open(fileobj=buf,mode="w",format=tarfile.PAX_FORMAT) as tar:
   for rel,p in sorted(files.items()):
    data=p.read_bytes();item=tarfile.TarInfo(ROOT+"/"+rel);item.size=len(data);item.mode=0o755 if p.stat().st_mode & 0o111 else 0o644;item.mtime=0;item.uid=item.gid=0;item.uname=item.gname="";tar.addfile(item,io.BytesIO(data))
  out=io.BytesIO()
  with gzip.GzipFile(fileobj=out,mode="wb",filename="",mtime=0,compresslevel=9) as gz:gz.write(buf.getvalue())
  output=out.getvalue();manifest["sanitized_archive_sha256"]=digest(output);manifest["sanitizer_sha256"]=digest(Path(__file__).read_bytes())
  Path(args.output).write_bytes(output);Path(args.manifest).write_text(json.dumps(manifest,indent=2,sort_keys=True)+"\n")
  print("sanitized archive",digest(output),"tree",manifest["tree_sha256"])
if __name__=="__main__":main()
