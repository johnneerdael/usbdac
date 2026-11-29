#!/usr/bin/env python3
"""Scoped host-only asset/render/loader probes with independent RIFF and MIDI oracles."""
import argparse,hashlib,json,pathlib,subprocess,os
p=argparse.ArgumentParser();p.add_argument('--case-exe',type=pathlib.Path,required=True);p.add_argument('--probe-dylib',type=pathlib.Path,required=True);p.add_argument('--sf2',type=pathlib.Path,required=True);p.add_argument('--inventory',type=pathlib.Path,required=True);p.add_argument('--midi',type=pathlib.Path,required=True);p.add_argument('--mode',choices=['stock','private'],required=True);p.add_argument('--output',type=pathlib.Path,required=True);a=p.parse_args()
if a.output.exists() and any(a.output.iterdir()):raise SystemExit('refusing nonempty test output')
a.output.mkdir(parents=True,exist_ok=True);inv=json.loads(a.inventory.read_text());midi=json.loads((a.midi/'manifest.json').read_text())
notes=a.output/'notes.txt';notes.write_text(''.join(f"{x['program']} {x['note']} {x['velocity']}\n" for x in inv['gm_notes']))
for e in midi['cases']:
 if hashlib.sha256((a.midi/(e['name']+'.mid')).read_bytes()).hexdigest()!=e['sha256']:raise ValueError('MIDI source hash mismatch')
