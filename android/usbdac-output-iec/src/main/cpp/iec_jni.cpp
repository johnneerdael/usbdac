// SPDX-License-Identifier: GPL-3.0-only
#include <jni.h>
#include "iec_packer.hpp"
#include <new>
#include <vector>
#include <string>
using namespace usbdac::iec;
namespace {
Packer* session(jlong h) { return reinterpret_cast<Packer*>(static_cast<std::uintptr_t>(h)); }
std::string str(JNIEnv* env,jstring value) {
  if (!value) return {};
  const char* p=env->GetStringUTFChars(value,nullptr); if(!p) return {};
  try { std::string result(p); env->ReleaseStringUTFChars(value,p); return result; }
  catch(...) { env->ReleaseStringUTFChars(value,p); throw; }
}
}
extern "C" JNIEXPORT jlong JNICALL Java_dev_usbdac_player_iec_IecNative_create(JNIEnv*,jobject,jlong generation) {
  if(generation<0) return 0;
  try { return static_cast<jlong>(reinterpret_cast<std::uintptr_t>(new Packer(static_cast<std::uint64_t>(generation)))); }
  catch(...) { return 0; }
}
extern "C" JNIEXPORT jint JNICALL Java_dev_usbdac_player_iec_IecNative_offer(JNIEnv* env,jobject,jlong handle,jlong generation,jint codec,
    jbyteArray bytes,jlong auId,jlong ptsUs,jstring occurrence,jstring track,jlong revision) {
  auto* p=session(handle); if(!p || !bytes || generation<0 || auId<0 || ptsUs<0 || revision<0 || (codec!=0 && codec!=1)) return -1;
  const auto n=env->GetArrayLength(bytes); if(n<0 || n>24568) return -1;
  try {
    std::vector<std::uint8_t> data(static_cast<std::size_t>(n)); env->GetByteArrayRegion(bytes,0,n,reinterpret_cast<jbyte*>(data.data()));
    if(env->ExceptionCheck()) return -1;
    AdmittedCodedAu au{codec==0?Codec::Ac3:Codec::Eac3,str(env,occurrence),str(env,track),static_cast<std::uint64_t>(revision),
      static_cast<std::uint64_t>(generation),static_cast<std::uint64_t>(auId),{static_cast<std::int64_t>(ptsUs),1000000},48000,1536,
      true,true,true,Signaling::BaseConfirmed,"android-bounded-bsi-no-addbsi",std::move(data)};
    return static_cast<jint>(p->offer(au));
  } catch(...) { return -1; }
}
extern "C" JNIEXPORT jbyteArray JNICALL Java_dev_usbdac_player_iec_IecNative_pollBytes(JNIEnv* env,jobject,jlong handle) {
  auto* p=session(handle); if(!p) return nullptr; const auto* burst=p->poll(); if(!burst) return nullptr;
  const auto n=static_cast<jsize>(burst->bytes.size()); auto result=env->NewByteArray(n); if(result) env->SetByteArrayRegion(result,0,n,reinterpret_cast<const jbyte*>(burst->bytes.data())); return result;
}
extern "C" JNIEXPORT jlongArray JNICALL Java_dev_usbdac_player_iec_IecNative_pollMeta(JNIEnv* env,jobject,jlong handle) {
  auto* p=session(handle); if(!p) return nullptr; const auto* b=p->poll(); if(!b || b->source.size()!=1) return nullptr;
  const jlong values[]={static_cast<jlong>(b->generation),static_cast<jlong>(b->id),static_cast<jlong>(b->source[0].id),
    static_cast<jlong>(b->source[0].bytes),static_cast<jlong>(b->start_pts.numerator),static_cast<jlong>(b->start_pts.denominator)};
  auto result=env->NewLongArray(6); if(result) env->SetLongArrayRegion(result,0,6,values); return result;
}
extern "C" JNIEXPORT jint JNICALL Java_dev_usbdac_player_iec_IecNative_ack(JNIEnv*,jobject,jlong handle,jlong generation,jlong burst) {
  auto* p=session(handle); if(!p || generation<0 || burst<0) return -1; return static_cast<jint>(p->ack(generation,burst));
}
extern "C" JNIEXPORT jint JNICALL Java_dev_usbdac_player_iec_IecNative_finish(JNIEnv*,jobject,jlong handle) {
  auto* p=session(handle); return p?static_cast<jint>(p->finishComplete()):-1;
}
extern "C" JNIEXPORT void JNICALL Java_dev_usbdac_player_iec_IecNative_close(JNIEnv*,jobject,jlong handle) { delete session(handle); }
