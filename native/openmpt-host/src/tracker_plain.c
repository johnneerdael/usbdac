/* SPDX-License-Identifier: GPL-3.0-only */
#include "tracker_plain.h"
#include <string.h>

#define LIMIT_BYTES 1048576u
#define LIMIT_SAMPLES 32u
static unsigned le16(const uint8_t *p) { return p[0] | (unsigned)p[1]<<8; }
static uint32_t le32(const uint8_t *p) { return le16(p) | (uint32_t)le16(p+2)<<16; }
static unsigned be16(const uint8_t *p) { return (unsigned)p[0]<<8 | p[1]; }
static int span(size_t at,size_t size,size_t total) { return at<=total && size<=total-at; }
static void title(tracker_plain_info *out,const uint8_t *p,size_t length) {
  if(length>64)length=64; size_t n=0;
  while(n<length && p[n]) { out->title[n]=(p[n]>=32 && p[n]<127)?(char)p[n]:'?'; n++; }
  while(n && out->title[n-1]==' ')n--; out->title[n]=0;
}
static int effect(unsigned fx,unsigned arg) {
  return (!fx && !arg) || (fx==12 && arg<=64) || (fx==15 && (arg==6 || arg==125)) || (fx==14 && (arg&0xf0)==0xc0);
}
static tracker_plain_result mod(const uint8_t *p,size_t n,tracker_plain_info *out,int *owned_extent) {
  *owned_extent=0;
  if(n<1084 || memcmp(p+1080,"M.K.",4)) return TRACKER_PLAIN_NOT_CANDIDATE;
  if(p[950]!=1 || p[952]!=0) return TRACKER_PLAIN_UNQUALIFIED;
  size_t end=1084+1024; if(!span(1084,1024,n))return TRACKER_PLAIN_CORRUPT;
  unsigned samples=0;
  for(unsigned i=0;i<31;i++) {
    const uint8_t *s=p+20+i*30; size_t length=(size_t)be16(s+22)*2, start=(size_t)be16(s+26)*2, loop=(size_t)be16(s+28)*2;
    if((s[24]&0xf0) || s[25]>64) return TRACKER_PLAIN_UNQUALIFIED;
    if(loop>2 && (start>length || loop>length-start)) return TRACKER_PLAIN_CORRUPT;
    if(length) samples++;
    if(length>n-end) return TRACKER_PLAIN_CORRUPT; end+=length;
  }
  if(end!=n) return TRACKER_PLAIN_UNQUALIFIED;
  *owned_extent=1;
  for(unsigned i=0;i<256;i++) {
    const uint8_t *v=p+1084+i*4; unsigned instrument=(v[0]&0xf0)|(v[2]>>4), period=((v[0]&15)<<8)|v[1];
    if(instrument>31 || (period && (period<113 || period>1712)) || !effect(v[2]&15,v[3])) return TRACKER_PLAIN_UNQUALIFIED;
  }
  *out=(tracker_plain_info){TRACKER_PLAIN_MOD,4,samples,1,64,1,{0}}; title(out,p,20); return TRACKER_PLAIN_OK;
}
static tracker_plain_result xm(const uint8_t *p,size_t n,tracker_plain_info *out) {
  if(n<17 || memcmp(p,"Extended Module: ",17)) return TRACKER_PLAIN_NOT_CANDIDATE;
  if(n<80 || p[37]!=0x1a || le16(p+58)!=0x104) return TRACKER_PLAIN_CORRUPT;
  uint32_t header=le32(p+60); unsigned orders=le16(p+64), channels=le16(p+68), patterns=le16(p+70), instruments=le16(p+72);
  if(header<276 || !span(60,header,n)) return TRACKER_PLAIN_CORRUPT;
  if(orders!=1 || le16(p+66)!=0 || !channels || channels>4 || patterns!=1 || instruments>LIMIT_SAMPLES || (le16(p+74)&~1u) || le16(p+76)!=6 || le16(p+78)!=125 || p[80]!=0)
    return TRACKER_PLAIN_UNQUALIFIED;
  size_t at=60+(size_t)header;
  if(!span(at,9,n))return TRACKER_PLAIN_CORRUPT;
  uint32_t ph=le32(p+at); unsigned packed=le16(p+at+7);
  if(ph<9 || !span(at,ph,n) || p[at+4] || le16(p+at+5)!=64) return TRACKER_PLAIN_UNQUALIFIED;
  at+=ph; if(!span(at,packed,n))return TRACKER_PLAIN_CORRUPT;
  size_t end=at+packed;
  if(packed) for(unsigned row=0;row<64;row++) for(unsigned ch=0;ch<channels;ch++) {
    if(at>=end)return TRACKER_PLAIN_CORRUPT;
    unsigned v[5]={0}, first=p[at++], mask=31;
    if(first&0x80) { if(first&0x60)return TRACKER_PLAIN_UNQUALIFIED; mask=first&31; } else v[0]=first;
    for(unsigned i=0;i<5;i++) if(mask&(1u<<i)) { if(i==0 && !(first&0x80))continue; if(at>=end)return TRACKER_PLAIN_CORRUPT; v[i]=p[at++]; }
    if(v[0]>97 || v[1]>instruments || (v[2] && (v[2]<0x10 || v[2]>0x50)) || !effect(v[3],v[4])) return TRACKER_PLAIN_UNQUALIFIED;
  }
  if(at!=end)return TRACKER_PLAIN_CORRUPT;
  unsigned samples=0;
  for(unsigned i=0;i<instruments;i++) {
    if(!span(at,29,n))return TRACKER_PLAIN_CORRUPT;
    uint32_t ih=le32(p+at); unsigned count=le16(p+at+27);
    if(ih<29 || !span(at,ih,n) || p[at+26]!=0 || count>16 || samples+count>LIMIT_SAMPLES)return TRACKER_PLAIN_UNQUALIFIED;
    if(!count) { for(size_t k=29;k<ih;k++) if(p[at+k])return TRACKER_PLAIN_UNQUALIFIED; at+=ih; continue; }
    if(ih<263)return TRACKER_PLAIN_UNQUALIFIED;
    for(unsigned k=0;k<96;k++) if(p[at+33+k]>=count)return TRACKER_PLAIN_CORRUPT;
    for(unsigned k=129;k<ih;k++) if(p[at+k])return TRACKER_PLAIN_UNQUALIFIED;
    uint32_t sh=le32(p+at+29); if(sh<40 || sh>256)return TRACKER_PLAIN_UNQUALIFIED;
    at+=ih; if(count > (n-at)/sh)return TRACKER_PLAIN_CORRUPT;
    size_t sampleHeaders=at; at+=(size_t)count*sh;
    for(unsigned j=0;j<count;j++) {
      const uint8_t *s=p+sampleHeaders+(size_t)j*sh; size_t length=le32(s), loopStart=le32(s+4), loopLength=le32(s+8);
      if((s[14]&~3u) || s[14]==3 || s[12]>64 || s[17]!=0)return TRACKER_PLAIN_UNQUALIFIED;
      if(loopStart>length || loopLength>length-loopStart || !span(at,length,n))return TRACKER_PLAIN_CORRUPT;
      at+=length; samples++;
    }
  }
  if(at!=n)return TRACKER_PLAIN_UNQUALIFIED;
  *out=(tracker_plain_info){TRACKER_PLAIN_XM,channels,samples,1,64,1,{0}}; title(out,p+17,20); return TRACKER_PLAIN_OK;
}
static tracker_plain_result it(const uint8_t *p,size_t n,tracker_plain_info *out) {
  if(n<4 || memcmp(p,"IMPM",4))return TRACKER_PLAIN_NOT_CANDIDATE;
  if(n<192)return TRACKER_PLAIN_CORRUPT;
  unsigned orders=le16(p+32), instruments=le16(p+34), samples=le16(p+36), patterns=le16(p+38), flags=le16(p+44);
  if((orders!=1 && orders!=2) || instruments || !samples || samples>LIMIT_SAMPLES || patterns!=1 ||
      (flags&~1u) || le16(p+46)!=0 || p[50]!=6 || p[51]!=125) return TRACKER_PLAIN_UNQUALIFIED;
  if(le16(p+42)!=0x214)return TRACKER_PLAIN_UNQUALIFIED;
  unsigned channels=0;
  for(unsigned i=0;i<64;i++) if(p[64+i]!=255) { if(i>=4)return TRACKER_PLAIN_UNQUALIFIED; channels=i+1; }
  if(!channels)return TRACKER_PLAIN_UNQUALIFIED;
  size_t pointers=192+(size_t)orders, table=(size_t)samples*4+4;
  if(!span(192,orders,n) || !span(pointers,table,n))return TRACKER_PLAIN_CORRUPT;
  if(p[192]!=0 || (orders==2 && p[193]!=255))return TRACKER_PLAIN_UNQUALIFIED;
  size_t pattern=le32(p+pointers+(size_t)samples*4);
  if(!span(pattern,8,n))return TRACKER_PLAIN_CORRUPT;
  size_t packed=le16(p+pattern), begin=pattern+8;
  if(le16(p+pattern+2)!=64 || le32(p+pattern+4)!=0 || !span(begin,packed,n))return TRACKER_PLAIN_UNQUALIFIED;
  size_t rangesStart[LIMIT_SAMPLES],rangesEnd[LIMIT_SAMPLES],headerStart[LIMIT_SAMPLES];
  for(unsigned i=0;i<samples;i++) {
    size_t at=le32(p+pointers+(size_t)i*4); if(!span(at,80,n) || memcmp(p+at,"IMPS",4))return TRACKER_PLAIN_CORRUPT;
    if(at<pointers+table || (at<begin+packed && pattern<at+80))return TRACKER_PLAIN_CORRUPT;
    for(unsigned j=0;j<i;j++) if((at<headerStart[j]+80 && headerStart[j]<at+80) ||
        (at<rangesEnd[j] && rangesStart[j]<at+80))return TRACKER_PLAIN_CORRUPT;
    headerStart[i]=at;
    unsigned sf=p[at+18], convert=p[at+46];
    if(!(sf&1) || (sf&0x0e) || (sf&~0x11u) || convert!=1 || p[at+17]>64 || p[at+19]>64) return TRACKER_PLAIN_UNQUALIFIED;
    size_t length=le32(p+at+48), loopStart=le32(p+at+52), loopEnd=le32(p+at+56), data=le32(p+at+72);
    if(!length || loopStart>loopEnd || loopEnd>length || ((sf&0x10) && loopStart==loopEnd) || !span(data,length,n))return TRACKER_PLAIN_CORRUPT;
    if(data<begin+packed) return TRACKER_PLAIN_UNQUALIFIED;
    for(unsigned j=0;j<=i;j++) if(data<headerStart[j]+80 && headerStart[j]<data+length)return TRACKER_PLAIN_CORRUPT;
    rangesStart[i]=data; rangesEnd[i]=data+length;
    for(unsigned j=0;j<i;j++) if(rangesStart[j]<rangesEnd[i] && rangesStart[i]<rangesEnd[j]) return TRACKER_PLAIN_CORRUPT;
  }
  uint8_t masks[4]={0},seen[4]={0}; size_t at=begin,end=begin+packed; unsigned rows=0;
  while(at<end) {
    unsigned ch=p[at++]; if(!ch) { if(++rows>64)return TRACKER_PLAIN_CORRUPT; continue; }
    unsigned id=(ch&0x7f); if(id<1 || id>channels)return TRACKER_PLAIN_UNQUALIFIED; id--;
    if(ch&0x80) { if(at>=end)return TRACKER_PLAIN_CORRUPT; masks[id]=p[at++]; }
    unsigned mask=masks[id]; if(!mask)return TRACKER_PLAIN_CORRUPT;
    for(unsigned bit=0;bit<4;bit++) if((mask&(1u<<bit)) && (mask&(0x10u<<bit)))return TRACKER_PLAIN_UNQUALIFIED;
    if((mask&0xf0) & ~(seen[id]<<4))return TRACKER_PLAIN_UNQUALIFIED;
    if(mask&1) { if(at>=end)return TRACKER_PLAIN_CORRUPT; unsigned note=p[at++]; if(note>119 && note!=253 && note!=254)return TRACKER_PLAIN_UNQUALIFIED; seen[id]|=1; }
    if(mask&2) { if(at>=end)return TRACKER_PLAIN_CORRUPT; unsigned instrument=p[at++]; if(!instrument || instrument>samples)return TRACKER_PLAIN_UNQUALIFIED; seen[id]|=2; }
    if(mask&4) { if(at>=end)return TRACKER_PLAIN_CORRUPT; unsigned volume=p[at++]; if(volume>64)return TRACKER_PLAIN_UNQUALIFIED; seen[id]|=4; }
    if(mask&8) { if(!span(at,2,end))return TRACKER_PLAIN_CORRUPT; unsigned fx=p[at++], arg=p[at++];
      if(!((fx==0 && arg==0) || (fx==1 && arg==6) || (fx==20 && arg==125) || (fx==19 && (arg&0xf0)==0xc0)))return TRACKER_PLAIN_UNQUALIFIED; seen[id]|=8; }
  }
  if(rows!=64)return TRACKER_PLAIN_CORRUPT;
  *out=(tracker_plain_info){TRACKER_PLAIN_IT,channels,samples,1,64,1,{0}}; title(out,p+4,26); return TRACKER_PLAIN_OK;
}
/* These fixed header fields distinguish a competing format from title bytes;
 * they are ownership evidence, not sufficient admission or decode authority. */
