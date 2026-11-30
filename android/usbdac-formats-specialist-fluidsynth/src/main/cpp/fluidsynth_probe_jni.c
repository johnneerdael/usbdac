/* SPDX-License-Identifier: GPL-3.0-only. Instrumentation-only probe. */
#define _POSIX_C_SOURCE 200809L
#define _FILE_OFFSET_BITS 64
#include <jni.h>
#include <sys/stat.h>
#include <stdlib.h>
#include <stdatomic.h>
#include "smf0.h"
#include "sf2_borrowed.h"
int fluid_probe_canary(int fd, int64_t base, int64_t length);
static jlongArray parse(JNIEnv *env, jclass type, jbyteArray input) {
    (void)type;
    if (!input) return NULL;
    jsize n = (*env)->GetArrayLength(env,input);
    if (n < 0 || n > 1048576) return NULL;
    jbyte *bytes = (*env)->GetByteArrayElements(env,input,NULL);
    if (!bytes) return NULL;
    atomic_uint_fast64_t epoch; atomic_init(&epoch,1);
    smf_score score = {0};
    int ok = smf0_parse((const uint8_t *)bytes,(size_t)n,64,&epoch,1,&score);
    (*env)->ReleaseByteArrayElements(env,input,bytes,JNI_ABORT);
    if (!ok) return NULL;
    size_t count = score.count * 6;
    jlong *values = calloc(count ? count : 1,sizeof(*values));
    if (!values) { smf0_free(&score); return NULL; }
    for (size_t i=0;i<score.count;i++) {
        smf_event *e = &score.events[i];
        values[i*6]=(jlong)e->tick; values[i*6+1]=(jlong)e->numerator;
        values[i*6+2]=(jlong)e->denominator; values[i*6+3]=(jlong)e->desired;
        values[i*6+4]=(jlong)e->effective; values[i*6+5]=(jlong)(e->status | (e->a<<8) | (e->b<<16));
    }
    jlongArray result = (*env)->NewLongArray(env,(jsize)count);
    if (result && count) (*env)->SetLongArrayRegion(env,result,0,(jsize)count,values);
    free(values); smf0_free(&score); return result;
}
static jint canary(JNIEnv *env, jclass type, jint fd, jlong base, jlong length) {
    (void)env; (void)type; return fluid_probe_canary(fd,base,length);
}
static jint probe(JNIEnv *env, jclass type, jint fd, jlong base, jlong length) {
    (void)env; (void)type;
    struct stat s;
    if (fstat(fd,&s)) return 0;
    return sf2_borrowed_probe(fd,base,length,&s);
}
JNIEXPORT jint JNICALL JNI_OnLoad(JavaVM *vm, void *reserved) {
    (void)reserved; JNIEnv *env = NULL;
    if ((*vm)->GetEnv(vm,(void **)&env,JNI_VERSION_1_6) != JNI_OK) return JNI_ERR;
#ifdef USBDAC_STOCK_PROBE
    jclass klass = (*env)->FindClass(env,"dev/usbdac/formats/fluidsynth/FluidSynthStockProbe");
#else
    jclass klass = (*env)->FindClass(env,"dev/usbdac/formats/fluidsynth/FluidSynthProbe");
#endif
    if (!klass) return JNI_ERR;
    JNINativeMethod methods[] = {{"probe", "(IJJ)I", (void *)probe}, {"canary", "(IJJ)I", (void *)canary}, {"parse", "([B)[J", (void *)parse}};
    return (*env)->RegisterNatives(env,klass,methods,3) ? JNI_ERR : JNI_VERSION_1_6;
}
