/* SPDX-License-Identifier: GPL-3.0-only */
#include "wavpack_inventory.h"
#include <stdlib.h>
#include <string.h>

static uint32_t le32(const unsigned char *p) { return (uint32_t)p[0]|(uint32_t)p[1]<<8|(uint32_t)p[2]<<16|(uint32_t)p[3]<<24; }
static int fail(wh_owner *o, wh_error e) { if (!o->error) o->error=e; return 0; }
void wh_inventory_free(wh_inventory *v) { free(v->groups); memset(v,0,sizeof(*v)); }
static int metadata(wh_lease *l, int64_t off, uint32_t size, int dsd) {
    int64_t p=off+32, end=off+size;
    while (p<end) {
        unsigned char h[4]; if(end-p<2 || wh_read_at(l,p,h,2)!=2) return fail(l->owner,WH_INVALID);
        unsigned header=(h[0]&ID_LARGE)?4:2; if(end-p<header) return fail(l->owner,WH_INVALID);
        if(header==4 && wh_read_at(l,p+2,h+2,2)!=2) return 0;
        uint32_t bytes=(uint32_t)h[1]*2; if(header==4) bytes+=(uint32_t)h[2]*512+(uint32_t)h[3]*131072;
        if ((h[0]&ID_ODD_SIZE) && !bytes) return fail(l->owner,WH_INVALID);
        if ((uint64_t)bytes>(uint64_t)(end-p-header)) return fail(l->owner,WH_INVALID);
        unsigned id=h[0]&ID_UNIQUE;
        if ((!dsd && id==ID_DSD_BLOCK) || ((id==ID_CHANNEL_INFO || id==ID_CHANNEL_IDENTITIES) && bytes>32)) return fail(l->owner,WH_LIMIT);
        p+=header+bytes;
    }
    return p==end;
}
static int inventory_build(wh_lease *l, wh_inventory *v, size_t max_headers, int dsd) {
    memset(v,0,sizeof(*v)); v->total=-1; int64_t off=0, next=0; wh_owner *o=l->owner;
    while (off<l->length) {
        unsigned char h[32]; int r=wh_read_at(l,off,h,sizeof(h));
        if (r!=sizeof(h)) return fail(o, WH_INVALID);
        if (memcmp(h,"wvpk",4)) return fail(o, WH_LIMIT); /* tags are not admitted by this profile */
        uint32_t ck=le32(h+4), frames=le32(h+20), flags=le32(h+24), lowtotal=le32(h+12);
        unsigned version=(unsigned)h[8]|(unsigned)h[9]<<8;
        int64_t start=(int64_t)le32(h+16)+((int64_t)h[10]<<32);
        int64_t total=lowtotal==UINT32_MAX?-1:(int64_t)lowtotal+((int64_t)h[11]<<32)-h[11];
        uint64_t size=(uint64_t)ck+8;
        if (version<0x402 || version>0x410 || ck<24 || (ck&1) || size>(uint64_t)(l->length-off)) return fail(o,WH_INVALID);
        if (size>4194304 || frames>65536 || !frames || total<0 || v->count>=max_headers) return fail(o, WH_LIMIT);
        if (!!(flags & DSD_FLAG) != dsd || !metadata(l,off,(uint32_t)size,dsd)) return fail(o,WH_LIMIT);
        if ((flags & (INITIAL_BLOCK|FINAL_BLOCK))!=(INITIAL_BLOCK|FINAL_BLOCK)) return fail(o,WH_LIMIT);
        if (start!=next || start>total || frames>(uint64_t)(total-start) || (v->total>=0 && v->total!=total)) return fail(o,WH_INVALID);
        if (v->count==v->capacity) { size_t cap=v->capacity?2*v->capacity:64; if (cap>65536) cap=65536; wh_group *p=realloc(v->groups,cap*sizeof(*p)); if(!p) return fail(o,WH_LIMIT); v->groups=p; v->capacity=cap; }
        v->groups[v->count++]=(wh_group){off,start,(uint32_t)size,frames,flags}; v->total=total; next=start+frames; off+=(int64_t)size;
    }
    if (!v->count || next!=v->total) return fail(o,WH_INVALID);
    return 1;
}
int wh_inventory_build(wh_lease *l, wh_inventory *v, size_t max_headers) { return inventory_build(l,v,max_headers,0); }
int wh_inventory_build_dsd(wh_lease *l, wh_inventory *v, size_t max_headers) { return inventory_build(l,v,max_headers,1); }
int wh_inventory_pair(wh_owner *o,const wh_inventory *a,const wh_inventory *b) {
    if(a->count!=b->count || a->total!=b->total) return fail(o,WH_INTEGRITY);
    for(size_t i=0;i<a->count;i++) if(a->groups[i].start!=b->groups[i].start || a->groups[i].frames!=b->groups[i].frames || a->groups[i].flags!=b->groups[i].flags) return fail(o,WH_INTEGRITY);
    return 1;
}
