#!/usr/bin/env python3
"""Original analytical MIDI controls, dedicated to public domain CC0-1.0."""
import argparse,hashlib,json,pathlib,struct
p=argparse.ArgumentParser();p.add_argument('--output',type=pathlib.Path,required=True);a=p.parse_args();out=a.output
if out.exists() and any(out.iterdir()):raise SystemExit('refusing nonempty MIDI staging')
out.mkdir(parents=True,exist_ok=True)
def vlq(n):
 b=[n&127];n>>=7
 while n:b.insert(0,128|(n&127));n>>=7
 return bytes(b)
def score(name,division,events):
 track=b'';last=0;tempo=500000;num=0;entries=[];running=None
 for tick,body,kind in events:
  delta=tick-last;num+=delta*tempo*48000;track+=vlq(delta)+bytes(body);last=tick
  if kind=='tempo':tempo=(body[-3]<<16)|(body[-2]<<8)|body[-1]
  if kind=='event':
   if body[0]&128:running=body[0];decoded=body
   else:
    if running is None:raise ValueError('running status absent')
    decoded=[running]+body
   entries.append({'tick':tick,'numerator':num,'denominator':division*1000000,'decoded':decoded})
 track+=b'\x00\xff\x2f\x00';data=b'MThd'+struct.pack('>IHHH',6,0,1,division)+b'MTrk'+struct.pack('>I',len(track))+track
 (out/(name+'.mid')).write_bytes(data);return {'name':name,'ppqn':division,'events':entries,'eot_numerator':num,'denominator':division*1000000,'sha256':hashlib.sha256(data).hexdigest()}
cases=[]
cases.append(score('timeline',480,[(0,[0xff,0x51,3,0x07,0xa1,0x20],'tempo'),(0,[0xc0,0],'event'),(0,[0xb0,7,100],'event'),(0,[0x90,60,100],'event'),(30,[62,80],'event'),(60,[62,0],'event'),(240,[0xb0,64,127],'event'),(400,[0xe0,0,80],'event'),(480,[0xff,0x51,3,0x03,0xd0,0x90],'tempo'),(481,[0xb0,11,80],'event'),(960,[0x80,60,0],'event'),(960,[0xb0,64,0],'event'),(960,[0xb0,123,0],'event'),(970,[0xb0,120,0],'event')]))
cases.append(score('fractional',32767,[(0,[0xff,0x51,3,0x07,0xa1,0x21],'tempo'),(0,[0x90,60,100],'event'),(88,[0xb0,11,80],'event'),(89,[0xff,0x51,3,0x03,0xd0,0x90],'tempo'),(91,[0x80,60,0],'event')]))
(out/'manifest.json').write_text(json.dumps({'license':'CC0-1.0 original analytical controls','cases':cases},indent=2)+'\n')
