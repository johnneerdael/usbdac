#!/usr/bin/env python3
"""CC0-1.0 original tracker controls. No third-party samples or tunes."""
import argparse,hashlib,json,pathlib,struct
p=argparse.ArgumentParser();p.add_argument('--output',type=pathlib.Path,required=True);a=p.parse_args();out=a.output.resolve()
if out.exists() and any(out.iterdir()):raise SystemExit('refusing nonempty destination')
out.mkdir(parents=True,exist_ok=True)
# Original distinct 8-bit signed source loops. Values are chronological samples.
samples=[bytes([24]*16+[48]*16),bytes([0xf0]*8+[0xd8]*24)]
def fixed(b,n):return b[:n].ljust(n,b'\0')
def mod_cell(sample=0,period=0,fx=0,param=0):return bytes([(sample&0xf0)|((period>>8)&15),period&255,((sample&15)<<4)|fx,param])
def xm_cell(note=0,ins=0,vol=0,fx=0,param=0):return bytes([note,ins,vol,fx,param])
def events(kind,variant):
 rows={0:[(0,'note',1)],8:[(0,'cut',0)],16:[(1,'note',2)],24:[(1,'cut',0)],32:[(0,'tempo',150)],40:[(0,'note',1)],48:[(0,'cut',0)]}
 if variant=='simple': rows[32]=[]
 if variant=='loop': rows.setdefault(4,[]).append((2,'loop_start',0));rows.setdefault(8,[]).append((2,'loop_count',2))
 if variant=='jump': rows.setdefault(12,[]).append((2,'jump',0))
 return rows
def make_mod(variant):
 h=fixed(b'CC0 TRACKER CONTROL',20)
 for i in range(31):
  if i<2:h+=fixed(('original-%d'%i).encode(),22)+struct.pack('>HBBHH',16,0,64,0,16)
  else:h+=bytes(30)
 h+=bytes([1,127])+bytes(128)+b'M.K.'
 rows=events('mod',variant);p=bytearray()
 for row in range(64):
  for c in range(4):
   event=next(((k,v) for ch,k,v in rows.get(row,[]) if ch==c),None)
   if not event:p+=bytes(4);continue
   kind,v=event
   if kind=='note':p+=mod_cell(v,428)
   elif kind=='cut':p+=mod_cell(fx=12,param=0)
   elif kind=='tempo':p+=mod_cell(fx=15,param=v)
   elif kind=='loop_start':p+=mod_cell(fx=14,param=0x60)
   elif kind=='loop_count':p+=mod_cell(fx=14,param=0x62)
   else:p+=mod_cell(fx=11,param=0)
 return h+p+b''.join(samples)
def xm_inst(sample,index):
 instrument=bytearray(263);struct.pack_into('<I',instrument,0,263);instrument[4:26]=fixed(('cc0-%d'%index).encode(),22);struct.pack_into('<H',instrument,27,1);struct.pack_into('<I',instrument,29,40)
 sh=struct.pack('<IIIBbBBbB22s',32,0,32,64,0,1,32 if index==0 else 224,0,0,fixed(b'cc0 sample',22));assert len(sh)==40
 prev=0;delta=bytearray()
 for x in sample:delta.append((x-prev)&255);prev=x
 return instrument+sh+delta
def make_xm(variant):
 h=b'Extended Module: '+fixed(b'CC0 TRACKER CONTROL',20)+b'\x1a'+fixed(b'FastTracker v2.00',20)+struct.pack('<HI',0x104,276)+struct.pack('<8H',1,0,4,1,2,1,6,125)+bytes(256);assert len(h)==336
 rows=events('xm',variant);p=bytearray()
 for row in range(64):
  for c in range(4):
   event=next(((k,v) for ch,k,v in rows.get(row,[]) if ch==c),None)
   if not event:p+=bytes(5);continue
   kind,v=event
   if kind=='note':p+=xm_cell(49,v)
   elif kind=='cut':p+=xm_cell(fx=12,param=0)
   elif kind=='tempo':p+=xm_cell(fx=15,param=v)
   elif kind=='loop_start':p+=xm_cell(fx=14,param=0x60)
   elif kind=='loop_count':p+=xm_cell(fx=14,param=0x62)
   else:p+=xm_cell(fx=11,param=0)
 return h+struct.pack('<IBHH',9,0,64,len(p))+p+xm_inst(samples[0],0)+xm_inst(samples[1],1)
