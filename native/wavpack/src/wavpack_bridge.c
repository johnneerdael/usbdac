/* SPDX-License-Identifier: GPL-3.0-only */
#include "wavpack_bridge.h"
#include <stdlib.h>
#include <string.h>
#include <limits.h>

struct wh_bridge {
    wh_owner owner; wh_lease main, correction; int has_correction;
    wh_inventory main_inv, correction_inv; WavpackContext *decoder;
    wh_policy policy; wh_format format; int32_t *stage;
    size_t group, staged_offset; int64_t requested; int staged, eos;
    wh_group_observer observer; void *observer_user;
    int phase, main_hybrid, dsd;
    uint64_t main_inventory_ops, main_inventory_bytes, main_inventory_ns;
};
static int bad(wh_bridge *b, wh_error e) { if (!b->owner.error) b->owner.error=e; return 0; }
static int valid(wh_bridge *b) {
    int mode=WavpackGetMode(b->decoder);
    if (b->owner.error || WavpackGetNumErrors(b->decoder)) return bad(b,WH_INTEGRITY);
    if (b->policy==WH_EXACT && (!(mode&MODE_LOSSLESS) || WavpackLossyBlocks(b->decoder) || ((mode&MODE_HYBRID) && (!(mode&MODE_WVC) || !b->has_correction)))) return bad(b,WH_INTEGRITY);
    if (b->policy==WH_EXPLICIT_LOSSY && (!(mode&MODE_HYBRID) || (mode&MODE_WVC))) return bad(b,WH_INVALID);
    return 1;
}
static wh_bridge *allocate_bridge(wh_policy policy,atomic_uint_fast64_t *token,uint64_t generation,wh_error *error) {
    wh_bridge *b=calloc(1,sizeof(*b)); if(!b) { if(error) *error=WH_LIMIT; return NULL; }
    b->main.fd=b->correction.fd=-1; b->main.closed=b->correction.closed=1;
    atomic_init(&b->owner.generation,generation); b->owner.external_generation=token; b->owner.expected_generation=generation; b->policy=policy;
    if (!token || atomic_load(token)!=generation) { bad(b,WH_CANCELLED); goto fail; }
    if (policy!=WH_EXACT && policy!=WH_EXPLICIT_LOSSY) { bad(b,WH_INVALID); goto fail; }
    return b;
fail: if(error) *error=b->owner.error; wh_bridge_close(b); return NULL;
}
static uint64_t dsd_le64(const unsigned char *p) {
    uint64_t value=0; for (int i=7;i>=0;i--) value=(value<<8)|p[i]; return value;
}
/* DSF may end inside its final byte; use only a retained, matching wrapper count. */
static uint32_t dsd_le32(const unsigned char *p) {
    return (uint32_t)p[0] | (uint32_t)p[1]<<8 | (uint32_t)p[2]<<16 | (uint32_t)p[3]<<24;
}
static int dsd_read_valid_count(wh_bridge *b) {
    int qmode=WavpackGetQualifyMode(b->decoder);
    unsigned format=WavpackGetFileFormat(b->decoder);
    uint32_t n=WavpackGetWrapperBytes(b->decoder);
    const unsigned char *p=WavpackGetWrapperData(b->decoder);
    int dsf_signature=p && n>=4 && !memcmp(p,"DSD ",4);
    int blocked=!!(qmode & QMODE_DSD_IN_BLOCKS);
    int bit_order=qmode & QMODE_DSD_AUDIO;
    if (b->format.total_frames<=0 || b->format.total_frames>INT64_MAX/8) return 0;
    b->format.dsd_valid_bits=b->format.total_frames*8;
    if (format!=WP_FORMAT_DSF && !blocked && !dsf_signature) {
        /* DSDIFF has byte-aligned sample data; unknown origins cannot prove the tail. */
        return format==WP_FORMAT_DFF && bit_order==QMODE_DSD_MSB_FIRST;
    }
    if (format!=WP_FORMAT_DSF || !blocked || !dsf_signature ||
        (bit_order!=QMODE_DSD_LSB_FIRST && bit_order!=QMODE_DSD_MSB_FIRST) || n<92 ||
        dsd_le64(p+4)!=28 || memcmp(p+28,"fmt ",4) || dsd_le64(p+32)!=52 ||
        dsd_le32(p+40)!=1 || dsd_le32(p+44)!=0 ||
        dsd_le32(p+48)!=b->format.channels || dsd_le32(p+52)!=b->format.channels ||
        dsd_le32(p+56)!=b->format.rate || dsd_le32(p+72)!=4096 || dsd_le32(p+76)!=0 ||
        memcmp(p+80,"data",4)) return 0;
    uint32_t width=dsd_le32(p+60);
    if (!((width==1 && bit_order==QMODE_DSD_LSB_FIRST) ||
          (width==8 && bit_order==QMODE_DSD_MSB_FIRST))) return 0;
    uint64_t bits=dsd_le64(p+64), declared=dsd_le64(p+84);
    if (!bits || bits>INT64_MAX || (bits+7)/8!=(uint64_t)b->format.total_frames) return 0;
    uint64_t blocks=(bits+32767)/32768;
    if (blocks>(UINT64_MAX-12)/(4096*b->format.channels) ||
        declared!=12+blocks*4096*b->format.channels) return 0;
    uint64_t file_size=dsd_le64(p+12), metadata=dsd_le64(p+20);
    if (file_size<80 || declared>file_size-80 || (metadata && (metadata<80+declared || metadata>file_size))) return 0;
    b->format.dsd_valid_bits=(int64_t)bits;
    return 1;
}
static int open_decoder(wh_bridge *b) {
    wh_budget(&b->owner,wh_now_ns()+1000000000ull,8192,33554432);
    char message[80]={0}; b->decoder=WavpackOpenFileInputEx64(&wh_reader,&b->main,b->has_correction?&b->correction:NULL,message,(b->has_correction?OPEN_WVC:0) | (b->dsd?(OPEN_DSD_NATIVE|OPEN_WRAPPER|OPEN_ALT_TYPES):0),0);
    if (!b->decoder) return bad(b,WH_INVALID);
    b->format.channels=WavpackGetNumChannels(b->decoder); b->format.bits=WavpackGetBitsPerSample(b->decoder);
    b->format.rate=b->dsd?WavpackGetNativeSampleRate(b->decoder):WavpackGetSampleRate(b->decoder); b->format.total_frames=WavpackGetNumSamples64(b->decoder);
    b->format.mode=WavpackGetMode(b->decoder); b->format.float_data=!!(b->format.mode&MODE_FLOAT); b->format.float_norm_exp=WavpackGetFloatNormExp(b->decoder);
    if (b->format.channels<1 || b->format.channels>2 || b->format.bits<1 || b->format.bits>32 || !b->format.rate || b->format.total_frames!=b->main_inv.total || WavpackGetSampleIndex64(b->decoder)!=0 || !valid(b)) return bad(b,WH_INVALID);
    if (b->dsd && (b->format.bits != 8 || b->format.float_data || b->format.rate != WavpackGetSampleRate(b->decoder) * 8ull)) return bad(b,WH_INVALID);
    if (b->dsd && !dsd_read_valid_count(b)) return bad(b,WH_LIMIT);
    WavpackGetChannelIdentities(b->decoder,b->format.identities);
    b->stage=malloc(4194304); if(!b->stage) return bad(b,WH_LIMIT);
    if (!wh_stable(&b->main) || (b->has_correction && !wh_stable(&b->correction))) return 0;
    b->phase=2; return 1;
}
static int prepare_bridge(wh_bridge *b,const unsigned char main_hash[32],const unsigned char corr_hash[32],wh_verify_digest verify) {
    if (!main_hash || !verify(&b->main,main_hash) || (b->has_correction && (!corr_hash || !verify(&b->correction,corr_hash)))) return bad(b,WH_ASSOCIATION);
    wh_budget(&b->owner,wh_now_ns()+2000000000ull,200000,8388608);
    if (!wh_inventory_build(&b->main,&b->main_inv,65536) || (b->has_correction && (!wh_inventory_build(&b->correction,&b->correction_inv,65536-b->main_inv.count) || !wh_inventory_pair(&b->owner,&b->main_inv,&b->correction_inv)))) return 0;
    if (!wh_stable(&b->main) || (b->has_correction && !wh_stable(&b->correction))) return 0;
    return open_decoder(b);
}
wh_bridge *wh_bridge_open(const char *main_path,const char *corr_path,const unsigned char main_hash[32],const unsigned char corr_hash[32],wh_policy policy,wh_verify_digest verify,atomic_uint_fast64_t *token,uint64_t generation,wh_error *error) {
    wh_bridge *b=allocate_bridge(policy,token,generation,error); if(!b)return NULL;
    if (!verify) { bad(b,WH_ASSOCIATION); goto fail; }
    if (policy==WH_EXPLICIT_LOSSY && corr_path) { bad(b,WH_INVALID); goto fail; }
    if (!main_path || !wh_open_lease(&b->main,&b->owner,main_path)) goto fail;
    if (corr_path) { if (!wh_open_lease(&b->correction,&b->owner,corr_path)) goto fail; b->has_correction=1; }
    if (!prepare_bridge(b,main_hash,corr_hash,verify)) goto fail;
    if(error) *error=WH_OK; return b;
fail: if(error) *error=b->owner.error?b->owner.error:WH_INVALID; wh_bridge_close(b); return NULL;
}
wh_bridge *wh_bridge_open_io(const wh_borrowed_io *main_io,const wh_borrowed_io *corr_io,const unsigned char main_hash[32],const unsigned char corr_hash[32],wh_policy policy,wh_verify_digest verify,atomic_uint_fast64_t *token,uint64_t generation,wh_error *error) {
    wh_bridge *b=wh_bridge_prepare_io(main_io,token,generation,error); if(!b)return NULL;
    if (!wh_bridge_finish_io(b,corr_io,main_hash,corr_hash,policy,verify,error)) { wh_bridge_close(b); return NULL; }
    return b;
}
static wh_bridge *prepare_io(const wh_borrowed_io *main_io,atomic_uint_fast64_t *token,uint64_t generation,wh_error *error,int dsd) {
    wh_bridge *b=allocate_bridge(WH_EXACT,token,generation,error); if(!b)return NULL;
    b->dsd=dsd;
    uint64_t start=wh_now_ns(); wh_budget(&b->owner,start+2000000000ull,200000,8388608);
    if (!wh_borrow_lease(&b->main,&b->owner,main_io) || !(dsd ? wh_inventory_build_dsd(&b->main,&b->main_inv,65536) : wh_inventory_build(&b->main,&b->main_inv,65536)) || !wh_stable(&b->main)) goto fail;
    b->main_hybrid=!!(b->main_inv.groups[0].flags & HYBRID_FLAG);
    if (dsd && b->main_hybrid) { bad(b,WH_LIMIT); goto fail; }
    for(size_t i=1;i<b->main_inv.count;i++) if (!!(b->main_inv.groups[i].flags & HYBRID_FLAG)!=b->main_hybrid) { bad(b,WH_INVALID); goto fail; }
    b->main_inventory_ops=b->owner.operations; b->main_inventory_bytes=b->owner.bytes; b->main_inventory_ns=wh_now_ns()-start;
    if(b->main_inventory_ns>=2000000000ull) { bad(b,WH_LIMIT); goto fail; }
    b->phase=1; if(error)*error=WH_OK; return b;
fail: if(error)*error=b->owner.error?b->owner.error:WH_INVALID; wh_bridge_close(b); return NULL;
}
wh_bridge *wh_bridge_prepare_io(const wh_borrowed_io *io,atomic_uint_fast64_t *token,uint64_t generation,wh_error *error) { return prepare_io(io,token,generation,error,0); }
wh_bridge *wh_bridge_prepare_dsd_io(const wh_borrowed_io *io,atomic_uint_fast64_t *token,uint64_t generation,wh_error *error) { return prepare_io(io,token,generation,error,1); }
int wh_bridge_prepared_hybrid(const wh_bridge *b) { return b && b->phase==1 ? b->main_hybrid : -1; }
int wh_bridge_finish_io(wh_bridge *b,const wh_borrowed_io *corr_io,const unsigned char main_hash[32],const unsigned char corr_hash[32],wh_policy policy,wh_verify_digest verify,wh_error *error) {
    if(!b || b->phase!=1 || b->owner.error) { if(error)*error=WH_INVALID; return 0; }
    b->phase=3; /* Any refusal is terminal; no retry can become a lossy plan. */
    if (policy!=WH_EXACT && policy!=WH_EXPLICIT_LOSSY) { bad(b,WH_INVALID); goto fail; }
    b->policy=policy;
    if (!b->main_hybrid && (corr_io || policy!=WH_EXACT)) { bad(b,WH_INVALID); goto fail; }
    if (b->main_hybrid && policy==WH_EXACT && !corr_io) { bad(b,WH_MISSING_CORRECTION); goto fail; }
    if (policy==WH_EXPLICIT_LOSSY && (!b->main_hybrid || corr_io)) { bad(b,WH_INVALID); goto fail; }
    if (corr_io && (!verify || !main_hash || !corr_hash)) { bad(b,WH_ASSOCIATION); goto fail; }
    if (!verify && (main_hash || corr_hash)) { bad(b,WH_ASSOCIATION); goto fail; }
    if (corr_io) {
        if (b->main_inventory_ops>=200000 || b->main_inventory_bytes>=8388608 || b->main_inventory_ns>=2000000000ull) { bad(b,WH_LIMIT); goto fail; }
        wh_budget(&b->owner,wh_now_ns()+2000000000ull-b->main_inventory_ns,200000-b->main_inventory_ops,8388608-b->main_inventory_bytes);
        if (!wh_borrow_lease(&b->correction,&b->owner,corr_io)) goto fail;
        b->has_correction=1;
        if (!wh_inventory_build(&b->correction,&b->correction_inv,65536-b->main_inv.count) || !wh_inventory_pair(&b->owner,&b->main_inv,&b->correction_inv)) goto fail;
    }
    wh_budget(&b->owner,wh_now_ns()+60000000000ull,200000,536870912);
    if (verify && (!main_hash || !verify(&b->main,main_hash) || (b->has_correction && !verify(&b->correction,corr_hash)))) { bad(b,WH_ASSOCIATION); goto fail; }
    wh_budget(&b->owner,wh_now_ns()+1000000000ull,8192,33554432);
    if (!wh_stable(&b->main) || (b->has_correction && !wh_stable(&b->correction))) goto fail;
    if (!open_decoder(b)) goto fail;
    if(error)*error=WH_OK; return 1;
fail: if(error)*error=b->owner.error?b->owner.error:WH_INVALID; return 0;
}
void wh_bridge_cancel(wh_bridge *b) { if(b) atomic_fetch_add(b->owner.external_generation,1); }
const wh_format *wh_bridge_format(const wh_bridge *b) { return b && b->phase==2 ? &b->format : NULL; }
wh_error wh_bridge_error(const wh_bridge *b) { return b->owner.error; }
void wh_bridge_set_observer(wh_bridge *b,wh_group_observer fn,void *user) { b->observer=fn; b->observer_user=user; }
void wh_bridge_get_stats(const wh_bridge *b, wh_stats *s) {
    *s=(wh_stats){b->owner.total_operations,b->owner.total_reads,b->owner.total_seeks,b->owner.total_bytes,
        b->owner.peak_stage_operations,b->owner.peak_stage_bytes,
        sizeof(*b)+(b->stage?4194304:0)+(b->main_inv.capacity+b->correction_inv.capacity)*sizeof(wh_group)};
}
static int group_failed(wh_bridge *b,wh_group *g,wh_error e) {
    bad(b,e); if(b->observer) b->observer(b->observer_user,g->start,g->frames,0,b->owner.error); return 0;
}
static int stage_group(wh_bridge *b) {
    wh_group *g=&b->main_inv.groups[b->group];
    if ((uint64_t)g->frames*b->format.channels*4>4194304) return group_failed(b,g,WH_LIMIT);
    if (WavpackGetSampleIndex64(b->decoder)!=g->start) return group_failed(b,g,WH_INTEGRITY);
    uint32_t got=WavpackUnpackSamples(b->decoder,b->stage,g->frames);
    if (!wh_check(&b->owner) || got!=g->frames || WavpackGetSampleIndex64(b->decoder)!=g->start+g->frames || !valid(b) || !wh_stable(&b->main) || (b->has_correction&&!wh_stable(&b->correction))) return group_failed(b,g,WH_INTEGRITY);
    if (!b->dsd && !b->format.float_data && b->format.bits<32) { unsigned shift=32-b->format.bits; for (size_t i=0;i<(size_t)got*b->format.channels;i++) b->stage[i]=(int32_t)((uint32_t)b->stage[i]<<shift); }
    b->staged_offset=(size_t)(b->requested>g->start?b->requested-g->start:0); b->staged=1;
    if(b->observer) b->observer(b->observer_user,g->start,g->frames,1,WH_OK);
    return 1;
}
int wh_bridge_next(wh_bridge *b,const int32_t **samples,uint32_t *frames,int64_t *start) {
    if (!b || b->phase!=2 || !samples || !frames || !start || b->owner.error) return -1;
    /* Each call gets its own bounded budget; a staged group remains verified
       across user pauses. A decoder call never receives a mid-call extension. */
    wh_budget(&b->owner,wh_now_ns()+1000000000ull,8192,33554432);
    if (atomic_load(b->owner.external_generation)!=b->owner.expected_generation) { bad(b,WH_CANCELLED); return -1; }
    if (b->staged && b->main.borrowed && (!wh_stable(&b->main) || (b->has_correction && !wh_stable(&b->correction)))) return -1;
    if (b->group==b->main_inv.count) {
        if (!b->eos && (WavpackGetSampleIndex64(b->decoder)!=b->format.total_frames || !valid(b) || !wh_stable(&b->main) || (b->has_correction&&!wh_stable(&b->correction)))) { bad(b,WH_INTEGRITY); return -1; }
        b->eos=1; return 0;
    }
    if (!b->staged && !stage_group(b)) return -1;
    wh_group *g=&b->main_inv.groups[b->group]; size_t remain=g->frames-b->staged_offset, max=65536/(4*b->format.channels); size_t n=remain<max?remain:max;
    if (!wh_check(&b->owner)) return -1;
    *samples=b->stage+b->staged_offset*b->format.channels; *frames=(uint32_t)n; *start=g->start+(int64_t)b->staged_offset;
    b->staged_offset+=n; if (b->staged_offset==g->frames) { b->group++; b->staged=0; } return 1;
}
int wh_bridge_seek(wh_bridge *b,int64_t target,uint64_t generation) {
    if (!b || b->phase!=2 || b->owner.error || target<0 || target>=b->format.total_frames) return 0;
    wh_budget(&b->owner,wh_now_ns()+1000000000ull,8192,33554432);
    if (!wh_stable(&b->main) || (b->has_correction&&!wh_stable(&b->correction))) return 0;
    size_t i=0; while(i<b->main_inv.count && b->main_inv.groups[i].start+b->main_inv.groups[i].frames<=target) {
        if ((i & 255)==0 && !wh_check(&b->owner)) return 0;
        i++;
    }
    if (i==b->main_inv.count) return bad(b,WH_INVALID);
    if (generation<=b->owner.expected_generation) return bad(b,WH_INVALID);
    uint_fast64_t expected=b->owner.expected_generation;
    if (!atomic_compare_exchange_strong(b->owner.external_generation,&expected,generation)) return bad(b,WH_CANCELLED);
    b->owner.expected_generation=generation; b->staged=0; b->eos=0;
    if (!WavpackSeekSample64(b->decoder,b->main_inv.groups[i].start) || !wh_check(&b->owner) || WavpackGetSampleIndex64(b->decoder)!=b->main_inv.groups[i].start || !valid(b)) return bad(b,WH_INTEGRITY);
    b->group=i; b->requested=target; return 1;
}
void wh_bridge_close(wh_bridge *b) { if(!b)return; if(b->decoder) WavpackCloseFile(b->decoder); wh_close_lease(&b->main); wh_close_lease(&b->correction); wh_inventory_free(&b->main_inv); wh_inventory_free(&b->correction_inv); free(b->stage); free(b); }

#ifdef WH_TEST_PROBES
void wh_bridge_test_fail_correction_at(wh_bridge *b,int64_t offset) { b->correction.fault_at=offset; }
void wh_bridge_test_cancel_at_operation(wh_bridge *b,uint64_t operation) { b->owner.cancel_at_operation=operation; }
void wh_bridge_test_expire_deadline(wh_bridge *b) { if(b) b->owner.deadline_ns=1; }
#endif
