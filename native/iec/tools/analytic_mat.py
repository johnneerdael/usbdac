#!/usr/bin/env python3
# SPDX-License-Identifier: GPL-3.0-only
"""Independent continuous-grid MAT oracle; never invokes the tested packer."""
import pathlib
import hashlib
import json
import struct
import sys

if len(sys.argv)!=2: raise SystemExit('usage: analytic_mat.py staging-directory')
root=pathlib.Path(sys.argv[1]).resolve(strict=True)
start=bytes.fromhex('079e000384010101800056a53bf48183498077e0')
middle=bytes.fromhex('c3c142493bfa8283498077e0')
end=bytes.fromhex('c3c2c0c4000000000000000000009711')
for codec in ('truehd','mlp'):
    source=(root/f'{codec}-stream.bin').read_bytes()
    packets=[tuple(map(int,line.split())) for line in (root/f'{codec}-packets.txt').read_text().splitlines()]
    oracle=(root/f'{codec}-oracle.spdif').read_bytes()
    if len(oracle)%61440: raise SystemExit('oracle has partial IEC burst')
    count=len(oracle)//61440
    expected=[bytearray(61424) for _ in range(count)]
    for payload in expected:
        payload[:20]=start; payload[30708:30720]=middle; payload[61408:61424]=end
    spans=[]; cursor=0
    def reserved(pos):
        off=pos%61440
        for left,right in ((0,20),(30708,30720),(61408,61440)):
            if left<=off<right: return pos+(right-off)
        return pos
    for i,(offset,length,timing) in enumerate(packets):
        au=source[offset:offset+length]
        if len(au)!=length: raise SystemExit('invalid packet bounds')
        slot=i*2560
        if cursor>slot: raise SystemExit(f'{codec} AU exceeds nominal spacing')
        cursor=slot; source_offset=0
        while source_offset<length:
            cursor=reserved(cursor)
            burst=cursor//61440; pos=cursor%61440
            next_reserved=next(x for x in (30708,61408,61424) if x>pos)
            size=min(length-source_offset,next_reserved-pos)
            if burst<count:
                expected[burst][pos:pos+size]=au[source_offset:source_offset+size]
                spans.append((burst,i+1,source_offset,size,pos))
            source_offset+=size; cursor+=size
    for i,payload in enumerate(expected):
        wire=bytearray(61440)
        wire[:8]=struct.pack('<HHHH',0xf872,0x4e1f,0x16,61424)
        wire[8:61432]=b''.join(bytes((payload[j+1],payload[j])) for j in range(0,61424,2))
        actual=oracle[i*61440:(i+1)*61440]
        if wire!=actual: raise SystemExit(f'{codec} analytical carrier mismatch at burst {i}')
    (root/f'{codec}-bursts.sha256').write_text(''.join(hashlib.sha256(oracle[i*61440:(i+1)*61440]).hexdigest()+'\n' for i in range(count)))
    (root/f'{codec}-analytic-spans.txt').write_text(''.join(' '.join(map(str,row))+'\n' for row in spans))
    print(f'{codec}: independently reconstructed {count} emitted burst(s), {len(spans)} source spans')

files = [p for p in sorted(root.iterdir()) if p.is_file() and p.name != 'mat-analytic-receipt.json']
receipt = {'schema': 1, 'algorithm': 'independent fixed 2560-byte source-slot grid with reserved MAT marker and inter-burst gap ranges',
           'analytic_script_sha256': hashlib.sha256(pathlib.Path(__file__).read_bytes()).hexdigest(),
           'note': 'Only actual FFmpeg emitted prefixes are byte-matched; later host bursts and finite residual are not oracle-qualified.',
           'files': [{'name': p.name, 'bytes': p.stat().st_size, 'sha256': hashlib.sha256(p.read_bytes()).hexdigest()} for p in files]}
(root/'mat-analytic-receipt.json').write_text(json.dumps(receipt,indent=2,sort_keys=True)+'\n')
