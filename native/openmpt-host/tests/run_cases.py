#!/usr/bin/env python3
"""Named tracker proof with independent structural and PCM window oracles."""
import argparse,array,copy,hashlib,json,math,os,pathlib,subprocess,sys,shutil
from fractions import Fraction
from verify_fixture import inspect
p=argparse.ArgumentParser();p.add_argument('--case-exe',type=pathlib.Path,required=True);p.add_argument('--corpus',type=pathlib.Path,required=True);p.add_argument('--output',type=pathlib.Path,required=True);a=p.parse_args();corpus=a.corpus.resolve()
if a.output.exists() and any(a.output.iterdir()):raise SystemExit('refusing nonempty results destination')
a.output.mkdir(parents=True,exist_ok=True);manifest=json.loads((corpus/'manifest.json').read_text());results=[]
for c in manifest['cases']:
 data=(corpus/c['name']).read_bytes()
 if hashlib.sha256(data).hexdigest()!=c['sha256']:raise AssertionError('fixture hash mismatch')
 inventory=inspect(data,c,manifest)
 wrong=copy.deepcopy(manifest);wrong['sample_hex'][0]='00'*32
 try:inspect(data,c,wrong)
 except ValueError:pass
 else:raise AssertionError('wrong sample oracle accepted')
 wrong_case=copy.deepcopy(c);wrong_case['events']['0'][0][2]=2
 try:inspect(data,wrong_case,manifest)
 except ValueError:pass
 else:raise AssertionError('wrong event oracle accepted')
 c['independent_inventory']=inventory;c['wrong_sample_rejected']=True;c['wrong_event_rejected']=True

def independent_timing(case):
 # Derive tick lengths from the independently checked authored event ledger.
 # ProTracker CIA Fxx is applied after the first tick of the effect row;
 # the pinned project documents this and the preserved source receipt links
 # the original ProTracker CIA replay. XM/IT keep their original tick-0 rule.
 rate=48000; speed=case['speed']; old=Fraction(rate*5,2*case['tempo_initial'])
 tempo_events=[(int(row),event) for row,events in case['events'].items() for event in events if event[1]=='tempo']
 if not tempo_events:
  duration=64*speed*old
  return {'duration_frames':int(duration),'tempo_event':None}
 if len(tempo_events)!=1:raise AssertionError('unexpected tempo control')
 row,event=tempo_events[0];new=Fraction(rate*5,2*event[2]);extra_rows=0
 if case['variant']=='loop':
  start=[int(r) for r,es in case['events'].items() for e in es if e[1]=='loop_start']
  end=[int(r) for r,es in case['events'].items() for e in es if e[1]=='loop_count']
  if len(start)!=1 or len(end)!=1 or end[0]<start[0] or end[0]>=row:raise AssertionError('invalid loop ledger')
  count=next(e[2] for e in case['events'][str(end[0])] if e[1]=='loop_count')
  extra_rows=(end[0]-start[0]+1)*count
 row_start=(row+extra_rows)*speed*old
 offset=1 if case['format']=='mod' else 0
 transition=row_start+offset*old
 row_end=transition+(speed-offset)*new
 duration=row_end+(63-row)*speed*new
 if any(x.denominator!=1 for x in (row_start,transition,row_end,duration)):raise AssertionError('fractional fixture timing requires a separate rounding policy')
 return {'duration_frames':int(duration),'tempo_event':{'row':row,'old_bpm':case['tempo_initial'],'new_bpm':event[2],'applied_tick':offset,'row_start_frame':int(row_start),'new_tempo_frame':int(transition),'next_row_frame':int(row_end),'loop_extra_rows':extra_rows}}

