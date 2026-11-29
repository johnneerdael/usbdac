#include "sid_session.h"
#include <jni.h>
#include <cstdint>
namespace {
struct Input { JNIEnv *env; jobject io; jbyteArray scratch; jmethodID read,validate,cancelled; };
bool clear(JNIEnv *e) { if(!e->ExceptionCheck())return false;e->ExceptionClear();return true; }
int64_t read_at(void *p,uint64_t offset,void *out,size_t count) { auto *i=static_cast<Input*>(p);jint n=i->env->CallIntMethod(i->io,i->read,jlong(offset),i->scratch,jint(count));if(clear(i->env)||n<=0||size_t(n)>count)return -1;i->env->GetByteArrayRegion(i->scratch,0,n,static_cast<jbyte*>(out));return clear(i->env)?-1:n; }
int validate(void *p) {auto *i=static_cast<Input*>(p);jint n=i->env->CallIntMethod(i->io,i->validate);return clear(i->env)?2:n;}
int cancelled(void *p) {auto *i=static_cast<Input*>(p);jboolean b=i->env->CallBooleanMethod(i->io,i->cancelled);return clear(i->env)?1:b;}
void fail(JNIEnv *e,sid_status status) {jclass c=e->FindClass("java/lang/IllegalStateException");if(c){e->ThrowNew(c,sid_status_name(status));e->DeleteLocalRef(c);}}
sid_session *ptr(jlong h) {return reinterpret_cast<sid_session*>(static_cast<intptr_t>(h));}
jlong prepare(JNIEnv *e,jclass,jobject io,jlong length,jlong interval,jboolean attested) {
 if(!io||length<=0||interval<=0){fail(e,SID_BAD_ARGUMENT);return 0;}
 jclass c=e->GetObjectClass(io);if(!c)return 0;
 Input i{e,io,nullptr,e->GetMethodID(c,"readNative","(J[BI)I"),e->GetMethodID(c,"validateNative","()I"),e->GetMethodID(c,"cancelledNative","()Z")};e->DeleteLocalRef(c);
 if(clear(e)||!i.read||!i.validate||!i.cancelled){fail(e,SID_SOURCE_IO);return 0;}
 i.scratch=e->NewByteArray(65536);if(!i.scratch)return 0;
 sid_source source{&i,uint64_t(length),read_at,validate,cancelled,attested?1:0};sid_session *s=nullptr;sid_status result=sid_open(&source,uint64_t(interval),&s);e->DeleteLocalRef(i.scratch);
 if(result!=SID_OK){fail(e,result);return 0;}return jlong(reinterpret_cast<intptr_t>(s));
}
jlong prepare_with_roms(JNIEnv *e,jclass,jobject io,jlong length,jlong interval,jbyteArray kernal,jbyteArray basic,jbyteArray character) {
 if(!io||length<=0||interval<=0||!kernal||!basic||!character || e->GetArrayLength(kernal)!=8192 || e->GetArrayLength(basic)!=8192 || e->GetArrayLength(character)!=4096){fail(e,SID_NEEDS_ASSET);return 0;}
 uint8_t k[8192],b[8192],crom[4096];
 e->GetByteArrayRegion(kernal,0,8192,reinterpret_cast<jbyte*>(k));if(e->ExceptionCheck())return 0;
 e->GetByteArrayRegion(basic,0,8192,reinterpret_cast<jbyte*>(b));if(e->ExceptionCheck())return 0;
 e->GetByteArrayRegion(character,0,4096,reinterpret_cast<jbyte*>(crom));if(e->ExceptionCheck())return 0;
 jclass c=e->GetObjectClass(io);if(!c)return 0;
 Input i{e,io,nullptr,e->GetMethodID(c,"readNative","(J[BI)I"),e->GetMethodID(c,"validateNative","()I"),e->GetMethodID(c,"cancelledNative","()Z")};e->DeleteLocalRef(c);
 if(clear(e)||!i.read||!i.validate||!i.cancelled){fail(e,SID_SOURCE_IO);return 0;}
 i.scratch=e->NewByteArray(65536);if(!i.scratch)return 0;
 sid_source source{&i,uint64_t(length),read_at,validate,cancelled,0};sid_roms roms{k,sizeof(k),b,sizeof(b),crom,sizeof(crom)};
 sid_session *s=nullptr;sid_status result=sid_open_with_roms(&source,&roms,uint64_t(interval),&s);e->DeleteLocalRef(i.scratch);
 if(result!=SID_OK){fail(e,result);return 0;}return jlong(reinterpret_cast<intptr_t>(s));
}
jlongArray info(JNIEnv *e,jclass,jlong h) {sid_info i{};sid_status s=sid_inspect(ptr(h),&i);if(s!=SID_OK){fail(e,s);return nullptr;}jlong values[]={i.songs,i.selected_song,i.installed_sids,jlong(i.frame),jlong(i.generated),jlong(i.discarded),jlong(i.cycles),jlong(i.interval),jlong(i.epoch)};jlongArray a=e->NewLongArray(9);if(a)e->SetLongArrayRegion(a,0,9,values);return a;}
jbyteArray hash(JNIEnv *e,jclass,jlong h) {sid_info i{};sid_status s=sid_inspect(ptr(h),&i);if(s!=SID_OK){fail(e,s);return nullptr;}jbyteArray a=e->NewByteArray(32);if(a)e->SetByteArrayRegion(a,0,32,reinterpret_cast<const jbyte*>(i.source_sha256));return a;}
jbyteArray regs(JNIEnv *e,jclass,jlong h) {uint8_t b[32];sid_status s=sid_registers(ptr(h),b);if(s!=SID_OK){fail(e,s);return nullptr;}jbyteArray a=e->NewByteArray(32);if(a)e->SetByteArrayRegion(a,0,32,reinterpret_cast<const jbyte*>(b));return a;}
jshortArray render(JNIEnv *e,jclass,jlong h,jint frames) {const int16_t *data=nullptr;size_t n=0;sid_status s=frames<=0?SID_BAD_ARGUMENT:sid_render(ptr(h),size_t(frames),&data,&n);if(s==SID_INTERVAL_END)return nullptr;if(s!=SID_OK){fail(e,s);return nullptr;}jshortArray a=e->NewShortArray(jsize(n*2));if(a)e->SetShortArrayRegion(a,0,jsize(n*2),reinterpret_cast<const jshort*>(data));return a;}
void consume(JNIEnv *e,jclass,jlong h,jint n) {sid_status s=n<0?SID_BAD_ARGUMENT:sid_consume(ptr(h),size_t(n));if(s!=SID_OK)fail(e,s);}
void select(JNIEnv *e,jclass,jlong h,jint n,jlong epoch) {sid_status s=n<=0||epoch<=0?SID_BAD_ARGUMENT:sid_select(ptr(h),uint32_t(n),uint64_t(epoch));if(s!=SID_OK)fail(e,s);}
void seek(JNIEnv *e,jclass,jlong h,jlong frame,jlong epoch) {sid_status s=frame<0||epoch<=0?SID_BAD_ARGUMENT:sid_seek(ptr(h),uint64_t(frame),uint64_t(epoch));if(s!=SID_OK)fail(e,s);}
void request_epoch(JNIEnv *,jclass,jlong h,jlong epoch) {if(epoch>0)sid_request_epoch(ptr(h),uint64_t(epoch));}
void cancel(JNIEnv *,jclass,jlong h) {sid_cancel(ptr(h));} void close(JNIEnv *e,jclass,jlong h) {sid_status s=sid_close(ptr(h));if(s!=SID_OK)fail(e,s); }
}
extern "C" JNIEXPORT jint JNICALL JNI_OnLoad(JavaVM *vm,void *) {JNIEnv *e=nullptr;if(vm->GetEnv(reinterpret_cast<void**>(&e),JNI_VERSION_1_6)!=JNI_OK)return JNI_ERR;jclass c=e->FindClass("dev/usbdac/formats/sid/SidNativeInput");if(!c)return JNI_ERR;
 const JNINativeMethod m[]={
 {const_cast<char*>("nativePrepare"),const_cast<char*>("(Ldev/usbdac/formats/sid/SidNativeIo;JJZ)J"),reinterpret_cast<void*>(prepare)},
 {const_cast<char*>("nativePrepareWithRoms"),const_cast<char*>("(Ldev/usbdac/formats/sid/SidNativeIo;JJ[B[B[B)J"),reinterpret_cast<void*>(prepare_with_roms)},
 {const_cast<char*>("nativeInfo"),const_cast<char*>("(J)[J"),reinterpret_cast<void*>(info)},
 {const_cast<char*>("nativeHash"),const_cast<char*>("(J)[B"),reinterpret_cast<void*>(hash)},
 {const_cast<char*>("nativeRegisters"),const_cast<char*>("(J)[B"),reinterpret_cast<void*>(regs)},
 {const_cast<char*>("nativeRender"),const_cast<char*>("(JI)[S"),reinterpret_cast<void*>(render)},
 {const_cast<char*>("nativeConsume"),const_cast<char*>("(JI)V"),reinterpret_cast<void*>(consume)},
 {const_cast<char*>("nativeSelect"),const_cast<char*>("(JIJ)V"),reinterpret_cast<void*>(select)},
 {const_cast<char*>("nativeSeek"),const_cast<char*>("(JJJ)V"),reinterpret_cast<void*>(seek)},
 {const_cast<char*>("nativeRequestEpoch"),const_cast<char*>("(JJ)V"),reinterpret_cast<void*>(request_epoch)},
 {const_cast<char*>("nativeCancel"),const_cast<char*>("(J)V"),reinterpret_cast<void*>(cancel)},
 {const_cast<char*>("nativeClose"),const_cast<char*>("(J)V"),reinterpret_cast<void*>(close)}};
 jint result=e->RegisterNatives(c,m,sizeof(m)/sizeof(m[0]));e->DeleteLocalRef(c);return result==0?JNI_VERSION_1_6:JNI_ERR; }
