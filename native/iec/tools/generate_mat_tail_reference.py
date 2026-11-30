#!/usr/bin/env python3
# SPDX-License-Identifier: GPL-3.0-only
"""Apply the explicitly patched reference muxer to the previously accepted source bytes."""
import hashlib
import json
import pathlib
import shutil
import subprocess
import sys

if len(sys.argv)!=4:
    raise SystemExit('usage: generate_mat_tail_reference.py tail-receipt.json original-full-oracle-dir empty-staging-dir')
receipt_path=pathlib.Path(sys.argv[1]).resolve(strict=True)
original=pathlib.Path(sys.argv[2]).resolve(strict=True)
out=pathlib.Path(sys.argv[3]).resolve(); out.mkdir(parents=True,exist_ok=True)
if any(out.iterdir()): raise SystemExit('staging directory must be empty')
build=json.loads(receipt_path.read_text()); exe=pathlib.Path(build['ffmpeg_executable']).resolve(strict=True)
def digest(path): return hashlib.sha256(path.read_bytes()).hexdigest()
if (build.get('source_archive_sha256')!='1a4d394ae63d190a526cd052eb4415c156b5c5e2df37efab41a7de0b8fde2433' or
    build.get('proposal_patch_sha256')!='07c32362a2859bd730c9172d0bdb2a47dbe48109b7fdea4ff3c4e24a87f24dad' or
    build.get('filtered_diff_sha256')!='10babc8d4622b0be258306e5c5fcb05c2c49a2f24b8d0c73d31974dce5d54b76' or
    build.get('verified_signing_fingerprint')!='FCF986EA15E6E293A5644F10B4322F04D67658D8' or digest(exe)!=build.get('ffmpeg_sha256')):
    raise SystemExit('patched oracle receipt or executable mismatch')
root=pathlib.Path(__file__).resolve().parent.parent
accepted=root/'corpus/mat'; known={x['name']:x for x in json.loads((accepted/'mat-analytic-receipt.json').read_text())['files']}
def verify(path,name):
    item=known[name]
    if path.stat().st_size!=item['bytes'] or digest(path)!=item['sha256']: raise SystemExit('accepted input hash mismatch: '+name)
commands=[]
for name in ['mat-original-48k-stereo-s16le.pcm','truehd-stream.bin','truehd-packets.txt','mlp-stream.bin','mlp-packets.txt']:
    verify(accepted/name,name); shutil.copy2(accepted/name,out/name)
summary={}
for codec in ('truehd','mlp'):
    old=original/f'{codec}-oracle.spdif'; verify(old,old.name)
    new=out/f'{codec}-oracle.spdif'
    cmd=[str(exe),'-hide_banner','-loglevel','error','-y','-f',codec,'-i',str(out/f'{codec}-stream.bin'),'-map','0:a:0','-c:a','copy','-f','spdif',str(new)]
    subprocess.run(cmd,check=True); commands.append(cmd)
    prefix=old.read_bytes(); candidate=new.read_bytes()
    if not candidate.startswith(prefix) or len(candidate)!=len(prefix)+61440: raise SystemExit(codec+': unchanged prefix / one-tail gate failed')
    summary[codec]={'prefix_bursts':len(prefix)//61440,'tail_bursts':1,'all_bursts':len(candidate)//61440,'old_prefix_sha256':digest(old),'candidate_sha256':digest(new)}
receipt={'schema':1,'scope':'candidate finite-tail, no receiver rendering claim','reference':'signed FFmpeg9.1 plus PR24424 patch4 spdifenc-only; shared algorithm lineage',
         'build_receipt':build,'build_receipt_sha256':digest(receipt_path),'commands':commands,'streams':summary}
(out/'tail-reference-receipt.json').write_text(json.dumps(receipt,indent=2,sort_keys=True)+'\n')
