/* SPDX-License-Identifier: GPL-3.0-only */
#define _POSIX_C_SOURCE 200809L
#define _FILE_OFFSET_BITS 64
#include <jni.h>
#include <stdint.h>
#include <stdlib.h>
#include <stdatomic.h>
#include <sys/stat.h>
#include <sys/resource.h>
#ifdef USBDAC_SESSION_PROBES
#include <time.h>
#include <errno.h>
#endif
#include "fluid_session.h"
#include "smf0.h"

typedef struct { atomic_uint_fast64_t generation; fluid_session *session; uint64_t discarded; int cleanup_attempted, cleanup_ok, voices_before;
#ifdef USBDAC_SESSION_PROBES
    atomic_int retire_delay_ms;
#endif
} context;
static atomic_flag residency = ATOMIC_FLAG_INIT;
static context *ctx(jlong v) { return (context *)(uintptr_t)v; }
static jlong new_context(JNIEnv *env, jclass type) {
    (void)env; (void)type;
    if (atomic_flag_test_and_set(&residency)) return -1;
    context *c = calloc(1, sizeof(*c));
    if (!c) atomic_flag_clear(&residency);
    if (c) {
        atomic_init(&c->generation, 1);
#ifdef USBDAC_SESSION_PROBES
        atomic_init(&c->retire_delay_ms, 0);
#endif
    }
    return (jlong)(uintptr_t)c;
}
static jboolean resource_ok(JNIEnv *env, jclass type) {
    (void)env; (void)type; struct rusage usage;
    return !getrusage(RUSAGE_SELF,&usage) && usage.ru_maxrss >= 0 && (uint64_t)usage.ru_maxrss <= UINT64_C(768) * 1024;
}
static jlongArray identity(JNIEnv *env, jclass type, jint fd) {
    (void)type; struct stat s;
    if (fstat(fd, &s) || !S_ISREG(s.st_mode)) return NULL;
    jlong values[] = {(jlong)s.st_dev, (jlong)s.st_ino, (jlong)s.st_size,
        (jlong)s.st_mtim.tv_sec, (jlong)s.st_mtim.tv_nsec,
        (jlong)s.st_ctim.tv_sec, (jlong)s.st_ctim.tv_nsec};
    jlongArray a = (*env)->NewLongArray(env, 7);
    if (a) (*env)->SetLongArrayRegion(env, a, 0, 7, values);
    return a;
}
static jint prepare(JNIEnv *env, jclass type, jlong handle, jint fd, jlong base,
                    jlong length, jlongArray snapshot, jbyteArray midi, jlong lease) {
    (void)type; context *c = ctx(handle);
    if (!c || c->session || !snapshot || (*env)->GetArrayLength(env,snapshot) != 7 || !midi) return 0;
    jsize size = (*env)->GetArrayLength(env,midi);
    if (size < 0 || size > 1048576) return 0;
    jlong values[7]; (*env)->GetLongArrayRegion(env,snapshot,0,7,values);
    if ((*env)->ExceptionCheck(env)) return 0;
    struct stat s = {0}; s.st_dev = (dev_t)values[0]; s.st_ino = (ino_t)values[1]; s.st_size = (off_t)values[2];
    s.st_mtim.tv_sec = values[3]; s.st_mtim.tv_nsec = values[4]; s.st_ctim.tv_sec = values[5]; s.st_ctim.tv_nsec = values[6];
    jbyte *bytes = (*env)->GetByteArrayElements(env,midi,NULL);
    if (!bytes) return 0;
    int ok = fluid_session_create(&c->session,fd,base,length,&s,&c->generation,1,(uint64_t)lease,(const uint8_t *)bytes,(size_t)size);
    (*env)->ReleaseByteArrayElements(env,midi,bytes,JNI_ABORT);
    return ok;
}
static jfloatArray pull(JNIEnv *env, jclass type, jlong handle) {
    (void)type; context *c = ctx(handle); const float *block = NULL;
    if (!c || !c->session) return NULL;
    int frames = fluid_session_pull(c->session, &block);
    if (frames < 0) return NULL;
    jfloatArray result = (*env)->NewFloatArray(env, frames * 2);
    if (result && frames) (*env)->SetFloatArrayRegion(env,result,0,frames*2,block);
    return result;
}
static jboolean ack(JNIEnv *env, jclass type, jlong handle, jint frames) {
    (void)env; (void)type; context *c = ctx(handle);
    return c && c->session && frames >= 0 && fluid_session_ack(c->session,(unsigned)frames);
}
static jlong emitted(JNIEnv *env, jclass type, jlong handle) {
    (void)env; (void)type; context *c = ctx(handle); return c && c->session ? (jlong)fluid_session_emitted(c->session) : 0;
}
static jlongArray timeline(JNIEnv *env, jclass type, jlong handle) {
    (void)type; context *c = ctx(handle); if (!c || !c->session) return NULL;
    uint64_t raw[4]; fluid_session_timeline(c->session,raw);
    jlong values[] = {(jlong)raw[0],(jlong)raw[1],(jlong)raw[2],(jlong)raw[3]};
    jlongArray out = (*env)->NewLongArray(env,4);
    if (out) (*env)->SetLongArrayRegion(env,out,0,4,values);
    return out;
}
/* Structural score inspection: no synth, soundfont, residency or asset open. */
static jlongArray inspect_score(JNIEnv *env, jclass type, jbyteArray midi) {
    (void)type;
    if (!midi) return NULL;
    jsize n=(*env)->GetArrayLength(env,midi);
    if(n<22 || n>1048576) return NULL;
    uint8_t *bytes=malloc((size_t)n);if(!bytes)return NULL;
    (*env)->GetByteArrayRegion(env,midi,0,n,(jbyte *)bytes);
    if((*env)->ExceptionCheck(env)){free(bytes);return NULL;}
    atomic_uint_fast64_t generation;atomic_init(&generation,1);smf_score score={0};
    int ok=smf0_parse(bytes,(size_t)n,64,&generation,1,&score);free(bytes);
    if(ok) for(size_t i=0;i<score.count;i++) {
        int kind=score.events[i].status&0xf0;
        if(kind!=0x80&&kind!=0x90&&kind!=0xa0&&kind!=0xb0&&kind!=0xc0&&kind!=0xd0&&kind!=0xe0){ok=0;break;}
    }
    if(!ok || score.final_frame>INT64_MAX-64-96000){smf0_free(&score);return NULL;}
    uint64_t end=((score.final_frame+63)/64)*64+96000;
    uint64_t last=score.count?score.events[score.count-1].effective:0;
    jlong values[]={(jlong)score.ppqn,(jlong)score.count,(jlong)score.final_frame,(jlong)last,(jlong)end};
    smf0_free(&score);
    jlongArray result=(*env)->NewLongArray(env,5);
    if(result)(*env)->SetLongArrayRegion(env,result,0,5,values);
    return result;
}
static jlongArray retirement_info(JNIEnv *env, jclass type, jlong handle) {
    (void)type; context *c = ctx(handle); if (!c || c->session || !c->cleanup_attempted) return NULL;
    jlong values[] = {(jlong)c->discarded,(jlong)c->voices_before,(jlong)c->cleanup_ok};
    jlongArray out = (*env)->NewLongArray(env,3);
    if (out) (*env)->SetLongArrayRegion(env,out,0,3,values);
    return out;
}
static jboolean resource_limit(JNIEnv *env, jclass type, jlong handle) { (void)env; (void)type; context *c = ctx(handle); return c && c->session && fluid_session_resource_limit(c->session); }
static void cancel(JNIEnv *env, jclass type, jlong handle) { (void)env; (void)type; context *c = ctx(handle); if (c) atomic_fetch_add(&c->generation, 1); }
#ifdef USBDAC_SESSION_PROBES
static jlongArray owner_stats(JNIEnv *env, jclass type, jlong handle) {
    (void)type; context *c = ctx(handle);
    const sf2_borrowed *o = c && c->session ? fluid_session_owner_stats(c->session) : NULL;
    if (!o) return NULL;
    jlong stats[] = {(jlong)o->staging_peak,(jlong)o->operations,(jlong)o->bytes,(jlong)o->handles,(jlong)o->staging,(jlong)o->load_ns};
    jlongArray result = (*env)->NewLongArray(env,6);
    if (result) (*env)->SetLongArrayRegion(env,result,0,6,stats);
    return result;
}
static jlongArray event_trace(JNIEnv *env, jclass type, jlong handle) {
    (void)type; context *c = ctx(handle);
    if (!c || !c->session) return NULL;
    size_t events = fluid_session_dispatched(c->session), count = events * 7;
    jlong *values = calloc(count ? count : 1,sizeof(*values));
    if (!values) return NULL;
    for (size_t i=0;i<events;i++) {
        const smf_event *e = fluid_session_event_at(c->session,i);
        values[i*7]=(jlong)e->tick; values[i*7+1]=(jlong)e->numerator;
        values[i*7+2]=(jlong)e->denominator; values[i*7+3]=(jlong)e->desired;
        values[i*7+4]=(jlong)e->effective; values[i*7+5]=(jlong)(e->status | (e->a<<8) | (e->b<<16));
        values[i*7+6]=(jlong)fluid_session_event_frame(c->session,i);
    }
    jlongArray out = (*env)->NewLongArray(env,(jsize)count);
    if (out && count) (*env)->SetLongArrayRegion(env,out,0,(jsize)count,values);
    free(values); return out;
}
static void delay_retirement(JNIEnv *env, jclass type, jlong handle, jint millis) {
    (void)env; (void)type; context *c = ctx(handle);
    if (c && millis >= 0 && millis <= 1000) atomic_store(&c->retire_delay_ms,millis);
}
#endif
static jboolean retire(JNIEnv *env, jclass type, jlong handle) {
    (void)env; (void)type; context *c = ctx(handle);
    if (!c) return JNI_TRUE;
#ifdef USBDAC_SESSION_PROBES
    int delay = atomic_exchange(&c->retire_delay_ms,0);
    struct timespec pause = {delay / 1000, (delay % 1000) * 1000000L};
    while (nanosleep(&pause,&pause) && errno == EINTR) {}
#endif
    if (!c->cleanup_attempted) {
        c->cleanup_attempted = 1;
        c->cleanup_ok = fluid_session_retire_voices(c->session,&c->discarded,&c->voices_before);
    }
    if (c->session && !fluid_session_destroy(c->session)) return JNI_FALSE;
    c->session = NULL;
    return JNI_TRUE;
}
static jboolean release_context(JNIEnv *env, jclass type, jlong handle) {
    (void)env; (void)type; context *c = ctx(handle);
    if (!c || c->session) return JNI_FALSE;
    free(c); atomic_flag_clear(&residency); return JNI_TRUE;
}
static JNINativeMethod methods[] = {
    {"newContext", "()J", (void *)new_context},
    {"identity", "(I)[J", (void *)identity},
    {"resourceOk", "()Z", (void *)resource_ok},
    {"prepare", "(JIJJ[J[BJ)I", (void *)prepare},
    {"pull", "(J)[F", (void *)pull},
    {"ack", "(JI)Z", (void *)ack},
    {"emitted", "(J)J", (void *)emitted},
    {"timeline", "(J)[J", (void *)timeline},
    {"inspectScore", "([B)[J", (void *)inspect_score},
    {"retirementInfo", "(J)[J", (void *)retirement_info},
    {"resourceLimit", "(J)Z", (void *)resource_limit},
    {"cancel", "(J)V", (void *)cancel},
    {"retire", "(J)Z", (void *)retire},
    {"releaseContext", "(J)Z", (void *)release_context}
};
JNIEXPORT jint JNICALL JNI_OnLoad(JavaVM *vm, void *reserved) {
    (void)reserved; JNIEnv *env = NULL;
    if ((*vm)->GetEnv(vm,(void **)&env,JNI_VERSION_1_6) != JNI_OK) return JNI_ERR;
    jclass klass = (*env)->FindClass(env,"dev/usbdac/formats/fluidsynth/FluidSynthNativeInput");
    if (!klass || (*env)->RegisterNatives(env,klass,methods,(jint)(sizeof(methods)/sizeof(methods[0])))) return JNI_ERR;
#ifdef USBDAC_SESSION_PROBES
    jclass debug = (*env)->FindClass(env,"dev/usbdac/formats/fluidsynth/FluidSynthDebug");
    JNINativeMethod debug_methods[] = {{"delayRetirement", "(JI)V", (void *)delay_retirement}, {"eventTrace", "(J)[J", (void *)event_trace}, {"ownerStats", "(J)[J", (void *)owner_stats}};
    if (!debug || (*env)->RegisterNatives(env,debug,debug_methods,3)) return JNI_ERR;
#endif
    return JNI_VERSION_1_6;
}