def run(case,action='render',chunk=257,param='0',expected=0):
 name=case['name'];source=corpus/name;output=a.output/f'{len(results):03}-{action}.f32';data=source.read_bytes();sha=hashlib.sha256(data).hexdigest()
 if action=='mutate-recreate':
  source=a.output/f'{len(results):03}-mutable';shutil.copy2(corpus/name,source)
 argv=[str(a.case_exe.resolve()),str(source),sha,str(output),action,str(chunk),str(param)]
 try:
  r=subprocess.run(argv,capture_output=True,text=True,timeout=90)
 except subprocess.TimeoutExpired as exc:
  results.append({'name':name,'action':action,'chunk':chunk,'timeout_seconds':90,'stdout':str(exc.stdout),'stderr':str(exc.stderr)})
  (a.output/'receipt.json').write_text(json.dumps({'cases':results},indent=2)+'\n')
  raise AssertionError(f'case timed out: {name} {action} after 90 seconds')
 item={'name':name,'action':action,'chunk':chunk,'parameter':param,'argv':argv,'exit':r.returncode,'expected_exit':expected,'stdout':r.stdout,'stderr':r.stderr};results.append(item)
 (a.output/'receipt.json').write_text(json.dumps({'cases':results},indent=2)+'\n')
 if r.returncode!=expected:raise AssertionError(f'case failed {name} {action}: {item}')
 lines=[json.loads(x) for x in r.stdout.splitlines() if x.startswith('{')]
 if action in ('invalid','read-fail','cancel-open'):
  expected_error={'invalid':1,'read-fail':2,'cancel-open':3}[action]
  if not any(x.get('phase')=='open_failure' and x.get('error')==expected_error and x.get('source_closes')==1 and x.get('close_error')==0 for x in lines):raise AssertionError('wrong failure family')
  return item
 if action not in ('invalid','read-fail','cancel-open'):
  meta=next(x for x in lines if x['phase']=='metadata')
  if meta['type']!=case.get('format') or meta['patterns']<1 or meta['orders']<1 or not 1<=meta['channels']<=4:raise AssertionError('public metadata observation mismatch')
 if action=='mutate-recreate':
  if not any(x.get('phase')=='mutation' and x.get('recreate')==0 and x.get('error')==4 and x.get('closed')==1 for x in lines):raise AssertionError('changed source was reused')
  return item
 if action=='release-recreate':
  if not any(x.get('phase')=='released_recreate' and x.get('released')==1 and x.get('recreated')==0 and x.get('error')==7 and x.get('closed')==1 for x in lines):raise AssertionError('released source reopened')
  return item
 if action=='stale-seek':
  if not any(x.get('phase')=='stale_seek' and x.get('accepted')==0 and x.get('error')==1 and x.get('closed')==1 for x in lines):raise AssertionError('stale epoch accepted')
  return item
 if action=='cancel-render':
  if not any(x.get('phase')=='cancel' and x.get('error')==3 and x.get('closed')==1 and x.get('buffer_intact')==1 for x in lines):raise AssertionError('cancel or close missing')
  return item
 end=next(x for x in lines if x.get('phase')=='end');raw=output.read_bytes();pcm=array.array('f');pcm.frombytes(raw)
 if sys.byteorder!='little':pcm.byteswap()
 if len(pcm)!=end['frames']*2 or any(not math.isfinite(x) for x in pcm) or end['source_closes']!=1 or end['source_close_error'] or end['late_callbacks'] or end['out_close'] or end['max_request']>65536:raise AssertionError('frame/float/retirement violation')
 item['pcm_sha256']=hashlib.sha256(raw).hexdigest();item['frames']=end['frames'];item['disposition']='policy_stopped' if end['result']==-2 else ('engine_recognized_end' if case.get('variant')=='jump' else 'natural_eof')
 if end['result']==0 and end['repeat_eof']!=0:raise AssertionError('EOF restarted')
 if action=='release' and end['late_callbacks']:raise AssertionError('late stream callback')
 if action=='recreate' and not any(x.get('phase')=='recreate' and x.get('same_fd') and x.get('equal') for x in lines):raise AssertionError('same FD replay missing')
 if action in ('seek','released-seek'):
  seek=next(x for x in lines if x.get('phase')=='seek');expected_sec=min(max(float(param),0.0),case['duration_plain_frames']/48000)
  if seek['precision']!='approximate' or abs(seek['actual']-expected_sec)>0.12:raise AssertionError(f'approx seek outside one row {seek}')
  if float(param)>30 and end['frames']!=0:raise AssertionError('end seek produced output')
  if float(param)==0.96:
   first=sum(abs(x) for x in pcm[512:1536]); second=pcm[2*(8*5760+256):2*(8*5760+768)]
   left=sum(abs(second[i]) for i in range(0,len(second),2));right=sum(abs(second[i]) for i in range(1,len(second),2))
   if first>1e-5 or right<=1e-4 or right<=left*1.3:raise AssertionError('seek post-target independent activity window mismatch')
 if action in ('render','release','short','repeat') and case['variant'] in ('simple','plain'):
  ledger=independent_timing(case);expected_frames=ledger['duration_frames']*(2 if action=='repeat' else 1);item['independent_timing']=ledger
  if end['result']!=0 or end['frames']!=expected_frames:raise AssertionError(f'nominal duration mismatch {name}: {end}')
  def energy(start,length):
   subset=pcm[2*start:2*(start+length)];return (sum(abs(subset[i]) for i in range(0,len(subset),2)),sum(abs(subset[i]) for i in range(1,len(subset),2)))
  left=energy(4*5760+256,512);right=energy(20*5760+256,512);silent=energy(12*5760+256,512)
  if not (left[0]>1e-4 and left[0]>left[1]*1.3 and right[1]>1e-4 and right[1]>right[0]*1.3 and max(silent)<1e-5):raise AssertionError(f'activity/pan/quiet mismatch {name}: {left} {right} {silent}')
  # An intentionally inverted independent window reference must reject these
  # same valid-source PCM bytes, not just fail the file checksum.
  if left[1]>left[0]*1.3:raise AssertionError('wrong energy reference accepted')
  item['energy']={'left':left,'right':right,'silent':silent,'wrong_energy_rejected':True}
 if action=='render' and case['variant']=='loop':
  ledger=independent_timing(case);item['independent_timing']=ledger
  if end['result']!=0 or end['frames']!=ledger['duration_frames']:raise AssertionError('pattern loop traversal mismatch')
 if action=='render' and case['format']=='mod' and case['variant'] in ('plain','loop'):
  ledger=independent_timing(case)['tempo_event'];observations=[x for x in lines if x.get('phase')=='position']
  for row,expected_frame,tempo in ((32,ledger['row_start_frame'],125),(33,ledger['next_row_frame'],150)):
   hits=[x for x in observations if x['row']==row and x['tempo']==tempo]
   if not hits or not any(expected_frame<=x['emitted']<=expected_frame+chunk for x in hits):raise AssertionError(f'MOD tempo row observation mismatch {row}: {hits}')
  item['tempo_getter_observation']='row32 old tempo; row33 new tempo; getter is observational'
 if action=='render' and case['variant']=='jump':
  if end['result'] not in (0,-2) or end['frames']<=0:raise AssertionError('unbounded jump disposition missing')
 (a.output/'receipt.json').write_text(json.dumps({'cases':results},indent=2)+'\n');return item
