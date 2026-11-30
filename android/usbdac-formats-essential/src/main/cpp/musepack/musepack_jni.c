/* GPL-3.0-only. Synchronous callbacks use the player's existing source owner. */
#include <jni.h>
#include <stdint.h>
#include <stdlib.h>
#include "musepack_session.h"

typedef struct bridge {
    JNIEnv *env;
    jobject host;
    jbyteArray scratch;
    jmethodID read, seek, position, length, cancelled;
    um_session *session;
} bridge;

static void raise(JNIEnv *env, const char *message) {
    if ((*env)->ExceptionCheck(env)) return;
    jclass type = (*env)->FindClass(env, "java/io/IOException");
    if (type) { (*env)->ThrowNew(env, type, message); (*env)->DeleteLocalRef(env, type); }
}

static int32_t read_host(void *context, void *destination, int32_t size) {
    bridge *b = context;
    if ((*b->env)->ExceptionCheck(b->env)) return -1;
    int32_t count = size < 65536 ? size : 65536;
    jint read = (*b->env)->CallIntMethod(b->env, b->host, b->read, b->scratch, 0, count);
    if ((*b->env)->ExceptionCheck(b->env)) return -1;
    if (read == -1) return 0;
    if (read <= 0 || read > count) return -1;
    (*b->env)->GetByteArrayRegion(b->env, b->scratch, 0, read, destination);
    return (*b->env)->ExceptionCheck(b->env) ? -1 : read;
}
static int seek_host(void *context, int64_t position) {
    bridge *b = context;
    if ((*b->env)->ExceptionCheck(b->env)) return 0;
    (*b->env)->CallVoidMethod(b->env, b->host, b->seek, (jlong) position);
    return !(*b->env)->ExceptionCheck(b->env);
}
static int64_t position_host(void *context) {
    bridge *b = context;
    if ((*b->env)->ExceptionCheck(b->env)) return -1;
    jlong result = (*b->env)->CallLongMethod(b->env, b->host, b->position);
    return (*b->env)->ExceptionCheck(b->env) ? -1 : result;
}
static int64_t length_host(void *context) {
    bridge *b = context;
    if ((*b->env)->ExceptionCheck(b->env)) return -1;
    jlong result = (*b->env)->CallLongMethod(b->env, b->host, b->length);
    return (*b->env)->ExceptionCheck(b->env) ? -1 : result;
}
static int cancelled_host(void *context) {
    bridge *b = context;
    if ((*b->env)->ExceptionCheck(b->env)) return 1;
    jboolean result = (*b->env)->CallBooleanMethod(b->env, b->host, b->cancelled);
    return (*b->env)->ExceptionCheck(b->env) || result;
}
static void dispose(JNIEnv *env, bridge *b) {
    if (!b) return;
    um_close(b->session);
    if (b->scratch) (*env)->DeleteGlobalRef(env, b->scratch);
    if (b->host) (*env)->DeleteGlobalRef(env, b->host);
    free(b);
}
static const char *status_message(um_status status) {
    switch (status) {
        case UM_END_UNVERIFIED: return "Musepack encoded ending is unverified";
        case UM_SOURCE_IO: return "Musepack source I/O failed";
        case UM_CANCELLED: return "Musepack source cancelled";
        case UM_UNSUPPORTED: return "Musepack source profile unsupported";
        case UM_CORRUPT: return "Musepack data is corrupt or incomplete";
        case UM_RESOURCE_LIMIT: return "Musepack resource limit";
        default: return "Musepack session failed";
    }
}

JNIEXPORT jlong JNICALL
Java_dev_usbdac_formats_essential_MusepackNativeSession_nativeOpen(JNIEnv *env, jclass cls, jobject host, jboolean positional) {
    (void) cls;
    if (!host) { raise(env, "Musepack source unavailable"); return 0; }
    bridge *b = calloc(1, sizeof(*b));
    if (!b) { raise(env, "Musepack allocation failed"); return 0; }
    b->env = env;
    b->host = (*env)->NewGlobalRef(env, host);
    if (!b->host || (*env)->ExceptionCheck(env)) goto binding_failed;
    jbyteArray scratch = (*env)->NewByteArray(env, 65536);
    if (!scratch || (*env)->ExceptionCheck(env)) goto binding_failed;
    b->scratch = (*env)->NewGlobalRef(env, scratch);
    (*env)->DeleteLocalRef(env, scratch);
    if (!b->scratch || (*env)->ExceptionCheck(env)) goto binding_failed;
    jclass type = (*env)->GetObjectClass(env, host);
    if (!type || (*env)->ExceptionCheck(env)) goto binding_failed;
#define LOOKUP(field, name, signature) do { \
    b->field = (*env)->GetMethodID(env, type, name, signature); \
    if (!b->field || (*env)->ExceptionCheck(env)) { \
        (*env)->DeleteLocalRef(env, type); goto binding_failed; \
    } \
} while (0)
    LOOKUP(read, "read", "([BII)I");
    LOOKUP(seek, "seek", "(J)V");
    LOOKUP(position, "position", "()J");
    LOOKUP(length, "size", "()J");
    LOOKUP(cancelled, "isCancelled", "()Z");
