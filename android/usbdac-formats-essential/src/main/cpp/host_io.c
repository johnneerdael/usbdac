/* GPL-3.0-only. FFmpeg is separately licensed as described in its source archive. */
#include <jni.h>
#include <errno.h>
#include <stdint.h>
#include <stdlib.h>
#include <string.h>
#include <stdio.h>
#include <libavformat/avformat.h>
#include <libavcodec/packet.h>
#include <libavutil/error.h>
#include <libavutil/avstring.h>
#include <libavutil/dict.h>
#include <libavutil/mem.h>
#include "channel_layout_wire.h"
#include <libavutil/mathematics.h>
#include <libavutil/intreadwrite.h>
#include <libavutil/time.h>
#include "packet_admission.h"
#include "flac_seek_policy.h"

#define IO_BUFFER_BYTES 65536
#define PROBE_BYTES (1024 * 1024)
#define PREPARE_DEADLINE_US 2000000

/* Bound CAF table allocation against the pinned FFmpeg public index ABI. */
_Static_assert(sizeof(AVIndexEntry) == 24, "Unexpected FFmpeg index entry size");

typedef struct Input {
    JavaVM *vm;
    jobject host;
    jbyteArray scratch;
    jthrowable failure;
    jmethodID read, seek, size, position, seekable, cancelled;
    AVFormatContext *format;
    AVIOContext *io;
    int64_t deadline;
    int64_t probe_read;
    int can_seek;
    int positional;
    int terminal;
    int stream_index;
    int container;
    int codec_wire;
    int protected_content;
    int64_t caf_valid_frames;
    int caf_remainder;
    int caf_frames_per_packet;
    int header_index_entries;
    enum AVCodecID admitted_codec;
    int admitted_bits, admitted_rate, admitted_channels;
    uint32_t admitted_flac_mask;
    AVRational admitted_timebase;
    int64_t admitted_duration;
    uint8_t admitted_flac_streaminfo[34];
    jintArray expected_sizes;
    jlongArray expected_positions, expected_timestamps;
    jsize expected_count;
    int last_packet;
    int seeking;
    int at_end;
    int64_t seek_target;
} Input;