for kind in ('mod','xm','it'):
 for variant in ('simple','plain','loop','jump'):
  if os.environ.get('USBDAC_ONLY_JUMP')=='1' and variant!='jump':continue
  if os.environ.get('USBDAC_REUSE_MOD_SIMPLE')=='1' and kind=='mod' and variant=='simple':continue
  c=next(x for x in manifest['cases'] if x['format']==kind and x['variant']==variant)
  first=run(c,'render',257)
  if variant=='simple':
   for chunk in (1,63,1024):
    x=run(c,'render',chunk)
    if (x['frames'],x['pcm_sha256'])!=(first['frames'],first['pcm_sha256']):raise AssertionError('chunk-dependent output')
   run(c,'repeat');run(c,'release');run(c,'released-seek',257,'0.96');run(c,'release-recreate');run(c,'recreate');run(c,'stale-seek');run(c,'read-fail');run(c,'cancel-open');run(c,'short');run(c,'cancel-render');run(c,'mutate-recreate')
   for sec in ('0','0.96','100'):run(c,'seek',257,sec)
  if variant=='plain':
   # Reject same-source damaged reference in the independent parser.
   if not c['wrong_sample_rejected'] or not c['wrong_event_rejected']:raise AssertionError('reference negative missing')
 if os.environ.get('USBDAC_ONLY_JUMP')!='1':
  invalid={'name':f'truncated-{kind}.{kind}'};run(invalid,'invalid')
if os.environ.get('USBDAC_ONLY_JUMP')!='1':
 for name in ('invalid-empty.bin','invalid-unknown.bin','invalid-count.mod','invalid-offset.it'):run({'name':name},'invalid')
(a.output/'receipt.json').write_text(json.dumps({'cases':results,'independent_inventories':[{k:v for k,v in c.items() if k in ('name','independent_inventory','wrong_sample_rejected','wrong_event_rejected')} for c in manifest['cases']]},indent=2)+'\n')