def it_event(ch,mask,*values):return bytes([0x80|(ch+1),mask,*values])
def make_it(variant):
 rows=events('it',variant);p=bytearray()
 for row in range(64):
  for ch,kind,v in rows.get(row,[]):
   if kind=='note':p+=it_event(ch,3,60,v)
   elif kind=='cut':p+=it_event(ch,4,0)
   elif kind=='tempo':p+=it_event(ch,8,20,v)
   elif kind=='loop_start':p+=it_event(ch,8,19,0xb0)
   elif kind=='loop_count':p+=it_event(ch,8,19,0xb2)
   else:p+=it_event(ch,8,2,0)
  p.append(0)
 h=bytearray(192);h[:4]=b'IMPM';h[4:30]=fixed(b'CC0 TRACKER CONTROL',26)
 struct.pack_into('<8H',h,32,2,0,2,1,0x214,0x214,1,0);h[48:54]=bytes([128,48,6,125,128,0]);h[64:128]=bytes([0,64,32,32]+[0xff]*60);h[128:192]=bytes([64]*64)
 base=192+2+2*4+4;sample_header=[base,base+80];patpos=base+160;datapos=patpos+8+len(p)
 def sample_header_bytes(index):
  sh=bytearray(80);sh[:4]=b'IMPS';sh[4:17]=fixed(b'cc0.raw',13);sh[17:20]=bytes([64,0x11,64]);sh[20:46]=fixed(b'original sample',26);sh[46:48]=bytes([1,0]);struct.pack_into('<7I',sh,48,32,0,32,8363,0,0,datapos+index*32);return sh
 return h+bytes([0,255])+struct.pack('<III',*sample_header,patpos)+sample_header_bytes(0)+sample_header_bytes(1)+struct.pack('<HHI',len(p),64,0)+p+b''.join(samples)
records=[]
for kind,func in [('mod',make_mod),('xm',make_xm),('it',make_it)]:
 for variant in ('simple','plain','loop','jump'):
  data=func(variant);name=f'cc0-{kind}-{variant}.{kind}';(out/name).write_bytes(data)
  records.append({'name':name,'format':kind,'variant':variant,'sha256':hashlib.sha256(data).hexdigest(),'sample_sha256':[hashlib.sha256(x).hexdigest() for x in samples], 'events':events(kind,variant),'tempo_initial':125,'speed':6,'tempo_change':{'row':32,'bpm':150},'duration_plain_frames':368640 if variant=='simple' else 337920})
 bad=(out/f'cc0-{kind}-plain.{kind}').read_bytes();(out/f'truncated-{kind}.{kind}').write_bytes(bad[:-1])
(out/'invalid-empty.bin').write_bytes(b'')
(out/'invalid-unknown.bin').write_bytes(b'UNSUPPORTED TRACKER INPUT')
malformed=bytearray((out/'cc0-mod-simple.mod').read_bytes());malformed[950]=255;(out/'invalid-count.mod').write_bytes(malformed)
overflow=bytearray((out/'cc0-it-simple.it').read_bytes());struct.pack_into('<I',overflow,194,0xffffffff);(out/'invalid-offset.it').write_bytes(overflow)
(out/'manifest.json').write_text(json.dumps({'license':'CC0-1.0; original synthetic samples and patterns authored for this project','sample_hex':[x.hex() for x in samples],'cases':records},indent=2,sort_keys=True)+'\n')
