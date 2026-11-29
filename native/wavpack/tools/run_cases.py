#!/usr/bin/env python3
"""Run the reviewed host case executable against generated, hash-pinned assets."""
import argparse
import hashlib
import json
import pathlib
import subprocess
p=argparse.ArgumentParser(); p.add_argument('--start-at'); p.add_argument('--only',help='comma-separated exact case names'); p.add_argument('--case-exe',type=pathlib.Path,required=True); p.add_argument('--corpus',type=pathlib.Path,required=True); p.add_argument('--receipt',type=pathlib.Path,required=True)
a=p.parse_args(); corpus=a.corpus.resolve(); manifest=json.loads((corpus/'manifest.json').read_text()); results=[]; started=not a.start_at
def sha(path): return hashlib.sha256(path.read_bytes()).hexdigest()
if not manifest.get('completed'): raise RuntimeError('corpus generation did not complete')
for name,expected in manifest['files'].items():
    if sha(corpus/name)!=expected: raise RuntimeError(f'corpus hash mismatch: {name}')
def case(name, main, correction, mainhash, corrhash, reference, policy, expected=0, argument=1):
    global started
    if a.only and name not in a.only.split(','): return
    if not started:
        if name != a.start_at: return
        started=True
    argv=[str(a.case_exe.resolve()), str(corpus/main), str(corpus/correction) if correction else '-', mainhash, corrhash or '-', str(corpus/reference), policy, str(argument)]
    run=subprocess.run(argv,capture_output=True,text=True)
    results.append({'name':name,'argv':argv,'exit':run.returncode,'expected_exit':expected,'stdout':run.stdout,'stderr':run.stderr})
    a.receipt.write_text(json.dumps({'cases':results},indent=2)+'\n')
    if run.returncode!=expected or (expected==3 and "reference_mismatch" not in run.stderr): raise RuntimeError(f'{name}: unexpected result {run.returncode}: {run.stderr}')
for name in ('i16','i24','i32','f32'):
    f=manifest['files']; main=f'{name}.wv'; corr=f'{name}.wvc'; ref=f'{name}.s32'; pure=f'{name}-pure.wv'; alt=f'{name}-alternate.wvc'; corrupt=f'{name}-late-corrupt.wvc'
    case(name+'-correct',main,corr,f[main],f[corr],ref,'exact')
    case(name+'-pure',pure,None,f[pure],None,ref,'exact')
    case(name+'-missing',main,None,f[main],None,ref,'open-fail-integrity')
    case(name+'-lossy',main,None,f[main],None,ref,'lossy')
    case(name+'-wrong-association',main,alt,f[main],f[corr],ref,'open-fail-association')
    case(name+'-wrong-reference',main,corr,f[main],f[corr],f'{name}-alternate.s32','exact',3)
    for variant in ('truncated-first','truncated-last'):
        bad=f'{name}-{variant}.wvc'; case(name+'-'+variant,main,bad,f[main],f[bad],ref,'open-fail-invalid')
    info=next(x for x in manifest['commands'] if x.get('case')==name)
    case(name+'-late-corrupt',main,corrupt,f[main],f[corrupt],ref,'late-fail',argument=info['affected_start'])
    case(name+'-late-seek',main,corrupt,f[main],f[corrupt],ref,'seek-late',argument=info['affected_start'])
    case(name+'-read-fail',main,corr,f[main],f[corr],ref,'read-fail',argument=str(info['affected_correction_offset'])+':'+str(info['affected_start']))
    for mode in ('cancel','cancel-open','cancel-seek','cancel-decode','stale-seek'):
        case(name+'-'+mode,main,corr,f[main],f[corr],ref,mode)
a.receipt.write_text(json.dumps({'cases':results},indent=2)+'\n')

if not started: raise RuntimeError(f'unknown start case {a.start_at}')

if a.only and {x['name'] for x in results} != set(a.only.split(',')): raise RuntimeError('one or more requested cases missing')
