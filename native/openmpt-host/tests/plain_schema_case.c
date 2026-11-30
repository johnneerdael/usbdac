/* Goal-specific generic-schema probe; no fixture names or hashes enter admission. */
#include "tracker_plain.h"
#include <stdio.h>
#include <stdlib.h>
#include <string.h>
static unsigned char *load(const char *path,size_t *size) {
  FILE *f=fopen(path,"rb");if(!f)return NULL;if(fseek(f,0,SEEK_END)){fclose(f);return NULL;}long n=ftell(f);
  if(n<=0 || n>1048576 || fseek(f,0,SEEK_SET)){fclose(f);return NULL;}
  unsigned char *p=malloc((size_t)n);if(!p || fread(p,1,(size_t)n,f)!=(size_t)n){free(p);fclose(f);return NULL;}
  fclose(f);*size=(size_t)n;return p;
}
int main(int argc,char **argv) {
  if(argc!=5){fprintf(stderr,"usage: plain_schema_case simple.mod simple.xm simple.it ordinary.mod\n");return 2;}
  for(int i=1;i<=4;i++) {
    size_t n; unsigned char *p=load(argv[i],&n);tracker_plain_info info;
    if(!p || tracker_plain_inspect(p,n,&info)!=TRACKER_PLAIN_OK){fprintf(stderr,"schema case %d refused\n",i);return 1;}
    if(i==1 || i==4) {
      memcpy(p,"ID3 alternate title",19);p[n-1]^=3;
      if(tracker_plain_inspect(p,n,&info)!=TRACKER_PLAIN_OK)return 1;
      const char *titles[]={"wvpk","fLaC","RIFF","caff","IMPM"};
      for(size_t j=0;j<sizeof(titles)/sizeof(titles[0]);j++) {
        memcpy(p,titles[j],4);
        if(tracker_plain_inspect(p,n,&info)!=TRACKER_PLAIN_OK)return 1;
      }
      memcpy(p,"Extended Module: ",17);
      if(tracker_plain_inspect(p,n,&info)!=TRACKER_PLAIN_OK)return 1;
      p[1084+2]=(p[1084+2]&0xf0)|11;p[1084+3]=0;
      if(tracker_plain_inspect(p,n,&info)!=TRACKER_PLAIN_UNQUALIFIED)return 1;
    }
    if(tracker_plain_inspect(p,n-1,&info)==TRACKER_PLAIN_OK)return 1;
    free(p);
  }
  puts("plain_schema mod_xm_it=1 ordinary=1 misleading_title=1 changed_sample=1 flow_refused=1 truncated_refused=1");return 0;
}