static JNIEnv *current_env(Input *input) {
    JNIEnv *env = NULL;
    if ((*input->vm)->GetEnv(input->vm, (void **)&env, JNI_VERSION_1_6) != JNI_OK) return NULL;
    return env;
}
static int capture_exception(Input *input, JNIEnv *env) {
    if (!(*env)->ExceptionCheck(env)) return 0;
    jthrowable exception = (*env)->ExceptionOccurred(env);
    (*env)->ExceptionClear(env);
    if (!input->failure) input->failure = (*env)->NewGlobalRef(env, exception);
    (*env)->DeleteLocalRef(env, exception);
    return 1;
}
static int interrupt_callback(void *opaque) {
    Input *input = opaque;
    JNIEnv *env = current_env(input);
    if (!env) return 1;
    if (input->deadline && av_gettime_relative() > input->deadline) { input->terminal = 1; return 1; }
    jboolean cancelled = (*env)->CallBooleanMethod(env, input->host, input->cancelled);
    if (capture_exception(input, env) || cancelled) { input->terminal = 1; return 1; }
    return 0;
}
static int read_callback(void *opaque, uint8_t *buffer, int size) {
    Input *input = opaque;
    JNIEnv *env = current_env(input);
    if (!env || interrupt_callback(input)) return AVERROR_EXIT;
    int count = size < IO_BUFFER_BYTES ? size : IO_BUFFER_BYTES;
    if (input->deadline) {
        int64_t left = (input->positional ? 4LL * PROBE_BYTES : PROBE_BYTES) - input->probe_read;
        if (left <= 0) { input->terminal = 1; return AVERROR(ENOBUFS); }
        if (count > left) count = (int)left;
    }
    jint result = (*env)->CallIntMethod(env, input->host, input->read, input->scratch, 0, count);
    if (capture_exception(input, env)) return AVERROR(EIO);
    if (interrupt_callback(input)) return AVERROR_EXIT;
    if (result == -1) return AVERROR_EOF;
    if (result <= 0 || result > count) return AVERROR(EIO);
    if (input->deadline) input->probe_read += result;
    (*env)->GetByteArrayRegion(env, input->scratch, 0, result, (jbyte *)buffer);
    if (capture_exception(input, env)) return AVERROR(EIO);
    return result;
}
static int64_t seek_callback(void *opaque, int64_t offset, int whence) {
    Input *input = opaque;
    JNIEnv *env = current_env(input);
    if (!env || interrupt_callback(input)) return AVERROR_EXIT;
    jlong length = (*env)->CallLongMethod(env, input->host, input->size);
    if (capture_exception(input, env)) return AVERROR(EIO);
    if (whence == AVSEEK_SIZE) return length >= 0 ? length : AVERROR(ENOSYS);
    if (!input->can_seek) return AVERROR(ENOSYS);
    whence &= ~AVSEEK_FORCE;
    int64_t base;
    if (whence == SEEK_SET) base = 0;
    else if (whence == SEEK_END && length >= 0) base = length;
    else if (whence == SEEK_CUR) {
        base = (*env)->CallLongMethod(env, input->host, input->position);
        if (capture_exception(input, env)) return AVERROR(EIO);
    } else return AVERROR(ENOSYS);
    int64_t target;
    if (__builtin_add_overflow(base, offset, &target) || target < 0 || (length >= 0 && target > length)) return AVERROR(EINVAL);
    (*env)->CallVoidMethod(env, input->host, input->seek, (jlong)target);
    if (capture_exception(input, env)) return AVERROR(EIO);
    return target;
}
static int deny_nested_io(AVFormatContext *context, AVIOContext **io, const char *url, int flags, AVDictionary **options) {
    (void)context; (void)io; (void)url; (void)flags; (void)options;
    return AVERROR(EPERM);
}
static void free_input(JNIEnv *env, Input *input) {
    if (!input) return;
    avformat_close_input(&input->format);
    if (input->io) { av_freep(&input->io->buffer); avio_context_free(&input->io); }
    if (input->scratch) (*env)->DeleteGlobalRef(env, input->scratch);
    if (input->expected_sizes) (*env)->DeleteGlobalRef(env, input->expected_sizes);
    if (input->expected_positions) (*env)->DeleteGlobalRef(env, input->expected_positions);
    if (input->expected_timestamps) (*env)->DeleteGlobalRef(env, input->expected_timestamps);
    if (input->host) (*env)->DeleteGlobalRef(env, input->host);
    if (input->failure) (*env)->DeleteGlobalRef(env, input->failure);
    free(input);
}
static int metadata_is_safe(const AVDictionary *dict, size_t *total) {
    const AVDictionaryEntry *entry = NULL;
    while ((entry = av_dict_iterate(dict, entry))) {
        size_t key = strlen(entry->key), value = strlen(entry->value);
        if (key > PROBE_BYTES || value > PROBE_BYTES || *total > PROBE_BYTES - key || *total + key > PROBE_BYTES - value) return 0;
        *total += key + value;
        if (av_stristr(entry->key, "encrypt") || av_stristr(entry->key, "drm")) return 0;
    }
    return 1;
}
/* Prepare the admitted container from the current AVIO position without opening another host lease. */
static int prepare_input(Input *input) {
    input->format = avformat_alloc_context();
    if (!input->format) return AVERROR_INVALIDDATA;
    input->format->pb = input->io;
    input->format->flags |= AVFMT_FLAG_CUSTOM_IO;
    if (!input->positional) input->format->flags |= AVFMT_FLAG_FAST_SEEK;
    input->format->io_open = deny_nested_io;
    input->format->interrupt_callback = (AVIOInterruptCB){ interrupt_callback, input };
    input->format->probesize = PROBE_BYTES;
    input->format->max_analyze_duration = PREPARE_DEADLINE_US;
    input->format->max_probe_packets = 2500;
    input->format->max_streams = 32;
    input->format->max_index_size = input->positional ? 8 * PROBE_BYTES : PROBE_BYTES;
    input->deadline = av_gettime_relative() + PREPARE_DEADLINE_US;
    const char *format_name = input->container == 1 ? "flac" : input->container == 2 ? "mov" : "caf";
    const AVInputFormat *format = av_find_input_format(format_name);
    // avformat_find_stream_info can decode during probing; admission must precede every decoder.
    AVDictionary *options = NULL;
    if (input->positional && input->container == 2 && av_dict_set(&options, "advanced_editlist", "0", 0) < 0)
        return AVERROR(ENOMEM);
    int open_result = format ? avformat_open_input(&input->format, NULL, format, &options) : AVERROR_INVALIDDATA;
    int unused_options = av_dict_count(options);
    av_dict_free(&options);
    if (open_result < 0 || unused_options) return AVERROR_INVALIDDATA;
    if (input->failure || input->terminal || interrupt_callback(input)) return AVERROR_INVALIDDATA;
    // FLAC headers do not populate channel/rate until parsed; inspect the sole
    // stream directly rather than calling av_find_best_stream before validation.
    if (input->format->nb_streams != 1) return AVERROR_INVALIDDATA;
    int index = 0;
    size_t metadata_size = 0;
    if (!metadata_is_safe(input->format->metadata, &metadata_size) || !metadata_is_safe(input->format->streams[index]->metadata, &metadata_size)) return AVERROR_INVALIDDATA;
    AVCodecParameters *parameters = input->format->streams[index]->codecpar;
    if (input->format->streams[index]->time_base.num <= 0 || input->format->streams[index]->time_base.den <= 0) return AVERROR_INVALIDDATA;
    for (int i = 0; i < parameters->nb_coded_side_data; i++) {
        enum AVPacketSideDataType type = parameters->coded_side_data[i].type;
        if (type == AV_PKT_DATA_ENCRYPTION_INFO || type == AV_PKT_DATA_ENCRYPTION_INIT_INFO) input->protected_content = 1;
    }
    enum AVCodecID expected_codec = input->container == 1 ? AV_CODEC_ID_FLAC : AV_CODEC_ID_ALAC;
    if (parameters->codec_id != expected_codec || parameters->codec_type != AVMEDIA_TYPE_AUDIO ||
        !parameters->extradata || parameters->nb_coded_side_data != 0) return AVERROR_INVALIDDATA;
    int bits, channels, rate;
    if (expected_codec == AV_CODEC_ID_FLAC) {
        if (parameters->extradata_size != 34) return AVERROR_INVALIDDATA;
        uint64_t streaminfo = AV_RB64(parameters->extradata + 10);
        rate = (int)(streaminfo >> 44);
        channels = (int)((streaminfo >> 41) & 7) + 1;
        bits = (int)((streaminfo >> 36) & 31) + 1;
    } else {
        // ALACSpecificConfig follows a 12-byte atom preamble; FFmpeg's pinned demuxers
        // produce the 36-byte cookie for both MOV and CAF without opening a decoder.
        const uint8_t *cookie = parameters->extradata;
        if (parameters->extradata_size != 36 || AV_RB32(cookie) != 36 || memcmp(cookie + 4, "alac", 4) ||
            AV_RB32(cookie + 8) != 0 || cookie[16] != 0) return AVERROR_INVALIDDATA;
        uint32_t max_frame = AV_RB32(cookie + 12);
        bits = cookie[17]; channels = cookie[21]; rate = (int)AV_RB32(cookie + 32);
        if (channels < 1 || channels > 2 || max_frame == 0 || max_frame > 1048576U / (unsigned)channels ||
            (input->container == 3 && max_frame != (uint32_t)input->caf_frames_per_packet))
            return AVERROR_INVALIDDATA;
    }
    if ((parameters->sample_rate > 0 && parameters->sample_rate != rate) ||
        (parameters->ch_layout.nb_channels > 0 && parameters->ch_layout.nb_channels != channels)) return AVERROR_INVALIDDATA;
    parameters->sample_rate = rate;
    parameters->bits_per_raw_sample = bits;
    if (!parameters->ch_layout.nb_channels) {
        parameters->ch_layout.order = AV_CHANNEL_ORDER_UNSPEC;
        parameters->ch_layout.nb_channels = channels;
    }
    if (channels > 2) {
        AVChannelLayout expected = {0};
        if (expected_codec != AV_CODEC_ID_FLAC || !input->admitted_flac_mask ||
            av_channel_layout_from_mask(&expected, input->admitted_flac_mask) < 0 ||
            expected.nb_channels != channels || av_channel_layout_compare(&expected, &parameters->ch_layout) != 0) {
            av_channel_layout_uninit(&expected); return AVERROR_INVALIDDATA;
        }
        av_channel_layout_uninit(&expected);
    } else if (input->admitted_flac_mask) return AVERROR_INVALIDDATA;
    if (parameters->codec_id != expected_codec ||
        !(bits == 16 || bits == 20 || bits == 24 || bits == 32 || (expected_codec == AV_CODEC_ID_FLAC && (bits == 8 || bits == 12))) ||
        parameters->nb_coded_side_data != 0 ||
        parameters->sample_rate <= 0 || parameters->sample_rate > 384000 ||
        parameters->ch_layout.nb_channels < 1 || (parameters->ch_layout.nb_channels > 2 &&
            !(expected_codec == AV_CODEC_ID_FLAC && (channels == 6 || channels == 8) && input->admitted_flac_mask)) ||
        parameters->extradata_size <= 0 || parameters->extradata_size > PROBE_BYTES) return AVERROR_INVALIDDATA;
    if (input->container == 3 && (input->caf_valid_frames <= 0 || parameters->initial_padding != 0 ||
        input->format->streams[index]->duration != input->caf_valid_frames ||
        input->format->streams[index]->time_base.num != 1 || input->format->streams[index]->time_base.den != parameters->sample_rate))
        return AVERROR_INVALIDDATA;
    input->stream_index = index;
    input->header_index_entries = avformat_index_get_entries_count(input->format->streams[index]);
    input->codec_wire = expected_codec == AV_CODEC_ID_FLAC ? 1 : 2;
    input->deadline = 0;
    return 0;
}
static jlong native_open(JNIEnv *env, jclass cls, jobject host, jint container, jlong valid_frames,
                         jint remainder, jlong packet_count, jint frames_per_packet, jboolean positional, jintArray packet_sizes,
                         jlongArray packet_positions, jlongArray packet_timestamps, jint flac_mask) {
    (void)cls;
    if (container < 1 || container > 3) return 0;
    if ((container != 1 && flac_mask != 0) || (flac_mask != 0 && !usbdac_layout_channels((uint32_t)flac_mask))) return 0;
    if (container == 3) {
        int64_t total, accounted;
        if (valid_frames <= 0 || remainder < 0 || packet_count <= 0 || packet_count > (positional ? 131072 : 4096) || frames_per_packet <= 0 ||
            remainder >= frames_per_packet || __builtin_mul_overflow((int64_t)packet_count, (int64_t)frames_per_packet, &total) ||
            __builtin_add_overflow((int64_t)valid_frames, (int64_t)remainder, &accounted) || total != accounted) return 0;
        if (positional && (!packet_sizes || (*env)->GetArrayLength(env, packet_sizes) != packet_count)) return 0;
    } else if (valid_frames != -1 || remainder != 0 || packet_count != 0 || frames_per_packet != 0) return 0;
    if (positional) {
        if (!packet_sizes || !packet_positions || !packet_timestamps) return 0;
        jsize n = (*env)->GetArrayLength(env, packet_sizes);
        if (n <= 0 || n > 131072 || (*env)->GetArrayLength(env, packet_positions) != n ||
            (*env)->GetArrayLength(env, packet_timestamps) != n) return 0;
        if (container == 3 && n != packet_count) return 0;
    }
    Input *input = calloc(1, sizeof(*input));
    if (!input) return 0;
    input->container = container;
    input->admitted_flac_mask = (uint32_t)flac_mask;
    input->positional = positional;
    input->caf_valid_frames = valid_frames;
    input->caf_remainder = remainder;
    input->caf_frames_per_packet = frames_per_packet;
    (*env)->GetJavaVM(env, &input->vm);
    input->host = (*env)->NewGlobalRef(env, host);
    jbyteArray scratch = (*env)->NewByteArray(env, IO_BUFFER_BYTES);
    if (!input->host || !scratch) { free_input(env, input); return 0; }
    input->scratch = (*env)->NewGlobalRef(env, scratch);
    (*env)->DeleteLocalRef(env, scratch);
    if (!input->scratch || (*env)->ExceptionCheck(env)) { free_input(env, input); return 0; }
    jclass host_class = (*env)->GetObjectClass(env, host);
    if (!host_class || (*env)->ExceptionCheck(env)) { free_input(env, input); return 0; }
#define LOOKUP(field, name, signature) do { \
    input->field = (*env)->GetMethodID(env, host_class, name, signature); \
    if (!input->field || (*env)->ExceptionCheck(env)) { (*env)->DeleteLocalRef(env, host_class); free_input(env, input); return 0; } \
} while (0)
    LOOKUP(read, "read", "([BII)I");
    LOOKUP(seek, "seek", "(J)V");
    LOOKUP(size, "size", "()J");
    LOOKUP(position, "position", "()J");
    LOOKUP(seekable, "isSeekable", "()Z");
    LOOKUP(cancelled, "isCancelled", "()Z");
