/* GPL-3.0-only. This private JNI bridge owns no source or player. */
#include "usac_session.h"
#include <jni.h>
#include <stdint.h>
#include <stdlib.h>
#include <string.h>

_Static_assert(sizeof(float) == 4, "USC2 requires binary32 status fields");

static void put32(uint8_t *p, uint32_t value) {
    for (unsigned i = 0; i < 4; ++i) p[i] = (uint8_t)(value >> (8 * i));
}
static void fail(JNIEnv *env, const char *message) {
    if ((*env)->ExceptionCheck(env)) return;
    jclass type = (*env)->FindClass(env, "java/io/IOException");
    if (type) { (*env)->ThrowNew(env, type, message); (*env)->DeleteLocalRef(env, type); }
}
static jlong open_session(JNIEnv *env, jclass cls, jboolean drc, jint effect, jint target, jint normalization,
                          jbyteArray config, jbyteArray loudness) {
    (void)cls;
    usac_session *session = NULL;
    jsize config_len = config ? (*env)->GetArrayLength(env, config) : 0;
    jsize loudness_len = loudness ? (*env)->GetArrayLength(env, loudness) : 0;
    if ((*env)->ExceptionCheck(env) || config_len < 0 || config_len > 768 || loudness_len < 0 || loudness_len > 768 ||
        (drc && (!config_len || !loudness_len))) { fail(env, "Invalid USAC processing metadata"); return 0; }
    uint8_t config_bytes[768], loudness_bytes[768];
    if (config_len) (*env)->GetByteArrayRegion(env, config, 0, config_len, (jbyte *)config_bytes);
    if (loudness_len) (*env)->GetByteArrayRegion(env, loudness, 0, loudness_len, (jbyte *)loudness_bytes);
    if ((*env)->ExceptionCheck(env)) return 0;
    const usac_settings settings = { drc ? 1 : 0, effect, target, normalization,
        config_len ? config_bytes : NULL, loudness_len ? loudness_bytes : NULL,
        (size_t)config_len, (size_t)loudness_len };
    if (usac_open(&settings, &session) != USAC_OK || !session) { fail(env, "USAC decoder initialization failed"); return 0; }
    return (jlong)(intptr_t)session;
}
static jint input_capacity(JNIEnv *env, jclass cls, jlong handle) {
    (void)cls;
    size_t capacity = usac_input_capacity((usac_session *)(intptr_t)handle);
    if (!capacity || capacity > INT32_MAX) { fail(env, "USAC decoder input capacity unavailable"); return 0; }
    return (jint)capacity;
}
static jstring build_identity(JNIEnv *env, jclass cls) {
    (void)cls;
    return (*env)->NewStringUTF(env, USBDAC_USAC_BUILD_ID);
}
static jbyteArray feed_session(JNIEnv *env, jclass cls, jlong handle, jbyteArray data, jboolean input_over) {
    (void)cls;
    usac_session *session = (usac_session *)(intptr_t)handle;
    if (!session) { fail(env, "USAC decoder closed"); return NULL; }
    jsize length = data ? (*env)->GetArrayLength(env, data) : 0;
    if ((*env)->ExceptionCheck(env) || length < 0 || length > 16 * 1024 * 1024) return NULL;
    if ((size_t)length > SIZE_MAX / 2 || !usac_reserve_temporary(session, (size_t)length * 2)) { fail(env, "USAC input budget exceeded"); return NULL; }
    uint8_t *input = length ? malloc((size_t)length) : NULL;
    if (length && !input) { usac_release_temporary(session, (size_t)length * 2); fail(env, "USAC input allocation failed"); return NULL; }
    if (length) (*env)->GetByteArrayRegion(env, data, 0, length, (jbyte *)input);
    if ((*env)->ExceptionCheck(env)) { free(input); usac_release_temporary(session, (size_t)length * 2); return NULL; }
    size_t consumed = 0;
    usac_output output;
    usac_status status = usac_feed(session, input, (size_t)length, input_over, &consumed, &output);
    free(input);
    usac_release_temporary(session, (size_t)length);
    if (status == USAC_INVALID || status == USAC_LIMIT || status == USAC_DECODER_ERROR || status == USAC_UNSUPPORTED) {
        usac_release_temporary(session, (size_t)length);
        fail(env, status == USAC_UNSUPPORTED ? "USAC decoder configuration unsupported" : "USAC decoding failed");
        return NULL;
    }
    size_t sample_count = output.frames * output.channels;
    if (consumed > INT32_MAX || output.frames > INT32_MAX || output.preroll_frames > INT32_MAX ||
        sample_count > (SIZE_MAX - 92) / 4 || sample_count * 4 > INT32_MAX - 92) {
        usac_release_temporary(session, (size_t)length); fail(env, "USAC output exceeds JNI bounds"); return NULL;
    }
    size_t size = 92 + sample_count * 4;
    if (size > SIZE_MAX / 2 || !usac_reserve_temporary(session, size * 2)) { usac_release_temporary(session, (size_t)length); fail(env, "USAC output budget exceeded"); return NULL; }
    uint8_t *wire = malloc(size);
    if (!wire) { usac_release_temporary(session, size * 2); usac_release_temporary(session, (size_t)length); fail(env, "USAC output allocation failed"); return NULL; }
    memcpy(wire, "USC2", 4);
    put32(wire + 4, (uint32_t)status); put32(wire + 8, (uint32_t)consumed);
    put32(wire + 12, output.sample_rate); put32(wire + 16, output.channels);
    put32(wire + 20, (uint32_t)output.frames); put32(wire + 24, output.preroll_slices);
    put32(wire + 28, (uint32_t)output.preroll_frames);
    put32(wire + 32, (uint32_t)output.initialized);
    put32(wire + 36, (uint32_t)output.drc_applied); put32(wire + 40, (uint32_t)output.drc_effect);
    put32(wire + 44, (uint32_t)output.drc_target_loudness); put32(wire + 48, (uint32_t)output.drc_normalization);
    put32(wire + 52, (uint32_t)output.drc_selected_count);
    for (size_t i = 0; i < 3; ++i) {
        put32(wire + 56 + i * 4, (uint32_t)output.drc_selected[i]);
        put32(wire + 68 + i * 4, (uint32_t)output.drc_downmix[i]);
    }
    uint32_t fbits;
    memcpy(&fbits, &output.drc_boost, 4); put32(wire + 80, fbits);
    memcpy(&fbits, &output.drc_compress, 4); put32(wire + 84, fbits);
    memcpy(&fbits, &output.drc_loudness_gain, 4); put32(wire + 88, fbits);
    for (size_t i = 0; i < sample_count; ++i) put32(wire + 92 + i * 4, (uint32_t)output.samples[i]);
    jbyteArray result = (*env)->NewByteArray(env, (jsize)size);
    if (result) (*env)->SetByteArrayRegion(env, result, 0, (jsize)size, (jbyte *)wire);
    free(wire);
    usac_release_temporary(session, size * 2);
    usac_release_temporary(session, (size_t)length);
    return result;
}
static void close_session(JNIEnv *env, jclass cls, jlong handle) {
    (void)env; (void)cls;
    usac_close((usac_session *)(intptr_t)handle);
}
JNIEXPORT jint JNICALL JNI_OnLoad(JavaVM *vm, void *reserved) {
    (void)reserved;
    JNIEnv *env = NULL;
    if ((*vm)->GetEnv(vm, (void **)&env, JNI_VERSION_1_6) != JNI_OK) return JNI_ERR;
    jclass type = (*env)->FindClass(env, "dev/usbdac/formats/essential/UsacNativeSession");
    if (!type) return JNI_ERR;
    const JNINativeMethod methods[] = {
        {"nativeOpen", "(ZIII[B[B)J", (void *)open_session},
        {"nativeInputCapacity", "(J)I", (void *)input_capacity},
        {"nativeBuildIdentity", "()Ljava/lang/String;", (void *)build_identity},
        {"nativeFeed", "(J[BZ)[B", (void *)feed_session},
        {"nativeClose", "(J)V", (void *)close_session},
    };
    jint result = (*env)->RegisterNatives(env, type, methods, 5);
    (*env)->DeleteLocalRef(env, type);
    return result == JNI_OK ? JNI_VERSION_1_6 : JNI_ERR;
}
