#!/usr/bin/env python3
"""Compare pinned wvunpack raw output against the original WAV data bytes."""
import argparse, hashlib, json, pathlib, struct, subprocess
p=argparse.ArgumentParser(); p.add_argument('--decoder',type=pathlib.Path,required=True); p.add_argument('--corpus',type=pathlib.Path,required=True); p.add_argument('--output',type=pathlib.Path,required=True); a=p.parse_args()
if a.output.exists() and any(a.output.iterdir()): raise SystemExit('refusing nonempty corroboration output')
a.output.mkdir(parents=True,exist_ok=True)
def sha(b): return hashlib.sha256(b).hexdigest()
def wav_data(path):
    b=path.read_bytes(); pos=12
    while pos+8<=len(b):
        tag=b[pos:pos+4]; n=struct.unpack_from('<I',b,pos+4)[0]; pos+=8
        if pos+n>len(b): raise ValueError('invalid WAV extent')
        if tag==b'data': return b[pos:pos+n]
        pos+=n+(n&1)
    raise ValueError('missing data')
results=[]
for name in ('i16','i24','i32','f32'):
    original=wav_data(a.corpus/f'{name}.wav'); output=a.output/f'{name}.raw'
    argv=[str(a.decoder.resolve()),'-r',str((a.corpus/f'{name}.wv').resolve()),'-o',str(output.resolve())]
    r=subprocess.run(argv,capture_output=True,text=True); actual=output.read_bytes() if output.exists() else b''
    item={'name':name,'argv':argv,'exit':r.returncode,'stdout':r.stdout,'stderr':r.stderr,
          'original_data_sha256':sha(original),'raw_sha256':sha(actual),'exact':original==actual}
    results.append(item); (a.output/'receipt.json').write_text(json.dumps({'decoder_sha256':sha(a.decoder.read_bytes()),'results':results},indent=2)+'\n')
    if r.returncode or not item['exact']: raise SystemExit(f'{name}: decoder corroboration failed')
