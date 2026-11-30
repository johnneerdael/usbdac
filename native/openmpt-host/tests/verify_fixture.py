#!/usr/bin/env python3
"""Independent narrow-schema fixture reader; no libopenmpt calls."""
import hashlib,struct

def inspect(data,case,manifest):
    u16=lambda p:struct.unpack_from('<H',data,p)[0]
    u32=lambda p:struct.unpack_from('<I',data,p)[0]
    name=case['format']; expected_samples=[bytes.fromhex(s) for s in manifest['sample_hex']]; samples=[]; events={}
    def put(row,ch,kind,value):events.setdefault(str(row),[]).append([ch,kind,value])
    if name=='mod':
        if len(data)!=2172 or data[1080:1084]!=b'M.K.' or data[950]!=1 or data[952]!=0:raise ValueError('MOD extent/order')
        for c in range(31):
            h=data[20+30*c:50+30*c]
            if c<2 and (struct.unpack_from('>H',h,22)[0]!=16 or h[24]!=0 or h[25]!=64 or struct.unpack_from('>HH',h,26)!=(0,16)):raise ValueError('MOD sample bounds')
            if c>=2 and any(h[22:]):raise ValueError('MOD unapproved sample')
        for row in range(64):
            for ch in range(4):
                a,b,c,d=data[1084+(row*4+ch)*4:1088+(row*4+ch)*4];sample=(a&0xf0)|(c>>4);period=((a&15)<<8)|b;fx=c&15
                if sample:
                    if sample not in (1,2) or period!=428:raise ValueError('MOD note')
                    put(row,ch,'note',sample)
                if fx:
                    if fx==12 and d==0:put(row,ch,'cut',0)
                    elif fx==15 and d==150:put(row,ch,'tempo',150)
                    elif fx==14 and d==0x60:put(row,ch,'loop_start',0)
                    elif fx==14 and d==0x62:put(row,ch,'loop_count',2)
                    elif fx==11 and d==0:put(row,ch,'jump',0)
                    else:raise ValueError('MOD unsupported effect')
        samples=[data[2108:2140],data[2140:2172]]
    elif name=='xm':
        if data[:17]!=b'Extended Module: ' or u16(58)!=0x104 or u32(60)!=276 or (u16(64),u16(68),u16(70),u16(72),u16(76),u16(78))!=(1,4,1,2,6,125):raise ValueError('XM header')
        if u32(336)!=9 or u16(341)!=64 or u16(343)!=1280:raise ValueError('XM pattern')
        for row in range(64):
            for ch in range(4):
                note,ins,vol,fx,arg=data[345+(row*4+ch)*5:350+(row*4+ch)*5]
                if note:
                    if note!=49 or ins not in (1,2):raise ValueError('XM note')
                    put(row,ch,'note',ins)
                if fx:
                    if fx==12 and not arg:put(row,ch,'cut',0)
                    elif fx==15 and arg==150:put(row,ch,'tempo',150)
                    elif fx==14 and arg==0x60:put(row,ch,'loop_start',0)
                    elif fx==14 and arg==0x62:put(row,ch,'loop_count',2)
                    elif fx==11 and not arg:put(row,ch,'jump',0)
                    else:raise ValueError('XM unsupported effect')
        pos=1625
        for _ in range(2):
            if u32(pos)!=263 or u16(pos+27)!=1 or u32(pos+29)!=40:raise ValueError('XM instrument')
            pos+=263
            if (u32(pos),u32(pos+4),u32(pos+8),data[pos+14])!=(32,0,32,1):raise ValueError('XM sample')
            pos+=40;current=0;raw=bytearray()
            for b in data[pos:pos+32]:current=(current+b)&255;raw.append(current)
            samples.append(bytes(raw));pos+=32
        if pos!=len(data):raise ValueError('XM trailing bytes')
    elif name=='it':
        if data[:4]!=b'IMPM' or (u16(32),u16(34),u16(36),u16(38),u16(42),u16(44))!=(2,0,2,1,0x214,1) or data[192:194]!=b'\0\xff':raise ValueError('IT header')
        h0,h1,pat=struct.unpack_from('<III',data,194)
        if (h0,h1,pat)!=(206,286,366):raise ValueError('IT pointers')
        size,rows=struct.unpack_from('<HH',data,pat);pos=pat+8;end=pos+size
        if rows!=64 or end+64!=len(data):raise ValueError('IT pattern extent')
        for h in (h0,h1):
            if data[h:h+4]!=b'IMPS' or data[h+18]!=0x11 or data[h+46]!=1 or (u32(h+48),u32(h+52),u32(h+56),u32(h+60))!=(32,0,32,8363):raise ValueError('IT sample flags')
            ptr=u32(h+72);samples.append(data[ptr:ptr+32])
        row=0
        while pos<end:
            first=data[pos];pos+=1
            if not first:row+=1;continue
            ch=(first&127)-1;mask=data[pos];pos+=1
            if not first&128 or ch>3:raise ValueError('IT channel')
            if mask==3:
                note,ins=data[pos:pos+2];pos+=2
                if note!=60 or ins not in (1,2):raise ValueError('IT note')
                put(row,ch,'note',ins)
            elif mask==4:
                if data[pos]!=0:raise ValueError('IT cut')
                pos+=1;put(row,ch,'cut',0)
            elif mask==8:
                fx,arg=data[pos:pos+2];pos+=2
                if fx==20 and arg==150:put(row,ch,'tempo',150)
                elif fx==19 and arg==0xb0:put(row,ch,'loop_start',0)
                elif fx==19 and arg==0xb2:put(row,ch,'loop_count',2)
                elif fx==2 and arg==0:put(row,ch,'jump',0)
                else:raise ValueError('IT unsupported effect')
            else:raise ValueError('IT mask')
        if row!=64:raise ValueError('IT row count')
    else:raise ValueError('unsupported')
    expected={k:v for k,v in case['events'].items() if v}
    if samples!=expected_samples or events!=expected:raise ValueError('sample/event reference mismatch')
    if [hashlib.sha256(s).hexdigest() for s in samples]!=case['sample_sha256']:raise ValueError('sample digest mismatch')
    return {'samples':len(samples),'events':events,'sample_sha256':[hashlib.sha256(s).hexdigest() for s in samples]}
