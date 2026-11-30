#!/usr/bin/env python3
# SPDX-License-Identifier: GPL-3.0-only
"""Recover coded AUs from independent analytic spans and verify lossless PCM/count."""
import hashlib
import json
import pathlib
import subprocess
import sys

if len(sys.argv)!=3: raise SystemExit('usage: verify_mat_tail_recovery.py staging-directory tail-build-receipt.json')
root=pathlib.Path(sys.argv[1]).resolve(strict=True); build=json.loads(pathlib.Path(sys.argv[2]).read_text())
exe=pathlib.Path(build['ffmpeg_executable']).resolve(strict=True)
def sha(b): return hashlib.sha256(b).hexdigest()
if sha(exe.read_bytes())!=build.get('ffmpeg_sha256'): raise SystemExit('oracle executable changed')
raw=(root/'mat-original-48k-stereo-s16le.pcm').read_bytes(); report={}
for codec in ('truehd','mlp'):
    source=(root/f'{codec}-stream.bin').read_bytes(); burst=(root/f'{codec}-oracle.spdif').read_bytes()
    packets=[tuple(map(int,x.split())) for x in (root/f'{codec}-packets.txt').read_text().splitlines()]
    recovered=bytearray(len(source)); covered=bytearray(len(source)); expected=0
    for off,size,_ in packets:
        if off!=expected or size<10 or off+size>len(source): raise SystemExit('packet coverage invalid')
        expected+=size
    if expected!=len(source): raise SystemExit('trailing coded bytes')
    for line in (root/f'{codec}-analytic-spans.txt').read_text().splitlines():
        burst_index,au_id,offset,length,payload_offset=map(int,line.split())
        if au_id<1 or au_id>len(packets) or burst_index*61440+61440>len(burst): raise SystemExit('invalid span identity')
        packet_off,packet_len,_=packets[au_id-1]
        if offset+length>packet_len or payload_offset+length>61424: raise SystemExit('invalid span bounds')
        for i in range(length):
            dst=packet_off+offset+i
            if covered[dst]: raise SystemExit('duplicate source byte')
            recovered[dst]=burst[burst_index*61440+8+((payload_offset+i)^1)]; covered[dst]=1
    if not all(covered) or bytes(recovered)!=source: raise SystemExit(codec+': incomplete or different recovered coded bytes')
    source_path=root/f'{codec}-recovered.bin'; source_path.write_bytes(recovered)
    decoded=root/f'{codec}-recovered.pcm'
    cmd=[str(exe),'-hide_banner','-loglevel','error','-y','-f',codec,'-i',str(source_path),'-map','0:a:0','-c:a','pcm_s16le','-f','s16le',str(decoded)]
    subprocess.run(cmd,check=True)
    if decoded.read_bytes()!=raw: raise SystemExit(codec+': recovered decode differs from source PCM/count')
    report[codec]={'covered_source_bytes':len(source),'coded_sha256':sha(source),'decoded_pcm_bytes':len(raw),'decoded_pcm_sha256':sha(raw),'decode_command':cmd}
    source_path.unlink(); decoded.unlink()
(root/'tail-recovery-receipt.json').write_text(json.dumps({'schema':1,'scope':'coded byte and source PCM integrity only; no MAT decoder or receiver claim','streams':report},indent=2,sort_keys=True)+'\n')
print('All coded bytes independently recovered; decoded PCM/count matched for TrueHD and MLP')
