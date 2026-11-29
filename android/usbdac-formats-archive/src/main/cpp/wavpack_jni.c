/* GPL-3.0-only. libwavpack is separately licensed in its retained archive. */
#include <jni.h>
#include <stdatomic.h>
#include <stdint.h>
#include <limits.h>
#include <stdlib.h>
#include <string.h>
#include "wavpack_bridge.h"
#if !defined(__BYTE_ORDER__) || __BYTE_ORDER__ != __ORDER_LITTLE_ENDIAN__
#error "Android WavPack PCM transport requires little-endian native words"
#endif

typedef struct Context Context;
typedef struct { Context *context; jobject object; jbyteArray scratch; jmethodID read, validate, verify; int64_t length; } Io;
struct Context { JavaVM *vm; atomic_uint_fast64_t generation; wh_bridge *bridge; Io main, correction; int has_correction, finish_attempted;
    int64_t group_start; uint32_t group_frames; int group_verified; };
static void group_observer(void *opaque,int64_t start,uint32_t frames,int verified,wh_error error) {
    Context *c=opaque; c->group_start=start; c->group_frames=frames; c->group_verified=verified && error==WH_OK;
}

static JNIEnv *env_for(Context *c) { JNIEnv *env=NULL; return (*c->vm)->GetEnv(c->vm,(void **)&env,JNI_VERSION_1_6)==JNI_OK ? env : NULL; }
static int clear_exception(JNIEnv *env) { if (!(*env)->ExceptionCheck(env)) return 0; (*env)->ExceptionClear(env); return 1; }
static void throw_reason(JNIEnv *env,wh_error error) {
    const char *reason = error==WH_CANCELLED ? "cancelled" : error==WH_SOURCE_CHANGED ? "source_changed" :
        error==WH_LIMIT ? "resource_limit" : error==WH_ASSOCIATION ? "association_mismatch" :
        error==WH_INTEGRITY ? "integrity_failure" : error==WH_MISSING_CORRECTION ? "missing_correction" :
        error==WH_IO ? "source_io" : "invalid_or_unsupported";
    jclass cls=(*env)->FindClass(env,"dev/usbdac/formats/archive/WavPackException");
    if(cls) { (*env)->ThrowNew(env,cls,reason); (*env)->DeleteLocalRef(env,cls); }
}
static int init_io(JNIEnv *env,Context *c,Io *io,jobject object,int64_t length) {
    memset(io,0,sizeof(*io)); io->context=c; io->length=length;
    io->object=(*env)->NewGlobalRef(env,object); int failed=clear_exception(env); if(!io->object || failed) return 0;
    jbyteArray local=(*env)->NewByteArray(env,65536); failed=clear_exception(env); if(!local || failed) return 0;
    io->scratch=(*env)->NewGlobalRef(env,local); (*env)->DeleteLocalRef(env,local);
    failed=clear_exception(env); if(!io->scratch || failed) return 0;
    jclass cls=(*env)->GetObjectClass(env,object); failed=clear_exception(env); if(!cls || failed) return 0;
    io->read=(*env)->GetMethodID(env,cls,"readNative","(J[BI)I");
    failed=clear_exception(env); if(!io->read || failed) { (*env)->DeleteLocalRef(env,cls); return 0; }
    io->validate=(*env)->GetMethodID(env,cls,"validateNative","()I");
    failed=clear_exception(env); if(!io->validate || failed) { (*env)->DeleteLocalRef(env,cls); return 0; }
    io->verify=(*env)->GetMethodID(env,cls,"verifyNative","([B)I");
    failed=clear_exception(env); if(!io->verify || failed) { (*env)->DeleteLocalRef(env,cls); return 0; }
    (*env)->DeleteLocalRef(env,cls); return 1;
}
static void free_io(JNIEnv *env,Io *io) {
    if(io->scratch) (*env)->DeleteGlobalRef(env,io->scratch);
    if(io->object) (*env)->DeleteGlobalRef(env,io->object);
    memset(io,0,sizeof(*io));
}
static wh_error mapped(int value) { return value>=WH_IO && value<=WH_MISSING_CORRECTION ? (wh_error)value : WH_IO; }
static int read_at(void *opaque,int64_t offset,void *buffer,int32_t count,wh_error *error) {
    Io *io=opaque; JNIEnv *env=env_for(io->context); if(!env) { *error=WH_IO; return -1; }
    jint n=(*env)->CallIntMethod(env,io->object,io->read,(jlong)offset,io->scratch,(jint)count);
    if(clear_exception(env)) { *error=WH_IO; return -1; }
    if(n<0) { *error=n==INT_MIN ? WH_IO : mapped(-n); return -1; }
    if(n<=0 || n>count || n>65536) { *error=WH_IO; return -1; }
    (*env)->GetByteArrayRegion(env,io->scratch,0,n,buffer);
    if(clear_exception(env)) { *error=WH_IO; return -1; }
    return n;
}
static int validate(void *opaque,wh_error *error) {
    Io *io=opaque; JNIEnv *env=env_for(io->context); if(!env) { *error=WH_IO; return 0; }
    jint code=(*env)->CallIntMethod(env,io->object,io->validate);
    if(clear_exception(env)) { *error=WH_IO; return 0; }
    if(code) { *error=mapped(code); return 0; } return 1;
}
static int verify_digest(wh_lease *lease,const unsigned char expected[32]) {
    Io *io=lease->io.context; JNIEnv *env=env_for(io->context); if(!env) { lease->owner->error=WH_IO; return 0; }
    jbyteArray hash=(*env)->NewByteArray(env,32); int failed=clear_exception(env); if(!hash || failed) { lease->owner->error=WH_IO; return 0; }
    (*env)->SetByteArrayRegion(env,hash,0,32,(const jbyte *)expected);
    if(clear_exception(env)) { (*env)->DeleteLocalRef(env,hash); lease->owner->error=WH_IO; return 0; }
    jint code=(*env)->CallIntMethod(env,io->object,io->verify,hash);
    if(clear_exception(env)) code=WH_IO;
    (*env)->DeleteLocalRef(env,hash);
    if(code) { lease->owner->error=mapped(code); return 0; } return 1;
}
static wh_borrowed_io borrowed(Io *io) { return (wh_borrowed_io){io,io->length,read_at,validate}; }
static void free_context(JNIEnv *env,Context *c) {
    if(!c)return; if(c->bridge)wh_bridge_close(c->bridge); free_io(env,&c->correction); free_io(env,&c->main); free(c);
}
static jlong prepare_mode(JNIEnv *env,jclass cls,jobject object,jlong length,int dsd) {
    (void)cls; if(!object || length<=0) { throw_reason(env,WH_INVALID); return 0; }
    Context *c=calloc(1,sizeof(*c)); if(!c) { throw_reason(env,WH_LIMIT); return 0; }
    (*env)->GetJavaVM(env,&c->vm); atomic_init(&c->generation,1);
    if(!init_io(env,c,&c->main,object,length)) { free_context(env,c); throw_reason(env,WH_IO); return 0; }
    wh_borrowed_io io=borrowed(&c->main); wh_error error=WH_OK;
    c->bridge=dsd ? wh_bridge_prepare_dsd_io(&io,&c->generation,1,&error) : wh_bridge_prepare_io(&io,&c->generation,1,&error);
    if(!c->bridge) { free_context(env,c); throw_reason(env,error); return 0; }
    return (jlong)(intptr_t)c;
}
static jlong native_prepare(JNIEnv *e,jclass c,jobject o,jlong n) { return prepare_mode(e,c,o,n,0); }
static jlong native_prepare_dsd(JNIEnv *e,jclass c,jobject o,jlong n) { return prepare_mode(e,c,o,n,1); }
static jboolean native_hybrid(JNIEnv *env,jclass cls,jlong handle) {
    (void)cls; Context *c=(Context *)(intptr_t)handle; int result=c?wh_bridge_prepared_hybrid(c->bridge):-1;
    if(result<0) { throw_reason(env,WH_INVALID); return JNI_FALSE; } return result?JNI_TRUE:JNI_FALSE;
}
static void native_finish(JNIEnv *env,jclass cls,jlong handle,jobject correction,jlong correction_length,jbyteArray main_hash,jbyteArray correction_hash,jboolean lossy) {
    (void)cls; Context *c=(Context *)(intptr_t)handle; if(!c) { throw_reason(env,WH_INVALID); return; }
    if(c->finish_attempted) { throw_reason(env,WH_INVALID); return; }
    c->finish_attempted=1;
    unsigned char m[32],w[32]; const unsigned char *mp=NULL,*wp=NULL; wh_borrowed_io correction_io; wh_borrowed_io *cp=NULL;
    if(main_hash) { if((*env)->GetArrayLength(env,main_hash)!=32) { throw_reason(env,WH_ASSOCIATION); return; } (*env)->GetByteArrayRegion(env,main_hash,0,32,(jbyte *)m); if(clear_exception(env)) { throw_reason(env,WH_IO); return; } mp=m; }
    if(correction_hash) { if((*env)->GetArrayLength(env,correction_hash)!=32) { throw_reason(env,WH_ASSOCIATION); return; } (*env)->GetByteArrayRegion(env,correction_hash,0,32,(jbyte *)w); if(clear_exception(env)) { throw_reason(env,WH_IO); return; } wp=w; }
    if(correction) {
        if(c->has_correction) { throw_reason(env,WH_INVALID); return; }
        if(correction_length<=0 || !init_io(env,c,&c->correction,correction,correction_length)) { free_io(env,&c->correction); throw_reason(env,WH_IO); return; }
        c->has_correction=1; correction_io=borrowed(&c->correction); cp=&correction_io;
    }
    wh_error error=WH_OK;
    if(!wh_bridge_finish_io(c->bridge,cp,mp,wp,lossy?WH_EXPLICIT_LOSSY:WH_EXACT,mp?verify_digest:NULL,&error)) { throw_reason(env,error); return; }
    wh_bridge_set_observer(c->bridge,group_observer,c);
}
static void put32(unsigned char *p,uint32_t value) { for(int i=0;i<4;i++)p[i]=(unsigned char)(value>>(8*i)); }
static void put64(unsigned char *p,uint64_t value) { for(int i=0;i<8;i++)p[i]=(unsigned char)(value>>(8*i)); }
static jbyteArray native_descriptor(JNIEnv *env,jclass cls,jlong handle) {
    (void)cls; Context *c=(Context *)(intptr_t)handle; const wh_format *f=c?wh_bridge_format(c->bridge):NULL;
    if(!f) { throw_reason(env,WH_INVALID); return NULL; }
    unsigned char out[40]; memcpy(out,"WVD2",4); put32(out+4,f->rate); put32(out+8,f->channels); put32(out+12,f->bits);
    put32(out+16,f->float_data); put32(out+20,(uint32_t)f->float_norm_exp); put64(out+24,(uint64_t)f->total_frames);
    put32(out+32,(uint32_t)f->mode); memcpy(out+36,f->identities,3); out[39]=0;
    jbyteArray result=(*env)->NewByteArray(env,40); if(result) (*env)->SetByteArrayRegion(env,result,0,40,(const jbyte *)out); return result;
}
static jlong native_dsd_valid_bits(JNIEnv *env,jclass cls,jlong handle) {
    (void)cls; Context *c=(Context *)(intptr_t)handle; const wh_format *f=c?wh_bridge_format(c->bridge):NULL;
    if (!f || f->dsd_valid_bits<=0) { throw_reason(env,WH_INVALID); return 0; }
    return (jlong)f->dsd_valid_bits;
}
static jbyteArray native_next(JNIEnv *env,jclass cls,jlong handle) {
    (void)cls; Context *c=(Context *)(intptr_t)handle; if(!c) { throw_reason(env,WH_INVALID); return NULL; }
    const int32_t *samples=NULL; uint32_t frames=0; int64_t start=0; int status=wh_bridge_next(c->bridge,&samples,&frames,&start);
    if(status<0) { throw_reason(env,wh_bridge_error(c->bridge)); return NULL; } if(!status) return NULL;
    const wh_format *f=wh_bridge_format(c->bridge); size_t bytes=(size_t)frames*f->channels*4;
    if(bytes>65536 || start<0 || !frames) { throw_reason(env,WH_INVALID); return NULL; }
    if(!c->group_verified || c->group_start<0 || start<c->group_start || frames>c->group_frames ||
        start-c->group_start>(int64_t)c->group_frames-frames) { throw_reason(env,WH_INTEGRITY); return NULL; }
    unsigned char header[40]; memcpy(header,"WVB2",4); put64(header+4,(uint64_t)start); put32(header+12,frames); put32(header+16,f->float_data); put32(header+20,(uint32_t)bytes);
    put64(header+24,(uint64_t)c->group_start); put32(header+32,c->group_frames); put32(header+36,1);
    jbyteArray result=(*env)->NewByteArray(env,(jsize)(40+bytes)); if(!result)return NULL;
    (*env)->SetByteArrayRegion(env,result,0,40,(const jbyte *)header);
    if(!(*env)->ExceptionCheck(env)) (*env)->SetByteArrayRegion(env,result,40,(jsize)bytes,(const jbyte *)samples);
    return result;
}
static void native_seek(JNIEnv *env,jclass cls,jlong handle,jlong frame,jlong epoch) {
    (void)cls; Context *c=(Context *)(intptr_t)handle;
    if(!c || epoch<1 || !wh_bridge_seek(c->bridge,frame,(uint64_t)epoch)) throw_reason(env,c?wh_bridge_error(c->bridge):WH_INVALID);
}
static void native_cancel(JNIEnv *env,jclass cls,jlong handle) { (void)env;(void)cls; Context *c=(Context *)(intptr_t)handle; if(c && c->bridge)wh_bridge_cancel(c->bridge); }
static void native_close(JNIEnv *env,jclass cls,jlong handle) { (void)cls; free_context(env,(Context *)(intptr_t)handle); }
JNIEXPORT jint JNICALL JNI_OnLoad(JavaVM *vm,void *reserved) {
    (void)reserved; JNIEnv *env=NULL; if((*vm)->GetEnv(vm,(void **)&env,JNI_VERSION_1_6)!=JNI_OK)return JNI_ERR;
    jclass cls=(*env)->FindClass(env,"dev/usbdac/formats/archive/WavPackNativeInput"); if(!cls)return JNI_ERR;
    const JNINativeMethod methods[]={
        {"nativePrepare","(Ldev/usbdac/formats/archive/WavPackNativeIo;J)J",(void *)native_prepare},
        {"nativePrepareDsd","(Ldev/usbdac/formats/archive/WavPackNativeIo;J)J",(void *)native_prepare_dsd},
        {"nativeHybrid","(J)Z",(void *)native_hybrid},
        {"nativeFinish","(JLdev/usbdac/formats/archive/WavPackNativeIo;J[B[BZ)V",(void *)native_finish},
        {"nativeDescriptor","(J)[B",(void *)native_descriptor}, {"nativeDsdValidBits","(J)J",(void *)native_dsd_valid_bits}, {"nativeNext","(J)[B",(void *)native_next},
        {"nativeSeek","(JJJ)V",(void *)native_seek}, {"nativeCancel","(J)V",(void *)native_cancel}, {"nativeClose","(J)V",(void *)native_close}
    };
    int status=(*env)->RegisterNatives(env,cls,methods,sizeof(methods)/sizeof(methods[0])); (*env)->DeleteLocalRef(env,cls);
    return status==0?JNI_VERSION_1_6:JNI_ERR;
}
