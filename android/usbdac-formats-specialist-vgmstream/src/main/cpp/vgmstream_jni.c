#include <jni.h>
#include <pthread.h>
#include <stdatomic.h>
#include <stdint.h>
#include <stdlib.h>
#include <string.h>
#include "session.h"

/* Private JNI candidate: capability objects survive every engine reopen. */
typedef struct retirement_owner {
    atomic_uint refs;
    atomic_uint failures;
} retirement_owner;
typedef struct {
    atomic_uint refs;
    JavaVM *vm;
    jobject io;
    jbyteArray scratch;
    jmethodID read, cancel, release;
    pthread_mutex_t scratch_lock;
    retirement_owner *owner;
} capability;
typedef struct entry {
    jlong id;
    unsigned refs;
    int removed;
    vgm_source_set *sources;
    vgm_host_session *session;
    retirement_owner *owner;
    struct entry *next;
} entry;
static JavaVM *vm;
static pthread_mutex_t lock = PTHREAD_MUTEX_INITIALIZER;
static pthread_cond_t retired = PTHREAD_COND_INITIALIZER;
static entry *entries;
static jlong next_id = 1;
#ifdef VGM_PRIVATE_TEST_BRIDGE
typedef struct held_child { jlong id; unsigned readers; int retiring; vgm_source_set *sources; vgm_source_lease *lease; struct held_child *next; } held_child;
static held_child *children;
static jlong next_child = 1;
#endif
static JNIEnv *environment(JavaVM *machine, int *attached) {
    JNIEnv *env = NULL; *attached = 0;
    jint r = (*machine)->GetEnv(machine, (void **)&env, JNI_VERSION_1_6);
    if (r == JNI_EDETACHED) {
        if ((*machine)->AttachCurrentThread(machine, &env, NULL) != JNI_OK) return NULL;
        *attached = 1;
    } else if (r != JNI_OK) return NULL;
    return env;
}
static void cap_retain(void *opaque) { atomic_fetch_add(&((capability *)opaque)->refs, 1); }
static void owner_retain(retirement_owner *o) { atomic_fetch_add(&o->refs, 1); }
static void owner_release(retirement_owner *o) { if (atomic_fetch_sub(&o->refs, 1) == 1) free(o); }
static void cap_release(void *opaque) {
    capability *c = opaque;
    if (atomic_fetch_sub(&c->refs, 1) != 1) return;
    int attached; JNIEnv *env = environment(c->vm, &attached);
    if (!env) { atomic_fetch_add(&c->owner->failures, 1); return; }
    if ((*env)->ExceptionCheck(env)) {
        atomic_fetch_add(&c->owner->failures, 1);
        return;
    }
    if (env) {
        if (c->io && c->release) {
            (*env)->CallVoidMethod(env, c->io, c->release);
            if ((*env)->ExceptionCheck(env)) { atomic_fetch_add(&c->owner->failures, 1); return; }
        }
        if (c->scratch) (*env)->DeleteGlobalRef(env, c->scratch);
        if (c->io) (*env)->DeleteGlobalRef(env, c->io);
        if (attached) (*c->vm)->DetachCurrentThread(c->vm);
    }
    pthread_mutex_destroy(&c->scratch_lock);
    owner_release(c->owner);
    free(c);
}
static int cap_read(void *opaque, uint64_t offset, void *destination, size_t length, size_t *actual) {
    capability *c = opaque; *actual = 0;
    if (offset > INT64_MAX || length > INT64_MAX - offset) return -1;
    int attached; JNIEnv *env = environment(c->vm, &attached);
    if (!env) return -1;
    if ((*env)->ExceptionCheck(env)) { atomic_fetch_add(&c->owner->failures, 1); return -1; }
    pthread_mutex_lock(&c->scratch_lock);
    int failure = 0;
    while (*actual < length) {
        size_t left = length - *actual;
        jint request = (jint)(left > 65536 ? 65536 : left);
        jint n = (*env)->CallIntMethod(env, c->io, c->read, (jlong)(offset + *actual), c->scratch, request);
        if ((*env)->ExceptionCheck(env)) { failure = 1; break; }
        if (n <= 0 || n > request) { failure = 1; break; }
        (*env)->GetByteArrayRegion(env, c->scratch, 0, n, (jbyte *)destination + *actual);
        if ((*env)->ExceptionCheck(env)) { failure = 1; break; }
        *actual += (size_t)n;
    }
    pthread_mutex_unlock(&c->scratch_lock);
    if (attached) {
        if ((*env)->ExceptionCheck(env)) atomic_fetch_add(&c->owner->failures, 1);
        else (*c->vm)->DetachCurrentThread(c->vm);
    }
    return failure ? -1 : 0;
}
static void cap_cancel(void *opaque) {
    capability *c = opaque; int attached; JNIEnv *env = environment(c->vm, &attached);
    if (!env) { atomic_fetch_add(&c->owner->failures, 1); return; }
    if ((*env)->ExceptionCheck(env)) { atomic_fetch_add(&c->owner->failures, 1); return; }
    (*env)->CallVoidMethod(env, c->io, c->cancel);
    if ((*env)->ExceptionCheck(env)) { atomic_fetch_add(&c->owner->failures, 1); return; }
    if (attached) (*c->vm)->DetachCurrentThread(c->vm);
}
static entry *acquire(jlong id) {
    pthread_mutex_lock(&lock); entry *e = entries;
    while (e && e->id != id) e = e->next;
    if (e) e->refs++;
    pthread_mutex_unlock(&lock); return e;
}
static void release_entry(entry *e) {
    if (!e) return;
    pthread_mutex_lock(&lock); int last = --e->refs == 0; pthread_cond_broadcast(&retired); pthread_mutex_unlock(&lock);
    if (last) { vgm_source_release(e->sources); owner_release(e->owner); free(e); }
}
static jlong create(JNIEnv *env, jclass type, jobjectArray ios, jobjectArray names,
                    jlongArray offsets, jlongArray lengths, jlong generation) {
    (void)type;
    if (!ios || !names || !offsets || !lengths) return 0;
    jsize count = (*env)->GetArrayLength(env, ios);
    if (count < 1 || count > 16 || (*env)->GetArrayLength(env, names) != count ||
        (*env)->GetArrayLength(env, offsets) != count || (*env)->GetArrayLength(env, lengths) != count) return 0;
    jlong starts[16], sizes[16];
    (*env)->GetLongArrayRegion(env, offsets, 0, count, starts);
    if ((*env)->ExceptionCheck(env)) return 0;
    (*env)->GetLongArrayRegion(env, lengths, 0, count, sizes);
    if ((*env)->ExceptionCheck(env)) return 0;
    retirement_owner *owner = calloc(1, sizeof(*owner));
    if (!owner) return 0;
    atomic_init(&owner->refs, 1); atomic_init(&owner->failures, 0);
    vgm_source_member members[16] = {{0}}; capability *caps[16] = {0}; char *paths[16] = {0};
    int good = 1;
    for (int i = 0; i < count && good; i++) {
        jobject io = (*env)->GetObjectArrayElement(env, ios, i);
        jstring path = !(*env)->ExceptionCheck(env) ? (*env)->GetObjectArrayElement(env, names, i) : NULL;
        if (!io || !path || starts[i] < 0 || sizes[i] < 0) { good = 0; if (io) (*env)->DeleteLocalRef(env, io); if (path) (*env)->DeleteLocalRef(env, path); break; }
        const char *text = (*env)->GetStringUTFChars(env, path, NULL);
        if (!text) { (*env)->DeleteLocalRef(env, io); (*env)->DeleteLocalRef(env, path); good = 0; break; }
        size_t n = strlen(text);
        if (!n || n > 255) good = 0;
        if (good) { paths[i] = malloc(n+1); if (!paths[i]) good = 0; else memcpy(paths[i], text, n+1); }
        (*env)->ReleaseStringUTFChars(env, path, text);
        capability *c = good ? calloc(1, sizeof(*c)) : NULL;
        if (!c) good = 0;
        if (c) {
            atomic_init(&c->refs, 1); c->vm = vm; c->owner = owner;
            if (pthread_mutex_init(&c->scratch_lock, NULL)) { free(c); c = NULL; good = 0; }
            else owner_retain(owner);
        }
        if (c) {
            jclass klass = (*env)->GetObjectClass(env, io);
            if (klass) c->read = (*env)->GetMethodID(env, klass, "readNative", "(J[BI)I");
            if (!(*env)->ExceptionCheck(env) && klass) c->cancel = (*env)->GetMethodID(env, klass, "cancelNative", "()V");
            if (!(*env)->ExceptionCheck(env) && klass) c->release = (*env)->GetMethodID(env, klass, "releaseNative", "()V");
            if (!(*env)->ExceptionCheck(env)) c->io = (*env)->NewGlobalRef(env, io);
            jbyteArray scratch = !(*env)->ExceptionCheck(env) ? (*env)->NewByteArray(env, 65536) : NULL;
            if (scratch) { c->scratch = (*env)->NewGlobalRef(env, scratch); (*env)->DeleteLocalRef(env, scratch); }
            if (klass) (*env)->DeleteLocalRef(env, klass);
            caps[i] = c;
            if (!c->read || !c->cancel || !c->release || !c->io || !c->scratch || (*env)->ExceptionCheck(env)) good = 0;
            members[i].name = paths[i]; members[i].identity = (uint64_t)i + 1;
            members[i].version = (uint64_t)generation; members[i].offset = (uint64_t)starts[i]; members[i].length = (uint64_t)sizes[i];
            members[i].capability = c; members[i].callbacks = (vgm_source_callbacks){cap_retain,cap_release,cap_read,cap_cancel};
        }
        (*env)->DeleteLocalRef(env, io); (*env)->DeleteLocalRef(env, path);
    }
    if ((*env)->ExceptionCheck(env)) good = 0;
    vgm_source_set *set = NULL;
    if (good && vgm_source_create(members, (size_t)count, (uint64_t)generation, &set) != VGM_SOURCE_OK) good = 0;
    for (int i = 0; i < count; i++) { free(paths[i]); if (caps[i]) cap_release(caps[i]); }
    if (!good) { if (set) vgm_source_release(set); owner_release(owner); return 0; }
    entry *e = calloc(1, sizeof(*e));
    if (!e) { vgm_source_release(set); owner_release(owner); return 0; }
    e->sources = set; e->refs = 1; e->owner = owner;
    pthread_mutex_lock(&lock);
    if (next_id <= 0 || next_id == INT64_MAX) { pthread_mutex_unlock(&lock); release_entry(e); return 0; }
    e->id = next_id++; e->next = entries; entries = e;
    pthread_mutex_unlock(&lock); return e->id;
}
static jint open_session(JNIEnv *env, jclass type, jlong id, jstring path, jint program,
                         jdouble loops, jdouble fade, jdouble delay, jint flags) {
    (void)type; entry *e = acquire(id); if (!e || !path) { release_entry(e); return VGM_OPEN_BAD_ARGUMENT; }
    const char *name = (*env)->GetStringUTFChars(env, path, NULL); if (!name) { release_entry(e); return VGM_OPEN_BAD_ARGUMENT; }
    vgm_host_policy policy = {.loop_count = loops, .fade_time = fade, .fade_delay = delay,
                              .ignore_loop = !!(flags & 1), .ignore_fade = !!(flags & 2),
                              .play_forever = !!(flags & 4)};
    vgm_open_status status;
    if (!e->session) e->session = vgm_host_open_set(e->sources, name, program, &policy, &status);
    else status = VGM_OPEN_BAD_ARGUMENT;
    (*env)->ReleaseStringUTFChars(env, path, name); release_entry(e); return status;
}
static jlongArray info(JNIEnv *env, jclass type, jlong id) {
    (void)type; entry *e = acquire(id); if (!e || !e->session) { release_entry(e); return NULL; }
    const libvgmstream_format_t *f = vgm_host_format(e->session);
    jlong v[] = {VGM_ADMISSION_VERSION, vgm_host_profile(e->session), f->channels, f->input_channels,
        f->sample_rate, f->sample_format, f->sample_size, f->channel_layout, f->subsong_index,
        f->subsong_count, f->stream_samples, f->loop_flag, f->loop_start, f->loop_end,
        f->play_samples, f->play_forever, (jlong)vgm_host_generation(e->session)};
    jlongArray out = (*env)->NewLongArray(env, sizeof(v)/sizeof(v[0]));
    if (out) (*env)->SetLongArrayRegion(env, out, 0, sizeof(v)/sizeof(v[0]), v);
    release_entry(e); return out;
}
static jlongArray render(JNIEnv *env, jclass type, jlong id, jbyteArray output, jlong epoch) {
    (void)type; entry *e = acquire(id); if (!e || !e->session || !output) { release_entry(e); return NULL; }
    jsize size = (*env)->GetArrayLength(env, output);
    if (size <= 0 || size > 1024 * 8 * 4) { release_entry(e); return NULL; }
    uint8_t *buffer = malloc((size_t)size); if (!buffer) { release_entry(e); return NULL; }
    size_t bytes = 0; int frames = 0, done = 0;
    int result = vgm_host_render_generation(e->session, (uint64_t)epoch, buffer, (size_t)size, &bytes, &frames, &done);
    if ((*env)->ExceptionCheck(env)) { free(buffer); release_entry(e); return NULL; }
    if (!result && bytes) (*env)->SetByteArrayRegion(env, output, 0, (jsize)bytes, (jbyte *)buffer);
    if ((*env)->ExceptionCheck(env)) { free(buffer); release_entry(e); return NULL; }
    jlong values[] = {result, (jlong)bytes, frames, done, (jlong)vgm_host_generation(e->session)};
    jlongArray out = (*env)->NewLongArray(env, 5);
    if (out) (*env)->SetLongArrayRegion(env, out, 0, 5, values);
    free(buffer); release_entry(e); return out;
}
static jlong seek(JNIEnv *env, jclass type, jlong id, jlong frame) {
    (void)env; (void)type; entry *e = acquire(id); if (!e || !e->session) { release_entry(e); return VGM_HOST_ERROR; }
    int64_t result = vgm_host_seek(e->session, frame); release_entry(e); return result;
}
static jint select_program(JNIEnv *env, jclass type, jlong id, jint program) {
    (void)env; (void)type; entry *e = acquire(id); if (!e || !e->session) { release_entry(e); return VGM_HOST_ERROR; }
    int result = vgm_host_select(e->session, program); release_entry(e); return result;
}
static jint reset(JNIEnv *env, jclass type, jlong id) {
    (void)env; (void)type; entry *e = acquire(id); if (!e || !e->session) { release_entry(e); return VGM_HOST_ERROR; }
    int result = vgm_host_reset_checked(e->session); release_entry(e); return result;
}
static void cancel(JNIEnv *env, jclass type, jlong id) {
    (void)env; (void)type; entry *e = acquire(id); if (!e) return;
    vgm_source_cancel(e->sources); release_entry(e);
}
static jint close_handle(JNIEnv *env, jclass type, jlong id) {
    (void)env; (void)type; pthread_mutex_lock(&lock); entry **p = &entries;
    while (*p && (*p)->id != id) p = &(*p)->next;
    entry *e = *p; if (e) { *p = e->next; e->removed = 1; }
    pthread_mutex_unlock(&lock); if (!e) return 0;
    retirement_owner *owner = e->owner;
    owner_retain(owner);
    /* An already acquired operation or cancellation may still reference the
     * entry. Remove it first, then wait before freeing its engine context. */
    pthread_mutex_lock(&lock);
    while (e->refs > 1) pthread_cond_wait(&retired, &lock);
    pthread_mutex_unlock(&lock);
    if (e->session) { vgm_host_close(e->session); e->session = NULL; }
    else vgm_source_retire(e->sources);
    pthread_mutex_lock(&lock);
#ifdef VGM_PRIVATE_TEST_BRIDGE
    for (held_child *c = children; c; c = c->next) if (c->sources == e->sources) c->retiring = 1;
    pthread_cond_broadcast(&retired);
#endif
    while (vgm_source_pending(e->sources)) pthread_cond_wait(&retired, &lock);
    pthread_mutex_unlock(&lock);
    release_entry(e);
    int unresolved = atomic_load(&owner->failures) != 0;
    owner_release(owner);
    return unresolved ? -1 : 0;
}
#ifdef VGM_PRIVATE_TEST_BRIDGE
static jlong hold_child(JNIEnv *env, jclass type, jlong id, jstring parent, jstring name) {
    (void)type; entry *e = acquire(id); if (!e || !parent || !name) { release_entry(e); return 0; }
    const char *p = (*env)->GetStringUTFChars(env, parent, NULL);
    const char *n = p ? (*env)->GetStringUTFChars(env, name, NULL) : NULL;
    vgm_source_lease *lease = NULL;
    if (p && n) (void)vgm_source_open(e->sources, p, n, &lease);
    if (n) (*env)->ReleaseStringUTFChars(env, name, n);
    if (p) (*env)->ReleaseStringUTFChars(env, parent, p);
    held_child *c = lease ? calloc(1, sizeof(*c)) : NULL;
    if (lease && !c) vgm_source_close(lease);
    if (c) {
        c->lease = lease; c->sources = e->sources; pthread_mutex_lock(&lock);
        c->id = next_child++; c->next = children; children = c;
        pthread_mutex_unlock(&lock);
    }
    release_entry(e); return c ? c->id : 0;
}
static jboolean await_retiring(JNIEnv *env, jclass type, jlong id) {
    (void)env; (void)type; pthread_mutex_lock(&lock);
    for (;;) {
        held_child *c = children;
        while (c && c->id != id) c = c->next;
        if (!c) { pthread_mutex_unlock(&lock); return JNI_FALSE; }
        if (c->retiring) { pthread_mutex_unlock(&lock); return JNI_TRUE; }
        pthread_cond_wait(&retired, &lock);
    }
}
static void release_child(JNIEnv *env, jclass type, jlong id) {
    (void)env; (void)type; pthread_mutex_lock(&lock); held_child **p = &children;
    while (*p && (*p)->id != id) p = &(*p)->next;
    held_child *c = *p;
    if (c) {
        *p = c->next;
        while (c->readers) pthread_cond_wait(&retired, &lock);
        vgm_source_close(c->lease); free(c); pthread_cond_broadcast(&retired);
    }
    pthread_mutex_unlock(&lock);
}
static jint read_child(JNIEnv *env, jclass type, jlong id, jlong offset, jbyteArray out) {
    (void)type; if (!out || offset < 0) return -1;
    jsize size = (*env)->GetArrayLength(env, out); if (size < 1 || size > 65536) return -1;
    uint8_t *buf = malloc((size_t)size); if (!buf) return -1;
    pthread_mutex_lock(&lock); held_child *c = children;
    while (c && c->id != id) c = c->next;
    if (c) c->readers++;
    pthread_mutex_unlock(&lock);
    size_t actual = 0; vgm_source_status result = c ? vgm_source_read(c->lease, (uint64_t)offset, buf, (size_t)size, &actual) : VGM_SOURCE_INVALID;
    if (c) { pthread_mutex_lock(&lock); c->readers--; pthread_cond_broadcast(&retired); pthread_mutex_unlock(&lock); }
    if (result == VGM_SOURCE_OK && actual) (*env)->SetByteArrayRegion(env, out, 0, (jsize)actual, (jbyte *)buf);
    free(buf); return result == VGM_SOURCE_OK ? (jint)actual : -1;
}
static jint buffer_status(JNIEnv *env, jclass type, jint frames, jint bytes, jint stride, jboolean done) {
    (void)env; (void)type;
    return stride > 0 ? vgm_host_buffer_status(frames, bytes, (size_t)stride, done) : VGM_HOST_ERROR;
}
static jlongArray source_stats(JNIEnv *env, jclass type, jlong id) {
    (void)type; entry *e = acquire(id); if (!e) return NULL;
    vgm_source_stats s = vgm_source_get_stats(e->sources);
    jlong values[] = {s.attempts, s.denied, s.limited, s.live};
    jlongArray result = (*env)->NewLongArray(env, 4);
    if (result) (*env)->SetLongArrayRegion(env, result, 0, 4, values);
    release_entry(e); return result;
}
/* Private deterministic accounting check; does not manufacture a JVM error. */
static jboolean inject_retirement_failure(JNIEnv *env, jclass type, jlong id) {
    (void)env; (void)type; entry *e = acquire(id); if (!e) return JNI_FALSE;
    atomic_fetch_add(&e->owner->failures, 1); release_entry(e); return JNI_TRUE;
}
static const JNINativeMethod debug_methods[] = {
    {"hold", "(JLjava/lang/String;Ljava/lang/String;)J", (void *)hold_child},
    {"read", "(JJ[B)I", (void *)read_child},
    {"release", "(J)V", (void *)release_child},
    {"awaitRetiring", "(J)Z", (void *)await_retiring},
    {"bufferStatus", "(IIIZ)I", (void *)buffer_status},
    {"stats", "(J)[J", (void *)source_stats},
    {"injectRetirementFailure", "(J)Z", (void *)inject_retirement_failure},
};
#endif
static const JNINativeMethod methods[] = {
    {"nativeCreate", "([Ldev/usbdac/formats/vgmstream/VgmstreamNativeIo;[Ljava/lang/String;[J[JJ)J", (void *)create},
    {"nativeOpen", "(JLjava/lang/String;IDDDI)I", (void *)open_session},
    {"nativeInfo", "(J)[J", (void *)info}, {"nativeRender", "(J[BJ)[J", (void *)render},
    {"nativeSeek", "(JJ)J", (void *)seek}, {"nativeSelect", "(JI)I", (void *)select_program},
    {"nativeReset", "(J)I", (void *)reset}, {"nativeCancel", "(J)V", (void *)cancel},
    {"nativeClose", "(J)I", (void *)close_handle},
};
JNIEXPORT jint JNICALL JNI_OnLoad(JavaVM *machine, void *reserved) {
    (void)reserved; JNIEnv *env = NULL; vm = machine;
    if ((*machine)->GetEnv(machine, (void **)&env, JNI_VERSION_1_6) != JNI_OK) return JNI_ERR;
    jclass klass = (*env)->FindClass(env, "dev/usbdac/formats/vgmstream/VgmstreamNativeInput");
    if (!klass || (*env)->RegisterNatives(env, klass, methods, sizeof(methods)/sizeof(methods[0])) != JNI_OK) return JNI_ERR;
#ifdef VGM_PRIVATE_TEST_BRIDGE
    jclass debug = (*env)->FindClass(env, "dev/usbdac/formats/vgmstream/VgmstreamDebugBridge");
    if (!debug || (*env)->RegisterNatives(env, debug, debug_methods, sizeof(debug_methods)/sizeof(debug_methods[0])) != JNI_OK) return JNI_ERR;
#endif
    return JNI_VERSION_1_6;
}
