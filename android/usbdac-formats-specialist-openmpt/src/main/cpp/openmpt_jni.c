/* GPL-3.0-only; OpenMPT retains its separately supplied license. */
#include <jni.h>
#include <stdatomic.h>
#include <stdint.h>
#include <limits.h>
#include <float.h>
#include <stdlib.h>
#include <string.h>
#include "openmpt_host.h"
#if !defined(__BYTE_ORDER__) || __BYTE_ORDER__ != __ORDER_LITTLE_ENDIAN__
#error "OpenMPT float transport requires little-endian Android"
#endif
_Static_assert(sizeof(float)==4 && FLT_RADIX==2 && FLT_MANT_DIG==24 && FLT_MAX_EXP==128, "OpenMPT requires IEEE binary32");
typedef struct { JavaVM *vm; jobject io; jbyteArray scratch; jmethodID read,validate; atomic_uint_fast64_t generation; om_session *session; } Context;
static JNIEnv *env_for(Context *c) { JNIEnv *env=NULL; return (*c->vm)->GetEnv(c->vm,(void **)&env,JNI_VERSION_1_6)==JNI_OK?env:NULL; }
static int clear(JNIEnv *e) { if(!(*e)->ExceptionCheck(e))return 0; (*e)->ExceptionClear(e); return 1; }
static void fail(JNIEnv *e,om_error error) {
  const char *reason=error==OM_CANCELLED?"cancelled":error==OM_CHANGED?"source_changed":error==OM_IO?"source_io":
    error==OM_LIMIT?"resource_limit":error==OM_POLICY_STOPPED?"policy_stopped":error==OM_UNQUALIFIED?"profile_unqualified":"invalid_or_unsupported";
  jclass c=(*e)->FindClass(e,"dev/usbdac/formats/openmpt/OpenMptException"); if(c) { (*e)->ThrowNew(e,c,reason); (*e)->DeleteLocalRef(e,c); }
}
static int read_at(void *opaque,int64_t offset,void *data,int count,om_error *error) {
  Context *c=opaque; JNIEnv *e=env_for(c); if(!e){*error=OM_IO;return -1;}
  jint n=(*e)->CallIntMethod(e,c->io,c->read,(jlong)offset,c->scratch,(jint)count);
  if(clear(e)){*error=OM_IO;return -1;} if(n<0){int code=n==INT_MIN?0:-n;*error=code>=OM_INVALID && code<=OM_UNQUALIFIED?(om_error)code:OM_IO;return -1;}
  if(n<=0 || n>count || n>65536){*error=OM_IO;return -1;}
  (*e)->GetByteArrayRegion(e,c->scratch,0,n,data); if(clear(e)){*error=OM_IO;return -1;} return n;
}
static int validate(void *opaque,om_error *error) {
  Context *c=opaque; JNIEnv *e=env_for(c); if(!e){*error=OM_IO;return 0;}
  jint code=(*e)->CallIntMethod(e,c->io,c->validate); if(clear(e)){*error=OM_IO;return 0;}
  if(code){*error=code>=OM_INVALID && code<=OM_UNQUALIFIED?(om_error)code:OM_IO;return 0;} return 1;
}
static void free_context(JNIEnv *e,Context *c) {
  if(!c)return; if(c->session)om_close(c->session); if(c->scratch)(*e)->DeleteGlobalRef(e,c->scratch); if(c->io)(*e)->DeleteGlobalRef(e,c->io); free(c);
}
static jlong prepare(JNIEnv *e,jclass cls,jobject io,jlong length) {
  (void)cls; if(!io || length<=0){fail(e,OM_INVALID);return 0;}
  Context *c=calloc(1,sizeof(*c)); if(!c){fail(e,OM_LIMIT);return 0;} (*e)->GetJavaVM(e,&c->vm); atomic_init(&c->generation,1);
  c->io=(*e)->NewGlobalRef(e,io); int bad=clear(e); if(!c->io||bad)goto error;
  jbyteArray local=(*e)->NewByteArray(e,65536); bad=clear(e); if(!local||bad)goto error;
  c->scratch=(*e)->NewGlobalRef(e,local); (*e)->DeleteLocalRef(e,local); bad=clear(e); if(!c->scratch||bad)goto error;
  jclass type=(*e)->GetObjectClass(e,io); bad=clear(e); if(!type||bad)goto error;
  c->read=(*e)->GetMethodID(e,type,"readNative","(J[BI)I"); bad=clear(e); if(!c->read||bad){(*e)->DeleteLocalRef(e,type);goto error;}
  c->validate=(*e)->GetMethodID(e,type,"validateNative","()I"); bad=clear(e); (*e)->DeleteLocalRef(e,type); if(!c->validate||bad)goto error;
  om_borrowed_io source={c,length,read_at,validate}; om_error status=OM_OK;
  c->session=om_open_io(&source,&c->generation,1,&status);
  if(!c->session){free_context(e,c);fail(e,status);return 0;}
  return (jlong)(intptr_t)c;
error: free_context(e,c); fail(e,OM_IO); return 0;
}
static void p32(unsigned char *p,uint32_t n){for(int i=0;i<4;i++)p[i]=(unsigned char)(n>>(8*i));}
static void p64(unsigned char *p,uint64_t n){for(int i=0;i<8;i++)p[i]=(unsigned char)(n>>(8*i));}
static jbyteArray info(JNIEnv *e,jclass cls,jlong h) {
  (void)cls; Context *c=(Context *)(intptr_t)h; const tracker_plain_info *v=c?om_plain_info(c->session):NULL;
  if(!v){fail(e,OM_INVALID);return NULL;} size_t n=strnlen(v->title,64); unsigned char wire[84];
  memcpy(wire,"OMI1",4);p32(wire+4,v->kind);p32(wire+8,v->tracker_channels);p32(wire+12,v->samples);p32(wire+16,(uint32_t)n);memcpy(wire+20,v->title,n);
  jbyteArray result=(*e)->NewByteArray(e,(jsize)(20+n)); if(result)(*e)->SetByteArrayRegion(e,result,0,(jsize)(20+n),(jbyte *)wire);return result;
}
static void activate(JNIEnv *e,jclass cls,jlong h){(void)cls;Context*c=(Context *)(intptr_t)h;if(!c||!om_activate(c->session))fail(e,c?om_last_error(c->session):OM_INVALID);}
static jstring version(JNIEnv *e,jclass cls,jlong h){(void)cls;Context*c=(Context *)(intptr_t)h;char value[128];if(!c||!om_engine_version(c->session,value,sizeof(value))){fail(e,c?om_last_error(c->session):OM_INVALID);return NULL;}return (*e)->NewStringUTF(e,value);}
static void retire(JNIEnv *e,jclass cls,jlong h){(void)cls;Context*c=(Context *)(intptr_t)h;if(!c||!om_retire_module(c->session))fail(e,c?om_last_error(c->session):OM_INVALID);}
static void repeat(JNIEnv *e,jclass cls,jlong h,jint count){(void)cls;Context*c=(Context *)(intptr_t)h;if(!c||!om_set_repeat(c->session,count))fail(e,c?om_last_error(c->session):OM_INVALID);}
static jbyteArray render(JNIEnv *e,jclass cls,jlong h) {
  (void)cls;Context*c=(Context *)(intptr_t)h;if(!c){fail(e,OM_INVALID);return NULL;}
  struct { float pcm[2048]; uint32_t guard[2]; } data; data.guard[0]=0x7f123456;data.guard[1]=0x7f654321;
  size_t count=0; uint64_t start=om_get_stats(c->session)->frames; int result=om_render(c->session,1024,data.pcm,&count);
  if(data.guard[0]!=0x7f123456 || data.guard[1]!=0x7f654321){fail(e,OM_NATIVE);return NULL;}
  if(result<0){fail(e,om_last_error(c->session));return NULL;} if(!result)return NULL;
  size_t bytes=count*8; unsigned char header[16];memcpy(header,"OMR1",4);p64(header+4,start);p32(header+12,(uint32_t)count);
  jbyteArray out=(*e)->NewByteArray(e,(jsize)(16+bytes));if(!out)return NULL;
  (*e)->SetByteArrayRegion(e,out,0,16,(jbyte *)header);if(!(*e)->ExceptionCheck(e))(*e)->SetByteArrayRegion(e,out,16,(jsize)bytes,(jbyte *)data.pcm);return out;
}
static jlongArray replay(JNIEnv *e,jclass cls,jlong h,jlong frame,jlong generation) {
  (void)cls;Context*c=(Context *)(intptr_t)h;int64_t actual=0;int end=0;
  if(!c || generation<=0 || !om_replay_to(c->session,frame,(uint64_t)generation,&actual,&end)){fail(e,c?om_last_error(c->session):OM_INVALID);return NULL;}
  jlong values[2]={actual,end};jlongArray out=(*e)->NewLongArray(e,2);if(out)(*e)->SetLongArrayRegion(e,out,0,2,values);return out;
}
static void cancel(JNIEnv *e,jclass cls,jlong h){(void)e;(void)cls;Context*c=(Context *)(intptr_t)h;if(c)atomic_fetch_add(&c->generation,1);}
static void close_input(JNIEnv *e,jclass cls,jlong h){(void)cls;free_context(e,(Context *)(intptr_t)h);}
JNIEXPORT jint JNICALL JNI_OnLoad(JavaVM *vm,void *reserved) {
  (void)reserved;JNIEnv *e=NULL;if((*vm)->GetEnv(vm,(void **)&e,JNI_VERSION_1_6)!=JNI_OK)return JNI_ERR;
  jclass c=(*e)->FindClass(e,"dev/usbdac/formats/openmpt/OpenMptNativeInput");if(!c)return JNI_ERR;
  const JNINativeMethod m[]={
    {"nativePrepare","(Ldev/usbdac/formats/openmpt/OpenMptNativeIo;J)J",(void *)prepare}, {"nativeInfo","(J)[B",(void *)info},
    {"nativeActivate","(J)V",(void *)activate},{"nativeVersion","(J)Ljava/lang/String;",(void *)version},{"nativeRetire","(J)V",(void *)retire},{"nativeRepeat","(JI)V",(void *)repeat},{"nativeRender","(J)[B",(void *)render},
    {"nativeReplay","(JJJ)[J",(void *)replay},{"nativeCancel","(J)V",(void *)cancel},{"nativeClose","(J)V",(void *)close_input}
  };
  int result=(*e)->RegisterNatives(e,c,m,sizeof(m)/sizeof(m[0]));(*e)->DeleteLocalRef(e,c);return result==0?JNI_VERSION_1_6:JNI_ERR;
}
