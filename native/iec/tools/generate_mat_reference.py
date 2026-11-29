#!/usr/bin/env python3
# SPDX-License-Identifier: GPL-3.0-only
"""Build non-Atmos TrueHD/MLP candidate inputs and FFmpeg SPDIF references in disposable staging."""
import hashlib
import json
import pathlib
import struct
import subprocess
import sys

if len(sys.argv) != 3:
    raise SystemExit('usage: generate_mat_reference.py /path/to/mat-oracle-build-receipt.json /empty/staging')
receipt_path = pathlib.Path(sys.argv[1]).resolve(strict=True)
build = json.loads(receipt_path.read_text())
exe = pathlib.Path(build['ffmpeg_executable']).resolve(strict=True)
probe = pathlib.Path(build['ffprobe_executable']).resolve(strict=True)
def sha(path): return hashlib.sha256(path.read_bytes()).hexdigest()
if (build.get('source_release') != '9.1' or build.get('source_archive_sha256') != '1a4d394ae63d190a526cd052eb4415c156b5c5e2df37efab41a7de0b8fde2433' or
    build.get('verified_signing_fingerprint') != 'FCF986EA15E6E293A5644F10B4322F04D67658D8' or
    sha(exe) != build.get('ffmpeg_sha256') or sha(probe) != build.get('ffprobe_sha256')):
    raise SystemExit('MAT oracle executable/receipt mismatch')
out = pathlib.Path(sys.argv[2]).resolve()
out.mkdir(parents=True, exist_ok=True)
if any(out.iterdir()): raise SystemExit('candidate directory must be empty')
commands=[]
def run(binary, args, capture=False):
    command = [str(binary), '-hide_banner', '-loglevel', 'error', *map(str,args)]
    commands.append(command)
    return subprocess.run(command, check=True, capture_output=capture).stdout if capture else subprocess.run(command, check=True)
raw = b''.join(struct.pack('<hh', ((i*73)%1023)-511, ((i*127+19)%1023)-511) for i in range(96000))
pcm=out/'mat-original-48k-stereo-s16le.pcm'; pcm.write_bytes(raw)
summary={}
for codec in ('truehd','mlp'):
    stream=out/f'{codec}-stream.bin'; decoded=out/f'{codec}-decoded.pcm'; oracle=out/f'{codec}-oracle.spdif'
    run(exe,['-y','-f','s16le','-ar','48000','-ac','2','-i',pcm,'-map','0:a:0','-threads','1','-flags','+bitexact','-strict','experimental','-c:a',codec,'-f',codec,stream])
    run(exe,['-y','-f',codec,'-i',stream,'-map','0:a:0','-c:a','pcm_s16le','-f','s16le',decoded])
    decoded_bytes=decoded.read_bytes()
    if decoded_bytes != raw: raise SystemExit(f'{codec} decoded PCM/count does not match source')
    decoded.unlink()
    packets=json.loads(run(probe,['-f',codec,'-show_packets','-show_entries','packet=pos,size','-of','json',stream],True))['packets']
    coded=stream.read_bytes(); manifest=[]; prev=None; rolled=False; next_offset=0
    for i, packet in enumerate(packets):
        off,size=int(packet['pos']),int(packet['size'])
        if off!=next_offset or size<10 or size>8190: raise SystemExit(f'{codec}: invalid/noncontiguous packet bounds')
        au=coded[off:off+size]; next_offset=off+size
        if len(au)!=size or (((au[0]&15)<<8)|au[1])*2 != size: raise SystemExit(f'{codec} packet is not one complete AU')
        timing=(au[2]<<8)|au[3]
        if prev is not None:
            if (timing-prev)&65535 != 40: raise SystemExit(f'{codec} non-continuous input timing')
            if timing<prev: rolled=True
        prev=timing
        manifest.append({'id':i+1,'offset':off,'length':size,'timing':timing,'pts_num':i*40,'pts_den':48000})
    if next_offset!=len(coded): raise SystemExit(f'{codec}: trailing or omitted coded bytes')
    if not manifest or not rolled: raise SystemExit(f'{codec}: no genuine timing rollover')
    first=coded[manifest[0]['offset']:][:manifest[0]['length']]
    if first[4:8] != (b'\xf8\x72\x6f\xba' if codec=='truehd' else b'\xf8\x72\x6f\xbb'): raise SystemExit(f'{codec}: incorrect first major sync')
    run(exe,['-y','-f',codec,'-i',stream,'-map','0:a:0','-c:a','copy','-f','spdif',oracle])
    if oracle.stat().st_size==0 or oracle.stat().st_size%61440: raise SystemExit(f'{codec}: invalid oracle burst count')
    (out/f'{codec}-packets.json').write_text(json.dumps(manifest,indent=2)+'\n')
    (out/f'{codec}-packets.txt').write_text(''.join(f"{p['offset']} {p['length']} {p['timing']}\n" for p in manifest))
    summary[codec]={'packets':len(manifest),'first_timing':manifest[0]['timing'],'last_timing':manifest[-1]['timing'],
                    'rollover_observed':rolled,'oracle_bursts':oracle.stat().st_size//61440,'source_samples':96000}
receipt={'schema':1,'license':'CC0-1.0','pcm':'original deterministic 48 kHz stereo integer signal; 96000 frames, peak 511/32768',
         'oracle':'signed FFmpeg9.1 encoder+separate spdif mux; same-lineage executable, not independent algorithm',
         'scope':'continuous non-Atmos channel TrueHD and MLP only','build_receipt':build,'build_receipt_sha256':sha(receipt_path),
         'commands':commands,'streams':summary,'files':[{'name':p.name,'bytes':p.stat().st_size,'sha256':sha(p)} for p in sorted(out.iterdir()) if p.is_file()]}
(out/'mat-manifest.json').write_text(json.dumps(receipt,indent=2,sort_keys=True)+'\n')
