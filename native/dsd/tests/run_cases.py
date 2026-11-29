#!/usr/bin/env python3
"""Compare the public host path with the independently authored bit oracle."""
import argparse, hashlib, json, pathlib, subprocess, shutil
p=argparse.ArgumentParser();p.add_argument('--case-exe',type=pathlib.Path,required=True);p.add_argument('--corpus',type=pathlib.Path,required=True);p.add_argument('--mode',choices=['baseline','patched'],required=True);p.add_argument('--output',type=pathlib.Path,required=True);a=p.parse_args()
if a.output.exists() and any(a.output.iterdir()):raise SystemExit('refusing nonempty test output')
a.output.mkdir(parents=True,exist_ok=True);corpus=a.corpus.resolve();manifest=json.loads((corpus/'manifest.json').read_text());results=[]
for name,digest in manifest['files'].items():
    if hashlib.sha256((corpus/name).read_bytes()).hexdigest()!=digest:raise SystemExit(f'corpus digest mismatch: {name}')
def run(case,target=None,action='decode',expect_success=True):
    output=a.output/f'{len(results):04}.raw'; source=corpus/(case['name']+'.dsf')
    if action=='mutate':
        source=a.output/f'{len(results):04}-mutable.dsf';shutil.copy2(corpus/(case['name']+'.dsf'),source)
    argv=[str(a.case_exe.resolve()),str(source.resolve()),'-' if target is None else str(target),str(output),action]
    r=subprocess.run(argv,capture_output=True,text=True);entry={'case':case['name'],'target':target,'action':action,'exit':r.returncode,'stdout':r.stdout,'stderr':r.stderr}
    results.append(entry);(a.output/'receipt.json').write_text(json.dumps({'mode':a.mode,'cases':results},indent=2)+'\n')
    if not expect_success:
        lines=[json.loads(x) for x in r.stdout.splitlines() if x.startswith('{')]
        if a.mode=='baseline' and case['name']=='n32768-t5-o8':
            if r.returncode!=3 or not any(x.get('phase')=='open' and x.get('error')==7 for x in lines):raise AssertionError(f'baseline type5 witness missing {entry}')
        elif a.mode=='baseline':
            if r.returncode!=1 or not any(x.get('phase')=='end' and x.get('error')==6 and x.get('valid_emitted')==32768 for x in lines):raise AssertionError(f'baseline tail witness missing {entry}')
        elif r.returncode!=3 or not any(x.get('phase')=='open' and x.get('error') in (1,5) for x in lines):raise AssertionError(f'expected admission refusal {entry}')
        return
    if r.returncode:raise AssertionError(f'failed real DSF path {entry}')
    if action in ('cancel','stale','mutate'):return
    if action=='reseek':
        n=case['bits']; c=case['channels']; targets=[n-1,1,n//2,0,n]
        events=[json.loads(x) for x in r.stdout.splitlines() if x.startswith('{') and json.loads(x).get('phase')=='reseek']
        if len(events)!=len(targets):raise AssertionError(f'missing seek epoch {entry}')
        for i,t in enumerate(targets):
            expected=bytearray((corpus/(case['name']+'.ref')).read_bytes()[(t//8)*c:])
            if t==n: expected.clear()
            elif t%8:
                for lane in range(c):expected[lane]&=0xff>>(t%8)
            if pathlib.Path(str(output)+f'.{i}').read_bytes()!=expected or events[i]['target']!=t or events[i]['valid_emitted']!=n-t or events[i]['error']:
                raise AssertionError(f'backward/partial seek mismatch {entry}')
        return
    lines=[json.loads(x) for x in r.stdout.splitlines() if x.startswith('{')];head=next(x for x in lines if x['phase']=='header');end=next(x for x in lines if x['phase']=='end')
    n=case['bits'];c=case['channels'];start=target or 0;expected=bytearray((corpus/(case['name']+'.ref')).read_bytes()[(start//8)*c:])
    if start==n: expected.clear()
    elif start%8:
        for lane in range(c):expected[lane]&=0xff>>(start%8)
    actual=output.read_bytes();entry.update({'output_sha256':hashlib.sha256(actual).hexdigest(),'reference_sha256':hashlib.sha256(expected).hexdigest()})
    if actual!=expected or end['error'] or end['valid_emitted']!=n-start or end['bits']!=n or end['rate']!=case['bit_rate'] or end['channels']!=c or end['type']!=case['type'] or end['order']!=case['order'] or end['first_valid_bit']!=start%8 or head['sha256']!=case['header_sha256'] or head['header_media_bytes']!=0 or head['header_media_denials']!=0 or head['header_bytes']>1048576 or end['max_read']>65536 or end['max_output']>256*1024 or (start<n and n%8 and (end['masked_unused_bits']!=(8-n%8)*c or end['raw_unused'][:c]!=[(1<<(8-n%8))-1]*c)):raise AssertionError(f'bit/ledger mismatch {entry}')
    (a.output/'receipt.json').write_text(json.dumps({'mode':a.mode,'cases':results},indent=2)+'\n')
for case in manifest['cases']:
    if a.mode=='baseline' and (case['bits']%8 or case['type']==5):continue
    run(case)
    if a.mode=='patched' and case['bits'] in (1,9,32769,65553) and case['channels'] in (1,2):
        for target in sorted({0,min(1,case['bits']),min(7,case['bits']),min(8,case['bits']),case['bits']-1,case['bits']}):run(case,target)
for case in manifest['cases']:
    if a.mode=='patched' and case['name']=='n32769-t5-o8':
        for target in (1,32768,32769):run(case,target)
    if a.mode=='patched' and case['name']=='n32769-c2-o8':run(case,action='cancel');run(case,action='stale');run(case,action='mutate');run(case,action='reseek')
if a.mode=='baseline':
    for name in ('n32769-c2-o8','n32768-t5-o8'):
        run(next(x for x in manifest['cases'] if x['name']==name),expect_success=False)
else:
    for name in manifest['invalid']:run({'name':name},expect_success=False)
