/* Goal-specific deadline/backpressure check over a real large single coding group. */
#define _POSIX_C_SOURCE 200809L
#include "wavpack_bridge.h"
#include <fcntl.h>
#include <stdio.h>
#include <stdlib.h>
#include <string.h>
#include <sys/stat.h>
#include <unistd.h>

typedef struct { int fd; int64_t length; } Source;
typedef struct { unsigned calls; uint32_t frames; } Observed;
static int read_at(void *opaque,int64_t pos,void *data,int32_t count,wh_error *error) {
    Source *s=opaque; ssize_t n=pread(s->fd,data,count,pos); if(n<0) { *error=WH_IO; return -1; } return (int)n;
}
static int identity(void *opaque,wh_error *error) {
    Source *s=opaque; struct stat st; if(fstat(s->fd,&st) || st.st_size!=s->length) { *error=WH_SOURCE_CHANGED; return 0; } return 1;
}
static void group(void *opaque,int64_t start,uint32_t frames,int verified,wh_error error) {
    Observed *o=opaque; if(start<0 || !verified || error!=WH_OK) abort(); o->calls++; o->frames=frames;
}
int main(int argc,char **argv) {
    if(argc!=2) { fprintf(stderr,"usage: borrowed_budget_case large-group-pure.wv\n"); return 2; }
    Source s={.fd=open(argv[1],O_RDONLY)}; struct stat st; if(s.fd<0 || fstat(s.fd,&st))return 2; s.length=st.st_size;
    wh_borrowed_io io={&s,s.length,read_at,identity}; atomic_uint_fast64_t token; atomic_init(&token,1); wh_error error=WH_OK;
    wh_bridge *b=wh_bridge_open_io(&io,NULL,NULL,NULL,WH_EXACT,NULL,&token,1,&error); if(!b) { fprintf(stderr,"open=%d\n",error); return 1; }
    const wh_format *format=wh_bridge_format(b); if(!format || format->channels!=2) return 1;
    Observed observed={0}; wh_bridge_set_observer(b,group,&observed);
    const int32_t *pcm; uint32_t frames; int64_t start;
    if(wh_bridge_next(b,&pcm,&frames,&start)!=1 || start!=0 || frames!=8192 || observed.calls!=1 || observed.frames<=8192) return 1;
    wh_bridge_test_expire_deadline(b);
    if(wh_bridge_next(b,&pcm,&frames,&start)!=1 || start!=8192 || observed.calls!=1) return 1;
    wh_bridge_test_expire_deadline(b);
    if(!wh_bridge_seek(b,100,2) || wh_bridge_next(b,&pcm,&frames,&start)!=1 || start!=100) return 1;
    int64_t end=start+frames;
    while(end<format->total_frames) {
        if(wh_bridge_next(b,&pcm,&frames,&start)!=1 || start!=end) return 1;
        end+=frames;
    }
    wh_bridge_test_expire_deadline(b);
    if(wh_bridge_next(b,&pcm,&frames,&start)!=0) return 1;
    wh_bridge_close(b); if(fcntl(s.fd,F_GETFD)<0)return 1; close(s.fd);
    printf("borrowed budgets staged_resume=1 seek_after_pause=1 first_eos_after_pause=1 large_group_frames=%u roots_retained=1\n",observed.frames);
    return 0;
}