#undef LOOKUP
    (*env)->DeleteLocalRef(env, type);
    um_source source = { b, read_host, seek_host, position_host, length_host, cancelled_host, positional };
    um_status status = um_open(&source, &b->session);
    if (status != UM_OK) { dispose(env, b); raise(env, status_message(status)); return 0; }
    return (jlong) (intptr_t) b;
binding_failed:
    dispose(env, b);
    raise(env, "Musepack source binding failed");
    return 0;
}
JNIEXPORT jlongArray JNICALL
Java_dev_usbdac_formats_essential_MusepackNativeSession_nativeInfo(JNIEnv *env, jclass cls, jlong handle) {
    (void) cls;
    bridge *b = (bridge *) (intptr_t) handle;
    if (!b) { raise(env, "Musepack session closed"); return NULL; }
    b->env = env;
    um_info info;
    um_status status = um_get_info(b->session, &info);
    if (status != UM_OK || info.declared_samples > INT64_MAX || info.beginning_silence > INT64_MAX) {
        raise(env, "Invalid Musepack stream information"); return NULL;
    }
    jlong fields[] = { info.version, info.sample_rate, info.channels, info.true_gapless,
                       (jlong) info.declared_samples, (jlong) info.beginning_silence };
    jlongArray result = (*env)->NewLongArray(env, 6);
    if (result) (*env)->SetLongArrayRegion(env, result, 0, 6, fields);
    return result;
}
JNIEXPORT jfloatArray JNICALL
Java_dev_usbdac_formats_essential_MusepackNativeSession_nativeDecode(JNIEnv *env, jclass cls, jlong handle) {
    (void) cls;
    bridge *b = (bridge *) (intptr_t) handle;
    if (!b) { raise(env, "Musepack session closed"); return NULL; }
    b->env = env;
    um_info info;
    const float *samples;
    uint32_t frames;
    um_status status = um_get_info(b->session, &info);
    if (status == UM_OK) status = um_decode(b->session, &samples, &frames);
    if (status == UM_END_VERIFIED) return NULL;
    if (status != UM_OK) { raise(env, status_message(status)); return NULL; }
    jsize count = (jsize) (frames * info.channels);
    jfloatArray result = (*env)->NewFloatArray(env, count);
    if (result && count) (*env)->SetFloatArrayRegion(env, result, 0, count, samples);
    return result;
}
JNIEXPORT void JNICALL
Java_dev_usbdac_formats_essential_MusepackNativeSession_nativeClose(JNIEnv *env, jclass cls, jlong handle) {
    (void) cls;
    dispose(env, (bridge *) (intptr_t) handle);
}

JNIEXPORT jint JNICALL JNI_OnLoad(JavaVM *vm, void *reserved) {
    (void) reserved;
    JNIEnv *env = NULL;
    if ((*vm)->GetEnv(vm, (void **) &env, JNI_VERSION_1_6) != JNI_OK) return JNI_ERR;
    jclass type = (*env)->FindClass(env, "dev/usbdac/formats/essential/MusepackNativeSession");
    if (!type) return JNI_ERR;
    const JNINativeMethod methods[] = {
        {"nativeOpen", "(Ldev/usbdac/formats/essential/NativeHostInput;Z)J", (void *) Java_dev_usbdac_formats_essential_MusepackNativeSession_nativeOpen},
        {"nativeInfo", "(J)[J", (void *) Java_dev_usbdac_formats_essential_MusepackNativeSession_nativeInfo},
        {"nativeDecode", "(J)[F", (void *) Java_dev_usbdac_formats_essential_MusepackNativeSession_nativeDecode},
        {"nativeClose", "(J)V", (void *) Java_dev_usbdac_formats_essential_MusepackNativeSession_nativeClose},
    };
    jint result = (*env)->RegisterNatives(env, type, methods, sizeof(methods) / sizeof(methods[0]));
    (*env)->DeleteLocalRef(env, type);
    return result == JNI_OK ? JNI_VERSION_1_6 : JNI_ERR;
}
