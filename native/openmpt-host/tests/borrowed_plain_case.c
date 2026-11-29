/* Goal-specific same-owner preparation/activation and callback-negative probe. */
#define _POSIX_C_SOURCE 200809L
#include "openmpt_host.h"
#include <fcntl.h>
#include <stdio.h>
#include <stdlib.h>
#include <string.h>
#include <sys/stat.h>
#include <unistd.h>
typedef struct { int fd,changed,oversize,tiny,cancel; int64_t length; atomic_uint_fast64_t *generation; } Source;
static int read_at(void *opaque,int64_t off,void *data,int count,om_error *error) {
  Source *s=opaque;if(s->changed){*error=OM_CHANGED;return -1;} if(s->oversize)return count+1;
  if(s->tiny){memset(data,0,1);return 1;}
  ssize_t n=pread(s->fd,data,(size_t)count,off);if(s->cancel)atomic_fetch_add(s->generation,1);
  if(n<0){*error=OM_IO;return -1;}return (int)n;
}
static int validate(void *opaque,om_error *error) {
  Source *s=opaque;if(s->changed){*error=OM_CHANGED;return 0;}return 1;
}
static om_borrowed_io view(Source *s){return (om_borrowed_io){s,s->length,read_at,validate};}
int main(int argc,char **argv){
  if(argc!=2){fprintf(stderr,"usage: borrowed_plain_case ordinary.mod\n");return 2;}
  Source s={.fd=open(argv[1],O_RDONLY)};struct stat st;if(s.fd<0||fstat(s.fd,&st))return 2;s.length=st.st_size;
  atomic_uint_fast64_t token;atomic_init(&token,1);s.generation=&token;om_error error=OM_OK;om_borrowed_io io=view(&s);
  s.oversize=1;if(om_open_io(&io,&token,1,&error)||error!=OM_IO)return 1;s.oversize=0;
  s.tiny=1;io.length=100001;if(om_open_io(&io,&token,1,&error)||error!=OM_LIMIT)return 1;s.tiny=0;io.length=s.length;
  s.cancel=1;if(om_open_io(&io,&token,1,&error)||error!=OM_CANCELLED)return 1;s.cancel=0;atomic_store(&token,1);
  om_session *prepared=om_open_io(&io,&token,1,&error);if(!prepared || !om_plain_info(prepared))return 1;
  char type[32];int orders,patterns,channels;if(om_describe(prepared,type,sizeof(type),&orders,&patterns,&channels))return 1;
  s.changed=1;if(om_activate(prepared)||om_last_error(prepared)!=OM_CHANGED)return 1;om_close(prepared);s.changed=0;
  prepared=om_open_io(&io,&token,1,&error);if(!prepared||!om_activate(prepared))return 1;
  float pcm[2048];size_t frames;if(om_render(prepared,1024,pcm,&frames)!=1 || !frames)return 1;
  om_probe_expire_deadline(prepared);
  int64_t actual=-1;int at_end=-1;if(!om_replay_to(prepared,1234,2,&actual,&at_end)||actual!=1234||at_end)return 1;
  if(!om_retire_module(prepared)||!om_activate(prepared))return 1;
  om_close(prepared);if(fcntl(s.fd,F_GETFD)<0)return 1;close(s.fd);
  puts("borrowed preopen=1 oversized=1 tiny_budget=1 postread_cancel=1 mutation=1 replay_after_pause=1 root_retained=1");return 0;
}