#undef LOOKUP
    (*env)->DeleteLocalRef(env, host_class);
    if (!input->scratch) { free_input(env, input); return 0; }
    uint8_t *buffer = av_malloc(IO_BUFFER_BYTES);
    if (!buffer) { free_input(env, input); return 0; }
    jboolean can_seek = (*env)->CallBooleanMethod(env, host, input->seekable);
    if (capture_exception(input, env)) { av_free(buffer); goto fail; }
    input->can_seek = can_seek;
    input->io = avio_alloc_context(buffer, IO_BUFFER_BYTES, 0, input, read_callback, NULL, seek_callback);
    if (!input->io) { av_free(buffer); goto fail; }
    input->io->seekable = can_seek ? AVIO_SEEKABLE_NORMAL : 0;
    if (input->positional) input->io->direct = 1;
    if (prepare_input(input) < 0) goto fail;
    if (input->positional && container == 3) {
        AVStream *stream = input->format->streams[input->stream_index];
        if (avformat_index_get_entries_count(stream) != packet_count) goto fail;
        input->deadline = av_gettime_relative() + PREPARE_DEADLINE_US;
        int64_t position = 0;
        for (jlong i = 0; i < packet_count; ++i) {
            if ((i & 255) == 0 && interrupt_callback(input)) goto fail;
            jint size;
            (*env)->GetIntArrayRegion(env, packet_sizes, (jsize)i, 1, &size);
            if (capture_exception(input, env)) goto fail;
            const AVIndexEntry *entry = avformat_index_get_entry(stream, (int)i);
            if (!entry || size <= 0 || size > 8 * PROBE_BYTES || entry->pos != position ||
                entry->timestamp != i * (int64_t)frames_per_packet || __builtin_add_overflow(position, (int64_t)size, &position)) goto fail;
        }
        input->deadline = 0;
    }
    if (input->positional && container == 2) {
        AVStream *stream = input->format->streams[input->stream_index];
        jsize count = (*env)->GetArrayLength(env, packet_sizes);
        if (avformat_index_get_entries_count(stream) != count) goto fail;
        input->deadline = av_gettime_relative() + PREPARE_DEADLINE_US;
        for (jsize i = 0; i < count; ++i) {
            if ((i & 255) == 0 && interrupt_callback(input)) goto fail;
            jint size; jlong position, timestamp;
            (*env)->GetIntArrayRegion(env, packet_sizes, i, 1, &size);
            if (capture_exception(input, env)) goto fail;
            (*env)->GetLongArrayRegion(env, packet_positions, i, 1, &position);
            if (capture_exception(input, env)) goto fail;
            (*env)->GetLongArrayRegion(env, packet_timestamps, i, 1, &timestamp);
            if (capture_exception(input, env)) goto fail;
            const AVIndexEntry *entry = avformat_index_get_entry(stream, i);
            if (!entry || size <= 0 || size > 8 * PROBE_BYTES || entry->pos != position ||
                entry->timestamp != timestamp || entry->size != size) goto fail;
        }
        input->deadline = 0;
    }
    AVStream *admitted = input->format->streams[input->stream_index];
    input->admitted_codec = admitted->codecpar->codec_id;
    input->admitted_bits = admitted->codecpar->bits_per_raw_sample;
    input->admitted_rate = admitted->codecpar->sample_rate;
    input->admitted_channels = admitted->codecpar->ch_layout.nb_channels;
    input->admitted_timebase = admitted->time_base;
    input->admitted_duration = admitted->duration;
    if (input->container == 1) memcpy(input->admitted_flac_streaminfo, admitted->codecpar->extradata, 34);
    if (input->positional) {
        input->expected_count = (*env)->GetArrayLength(env, packet_sizes);
        input->expected_sizes = (*env)->NewGlobalRef(env, packet_sizes);
        if (capture_exception(input, env) || !input->expected_sizes) goto fail;
        input->expected_positions = (*env)->NewGlobalRef(env, packet_positions);
        if (capture_exception(input, env) || !input->expected_positions) goto fail;
        input->expected_timestamps = (*env)->NewGlobalRef(env, packet_timestamps);
        if (capture_exception(input, env) || !input->expected_timestamps) goto fail;
        input->last_packet = -1;
    }
    return (jlong)(intptr_t)input;
