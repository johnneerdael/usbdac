#!/usr/bin/env python3
"""Bounded independent RIFF/SF2 inventory; never rewrites sample assets."""
import argparse, hashlib, json, os, pathlib, struct, time
p=argparse.ArgumentParser();p.add_argument('--sf2',type=pathlib.Path,required=True);p.add_argument('--output',type=pathlib.Path,required=True);a=p.parse_args()
expected='ee51d2c4b1525e70f19a45909c4fd7a2e26d91d115fa89dbf5a6bc413d8b9bf3'
with a.sf2.open('rb') as f:
 st=os.fstat(f.fileno());digest=hashlib.sha256(); deadline=time.monotonic()+60; hash_bytes=0; hash_ops=0
 while True:
  if time.monotonic()>deadline or hash_ops>512:raise TimeoutError('identity hash budget exceeded')
  block=f.read(1024*1024);hash_ops+=1
  if not block:break
  hash_bytes+=len(block);digest.update(block)
 if st.st_size!=215614036 or digest.hexdigest()!=expected:raise ValueError('font identity mismatch')
 inventory_deadline=time.monotonic()+30; inventory_ops=0; inventory_bytes=0
 def read(pos,n):
  global inventory_ops, inventory_bytes
  inventory_ops+=1; inventory_bytes+=n
  if time.monotonic()>inventory_deadline or inventory_ops>200000 or inventory_bytes>16*1024*1024:raise TimeoutError('inventory budget exceeded')
  if pos<0 or n<0 or pos+n>st.st_size or n>2*1024*1024:raise ValueError('bounded extent')
  f.seek(pos);b=f.read(n)
  if len(b)!=n:raise ValueError('short read')
  return b
 def chunks(start,end):
  p=start
  while p<end:
   if p+8>end:raise ValueError('truncated chunk')
   h=read(p,8);n=struct.unpack_from('<I',h,4)[0];q=p+8+n+(n&1)
   if q>end:raise ValueError('overlapping chunk')
   yield h[:4],p+8,n
   p=q
  if p!=end:raise ValueError('misaligned chunks')
 h=read(0,12)
 if h[:4]!=b'RIFF' or h[8:]!=b'sfbk' or struct.unpack_from('<I',h,4)[0]+8!=st.st_size:raise ValueError('invalid RIFF')
 lists={}
 for tag,start,n in chunks(12,st.st_size):
  if tag==b'LIST':
   if n<4:raise ValueError('short LIST')
   kind=read(start,4)
   if kind in lists:raise ValueError('duplicate LIST')
   child={}
   for t,pos,size in chunks(start+4,start+n):
    if t in child:raise ValueError(f'duplicate {kind!r} child {t!r}')
    child[t]=(pos,size)
   lists[kind]=child
 pd=lists[b'pdta']; sd=lists[b'sdta']; smpl=sd[b'smpl'];
 if smpl[1]%2:raise ValueError('odd sample extent')
 def table(tag,width,fmt):
  pos,n=pd[tag]
  if n%width or n>2*1024*1024:raise ValueError('invalid table '+repr(tag))
  raw=read(pos,n);return list(struct.iter_unpack(fmt,raw))
 ph=table(b'phdr',38,'<20sHHHIII');pb=table(b'pbag',4,'<HH');pg=table(b'pgen',4,'<HH');pm=table(b'pmod',10,'<HHhHH');ins=table(b'inst',22,'<20sH');ib=table(b'ibag',4,'<HH');ig=table(b'igen',4,'<HH');im=table(b'imod',10,'<HHhHH');sh=table(b'shdr',46,'<20sIIIIIBbHH')
 def name(x):return x.split(b'\0',1)[0].decode('ascii','replace')
 if not ph or name(ph[-1][0])!='EOP' or not ins or name(ins[-1][0])!='EOI' or not sh or name(sh[-1][0])!='EOS':raise ValueError('missing terminal records')
 def monotonic(vals,upper):
  if not vals or vals[0]!=0 or any(x>y for x,y in zip(vals,vals[1:])) or vals[-1]!=upper:raise ValueError('table terminal/index bounds')
 monotonic([x[3] for x in ph],len(pb)-1);monotonic([x[1] for x in ins],len(ib)-1)
 monotonic([x[0] for x in pb],len(pg)-1);monotonic([x[1] for x in pb],len(pm)-1)
 monotonic([x[0] for x in ib],len(ig)-1);monotonic([x[1] for x in ib],len(im)-1)
 for sample_index,row in enumerate(sh[:-1]):
  _,start,end,loop1,loop2,rate,pitch,corr,link,typ=row
  if not (start<end<=smpl[1]//2 and start<=loop1<=loop2<=end and rate>0 and (typ&15 in (1,2,4,8))):raise ValueError('sample bounds/type')
  if (typ&15) in (2,4,8):
   if link>=len(sh)-1:raise ValueError('sample link')
   partner=sh[link]; partner_type=partner[-1]&15
   if partner[-2] != sample_index or partner_type != {2:4,4:2,8:8}[typ&15] or partner[5] != rate:raise ValueError('sample pair reciprocity/type/rate')
 def range_zone(gens):
  lo,hi,vlo,vhi=0,127,0,127
  for op,val in gens:
   if op==43:lo=max(lo,val&255);hi=min(hi,val>>8)
   if op==44:vlo=max(vlo,val&255);vhi=min(vhi,val>>8)
  if lo>hi or hi>127 or vlo>vhi or vhi>127:raise ValueError('key/velocity range')
  return lo,hi,vlo,vhi
 def zones(bags,gens,start,end):
  return [gens[bags[j][0]:bags[j+1][0]] for j in range(start,end)]
 def intersection(a,b):return max(a[0],b[0]),min(a[1],b[1]),max(a[2],b[2]),min(a[3],b[3])
 instruments=[]
 for i,row in enumerate(ins[:-1]):
  global_range=(0,127,0,127);out=[]
  for z in zones(ib,ig,row[1],ins[i+1][1]):
   rr=range_zone(z);ids=[v for op,v in z if op==53]
   if not ids:global_range=intersection(global_range,rr);continue
   if len(ids)!=1 or ids[0]>=len(sh)-1:raise ValueError('sample generator index')
   k=intersection(global_range,rr)
   if k[0]<=k[1] and k[2]<=k[3]:out.append((k,ids[0]))
  instruments.append(out)
 presets=[]
 for i,row in enumerate(ph[:-1]):
  global_range=(0,127,0,127); playable=[]
  for z in zones(pb,pg,row[3],ph[i+1][3]):
   rr=range_zone(z);ids=[v for op,v in z if op==41]
   if not ids:global_range=intersection(global_range,rr);continue
   if len(ids)!=1 or ids[0]>=len(instruments):raise ValueError('instrument generator index')
   pr=intersection(global_range,rr)
   for ir,sample in instruments[ids[0]]:
    k=intersection(pr,ir)
    if k[0]<=k[1] and k[2]<=k[3]:playable.append({'low':k[0],'high':k[1],'velocity_low':k[2],'velocity_high':k[3],'instrument':ids[0],'sample':sample})
  presets.append({'name':name(row[0]),'bank':row[2],'program':row[1],'zones':playable})
 keys={(x['bank'],x['program']) for x in presets}
 if len(keys)!=len(presets) or not all((0,i) in keys for i in range(128)) or (128,0) not in keys:raise ValueError('missing/duplicate GM presets')
 gm=[]
 for i in range(128):
  item=next(x for x in presets if x['bank']==0 and x['program']==i)
  valid=[z for z in item['zones'] if z['low']<=60<=z['high']]
  if not valid:valid=item['zones']
  if not valid:raise ValueError(f'program {i} has no playable zone')
  zone=valid[0];gm.append({'program':i,'note':min(max(60,zone['low']),zone['high']),'velocity':min(max(100,zone['velocity_low']),zone['velocity_high']),'instrument':zone['instrument'],'sample':zone['sample'],'zone':zone})
 drum=next(x for x in presets if (x['bank'],x['program'])==(128,0))
 for note in (35,38,42):
  if not any(z['low']<=note<=z['high'] and z['velocity_low']<=100<=z['velocity_high'] for z in drum['zones']):raise ValueError(f'drum {note} not mapped')
 endstat=os.fstat(f.fileno())
 if (endstat.st_dev,endstat.st_ino,endstat.st_size,endstat.st_mtime_ns,endstat.st_ctime_ns)!=(st.st_dev,st.st_ino,st.st_size,st.st_mtime_ns,st.st_ctime_ns):raise ValueError('source changed during inventory')
 result={'asset_sha256':expected,'asset_bytes':st.st_size,'preset_count':len(presets),'instrument_count':len(ins)-1,'sample_count':len(sh)-1,'sample_bytes':smpl[1],'hash_bytes':hash_bytes,'hash_ops':hash_ops,'inventory_bytes':inventory_bytes,'inventory_ops':inventory_ops,'gm_notes':gm,'drum_notes':[35,38,42],'presets':presets}
a.output.write_text(json.dumps(result,indent=2,sort_keys=True)+'\n')
