/* Goal-specific borrowed-owner check; existing host test framework remains unchanged. */
#define _POSIX_C_SOURCE 200809L
#include "wavpack_bridge.h"
#include "wavpack_host_sha.h"
#include <fcntl.h>
#include <stdio.h>
#include <stdlib.h>
#include <string.h>
#include <sys/stat.h>
#include <unistd.h>

typedef struct { int fd, changed, cancel_on_read; int64_t length; atomic_uint_fast64_t *generation; } source;
static int read_at(void *opaque,int64_t offset,void *buffer,int32_t count,wh_error *error) {
    source *s=opaque;
    if (s->changed) { *error=WH_SOURCE_CHANGED; return -1; }
    ssize_t n=pread(s->fd,buffer,(size_t)count,(off_t)offset);
    if (s->cancel_on_read) atomic_fetch_add(s->generation,1);
    if (n<0) { *error=WH_IO; return -1; }
    return (int)n;
}
static int identity(void *opaque,wh_error *error) {
    source *s=opaque; struct stat st;
    if (s->changed) { *error=WH_SOURCE_CHANGED; return 0; }
    if (fstat(s->fd,&st) || st.st_size!=s->length) { *error=WH_SOURCE_CHANGED; return 0; }
    return 1;
}
static int load(source *s,const char *path,atomic_uint_fast64_t *generation) {
    struct stat st; memset(s,0,sizeof(*s)); s->fd=open(path,O_RDONLY); s->generation=generation;
    if(s->fd<0 || fstat(s->fd,&st)) return 0; s->length=st.st_size; return 1;
}
static wh_borrowed_io view(source *s) { return (wh_borrowed_io){s,s->length,read_at,identity}; }
static int parse_hash(const char *text,unsigned char out[32]) {
    if(strlen(text)!=64)return 0;
    for(int i=0;i<32;i++) { unsigned value; if(sscanf(text+i*2,"%2x",&value)!=1)return 0; out[i]=(unsigned char)value; }
    return 1;
}
int main(int argc,char **argv) {
    if(argc!=7) { fprintf(stderr,"usage: borrowed_io_case pure.wv hybrid.wv expected.s32 correction.wvc main_sha correction_sha\n"); return 2; }
    atomic_uint_fast64_t generation; atomic_init(&generation,1); source pure,hybrid,correction;
    unsigned char main_hash[32],correction_hash[32];
    if(!load(&pure,argv[1],&generation) || !load(&hybrid,argv[2],&generation) || !load(&correction,argv[4],&generation) ||
        !parse_hash(argv[5],main_hash) || !parse_hash(argv[6],correction_hash)) return 2;
    wh_borrowed_io p=view(&pure),h=view(&hybrid); wh_error error=WH_OK;
    wh_bridge *pending=wh_bridge_prepare_io(&h,&generation,1,&error);
    if(!pending || wh_bridge_prepared_hybrid(pending)!=1 || wh_bridge_format(pending)!=NULL) return 1;
    wh_bridge_close(pending); if(fcntl(hybrid.fd,F_GETFD)<0) return 1;
    wh_bridge *bridge=wh_bridge_open_io(&p,NULL,NULL,NULL,WH_EXACT,NULL,&generation,1,&error);
    if(!bridge) { fprintf(stderr,"pure open error=%d\n",error); return 1; }
    FILE *reference=fopen(argv[3],"rb"); if(!reference) return 2;
    const wh_format *format=wh_bridge_format(bridge); uint64_t frames_total=0; int64_t expected_start=0;
    const int32_t *samples; uint32_t frames; int64_t start; int status;
    while((status=wh_bridge_next(bridge,&samples,&frames,&start))>0) {
        size_t bytes=(size_t)frames*format->channels*4; unsigned char expected[65536];
        if(start!=expected_start || bytes>sizeof(expected) || fread(expected,1,bytes,reference)!=bytes || memcmp(samples,expected,bytes)) return 1;
        frames_total+=frames; expected_start+=frames;
    }
    if(status || fgetc(reference)!=EOF || frames_total!=(uint64_t)format->total_frames) return 1;
    fclose(reference); wh_bridge_close(bridge);
    if(fcntl(pure.fd,F_GETFD)<0) return 1;
    bridge=wh_bridge_open_io(&h,NULL,NULL,NULL,WH_EXACT,NULL,&generation,1,&error);
    if(bridge || error!=WH_MISSING_CORRECTION) return 1;
    wh_borrowed_io c=view(&correction);
    bridge=wh_bridge_prepare_io(&h,&generation,1,&error);
    if(!bridge || wh_bridge_prepared_hybrid(bridge)!=1 || wh_bridge_format(bridge)!=NULL ||
        !wh_bridge_finish_io(bridge,&c,main_hash,correction_hash,WH_EXACT,wh_host_verify_sha256,&error)) return 1;
    reference=fopen(argv[3],"rb"); if(!reference)return 2; format=wh_bridge_format(bridge); expected_start=0;
    while((status=wh_bridge_next(bridge,&samples,&frames,&start))>0) {
        size_t bytes=(size_t)frames*format->channels*4; unsigned char expected[65536];
        if(start!=expected_start || bytes>sizeof(expected) || fread(expected,1,bytes,reference)!=bytes || memcmp(samples,expected,bytes)) return 1;
        expected_start+=frames;
    }
    if(status || fgetc(reference)!=EOF || expected_start!=format->total_frames) return 1;
    fclose(reference); wh_bridge_close(bridge);
    bridge=wh_bridge_open_io(&p,NULL,NULL,NULL,WH_EXACT,NULL,&generation,1,&error);
    if(!bridge) return 1;
    pure.changed=1;
    if(wh_bridge_next(bridge,&samples,&frames,&start)!=-1 || wh_bridge_error(bridge)!=WH_SOURCE_CHANGED) return 1;
    wh_bridge_close(bridge); pure.changed=0;
    pure.cancel_on_read=1;
    bridge=wh_bridge_prepare_io(&p,&generation,1,&error);
    if(bridge || error!=WH_CANCELLED) return 1;
    if(fcntl(pure.fd,F_GETFD)<0 || fcntl(hybrid.fd,F_GETFD)<0 || fcntl(correction.fd,F_GETFD)<0) return 1;
    close(pure.fd); close(hybrid.fd); close(correction.fd);
    printf("borrowed pure_exact=1 corrected_exact=1 hybrid_missing=1 mutation=1 cancelled_after_read=1 roots_retained=1 frames=%llu\n",(unsigned long long)frames_total);
    return 0;
}