fail:
    if (input->failure) {
        jthrowable error = (*env)->NewLocalRef(env, input->failure);
        free_input(env, input);
        (*env)->Throw(env, error);
        (*env)->DeleteLocalRef(env, error);
    } else if (input->protected_content) {
        jclass error = (*env)->FindClass(env, "dev/usbdac/player/SourceProtectionException");
        free_input(env, input);
        if (error) { (*env)->ThrowNew(env, error, "Protected codec initialization data"); (*env)->DeleteLocalRef(env, error); }
    } else free_input(env, input);
    return 0;
}
static void put32(uint8_t *p, uint32_t value) {
    for (unsigned i = 0; i < 4; i++) p[i] = (uint8_t)(value >> (8 * i));
}
static void put64(uint8_t *p, uint64_t value) {
    for (unsigned i = 0; i < 8; i++) p[i] = (uint8_t)(value >> (8 * i));
}
static void io_exception(JNIEnv *env, const char *message) {
    jclass cls = (*env)->FindClass(env, "dev/usbdac/formats/essential/NativeFormatException");
    if (cls) { (*env)->ThrowNew(env, cls, message); (*env)->DeleteLocalRef(env, cls); }
}
/* Versioned, owned descriptor: native details remain private to this module. */
static jbyteArray native_descriptor(JNIEnv *env, jclass cls, jlong handle) {
    (void)cls;
    Input *input = (Input *)(intptr_t)handle;
    if (!input || !input->format) { io_exception(env, "Native input is closed"); return NULL; }
    if (input->positional && input->at_end) return NULL;
    AVStream *stream = input->format->streams[input->stream_index];
    AVCodecParameters *p = stream->codecpar;
    int size = (input->admitted_flac_mask ? 64 : 56) + p->extradata_size;
    uint8_t *buffer = av_malloc(size);
    if (!buffer) { io_exception(env, "Descriptor allocation failed"); return NULL; }
    memcpy(buffer, input->admitted_flac_mask ? "UFD5" : "UFD4", 4);
    put32(buffer + 4, input->codec_wire); put32(buffer + 8, input->container);
    put32(buffer + 12, p->sample_rate); put32(buffer + 16, p->ch_layout.nb_channels);
    put32(buffer + 20, p->bits_per_raw_sample); put32(buffer + 24, stream->time_base.num);
    put32(buffer + 28, stream->time_base.den); put64(buffer + 32, (uint64_t)stream->duration);
    put64(buffer + 40, (uint64_t)input->caf_valid_frames); put32(buffer + 48, input->caf_remainder);
    put32(buffer + 52, p->extradata_size);
    if (input->admitted_flac_mask) { put32(buffer + 56, input->admitted_flac_mask); put32(buffer + 60, 0); }
    memcpy(buffer + (input->admitted_flac_mask ? 64 : 56), p->extradata, p->extradata_size);
    jbyteArray result = (*env)->NewByteArray(env, size);
    if (result) (*env)->SetByteArrayRegion(env, result, 0, size, (jbyte *)buffer);
    av_free(buffer);
    return result;
}
/* Preserve packet timebase units; unrecognized side data is rejected, never silently stripped. */
static jbyteArray native_next_packet(JNIEnv *env, jclass cls, jlong handle) {
    (void)cls;
    Input *input = (Input *)(intptr_t)handle;
    if (!input || !input->format) { io_exception(env, "Native input is closed"); return NULL; }
    AVPacket *packet = av_packet_alloc();
    if (!packet) { io_exception(env, "Packet allocation failed"); return NULL; }
    int result = av_read_frame(input->format, packet);
    if (result == AVERROR_EOF && !input->failure && !input->terminal) {
        av_packet_free(&packet);
        if (input->positional && input->last_packet != input->expected_count - 1 && !(input->seeking && input->seek_target >= input->admitted_duration))
            io_exception(env, "Native source ended before admitted final packet");
        return NULL;
    }
    if (result < 0 || input->failure || input->terminal) {
        av_packet_free(&packet);
        if (input->failure) { (*env)->Throw(env, input->failure); } else io_exception(env, "Native demux failed");
        return NULL;
    }
    enum PacketAdmission admission = input->container == 3 ?
        admit_caf_packet(packet, input->stream_index, 8 * 1024 * 1024, input->caf_valid_frames, input->caf_remainder, input->caf_frames_per_packet) :
        admit_packet(packet, input->stream_index, 8 * 1024 * 1024);
    if (admission != PACKET_CLEAR) {
        av_packet_free(&packet);
        if (admission == PACKET_PROTECTED) {
            jclass error = (*env)->FindClass(env, "dev/usbdac/player/SourceProtectionException");
            if (error) { (*env)->ThrowNew(env, error, "Protected native packet"); (*env)->DeleteLocalRef(env, error); }
        } else io_exception(env, admission == PACKET_CORRUPT ? "Corrupt, empty or oversized native packet" : "Unqualified native packet side data");
        return NULL;
    }
    if (input->positional) {
        jsize low = input->last_packet + 1, high = input->expected_count;
        if (input->seeking) {
            low = 0;
            while (low < high) {
                jsize middle = low + (high - low) / 2; jlong value;
                (*env)->GetLongArrayRegion(env, input->expected_timestamps, middle, 1, &value);
                if (capture_exception(input, env)) { av_packet_free(&packet); (*env)->Throw(env, input->failure); return NULL; }
                if (value < packet->pts) low = middle + 1; else high = middle;
            }
        }
        jlong stamp = -1, position = -1, next = input->admitted_duration; jint expected_size = 0;
        if (low < input->expected_count) {
            (*env)->GetLongArrayRegion(env, input->expected_timestamps, low, 1, &stamp);
            if (capture_exception(input, env)) { av_packet_free(&packet); (*env)->Throw(env, input->failure); return NULL; }
            (*env)->GetLongArrayRegion(env, input->expected_positions, low, 1, &position);
            if (capture_exception(input, env)) { av_packet_free(&packet); (*env)->Throw(env, input->failure); return NULL; }
            (*env)->GetIntArrayRegion(env, input->expected_sizes, low, 1, &expected_size);
            if (capture_exception(input, env)) { av_packet_free(&packet); (*env)->Throw(env, input->failure); return NULL; }
            if (low + 1 < input->expected_count) (*env)->GetLongArrayRegion(env, input->expected_timestamps, low + 1, 1, &next);
        }
        if (capture_exception(input, env)) { av_packet_free(&packet); (*env)->Throw(env, input->failure); return NULL; }
        if (low >= input->expected_count || stamp != packet->pts || packet->dts != stamp || position != packet->pos || expected_size != packet->size ||
            next <= stamp || packet->duration != next - stamp ||
            (input->seeking && (stamp > input->seek_target || next <= input->seek_target))) {
            av_packet_free(&packet); input->terminal = 1; io_exception(env, "Native packet differs from admitted sample table"); return NULL;
        }
        input->last_packet = low; input->seeking = 0;
    }
    int length = 32 + packet->size;
    uint8_t *wire = av_malloc(length);
    if (!wire) { av_packet_free(&packet); io_exception(env, "Packet allocation failed"); return NULL; }
    memcpy(wire, "UFP1", 4); put64(wire + 4, (uint64_t)packet->pts); put64(wire + 12, (uint64_t)packet->dts);
    put64(wire + 20, (uint64_t)packet->duration); put32(wire + 28, packet->size);
    memcpy(wire + 32, packet->data, packet->size);
    jbyteArray output = (*env)->NewByteArray(env, length);
    if (output) (*env)->SetByteArrayRegion(env, output, 0, length, (jbyte *)wire);
    av_free(wire); av_packet_free(&packet);
    return output;
}
static void native_seek(JNIEnv *env, jclass cls, jlong handle, jlong timestamp) {
    (void)cls;
    Input *input = (Input *)(intptr_t)handle;
    if (!input || !input->format || !input->can_seek || timestamp < 0 || input->terminal || input->failure) {
        io_exception(env, "Input is closed, failed or not seekable"); return;
    }
    if (input->positional && timestamp >= input->admitted_duration) {
        input->at_end = 1; input->seeking = 0; input->last_packet = input->expected_count - 1; return;
    }
    int64_t target_us = 0;
    jlong source_length = -1;
    int prefer_rewind = 0;
    if (input->container == 1) {
        target_us = av_rescale_q(timestamp, input->admitted_timebase, AV_TIME_BASE_Q);
        source_length = (*env)->CallLongMethod(env, input->host, input->size);
        if (capture_exception(input, env)) { (*env)->Throw(env, input->failure); return; }
        prefer_rewind = prefer_bounded_flac_rewind(input->container, input->header_index_entries,
            source_length, target_us, PROBE_BYTES, PREPARE_DEADLINE_US);
    }
    const char *failure_stage = "indexed-or-binary-seek";
    int status = prefer_rewind ? AVERROR(ENOSYS) :
        avformat_seek_file(input->format, input->stream_index, INT64_MIN, timestamp, timestamp, AVSEEK_FLAG_BACKWARD);
    if (input->failure) { (*env)->Throw(env, input->failure); return; }
    if (status < 0 && !input->terminal && input->container == 1) {
        /* Only small, known-length inputs and at most two seconds of preroll can restart. */
        if (source_length < 0 || source_length > PROBE_BYTES || target_us < 0 || target_us > PREPARE_DEADLINE_US) {
            io_exception(env, "Native seek failed; bounded rewind unavailable"); return;
        }
        avformat_close_input(&input->format);
        av_freep(&input->io->buffer); avio_context_free(&input->io);
        (*env)->CallVoidMethod(env, input->host, input->seek, (jlong)0);
        if (capture_exception(input, env)) { (*env)->Throw(env, input->failure); return; }
        uint8_t *buffer = av_malloc(IO_BUFFER_BYTES);
        if (!buffer) { io_exception(env, "Seek buffer allocation failed"); return; }
        input->io = avio_alloc_context(buffer, IO_BUFFER_BYTES, 0, input, read_callback, NULL, seek_callback);
        if (!input->io) { av_free(buffer); io_exception(env, "Seek AVIO allocation failed"); return; }
        input->io->seekable = AVIO_SEEKABLE_NORMAL;
        input->probe_read = 0;
        failure_stage = "rewind-header";
        status = prepare_input(input);
        if (status >= 0) {
            AVStream *next = input->format->streams[input->stream_index];
            AVCodecParameters *parameters = next->codecpar;
            if (parameters->codec_id != input->admitted_codec || parameters->bits_per_raw_sample != input->admitted_bits ||
                parameters->sample_rate != input->admitted_rate || parameters->ch_layout.nb_channels != input->admitted_channels ||
                parameters->extradata_size != 34 || memcmp(parameters->extradata, input->admitted_flac_streaminfo, 34) ||
                av_cmp_q(next->time_base, input->admitted_timebase) || next->duration != input->admitted_duration) {
                failure_stage = "rewind-descriptor";
                status = AVERROR_INVALIDDATA;
            }
        }
    }
    if (input->failure) { (*env)->Throw(env, input->failure); return; }
    if (status < 0 || input->terminal) {
        char message[160];
        snprintf(message, sizeof(message), "Native seek failed: stage=%s status=%d terminal=%d headerIndex=%d",
            failure_stage, status, input->terminal, input->header_index_entries);
        io_exception(env, message);
    } else if (input->positional) { input->at_end = 0; input->seeking = 1; input->seek_target = timestamp; input->last_packet = -1; }
}
static void native_close(JNIEnv *env, jclass cls, jlong handle) {
    (void)cls;
    free_input(env, (Input *)(intptr_t)handle);
}
int register_decoder(JNIEnv *env);
int register_ffmpeg_host_input(JNIEnv *env);
JNIEXPORT jint JNICALL JNI_OnLoad(JavaVM *vm, void *reserved) {
    (void)reserved;
    JNIEnv *env = NULL;
    if ((*vm)->GetEnv(vm, (void **)&env, JNI_VERSION_1_6) != JNI_OK) return JNI_ERR;
    jclass cls = (*env)->FindClass(env, "dev/usbdac/formats/essential/NativeInput");
    if (!cls) return JNI_ERR;
    const JNINativeMethod methods[] = {
        {"nativeOpen", "(Ldev/usbdac/formats/essential/NativeHostIo;IJIJIZ[I[J[JI)J", (void *)native_open},
        {"nativeClose", "(J)V", (void *)native_close},
        {"nativeDescriptor", "(J)[B", (void *)native_descriptor},
        {"nativeNextPacket", "(J)[B", (void *)native_next_packet},
        {"nativeSeek", "(JJ)V", (void *)native_seek}
    };
    int result = (*env)->RegisterNatives(env, cls, methods, 5);
    (*env)->DeleteLocalRef(env, cls);
    if (result != 0 || register_decoder(env) != 0 || register_ffmpeg_host_input(env) != 0) return JNI_ERR;
    return JNI_VERSION_1_6;
}
