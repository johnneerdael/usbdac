/* SPDX-License-Identifier: GPL-3.0-only */
#include "wavpack_bridge.h"
#include "wavpack_host_sha.h"
#include <stdio.h>
#include <stdlib.h>
#include <string.h>
static atomic_uint_fast64_t *cancel_token;
typedef struct { int64_t start,end; int verified, failed; } group_ledger;
static void group_event(void *user,int64_t start,uint32_t frames,int verified,wh_error error) {
    group_ledger *g=user; g->start=start; g->end=start+frames; g->verified=verified; g->failed+=!verified;
    fprintf(stderr,"group start=%lld end=%lld verdict=%s error=%d\n",(long long)start,(long long)(start+frames),verified?"verified":"refused",error);
}
static int verify_then_cancel(wh_lease *lease,const unsigned char expected[32]) {
    int ok=wh_host_verify_sha256(lease,expected); if(ok) atomic_fetch_add(cancel_token,1); return ok;
}
static int unhex(const char *s,unsigned char out[32]) { if(strlen(s)!=64)return 0; for(int i=0;i<32;i++) { unsigned v; if(sscanf(s+i*2,"%2x",&v)!=1)return 0; out[i]=(unsigned char)v; } return 1; }
int main(int argc,char **argv) {
    if(argc!=8) { fprintf(stderr,"main correction-or-- mainhash corrhash-or-- reference case generation\n"); return 2; }
    unsigned char mh[32],ch[32]; if(!unhex(argv[3],mh))return 2;
    int have=strcmp(argv[2],"-")!=0; if(have&&!unhex(argv[4],ch))return 2;
    int lossy=!strcmp(argv[6],"lossy"); int expect_open_fail=!strncmp(argv[6],"open-fail-",10); int late=!strcmp(argv[6],"late-fail") || !strcmp(argv[6],"read-fail");
    int seek_late=!strcmp(argv[6],"seek-late"); int cancel=!strcmp(argv[6],"cancel");
    atomic_uint_fast64_t token; atomic_init(&token,1); cancel_token=&token; wh_error error;
    wh_bridge *b=wh_bridge_open(argv[1],have?argv[2]:NULL,mh,have?ch:NULL,lossy?WH_EXPLICIT_LOSSY:WH_EXACT,!strcmp(argv[6],"cancel-open")?verify_then_cancel:wh_host_verify_sha256,&token,1,&error);
    if(!b) {
        if(!strcmp(argv[6],"cancel-open")) return error==WH_CANCELLED?0:1;
        fprintf(stderr,"open failure %d\n",error);
        int expected=!strcmp(argv[6],"open-fail-association")?WH_ASSOCIATION:
                     !strcmp(argv[6],"open-fail-integrity")?WH_INTEGRITY:
                     !strcmp(argv[6],"open-fail-invalid")?WH_INVALID:-1;
        return expect_open_fail && error==expected?0:1;
    }
    group_ledger ledger={0}; wh_bridge_set_observer(b,group_event,&ledger);
    if(expect_open_fail || !strcmp(argv[6],"cancel-open")) { wh_bridge_close(b); return 1; }
    if(!strcmp(argv[6],"cancel-seek")) {
        wh_bridge_test_cancel_at_operation(b,1);
        int ok=wh_bridge_seek(b,1000,2), e=wh_bridge_error(b); wh_bridge_close(b);
        return !ok && e==WH_CANCELLED?0:1;
    }
    if(!strcmp(argv[6],"stale-seek")) {
        int ok=wh_bridge_seek(b,1000,1), e=wh_bridge_error(b); wh_bridge_close(b);
        return !ok && e==WH_INVALID?0:1;
    }
    if (seek_late) {
        int ok=wh_bridge_seek(b,strtoll(argv[7],NULL,10)+7,2);
        const int32_t *p=NULL; uint32_t count=0; int64_t start=0;
        int rc=ok?wh_bridge_next(b,&p,&count,&start):-1;
        int e=wh_bridge_error(b); wh_bridge_close(b); return rc==-1 && e==WH_INTEGRITY?0:1;
    }
    if (cancel) {
        atomic_fetch_add(&token,1); const int32_t *p=NULL; uint32_t count=0; int64_t start=0;
        int rc=wh_bridge_next(b,&p,&count,&start); int e=wh_bridge_error(b);
        wh_bridge_close(b); return rc==-1 && e==WH_CANCELLED?0:1;
    }
    FILE *f=fopen(argv[5],"rb"); if(!f) { wh_bridge_close(b); return 2; }
    const wh_format *fmt=wh_bridge_format(b);
    if(fmt->channels!=2 || fmt->rate!=48000 || fmt->total_frames!=4096 ||
       (strstr(argv[5],"f32")!=NULL)!=fmt->float_data ||
       (strstr(argv[5],"i16") && fmt->bits!=16) || (strstr(argv[5],"i24") && fmt->bits!=24) ||
       ((strstr(argv[5],"i32") || strstr(argv[5],"f32")) && fmt->bits!=32)) { fclose(f); wh_bridge_close(b); return 1; }
    int64_t previous=0; int result=1, read_status=0, observed_difference=0, reference_mismatch=0;
    const int32_t *samples; uint32_t frames; int64_t start;
    while((read_status=wh_bridge_next(b,&samples,&frames,&start))==1) {
        fprintf(stderr,"publish start=%lld frames=%u\n",(long long)start,frames);
        if(start!=previous || !ledger.verified || start<ledger.start || start+frames>ledger.end) { result=0; break; }
        size_t bytes=(size_t)frames*fmt->channels*4; unsigned char *ref=malloc(bytes); if(!ref || fread(ref,1,bytes,f)!=bytes) { free(ref); result=0; break; }
        if(memcmp(ref,samples,bytes)) { if(lossy) observed_difference=1; else { free(ref); result=0; reference_mismatch=1; break; } }
        free(ref); previous+=frames;
        if(!strcmp(argv[6],"cancel-decode") && previous==frames) wh_bridge_test_cancel_at_operation(b,1);
        if(!strcmp(argv[6],"read-fail") && previous==frames) wh_bridge_test_fail_correction_at(b,strtoll(argv[7],NULL,10));
    }
    if(!strcmp(argv[6],"cancel-decode")) { if(read_status!=-1 || previous<=0 || wh_bridge_error(b)!=WH_CANCELLED) result=0; }
    else if(late) {
        wh_error expected=!strcmp(argv[6],"read-fail")?WH_IO:WH_INTEGRITY;
        if(read_status!=-1 || previous<=0 || previous>=fmt->total_frames || wh_bridge_error(b)!=expected || ledger.verified || !ledger.failed || ledger.start!=previous) result=0;
        if(!strcmp(argv[6],"late-fail") && previous!=strtoll(argv[7],NULL,10)) result=0;
        if(!strcmp(argv[6],"read-fail")) { const char *sep=strchr(argv[7],':'); if(!sep || previous!=strtoll(sep+1,NULL,10)) result=0; }
    } else {
        if(read_status!=0 || previous!=fmt->total_frames || fgetc(f)!=EOF) result=0;
        if(lossy && (!observed_difference || !(fmt->mode&MODE_HYBRID) || (fmt->mode&MODE_WVC))) result=0;
    }
    if(!strcmp(argv[6],"exact") && result) {
        int64_t points[]={0,fmt->total_frames/2+13,fmt->total_frames-7};
        for(unsigned i=0;i<3;i++) { if(!wh_bridge_seek(b,points[i],i+2)) { result=0; break; }
            if(wh_bridge_next(b,&samples,&frames,&start)!=1 || start!=points[i] || fseek(f,(long)(start*fmt->channels*4),SEEK_SET)) { result=0; break; }
            size_t bytes=(size_t)frames*fmt->channels*4; unsigned char *ref=malloc(bytes);
            if(!ref || fread(ref,1,bytes,f)!=bytes || memcmp(ref,samples,bytes)) result=0;
            free(ref); if(!result)break;
        }
    }
    fprintf(stderr,"case=%s published_frames=%lld status=%d error=%d\n",argv[6],(long long)previous,read_status,wh_bridge_error(b));
    wh_stats stats; wh_bridge_get_stats(b,&stats);
    fprintf(stderr,"stats operations=%llu reads=%llu seeks=%llu bytes=%llu peak_stage_ops=%llu peak_stage_bytes=%llu bridge_bytes=%zu libwavpack_memory=uninstrumented\n",
       (unsigned long long)stats.operations,(unsigned long long)stats.read_calls,(unsigned long long)stats.seek_calls,
       (unsigned long long)stats.bytes_read,(unsigned long long)stats.peak_stage_operations,(unsigned long long)stats.peak_stage_bytes,stats.bridge_allocated_bytes);
    fclose(f); wh_bridge_close(b); if(reference_mismatch) { fprintf(stderr,"reference_mismatch\n"); return 3; } return result?0:1;
}
