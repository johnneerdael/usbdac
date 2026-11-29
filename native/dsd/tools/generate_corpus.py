#!/usr/bin/env python3
"""Author deterministic one-bit DSF vectors; output is CC0-1.0.

Original bit oracle v1 uses lane/index arithmetic, with literal edge impulses.
It shares no codec, demuxer or decoder implementation with the system under test.
"""
import argparse, hashlib, json, pathlib, struct
p=argparse.ArgumentParser();p.add_argument('--output',type=pathlib.Path,required=True);a=p.parse_args();out=a.output.resolve()
if out.exists() and any(out.iterdir()): raise SystemExit('refusing nonempty corpus destination')
out.mkdir(parents=True,exist_ok=True)
def digest(p):return hashlib.sha256(p.read_bytes()).hexdigest()
def bit(i,c,n):
    if i in (0,7,8,32767,32768,n-1): return ((i//7+c*3+1)&1)
    return (((i * (13 + c * 6) + (i // 8) * (7 + c * 4) + (i // 97) * 3) ^ (i >> (c + 1)) ^ (c * 11)) >> (c + 1)) & 1
def write(name,n,ch,typ,order,tag=False):
    v=(n+7)//8;groups=(v+4095)//4096
    planes=[]
    for c in range(ch):
        lane=bytearray()
        for j in range(v):
            x=0
            for k in range(8):
                b=bit(j*8+k,c,n) if j*8+k<n else 1
                x|=b<<(k if order==1 else 7-k)
            lane.append(x)
        planes.append(lane)
    payload=bytearray()
    for g in range(groups):
        for lane in planes:
            part=lane[g*4096:(g+1)*4096];payload.extend(part);payload.extend(bytes(4096-len(part)))
    # Build the reference directly from chronological source bits, in a
    # distinct interleaved loop and with no dependence on stored lane bytes.
    ref=bytearray()
    for j in range(v):
        for c in range(ch):
            x=0
            for k in range(8):
                if j*8+k<n:x|=bit(j*8+k,c,n)<<(7-k)
            ref.append(x)
    id3=b'ID3\x04\x00\x00\x00\x00\x00\x00' if tag else b'';end=92+len(payload);size=end+len(id3)
    header=b'DSD '+struct.pack('<QQQ',28,size,end if tag else 0)+b'fmt '+struct.pack('<QIIIIIIQII',52,1,0,typ,ch,2822400,order,n,4096,0)+b'data'+struct.pack('<Q',12+len(payload))
    assert len(header)==92
    (out/f'{name}.dsf').write_bytes(header+payload+id3);(out/f'{name}.ref').write_bytes(ref)
    return {'name':name,'bits':n,'channels':ch,'type':typ,'order':order,'bit_rate':2822400,'header_sha256':hashlib.sha256(header).hexdigest(),'valid_unused_bits':(8-n%8)%8,'metadata':tag}
records=[]
for n in (1,7,8,9,15,16,17,32767,32768,32769,65553,98304):
    for ch,typ in ((1,1),(2,2)):
        for order in (1,8): records.append(write(f'n{n}-c{ch}-o{order}',n,ch,typ,order))
for typ in (4,5):
    signatures=[tuple(bit(i,c,32769) for i in range(2048)) for c in range(4)]
    assert len(set(signatures)) == 4, 'four-lane source signatures must be pairwise distinct'
    for order in (1,8):records.append(write(f'n32769-t{typ}-o{order}',32769,4,typ,order))
records.append(write('n32768-t5-o8',32768,4,5,8))
records.append(write('metadata-empty-id3',17,2,2,8,True))
base=bytearray((out/'n32769-c2-o8.dsf').read_bytes())
def bad(name,offset,fmt,value):
    d=bytearray(base);struct.pack_into(fmt,d,offset,value);(out/f'{name}.dsf').write_bytes(d)
bad('bad-version',40,'<I',2);bad('bad-channel-count',52,'<I',1);bad('bad-channel-type',48,'<I',99);bad('bad-order',60,'<I',2);bad('bad-rate',56,'<I',2822401);bad('bad-reserved',76,'<I',1);bad('bad-fmt-size',32,'<Q',51);bad('bad-data-size',84,'<Q',12);bad('bad-n-overflow',64,'<Q',0xffffffffffffffff);bad('bad-metadata-overlap',20,'<Q',92)
d=bytearray(base);d[92+4096*2+1]=1;(out/'bad-whole-padding.dsf').write_bytes(d)
for cut in (1,4096,8193):
    d=bytearray(base[:-cut]);struct.pack_into('<Q',d,12,len(d));(out/f'truncated-{cut}.dsf').write_bytes(d)
manifest={'license':'Original analytical bit patterns and generated files are dedicated to the public domain under CC0-1.0.','algorithm':'v1 bit(i,c,n), with edge impulses, defined in generate_corpus.py','cases':records,'invalid':[p.stem for p in sorted(out.glob('bad-*.dsf'))]+[p.stem for p in sorted(out.glob('truncated-*.dsf'))],'files':{p.name:digest(p) for p in sorted(out.iterdir()) if p.is_file()}}
(out/'manifest.json').write_text(json.dumps(manifest,indent=2)+'\n')