static int xm_owned_header(const uint8_t *p,size_t n) {
  if(n<80 || memcmp(p,"Extended Module: ",17) || p[37]!=0x1a || le16(p+58)!=0x104)return 0;
  uint32_t header=le32(p+60);
  return header>=276 && span(60,header,n);
}
static int it_owned_header(const uint8_t *p,size_t n) {
  if(n<192 || memcmp(p,"IMPM",4) || le16(p+42)!=0x214)return 0;
  size_t orders=le16(p+32), instruments=le16(p+34), samples=le16(p+36), patterns=le16(p+38);
  if(!orders || !patterns || (!samples && !instruments))return 0;
  size_t entries=instruments+samples+patterns;
  return span(192,orders,n) && entries <= (n-192-orders)/4;
}
tracker_plain_result tracker_plain_inspect(const uint8_t *p,size_t n,tracker_plain_info *out) {
  if(!p || !out)return TRACKER_PLAIN_CORRUPT;
  if(n>LIMIT_BYTES)return TRACKER_PLAIN_LIMIT;
  memset(out,0,sizeof(*out)); tracker_plain_info candidate; unsigned accepted=0; tracker_plain_result refusal=TRACKER_PLAIN_NOT_CANDIDATE;
  if(n>=17 && !memcmp(p,"Extended Module: ",17)) {
    tracker_plain_result r=xm(p,n,&candidate); if(r==TRACKER_PLAIN_OK){*out=candidate;accepted++;} else refusal=r;
  }
  if(n>=4 && !memcmp(p,"IMPM",4)) {
    tracker_plain_result r=it(p,n,&candidate); if(r==TRACKER_PLAIN_OK){*out=candidate;accepted++;} else if(refusal==TRACKER_PLAIN_NOT_CANDIDATE)refusal=r;
  }
  if(n>=1084 && !memcmp(p+1080,"M.K.",4)) {
    int mod_owned_extent=0;
    tracker_plain_result r=mod(p,n,&candidate,&mod_owned_extent); if(r==TRACKER_PLAIN_OK){*out=candidate;accepted++;}
    else if(refusal==TRACKER_PLAIN_NOT_CANDIDATE ||
            (r==TRACKER_PLAIN_UNQUALIFIED && mod_owned_extent && !xm_owned_header(p,n) && !it_owned_header(p,n)))refusal=r;
  }
  return accepted==1?TRACKER_PLAIN_OK:accepted>1?TRACKER_PLAIN_UNQUALIFIED:refusal;
}