results=[]
def run(action,score='timeline',chunk=512):
 output=a.output/f'{len(results):02}-{action}-{score}-{chunk}.pcm';font=a.sf2
 if action=='identityfail':
  font=a.output/'invalid-font';font.write_bytes(b'not a soundfont')
 argv=[str(a.case_exe.resolve()),str(font.resolve()),str(notes.resolve()),str((a.midi/(score+'.mid')).resolve()),str(output),action,str(chunk)]
 env=os.environ.copy();env['DYLD_INSERT_LIBRARIES']=str(a.probe_dylib.resolve())
 r=subprocess.run(argv,capture_output=True,text=True,env=env);entry={'action':action,'score':score,'chunk':chunk,'argv':argv,'exit':r.returncode,'stdout':r.stdout,'stderr':r.stderr};results.append(entry)
 (a.output/'receipt.json').write_text(json.dumps({'mode':a.mode,'cases':results},indent=2)+'\n')
 if r.returncode:raise AssertionError(f'case failed {entry}')
 lines=[json.loads(x) for x in r.stdout.splitlines() if x.startswith('{')];
 if action=='identityfail':
  close=next(x for x in lines if x['phase']=='identity_failure')
  if close['error']!=5 or close['close_count']!=1 or close['close_error']!=0:raise AssertionError('failed acquisition was not retired')
  return entry
 close=next(x for x in lines if x['phase']=='fd_close') if action!='atomicfail' else next(x for x in lines if x['phase']=='atomic_failure')
 if (close.get('count',close.get('close_count'))!=1 or (close['close_error'] if action=='atomicfail' else close['error'])!=0):raise AssertionError(f'closure failure {entry}')
 if action=='atomicfail':
  if close['intact']!=1 or close['error']!=1 or close['close_error']!=0:raise AssertionError('partial callback destination changed')
  return entry
 retire=next(x for x in lines if x['phase']=='retire')
 if retire['handles'] or retire['opens']!=retire['closes'] or retire['max_rss']>1073741824:raise AssertionError(f'owner/peak failure {entry}')
 if action=='canary':
  x=next(x for x in lines if x['phase']=='canary')
  if x['extended_hits']<1 or x['plain_hits']<1 or x['stat']<1 or x['status'] or x['close']:raise AssertionError('direct interposer canary failed')
 if action=='path':
  x=next(x for x in lines if x['phase']=='path')
  if a.mode=='private' and (x['id']>=0 or x['fopen'] or x['stat'] or x['denied']!=1):raise AssertionError(f'private fallback escaped {entry}')
  if a.mode=='stock' and (x['id']<0 or x['fopen']<1):raise AssertionError(f'upstream fallback positive control absent {entry}')
 if action in ('openfail','readfail','cancelfail'):
  x=next(x for x in lines if x['phase']=='fault');expected=2 if action=='cancelfail' else 1
  if x['id']>=0 or x['error']!=expected or (a.mode=='private' and (x['fopen'] or x['stat'])) or (a.mode=='stock' and action=='openfail' and x['stat']<1):raise AssertionError(f'callback failure/fallback mismatch {entry}')
 if action in ('render','replay','load','cancel-render'):
  x=next(x for x in lines if x['phase']=='load')
  if (a.mode=='private' and (x['fopen'] or x['stat'])) or (a.mode=='stock' and x['stat']<1):raise AssertionError(f'samplecache path witness mismatch {entry}')
 if action=='cancel-render' and not any(x.get('phase')=='cancel_render' and x.get('cancelled')==1 and x.get('emitted_frames')==0 for x in lines):raise AssertionError('cancelled render published data')
 if action in ('render','replay'):
  gm=[x for x in lines if x['phase']=='gm'];drum=[x for x in lines if x['phase']=='drum'];presets={(x['bank'],x['program']) for x in lines if x['phase']=='preset'}
  if len(gm)!=128 or [(x['program'],x['note'],x['velocity']) for x in gm]!=[(x['program'],x['note'],x['velocity']) for x in inv['gm_notes']] or any(x['pre_voices']!=0 or x['cleanup_frames']>96000 for x in gm) or len(drum)!=3 or presets!={(x['bank'],x['program']) for x in inv['presets']}:raise AssertionError(f'GM/drum/inventory mismatch {entry}')
  if not any(x['phase']=='fallback' and x['result']=='explicit_bank0' for x in lines):raise AssertionError('fallback not recorded')
  events=[x for x in lines if x['phase']=='event'];oracle=next(x for x in midi['cases'] if x['name']==score);ref=oracle['events'];q=next(x for x in lines if x['phase']=='settings')['quantum']
  if action=='replay':
   witness=next(x for x in lines if x['phase']=='reset_replay')
   if witness['prior_held_note_cleared']!=1 or len(events)!=2*len(ref):raise AssertionError('reset replay witness missing')
   replay=pathlib.Path(str(output)+'.replay')
   if not replay.is_file() or hashlib.sha256(replay.read_bytes()).digest()!=hashlib.sha256(output.read_bytes()).digest():raise AssertionError('same-synth reset replay changed output')
   events=events[:len(ref)]
  if len(events)!=len(ref) or q<=0:raise AssertionError('event count/quantum')
  def matches(x,y):
   desired=(y['numerator']+y['denominator']-1)//y['denominator'];effective=((desired+q-1)//q)*q
   return (x['tick'],x['numerator'],x['denominator'],x['desired'],x['effective'])==(y['tick'],y['numerator'],y['denominator'],desired,effective) and [x['status'],x['a']]+([] if (x['status']&0xf0) in (0xc0,0xd0) else [x['b']])==y['decoded'] and 0<=effective-desired<q
  for x,y in zip(events,ref):
   if not matches(x,y):raise AssertionError(f'event timing mismatch {x} {y}')
  wrong=dict(ref[0]);wrong['numerator']+=wrong['denominator']
  if matches(events[0],wrong):raise AssertionError('deliberately wrong timing reference was accepted')
  wrong_presets=set((x['bank'],x['program']) for x in inv['presets']);wrong_presets.remove((0,0))
  if presets==wrong_presets:raise AssertionError('deliberately wrong inventory accepted')
  entry['wrong_event_reference_rejected']=True;entry['wrong_inventory_rejected']=True
  if score=='fractional':
   e=events[1]
   if not (e['numerator']>64*e['denominator'] and e['desired']==65 and e['effective']>=65):raise AssertionError('fractional event delivered early')
  end_desired=(oracle['eot_numerator']+oracle['denominator']-1)//oracle['denominator']; end_effective=((end_desired+q-1)//q)*q; expected_frames=end_effective+96000
  score_reports=[x for x in lines if x['phase']=='score']
  if not score_reports or any(x['frames']!=expected_frames or x['peak']<=0 for x in score_reports) or output.stat().st_size!=expected_frames*8:raise AssertionError('EOT/tail PCM frame count mismatch')
  entry['pcm_sha256']=hashlib.sha256(output.read_bytes()).hexdigest();entry['pcm_bytes']=output.stat().st_size
 return entry
render_only=os.environ.get('USBDAC_RENDER_ONLY')=='1'
if not render_only:
 run('identityfail');run('canary');run('path');run('openfail')
if a.mode=='stock':
 if not render_only:run('load')
else:
 if not render_only:run('readfail');run('cancelfail');run('atomicfail');run('cancel-render')
 first=run('render','timeline',63);second=run('render','timeline',257)
 if first['pcm_sha256']!=second['pcm_sha256'] or first['pcm_bytes']!=second['pcm_bytes']:raise AssertionError('external chunk size changed rendered score')
 run('render','fractional',113);run('replay','timeline',127)
(a.output/'receipt.json').write_text(json.dumps({'mode':a.mode,'cases':results},indent=2)+'\n')
