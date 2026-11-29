/* SPDX-License-Identifier: GPL-3.0-only */
#include <jni.h>
#include <stdint.h>
#include <stdatomic.h>
#include <stdlib.h>
#include <string.h>
#include "dsf_host.h"

typedef struct {
    JavaVM *vm;
    jobject source;
    jbyteArray scratch;
    jmethodID read, validate;
    atomic_uint_fast64_t generation;
    dsf_host *host;
} DsfJni;

static JNIEnv *env_for(DsfJni *c) {
    JNIEnv *env = NULL;
    return (*c->vm)->GetEnv(c->vm, (void **)&env, JNI_VERSION_1_6) == JNI_OK ? env : NULL;
}
static int clear_exception(JNIEnv *env) {
    if (!(*env)->ExceptionCheck(env)) return 0;
    (*env)->ExceptionClear(env); return 1;
}
static dsf_error mapped(int code) {
    return code >= DSF_INVALID && code <= DSF_LAYOUT ? (dsf_error)code : DSF_IO;
}
static int read_at(void *opaque, uint64_t pos, uint8_t *buffer, int count) {
    DsfJni *c = opaque; JNIEnv *env = env_for(c);
    if (!env || pos > INT64_MAX || count < 1 || count > 65536) return -DSF_IO;
    jint n = (*env)->CallIntMethod(env, c->source, c->read, (jlong)pos, c->scratch, (jint)count);
    if (clear_exception(env)) return -DSF_IO;
    if (n < 0) return n >= -(jint)DSF_LAYOUT ? -(int)mapped(-(int)n) : -DSF_IO;
    if (!n || n > count) return -DSF_IO;
    (*env)->GetByteArrayRegion(env, c->scratch, 0, n, (jbyte *)buffer);
    if (clear_exception(env)) return -DSF_IO;
    return n;
}
static dsf_error validate(void *opaque) {
    DsfJni *c = opaque; JNIEnv *env = env_for(c);
    if (!env) return DSF_IO;
    jint code = (*env)->CallIntMethod(env, c->source, c->validate);
    if (clear_exception(env)) return DSF_IO;
    return code ? mapped(code) : DSF_OK;
}
static void throw_error(JNIEnv *env, dsf_error error) {
    const char *reason = error == DSF_CANCELLED ? "cancelled" : error == DSF_CHANGED ? "source_changed" :
        error == DSF_LIMIT ? "profile_limit" : error == DSF_IO ? "source_io" :
        error == DSF_NOT_ACTIVATED ? "worker_not_activated" :
        error == DSF_LAYOUT ? "unsupported_layout" : error == DSF_NATIVE ? "decoder_failure" : "invalid_source";
    jclass cls = (*env)->FindClass(env, "dev/usbdac/formats/archive/dsf/DsfException");
    if (cls) { (*env)->ThrowNew(env, cls, reason); (*env)->DeleteLocalRef(env, cls); }
}
static void retire(JNIEnv *env, DsfJni *c) {
    if (!c) return;
    if (c->host) dsf_close(c->host);
    if (c->scratch) (*env)->DeleteGlobalRef(env, c->scratch);
    if (c->source) (*env)->DeleteGlobalRef(env, c->source);
    free(c);
}
static jlong open_source(JNIEnv *env, jclass cls, jobject source, jlong length) {
    (void)cls;
    if (!source || length <= 0) { throw_error(env, DSF_INVALID); return 0; }
    DsfJni *c = calloc(1, sizeof(*c));
    if (!c) { throw_error(env, DSF_LIMIT); return 0; }
    if ((*env)->GetJavaVM(env, &c->vm) != JNI_OK) { free(c); throw_error(env, DSF_IO); return 0; }
    atomic_init(&c->generation, 1);
    c->source = (*env)->NewGlobalRef(env, source);
    if (clear_exception(env) || !c->source) { retire(env, c); throw_error(env, DSF_IO); return 0; }
    jbyteArray scratch = (*env)->NewByteArray(env, 65536);
    if (clear_exception(env) || !scratch) { retire(env, c); throw_error(env, DSF_IO); return 0; }
    if (scratch) c->scratch = (*env)->NewGlobalRef(env, scratch);
    if (scratch) (*env)->DeleteLocalRef(env, scratch);
    if (clear_exception(env) || !c->scratch) { retire(env, c); throw_error(env, DSF_IO); return 0; }
    jclass io_cls = (*env)->GetObjectClass(env, source);
    if (clear_exception(env) || !io_cls) { retire(env, c); throw_error(env, DSF_IO); return 0; }
    if (io_cls) {
        c->read = (*env)->GetMethodID(env, io_cls, "readNative", "(J[BI)I");
        if (clear_exception(env) || !c->read) {
            (*env)->DeleteLocalRef(env, io_cls); retire(env, c); throw_error(env, DSF_IO); return 0;
        }
        c->validate = (*env)->GetMethodID(env, io_cls, "validateNative", "()I");
        (*env)->DeleteLocalRef(env, io_cls);
    }
    int raised = clear_exception(env);
    if (raised || !c->source || !c->scratch || !c->read || !c->validate) {
        retire(env, c); throw_error(env, DSF_IO); return 0;
    }
    dsf_borrowed_source input = { c, read_at, validate, (uint64_t)length };
    dsf_error error = DSF_OK;
    c->host = dsf_open_borrowed(&input, &c->generation, 1, &error);
    if (!c->host) { retire(env, c); throw_error(env, error); return 0; }
    return (jlong)(intptr_t)c;
}
static void put32(uint8_t *p, uint32_t n) { for (unsigned i=0; i<4; ++i) p[i]=(uint8_t)(n>>(8*i)); }
static void put64(uint8_t *p, uint64_t n) { for (unsigned i=0; i<8; ++i) p[i]=(uint8_t)(n>>(8*i)); }
static jbyteArray descriptor(JNIEnv *env, jclass cls, jlong handle) {
    (void)cls; DsfJni *c=(DsfJni *)(intptr_t)handle;
    if (!c || !c->host) { throw_error(env, DSF_INVALID); return NULL; }
    const dsf_ledger *l = dsf_get_ledger(c->host);
    uint8_t wire[72] = {0}; memcpy(wire, "DSD1", 4);
    put32(wire+4, l->bit_rate); put32(wire+8, l->channels); put32(wire+12, l->channel_type);
    put32(wire+16, l->order); put64(wire+20, l->valid_bits); put64(wire+28, l->header_bytes);
    memcpy(wire+36, l->header_sha256, 32);
    jbyteArray out=(*env)->NewByteArray(env, sizeof(wire));
    if (out) (*env)->SetByteArrayRegion(env, out, 0, sizeof(wire), (const jbyte *)wire);
    return out;
}
static jbyteArray next(JNIEnv *env, jclass cls, jlong handle) {
    (void)cls; DsfJni *c=(DsfJni *)(intptr_t)handle;
    if (!c || !c->host) { throw_error(env, DSF_INVALID); return NULL; }
    const dsf_ledger *l=dsf_get_ledger(c->host);
    uint64_t epoch=atomic_load(&c->generation), before=l->emitted_valid_bits;
    const uint8_t *data=NULL; int count=0, status=dsf_next(c->host, &data, &count);
    if (status < 0) { throw_error(env, dsf_get_error(c->host)); return NULL; }
    if (atomic_load(&c->generation) != epoch) { throw_error(env, DSF_CANCELLED); return NULL; }
    if (!status) return NULL;
    l=dsf_get_ledger(c->host);
    if (!data || count < 1 || count > 65536 || l->emitted_valid_bits <= before) {
        throw_error(env, DSF_NATIVE); return NULL;
    }
    uint64_t first=l->first_bit+before, valid=l->emitted_valid_bits-before;
    uint8_t header[36]; memcpy(header, "DSB1", 4); put64(header+4, first); put64(header+12, valid);
    put64(header+20, epoch); put32(header+28, first%8); put32(header+32, count);
    jbyteArray out=(*env)->NewByteArray(env, 36+count);
    if (!out) return NULL;
    (*env)->SetByteArrayRegion(env, out, 0, 36, (const jbyte *)header);
    if (!(*env)->ExceptionCheck(env)) (*env)->SetByteArrayRegion(env, out, 36, count, (const jbyte *)data);
    if (atomic_load(&c->generation) != epoch) { (*env)->DeleteLocalRef(env, out); throw_error(env, DSF_CANCELLED); return NULL; }
    return out;
}
static void seek_bit(JNIEnv *env, jclass cls, jlong handle, jlong bit, jlong epoch) {
    (void)cls; DsfJni *c=(DsfJni *)(intptr_t)handle;
    if (!c || !c->host || bit < 0 || epoch <= 0 || !dsf_seek(c->host, bit, epoch))
        throw_error(env, c && c->host ? dsf_get_error(c->host) : DSF_INVALID);
}
static void activate_worker(JNIEnv *env, jclass cls, jlong handle, jlong bit, jlong epoch) {
    (void)cls; DsfJni *c=(DsfJni *)(intptr_t)handle;
    if (!c || !c->host || bit < 0 || epoch <= 0 || !dsf_activate_worker(c->host, epoch, bit))
        throw_error(env, c && c->host ? dsf_get_error(c->host) : DSF_INVALID);
}
static void cancel(JNIEnv *env, jclass cls, jlong handle) {
    (void)env; (void)cls; DsfJni *c=(DsfJni *)(intptr_t)handle;
    if (c) atomic_fetch_add(&c->generation, 1);
}
static void close_input(JNIEnv *env, jclass cls, jlong handle) { (void)cls; retire(env, (DsfJni *)(intptr_t)handle); }
#ifdef USBDAC_DSD_EXTENDED
int usbdac_register_dst(JNIEnv *env);
int usbdac_register_sacd(JNIEnv *env);
#endif
JNIEXPORT jint JNICALL JNI_OnLoad(JavaVM *vm, void *reserved) {
    (void)reserved; JNIEnv *env=NULL;
    if ((*vm)->GetEnv(vm, (void **)&env, JNI_VERSION_1_6) != JNI_OK) return JNI_ERR;
    jclass cls=(*env)->FindClass(env, "dev/usbdac/formats/archive/dsf/DsfNativeInput");
    if (!cls) return JNI_ERR;
    const JNINativeMethod methods[] = {
        {"nativeOpen", "(Ldev/usbdac/formats/archive/dsf/DsfNativeIo;J)J", (void *)open_source},
        {"nativeDescriptor", "(J)[B", (void *)descriptor}, {"nativeNext", "(J)[B", (void *)next},
        {"nativeActivate", "(JJJ)V", (void *)activate_worker},
        {"nativeSeek", "(JJJ)V", (void *)seek_bit}, {"nativeCancel", "(J)V", (void *)cancel},
        {"nativeClose", "(J)V", (void *)close_input}
    };
    int r=(*env)->RegisterNatives(env, cls, methods, sizeof(methods)/sizeof(methods[0]));
    (*env)->DeleteLocalRef(env, cls);
    if (r != 0) return JNI_ERR;
#ifdef USBDAC_DSD_EXTENDED
    if (usbdac_register_dst(env) != 0 || usbdac_register_sacd(env) != 0) return JNI_ERR;
#endif
    return JNI_VERSION_1_6;
}
