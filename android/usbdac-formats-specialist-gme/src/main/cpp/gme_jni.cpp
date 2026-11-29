#include "gme_session.h"
#include "gme_text.h"
#include <cstdint>
#include <cstdio>
#include <cstring>
#include <jni.h>

static_assert(sizeof(jchar) == sizeof(uint16_t),
              "JNI UTF-16 units must be 16-bit");

namespace {
struct Input {
  JNIEnv *env;
  jobject io;
  jbyteArray scratch;
  jmethodID read, validate, cancelled;
};
jstring safe_string(JNIEnv *env, const char *value, size_t capacity) {
  uint16_t units[16385];
  size_t count = 0;
  if (capacity > 16385 ||
      !ug_text_utf16(value, capacity, units, 16385, &count)) {
    static const jchar fallback[] = {'i', 'n', 'v', 'a', 'l', 'i',
                                     'd', ' ', 't', 'e', 'x', 't'};
    return env->NewString(fallback, sizeof(fallback) / sizeof(fallback[0]));
  }
  return env->NewString(reinterpret_cast<const jchar *>(units),
                        static_cast<jsize>(count));
}
void fail(JNIEnv *env, ug_status status) {
  char message[1152];
  const char *detail = (status == UG_CORRUPT || status == UG_RENDER_FAILED)
                           ? ug_error_detail()
                           : nullptr;
  if (detail && *detail)
    std::snprintf(message, sizeof(message), "%s: %s", ug_status_name(status),
                  detail);
  else
    std::snprintf(message, sizeof(message), "%s", ug_status_name(status));
  jclass type = env->FindClass("java/lang/IllegalStateException");
  if (type) {
    jmethodID constructor =
        env->GetMethodID(type, "<init>", "(Ljava/lang/String;)V");
    jstring text =
        constructor ? safe_string(env, message, sizeof(message)) : nullptr;
    jobject exception =
        text ? env->NewObject(type, constructor, text) : nullptr;
    if (exception)
      env->Throw(static_cast<jthrowable>(exception));
    if (exception)
      env->DeleteLocalRef(exception);
    if (text)
      env->DeleteLocalRef(text);
    env->DeleteLocalRef(type);
  }
}
bool clear(JNIEnv *e) {
  if (!e->ExceptionCheck())
    return false;
  e->ExceptionClear();
  return true;
}
int64_t read_at(void *p, uint64_t offset, void *out, size_t count) {
  Input *in = static_cast<Input *>(p);
  JNIEnv *e = in->env;
  jint n = e->CallIntMethod(in->io, in->read, static_cast<jlong>(offset),
                            in->scratch, static_cast<jint>(count));
  if (clear(e) || n <= 0 || static_cast<size_t>(n) > count)
    return -1;
  e->GetByteArrayRegion(in->scratch, 0, n, static_cast<jbyte *>(out));
  return clear(e) ? -1 : n;
}
int validate(void *p) {
  Input *in = static_cast<Input *>(p);
  jint r = in->env->CallIntMethod(in->io, in->validate);
  return clear(in->env) ? 2 : r;
}
int cancelled(void *p) {
  Input *in = static_cast<Input *>(p);
  jboolean r = in->env->CallBooleanMethod(in->io, in->cancelled);
  return clear(in->env) ? 1 : r;
}
ug_session *session(jlong h) {
  return reinterpret_cast<ug_session *>(static_cast<intptr_t>(h));
}
jlong prepare(JNIEnv *e, jclass, jobject io, jlong length, jlong interval) {
  if (!io || length <= 0 || interval <= 0) {
    fail(e, UG_BAD_ARGUMENT);
    return 0;
  }
  jclass type = e->GetObjectClass(io);
  if (!type)
    return 0;
  Input in{e,
           io,
           nullptr,
           e->GetMethodID(type, "readNative", "(J[BI)I"),
           e->GetMethodID(type, "validateNative", "()I"),
           e->GetMethodID(type, "cancelledNative", "()Z")};
  e->DeleteLocalRef(type);
  if (clear(e) || !in.read || !in.validate || !in.cancelled) {
    fail(e, UG_SOURCE_IO);
    return 0;
  }
  in.scratch = e->NewByteArray(65536);
  if (!in.scratch)
    return 0;
  ug_source source{&in, static_cast<uint64_t>(length), read_at, validate,
                   cancelled};
  ug_session *out = nullptr;
  ug_status status = ug_prepare(&source, static_cast<uint64_t>(interval), &out);
  e->DeleteLocalRef(in.scratch);
  if (status != UG_OK) {
    fail(e, status);
    return 0;
  }
  return static_cast<jlong>(reinterpret_cast<intptr_t>(out));
}
jlongArray info(JNIEnv *e, jclass, jlong h) {
  ug_info i{};
  ug_status status = ug_inspect(session(h), &i);
  if (status != UG_OK) {
    fail(e, status);
    return nullptr;
  }
  jlong treble = 0, bass = 0;
  static_assert(sizeof(jlong) == sizeof(double), "64-bit IEEE double required");
  std::memcpy(&treble, &i.equalizer_treble, sizeof(treble));
  std::memcpy(&bass, &i.equalizer_bass, sizeof(bass));
  jlong values[] = {i.programs,
                    i.selected_program,
                    i.sample_rate,
                    static_cast<jlong>(i.frame_cursor),
                    static_cast<jlong>(i.generated_frames),
                    static_cast<jlong>(i.interval_frames),
                    static_cast<jlong>(i.epoch),
                    i.engine_ended_early,
                    i.compressed,
                    i.length_ms,
                    i.intro_ms,
                    i.loop_ms,
                    i.estimated_play_ms,
                    i.active,
                    i.autoload_limit,
                    treble,
                    bass};
  jlongArray result = e->NewLongArray(sizeof(values) / sizeof(values[0]));
  if (result)
    e->SetLongArrayRegion(result, 0, sizeof(values) / sizeof(values[0]),
                          values);
  return result;
}
jbyteArray hashes(JNIEnv *e, jclass, jlong h) {
  ug_info i{};
  ug_status status = ug_inspect(session(h), &i);
  if (status != UG_OK) {
    fail(e, status);
    return nullptr;
  }
  jbyteArray out = e->NewByteArray(64);
  if (out) {
    e->SetByteArrayRegion(out, 0, 32,
                          reinterpret_cast<const jbyte *>(i.source_sha256));
    e->SetByteArrayRegion(out, 32, 32,
                          reinterpret_cast<const jbyte *>(i.inner_sha256));
  }
  return out;
}
jobjectArray metadata(JNIEnv *e, jclass, jlong h) {
  ug_info i{};
  ug_status status = ug_inspect(session(h), &i);
  if (status != UG_OK) {
    fail(e, status);
    return nullptr;
  }
  jclass string = e->FindClass("java/lang/String");
  if (!string)
    return nullptr;
  jobjectArray out = e->NewObjectArray(8, string, nullptr);
  e->DeleteLocalRef(string);
  if (!out)
    return nullptr;
  const char *values[] = {i.system,    i.game,    i.song,   i.author,
                          i.copyright, i.comment, i.dumper, i.warning};
  const size_t capacities[] = {sizeof(i.system),    sizeof(i.game),
                               sizeof(i.song),      sizeof(i.author),
                               sizeof(i.copyright), sizeof(i.comment),
                               sizeof(i.dumper),    sizeof(i.warning)};
  for (jsize n = 0; n < 8; n++) {
    jstring text = safe_string(e, values[n], capacities[n]);
    if (!text)
      return nullptr;
    e->SetObjectArrayElement(out, n, text);
    e->DeleteLocalRef(text);
    if (e->ExceptionCheck())
      return nullptr;
  }
  return out;
}
jlongArray program_table(JNIEnv *e, jclass, jlong h) {
  ug_program_table table{};
  ug_status status = ug_programs(session(h), &table);
  if (status != UG_OK) {
    fail(e, status);
    return nullptr;
  }
  jlong values[] = {1,
                    table.profile,
                    table.logical_count,
                    table.physical_count,
                    table.default_physical,
                    table.auth_count};
  jlongArray out = e->NewLongArray(6);
  if (out)
    e->SetLongArrayRegion(out, 0, 6, values);
  return out;
}
jbyteArray program_identity(JNIEnv *e, jclass, jlong h) {
  ug_program_table table{};
  ug_status status = ug_programs(session(h), &table);
  if (status != UG_OK) {
    fail(e, status);
    return nullptr;
  }
  jbyteArray out = e->NewByteArray(128);
  if (out) {
    e->SetByteArrayRegion(out, 0, 32,
                          reinterpret_cast<const jbyte *>(table.map_sha256));
    e->SetByteArrayRegion(
        out, 32, 96, reinterpret_cast<const jbyte *>(table.nsf_header_fields));
  }
  return out;
}
jobjectArray program_auth(JNIEnv *e, jclass, jlong h) {
  ug_program_table table{};
  ug_status status = ug_programs(session(h), &table);
  if (status != UG_OK) {
    fail(e, status);
    return nullptr;
  }
  jclass string = e->FindClass("java/lang/String");
  if (!string)
    return nullptr;
  jobjectArray out = e->NewObjectArray(4, string, nullptr);
  e->DeleteLocalRef(string);
  if (!out)
    return nullptr;
  for (jsize i = 0; i < 4; i++) {
    jstring value =
        safe_string(e, table.source_auth[i], sizeof(table.source_auth[i]));
    if (!value)
      return nullptr;
    e->SetObjectArrayElement(out, i, value);
    e->DeleteLocalRef(value);
    if (e->ExceptionCheck())
      return nullptr;
  }
  return out;
}
jlongArray program(JNIEnv *e, jclass, jlong h, jint logical) {
  ug_program_info info{};
  ug_status status =
      logical < 0
          ? UG_INVALID_PROGRAM
          : ug_program(session(h), static_cast<uint32_t>(logical), &info);
  if (status != UG_OK) {
    fail(e, status);
    return nullptr;
  }
  jlong values[] = {info.logical,        info.physical,  info.default_physical,
                    info.source_time_ms, info.has_label, info.has_time};
  jlongArray out = e->NewLongArray(6);
  if (out)
    e->SetLongArrayRegion(out, 0, 6, values);
  return out;
}
jstring program_label(JNIEnv *e, jclass, jlong h, jint logical) {
  ug_program_info info{};
  ug_status status =
      logical < 0
          ? UG_INVALID_PROGRAM
          : ug_program(session(h), static_cast<uint32_t>(logical), &info);
  if (status != UG_OK) {
    fail(e, status);
    return nullptr;
  }
  return safe_string(e, info.label, sizeof(info.label));
}
void select(JNIEnv *e, jclass, jlong h, jint track, jlong epoch) {
  ug_status s = track < 0 || epoch <= 0
                    ? UG_BAD_ARGUMENT
                    : ug_select(session(h), static_cast<uint32_t>(track),
                                static_cast<uint64_t>(epoch));
  if (s != UG_OK)
    fail(e, s);
}
void configure_termination(JNIEnv *e, jclass, jlong h, jboolean automatic,
                           jlong ceiling) {
  ug_status status = ceiling <= 0 ? UG_BAD_ARGUMENT :
      ug_configure_termination(session(h), automatic ? UG_AUTOMATIC_END : UG_FIXED_INTERVAL,
                               static_cast<uint64_t>(ceiling));
  if (status != UG_OK) fail(e, status);
}
jlongArray termination(JNIEnv *e, jclass, jlong h) {
  ug_termination value{};
  ug_status status = ug_termination_snapshot(session(h), &value);
  if (status != UG_OK) { fail(e, status); return nullptr; }
  jlong values[] = {value.version, value.policy, value.quantum, value.reason,
                    static_cast<jlong>(value.ceiling), static_cast<jlong>(value.generated),
                    static_cast<jlong>(value.consumed),
                    value.has_observation ? static_cast<jlong>(value.observation_start) : -1,
                    value.has_observation ? static_cast<jlong>(value.observation_end) : -1,
                    value.has_endpoint ? static_cast<jlong>(value.endpoint) : -1,
                    value.cached_endpoint_ack};
  jlongArray out = e->NewLongArray(11);
  if (out) e->SetLongArrayRegion(out, 0, 11, values);
  return out;
}
jshortArray render(JNIEnv *e, jclass, jlong h, jint frames) {
  const int16_t *data = nullptr;
  size_t n = 0;
  ug_status s = frames <= 0 ? UG_BAD_ARGUMENT
                            : ug_render(session(h), static_cast<size_t>(frames),
                                        &data, &n);
  if (s == UG_INTERVAL_END)
    return nullptr;
  if (s != UG_OK) {
    fail(e, s);
    return nullptr;
  }
  jshortArray out = e->NewShortArray(static_cast<jsize>(n * 2));
  if (out)
    e->SetShortArrayRegion(out, 0, static_cast<jsize>(n * 2),
                           reinterpret_cast<const jshort *>(data));
  if (e->ExceptionCheck())
    return nullptr;
  if (ug_is_cancelled(session(h))) {
    if (out)
      e->DeleteLocalRef(out);
    fail(e, UG_CANCELLED);
    return nullptr;
  }
  return out;
}
void consume(JNIEnv *e, jclass, jlong h, jint frames) {
  ug_status s = frames < 0
                    ? UG_BAD_ARGUMENT
                    : ug_consume(session(h), static_cast<size_t>(frames));
  if (s != UG_OK)
    fail(e, s);
}
void seek(JNIEnv *e, jclass, jlong h, jlong frame, jlong epoch) {
  ug_status s = frame < 0 || epoch <= 0
                    ? UG_BAD_ARGUMENT
                    : ug_seek(session(h), static_cast<uint64_t>(frame),
                              static_cast<uint64_t>(epoch));
  if (s != UG_OK)
    fail(e, s);
}
void cancel(JNIEnv *, jclass, jlong h) { ug_cancel(session(h)); }
void close(JNIEnv *, jclass, jlong h) { ug_close(session(h)); }
} // namespace
extern "C" JNIEXPORT jint JNICALL JNI_OnLoad(JavaVM *vm, void *) {
  JNIEnv *e = nullptr;
  if (vm->GetEnv(reinterpret_cast<void **>(&e), JNI_VERSION_1_6) != JNI_OK)
    return JNI_ERR;
  jclass c = e->FindClass("dev/usbdac/formats/gme/GmeNativeInput");
  if (!c)
    return JNI_ERR;
  const JNINativeMethod methods[] = {
      {const_cast<char *>("nativePrepare"),
       const_cast<char *>("(Ldev/usbdac/formats/gme/GmeNativeIo;JJ)J"),
       reinterpret_cast<void *>(prepare)},
      {const_cast<char *>("nativeInfo"), const_cast<char *>("(J)[J"),
       reinterpret_cast<void *>(info)},
      {const_cast<char *>("nativeHashes"), const_cast<char *>("(J)[B"),
       reinterpret_cast<void *>(hashes)},
      {const_cast<char *>("nativeMetadata"),
       const_cast<char *>("(J)[Ljava/lang/String;"),
       reinterpret_cast<void *>(metadata)},
      {const_cast<char *>("nativeProgramTable"), const_cast<char *>("(J)[J"),
       reinterpret_cast<void *>(program_table)},
      {const_cast<char *>("nativeProgramIdentity"), const_cast<char *>("(J)[B"),
       reinterpret_cast<void *>(program_identity)},
      {const_cast<char *>("nativeProgramAuth"),
       const_cast<char *>("(J)[Ljava/lang/String;"),
       reinterpret_cast<void *>(program_auth)},
      {const_cast<char *>("nativeProgram"), const_cast<char *>("(JI)[J"),
       reinterpret_cast<void *>(program)},
      {const_cast<char *>("nativeProgramLabel"),
       const_cast<char *>("(JI)Ljava/lang/String;"),
       reinterpret_cast<void *>(program_label)},
      {const_cast<char *>("nativeSelect"), const_cast<char *>("(JIJ)V"),
       reinterpret_cast<void *>(select)},
      {const_cast<char *>("nativeConfigureTermination"), const_cast<char *>("(JZJ)V"),
       reinterpret_cast<void *>(configure_termination)},
      {const_cast<char *>("nativeTermination"), const_cast<char *>("(J)[J"),
       reinterpret_cast<void *>(termination)},
      {const_cast<char *>("nativeRender"), const_cast<char *>("(JI)[S"),
       reinterpret_cast<void *>(render)},
      {const_cast<char *>("nativeConsume"), const_cast<char *>("(JI)V"),
       reinterpret_cast<void *>(consume)},
      {const_cast<char *>("nativeSeek"), const_cast<char *>("(JJJ)V"),
       reinterpret_cast<void *>(seek)},
      {const_cast<char *>("nativeCancel"), const_cast<char *>("(J)V"),
       reinterpret_cast<void *>(cancel)},
      {const_cast<char *>("nativeClose"), const_cast<char *>("(J)V"),
       reinterpret_cast<void *>(close)}};
  jint result =
      e->RegisterNatives(c, methods, sizeof(methods) / sizeof(methods[0]));
  e->DeleteLocalRef(c);
  return result == 0 ? JNI_VERSION_1_6 : JNI_ERR;
}
