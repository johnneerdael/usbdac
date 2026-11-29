/* GPL-3.0-only. Serialized Media3 host callbacks; no native protocol or nested open. */
#include <jni.h>
#include <errno.h>
#include <stdint.h>
#include <stdio.h>
#include <stdlib.h>
#include <string.h>
#include <libavcodec/codec_id.h>
#include <libavcodec/codec_desc.h>
#include <libavcodec/packet.h>
#include <libavformat/avformat.h>
#include <libavutil/error.h>
#include <libavutil/mem.h>
#include <libavutil/time.h>
#include "packet_admission.h"
#include "ffmpeg_codec_allowlist.h"

#define BUF 65536
#define MAX_EXTRA (1024 * 1024)
#define MAX_PACKET (8 * 1024 * 1024)
#define CALL_BUDGET (16LL * 1024 * 1024)
#define CALL_DEADLINE 2000000

typedef struct HostInput {
    JavaVM *vm; jobject host; jbyteArray scratch; jthrowable error;
    jmethodID read, seek, size, position, cancelled;
    AVFormatContext *format; AVIOContext *io;
    int seekable, terminal, stream, protected_failure; const char *failure_reason; int64_t deadline, consumed;
    enum AVCodecID codec; int clock_frame_samples; int64_t clock_total_samples, next_frame;
} HostInput;
static JNIEnv *env_for(HostInput *i) { JNIEnv *e = NULL; return (*i->vm)->GetEnv(i->vm, (void **)&e, JNI_VERSION_1_6) == JNI_OK ? e : NULL; }
static int capture(HostInput *i, JNIEnv *e) {
    if (!(*e)->ExceptionCheck(e)) return 0;
    jthrowable value = (*e)->ExceptionOccurred(e); (*e)->ExceptionClear(e);
    if (!i->error) i->error = (*e)->NewGlobalRef(e, value);
    (*e)->DeleteLocalRef(e, value); i->terminal = 1; return 1;
}
static int interrupted(void *opaque) {
    HostInput *i = opaque; JNIEnv *e = env_for(i);
    if (!e || i->terminal || (i->deadline && av_gettime_relative() > i->deadline)) { if (!i->failure_reason) i->failure_reason = "Native source deadline or interruption"; i->terminal = 1; return 1; }
    jboolean cancelled = (*e)->CallBooleanMethod(e, i->host, i->cancelled);
    if (capture(i, e) || cancelled) { if (!i->failure_reason) i->failure_reason = "Native source cancelled"; i->terminal = 1; return 1; }
    return 0;
}
static int read_host(void *opaque, uint8_t *out, int length) {
    HostInput *i = opaque; JNIEnv *e = env_for(i);
    if (!e || interrupted(i)) return AVERROR_EXIT;
    int count = length < BUF ? length : BUF;
    if (count <= 0 || i->consumed > CALL_BUDGET - count) { i->terminal = 1; return AVERROR(ENOBUFS); }
    jint n = (*e)->CallIntMethod(e, i->host, i->read, i->scratch, 0, count);
    if (capture(i, e) || interrupted(i)) return AVERROR_EXIT;
    if (n == -1) return AVERROR_EOF;
    if (n <= 0 || n > count) { i->terminal = 1; return AVERROR(EIO); }
    (*e)->GetByteArrayRegion(e, i->scratch, 0, n, (jbyte *)out);
    if (capture(i, e)) return AVERROR(EIO);
    i->consumed += n; return n;
}
static int64_t seek_host(void *opaque, int64_t offset, int whence) {
    HostInput *i = opaque; JNIEnv *e = env_for(i);
    if (!e || interrupted(i)) return AVERROR_EXIT;
    jlong size = (*e)->CallLongMethod(e, i->host, i->size);
    if (capture(i, e)) return AVERROR(EIO);
    if (whence == AVSEEK_SIZE) return size >= 0 ? size : AVERROR(ENOSYS);
    if (!i->seekable) return AVERROR(ENOSYS);
    whence &= ~AVSEEK_FORCE; int64_t base;
    if (whence == SEEK_SET) base = 0;
    else if (whence == SEEK_END && size >= 0) base = size;
    else if (whence == SEEK_CUR) { base = (*e)->CallLongMethod(e, i->host, i->position); if (capture(i, e)) return AVERROR(EIO); }
    else return AVERROR(ENOSYS);
    int64_t target;
    if (__builtin_add_overflow(base, offset, &target) || target < 0 || (size >= 0 && target > size)) return AVERROR(EINVAL);
    (*e)->CallVoidMethod(e, i->host, i->seek, (jlong)target);
    return capture(i, e) ? AVERROR(EIO) : target;
}
static int deny_io(AVFormatContext *f, AVIOContext **io, const char *url, int flags, AVDictionary **options) {
    (void)f; (void)io; (void)url; (void)flags; (void)options; return AVERROR(EPERM);
}
static void dispose(JNIEnv *e, HostInput *i) {
    if (!i) return;
    avformat_close_input(&i->format);
    if (i->io) { av_freep(&i->io->buffer); avio_context_free(&i->io); }
    if (i->scratch) (*e)->DeleteGlobalRef(e, i->scratch);
    if (i->host) (*e)->DeleteGlobalRef(e, i->host);
    if (i->error) (*e)->DeleteGlobalRef(e, i->error);
    free(i);
}
static void raise_error(JNIEnv *e, HostInput *i, const char *message) {
    if (i && i->error) { (*e)->Throw(e, i->error); return; }
    if (i && i->failure_reason) message = i->failure_reason;
    jclass cls = (*e)->FindClass(e, i && i->protected_failure ? "dev/usbdac/player/SourceProtectionException" : "java/io/IOException");
    if (cls) { (*e)->ThrowNew(e, cls, message); (*e)->DeleteLocalRef(e, cls); }
}
static int allowed_format(const char *s) {
    static const char *const names[] = {"aiff", "asf", "ape", "tak", "tta", "shorten", "mpc", "mpc8", "au", "dts", "ac3", "eac3", "truehd", "mlp", "oma", "rm", "ogg", "matroska", "mov", "amr", "w64", "wav"};
    for (size_t n = 0; n < sizeof(names)/sizeof(names[0]); ++n) if (!strcmp(s, names[n])) return 1;
    return 0;
}
static int allowed_pair(const char *name, enum AVCodecID id) {
    if (!allowed_general_codec(id)) return 0;
    if (!strcmp(name, "ape")) return id == AV_CODEC_ID_APE;
    if (!strcmp(name, "tak")) return id == AV_CODEC_ID_TAK;
    if (!strcmp(name, "tta")) return id == AV_CODEC_ID_TTA;
    if (!strcmp(name, "shorten")) return id == AV_CODEC_ID_SHORTEN;
    if (!strcmp(name, "mpc")) return id == AV_CODEC_ID_MUSEPACK7;
    if (!strcmp(name, "mpc8")) return id == AV_CODEC_ID_MUSEPACK8;
    if (!strcmp(name, "dts")) return id == AV_CODEC_ID_DTS;
    if (!strcmp(name, "ac3")) return id == AV_CODEC_ID_AC3;
    if (!strcmp(name, "eac3")) return id == AV_CODEC_ID_EAC3;
    if (!strcmp(name, "truehd")) return id == AV_CODEC_ID_TRUEHD;
    if (!strcmp(name, "mlp")) return id == AV_CODEC_ID_MLP;
    if (!strcmp(name, "asf")) return id == AV_CODEC_ID_WMAV1 || id == AV_CODEC_ID_WMAV2 || id == AV_CODEC_ID_WMAPRO || id == AV_CODEC_ID_WMALOSSLESS;
    if (!strcmp(name, "aiff") || !strcmp(name, "au")) return id == AV_CODEC_ID_PCM_S8 || id == AV_CODEC_ID_PCM_U8 ||
        id == AV_CODEC_ID_PCM_S16BE || id == AV_CODEC_ID_PCM_S16LE || id == AV_CODEC_ID_PCM_S24BE || id == AV_CODEC_ID_PCM_S24LE ||
        id == AV_CODEC_ID_PCM_S32BE || id == AV_CODEC_ID_PCM_S32LE || id == AV_CODEC_ID_PCM_F32BE || id == AV_CODEC_ID_PCM_F32LE ||
        id == AV_CODEC_ID_PCM_F64BE || id == AV_CODEC_ID_PCM_F64LE || id == AV_CODEC_ID_PCM_ALAW || id == AV_CODEC_ID_PCM_MULAW || id == AV_CODEC_ID_ADPCM_IMA_QT ||
        (!strcmp(name, "au") && (id == AV_CODEC_ID_ADPCM_G722 || id == AV_CODEC_ID_ADPCM_G726LE));
    if (!strcmp(name, "ogg")) return id == AV_CODEC_ID_VORBIS || id == AV_CODEC_ID_OPUS || id == AV_CODEC_ID_SPEEX;
    if (!strcmp(name, "matroska")) return id == AV_CODEC_ID_OPUS || id == AV_CODEC_ID_VORBIS || id == AV_CODEC_ID_AAC ||
        id == AV_CODEC_ID_AC3 || id == AV_CODEC_ID_EAC3 || id == AV_CODEC_ID_DTS || id == AV_CODEC_ID_TRUEHD || id == AV_CODEC_ID_MLP;
    if (!strcmp(name, "oma")) return id == AV_CODEC_ID_ATRAC3 || id == AV_CODEC_ID_ATRAC3P || id == AV_CODEC_ID_ATRAC3AL || id == AV_CODEC_ID_ATRAC3PAL;
    if (!strcmp(name, "rm")) return id == AV_CODEC_ID_COOK || id == AV_CODEC_ID_RALF || id == AV_CODEC_ID_SIPR || id == AV_CODEC_ID_RA_144 || id == AV_CODEC_ID_RA_288 || id == AV_CODEC_ID_ATRAC3 || id == AV_CODEC_ID_AAC;
    if (!strcmp(name, "amr")) return id == AV_CODEC_ID_AMR_NB || id == AV_CODEC_ID_AMR_WB;
    if (!strcmp(name, "mov")) return id == AV_CODEC_ID_AMR_NB || id == AV_CODEC_ID_AMR_WB;
    if (!strcmp(name, "wav") || !strcmp(name, "w64")) return id == AV_CODEC_ID_PCM_U8 || id == AV_CODEC_ID_PCM_S16LE ||
        id == AV_CODEC_ID_PCM_S24LE || id == AV_CODEC_ID_PCM_S32LE || id == AV_CODEC_ID_PCM_F32LE || id == AV_CODEC_ID_PCM_F64LE ||
        id == AV_CODEC_ID_PCM_ALAW || id == AV_CODEC_ID_PCM_MULAW || id == AV_CODEC_ID_ADPCM_IMA_WAV || id == AV_CODEC_ID_ADPCM_MS ||
        (!strcmp(name, "wav") && (id == AV_CODEC_ID_ATRAC3 || id == AV_CODEC_ID_ATRAC3P || id == AV_CODEC_ID_ATRAC9));
    return 0;
}
/* AVIO limits are not a demux allocation proof: callers must first apply the
 * selected format's bounded structural admission, including allocation limits. */
static jlong open_input(JNIEnv *e, jclass ignored, jobject host, jstring format_name, jstring codec_name, jboolean seekable, jboolean seek_after_header, jint frame_samples, jlong total_samples) {
    (void)ignored;
    const char *name = (*e)->GetStringUTFChars(e, format_name, NULL); if (!name) return 0;
    const char *codec = (*e)->GetStringUTFChars(e, codec_name, NULL);
    if (!codec) { (*e)->ReleaseStringUTFChars(e, format_name, name); return 0; }
    const AVCodecDescriptor *description = avcodec_descriptor_get_by_name(codec);
    enum AVCodecID expected_codec = description ? description->id : AV_CODEC_ID_NONE;
    const AVInputFormat *format = allowed_format(name) && allowed_pair(name, expected_codec) ? av_find_input_format(name) : NULL;
    (*e)->ReleaseStringUTFChars(e, codec_name, codec);
    (*e)->ReleaseStringUTFChars(e, format_name, name);
    if (!format || (expected_codec == AV_CODEC_ID_TAK ? (frame_samples <= 0 || total_samples <= 0) : (frame_samples != 0 || total_samples != 0))) {
        raise_error(e, NULL, "Unapproved native container or clock"); return 0;
    }
    HostInput *i = calloc(1, sizeof(*i)); if (!i) return 0;
    (*e)->GetJavaVM(e, &i->vm); i->seekable = seekable; i->codec = expected_codec; i->clock_frame_samples = frame_samples; i->clock_total_samples = total_samples;
    i->host = (*e)->NewGlobalRef(e, host); jbyteArray scratch = (*e)->NewByteArray(e, BUF);
    if (!i->host || !scratch) { dispose(e, i); return 0; }
    i->scratch = (*e)->NewGlobalRef(e, scratch); (*e)->DeleteLocalRef(e, scratch);
    jclass cls = (*e)->GetObjectClass(e, host);
    if (!cls || !i->scratch || (*e)->ExceptionCheck(e)) { dispose(e, i); return 0; }
#define LOOKUP(field, method, sig) do { i->field = (*e)->GetMethodID(e, cls, method, sig); if (!i->field || (*e)->ExceptionCheck(e)) { (*e)->DeleteLocalRef(e, cls); dispose(e, i); return 0; } } while (0)
    LOOKUP(read, "read", "([BII)I"); LOOKUP(seek, "seek", "(J)V"); LOOKUP(size, "size", "()J");
    LOOKUP(position, "position", "()J"); LOOKUP(cancelled, "isCancelled", "()Z");
#undef LOOKUP
    (*e)->DeleteLocalRef(e, cls);
    uint8_t *buffer = av_malloc(BUF); if (!buffer) { dispose(e, i); return 0; }
    i->io = avio_alloc_context(buffer, BUF, 0, i, read_host, NULL, seek_host);
    if (!i->io) { av_free(buffer); dispose(e, i); return 0; }
    i->io->seekable = seekable && !seek_after_header ? AVIO_SEEKABLE_NORMAL : 0;
    i->format = avformat_alloc_context(); if (!i->format) { dispose(e, i); return 0; }
    i->format->pb = i->io; i->format->flags |= AVFMT_FLAG_CUSTOM_IO; i->format->io_open = deny_io;
    i->format->interrupt_callback = (AVIOInterruptCB){ interrupted, i }; i->format->probesize = 1048576;
    i->format->max_streams = 16; i->format->max_index_size = 8 * 1048576;
    i->deadline = av_gettime_relative() + CALL_DEADLINE;
    int status = avformat_open_input(&i->format, NULL, format, NULL);
    if (status < 0 || i->terminal || i->error || interrupted(i) || i->format->nb_streams != 1) goto bad;
    AVStream *stream = i->format->streams[0]; AVCodecParameters *p = stream->codecpar;
    for (int n = 0; n < p->nb_coded_side_data; ++n) {
        enum AVPacketSideDataType type = p->coded_side_data[n].type;
        if (type == AV_PKT_DATA_ENCRYPTION_INFO || type == AV_PKT_DATA_ENCRYPTION_INIT_INFO) i->protected_failure = 1;
    }
    int deferred_geometry = p->codec_id == AV_CODEC_ID_AC3 || p->codec_id == AV_CODEC_ID_EAC3 || p->codec_id == AV_CODEC_ID_DTS ||
        p->codec_id == AV_CODEC_ID_TRUEHD || p->codec_id == AV_CODEC_ID_MLP || p->codec_id == AV_CODEC_ID_RALF;
    if (p->codec_type != AVMEDIA_TYPE_AUDIO || p->codec_id != (enum AVCodecID)expected_codec || p->nb_coded_side_data != 0 ||
        p->sample_rate < (deferred_geometry ? 0 : 1) || p->sample_rate > 384000 ||
        p->ch_layout.nb_channels < (deferred_geometry ? 0 : 1) || p->ch_layout.nb_channels > (deferred_geometry ? 8 : 2) ||
        p->extradata_size < 0 || p->extradata_size > MAX_EXTRA || p->block_align < 0 || p->block_align > MAX_PACKET ||
        p->bits_per_coded_sample < 0 || p->bits_per_coded_sample > 64 || p->initial_padding < 0 || p->trailing_padding < 0 || stream->time_base.num <= 0 || stream->time_base.den <= 0) goto bad;
    i->stream = 0; i->deadline = 0; if (seek_after_header && seekable) i->io->seekable = AVIO_SEEKABLE_NORMAL; return (jlong)(intptr_t)i;
bad:
    if (i->error) { jthrowable saved = (*e)->NewLocalRef(e, i->error); dispose(e, i); (*e)->Throw(e, saved); (*e)->DeleteLocalRef(e, saved); }
    else {
        int protected_failure = i->protected_failure; dispose(e, i);
        if (protected_failure) {
            jclass protection = (*e)->FindClass(e, "dev/usbdac/player/SourceProtectionException");
            if (protection) { (*e)->ThrowNew(e, protection, "Protected FFmpeg stream"); (*e)->DeleteLocalRef(e, protection); }
        } else raise_error(e, NULL, "FFmpeg header or source refused");
    }
    return 0;
}
static void put32(uint8_t *p, uint32_t v) { for (int n = 0; n < 4; ++n) p[n] = (uint8_t)(v >> (n * 8)); }
static void put64(uint8_t *p, uint64_t v) { for (int n = 0; n < 8; ++n) p[n] = (uint8_t)(v >> (n * 8)); }
static jbyteArray descriptor(JNIEnv *e, jclass ignored, jlong handle) {
    (void)ignored; HostInput *i = (HostInput *)(intptr_t)handle; if (!i || !i->format) { raise_error(e, i, "Source closed"); return NULL; }
    AVStream *s = i->format->streams[i->stream]; AVCodecParameters *p = s->codecpar;
    size_t size = 72 + (size_t)p->extradata_size; uint8_t *buffer = av_malloc(size); if (!buffer) return NULL;
    memcpy(buffer, "UFG1", 4); put32(buffer + 4, p->codec_id); put32(buffer + 8, p->sample_rate); put32(buffer + 12, p->ch_layout.nb_channels);
    put32(buffer + 16, p->bits_per_raw_sample); put32(buffer + 20, s->time_base.num); put32(buffer + 24, s->time_base.den);
    put64(buffer + 28, (uint64_t)s->duration); put32(buffer + 36, p->extradata_size);
    put32(buffer + 40, p->block_align); put32(buffer + 44, p->bits_per_coded_sample);
    put32(buffer + 48, p->profile); put32(buffer + 52, p->codec_tag);
    put32(buffer + 56, p->initial_padding); put32(buffer + 60, p->trailing_padding);
    put64(buffer + 64, (uint64_t)p->bit_rate);
    if (p->extradata_size) memcpy(buffer + 72, p->extradata, p->extradata_size);
    jbyteArray result = (*e)->NewByteArray(e, (jsize)size); if (result) (*e)->SetByteArrayRegion(e, result, 0, (jsize)size, (jbyte *)buffer);
    av_free(buffer); return result;
}
/* TAK parser emits complete frames after validating the pinned TAK header CRC.
 * Bind any missing timestamps to its independently admitted frame number/length. */
static int tak_packet_clock(HostInput *i, AVPacket *p) {
    if (p->size < 8 || p->data[0] != 0xff || p->data[1] != 0xa0) return 0;
    unsigned flags = p->data[2] & 7;
    uint32_t number = ((uint32_t)p->data[2] >> 3) | ((uint32_t)p->data[3] << 5) | ((uint32_t)p->data[4] << 13);
    int64_t start;
    if ((flags & 4) || number != (uint32_t)i->next_frame || __builtin_mul_overflow((int64_t)number, (int64_t)i->clock_frame_samples, &start) || start >= i->clock_total_samples) return 0;
    int64_t remaining = i->clock_total_samples - start;
    int duration = remaining < i->clock_frame_samples ? (int)remaining : i->clock_frame_samples;
    int last = remaining <= i->clock_frame_samples;
    if (!!(flags & 1) != last || ((flags & 1) && ((((unsigned)p->data[5] | ((unsigned)p->data[6] << 8)) & 0x3fff) + 1 != (unsigned)duration)) ||
        (p->duration > 0 && p->duration != duration) || (p->pts != AV_NOPTS_VALUE && p->pts != start) || (p->dts != AV_NOPTS_VALUE && p->dts != start)) return 0;
    p->pts = p->dts = start; p->duration = duration; i->next_frame++; return 1;
}
static jbyteArray next_packet_common(JNIEnv *e, jlong handle, int typed) {
    HostInput *i = (HostInput *)(intptr_t)handle; if (!i || !i->format || i->terminal) { raise_error(e, i, "Source closed or failed"); return NULL; }
    AVPacket *p = av_packet_alloc(); if (!p) { i->terminal = 1; i->failure_reason = "Native packet allocation failed"; raise_error(e, i, i->failure_reason); return NULL; }
    i->deadline = av_gettime_relative() + CALL_DEADLINE; i->consumed = 0;
    int result = av_read_frame(i->format, p); int cancelled = interrupted(i); i->deadline = 0;
    if (!cancelled && result == AVERROR_EOF && !i->terminal && !i->error) { av_packet_free(&p); return NULL; }
    enum PacketAdmission proof = result < 0 ? PACKET_CORRUPT : admit_packet(p, i->stream, MAX_PACKET);
    if (typed && proof == PACKET_UNQUALIFIED) {
        unsigned seen = 0;
        proof = PACKET_CLEAR;
        for (int n = 0; n < p->side_data_elems; ++n) {
            AVPacketSideData *side = &p->side_data[n];
            unsigned bit = side->type == AV_PKT_DATA_NEW_EXTRADATA ? 1 : side->type == AV_PKT_DATA_SKIP_SAMPLES ? 2 : 0;
            if (!bit || (seen & bit) || !side->data || side->size == 0 || side->size > MAX_EXTRA ||
                (bit == 2 && side->size != 10)) { proof = PACKET_UNQUALIFIED; break; }
            seen |= bit;
        }
    }
    if (proof == PACKET_CLEAR && i->codec == AV_CODEC_ID_TAK && !tak_packet_clock(i, p)) proof = PACKET_CORRUPT;
    /* ASF WMA is nonreordering audio; its demuxer exposes the object timestamp as DTS. */
    if (proof == PACKET_CLEAR && (i->codec == AV_CODEC_ID_MUSEPACK7 || i->codec == AV_CODEC_ID_MUSEPACK8) &&
        p->dts == AV_NOPTS_VALUE && p->pts != AV_NOPTS_VALUE) p->dts = p->pts;
    if (proof == PACKET_CLEAR && (i->codec == AV_CODEC_ID_WMAV1 || i->codec == AV_CODEC_ID_WMAV2 ||
        i->codec == AV_CODEC_ID_WMAPRO || i->codec == AV_CODEC_ID_WMALOSSLESS) &&
        p->pts == AV_NOPTS_VALUE && p->dts != AV_NOPTS_VALUE) p->pts = p->dts;
    if (proof != PACKET_CLEAR || i->terminal || i->error || (!typed && (p->pts == AV_NOPTS_VALUE || p->dts == AV_NOPTS_VALUE)) || p->duration < 0) {
        i->terminal = 1; if (!i->failure_reason) { i->protected_failure = proof == PACKET_PROTECTED; i->failure_reason = i->protected_failure ? "Protected native packet" : "Invalid or unqualified native packet"; } av_packet_free(&p); raise_error(e, i, i->failure_reason); return NULL;
    }
    if (typed && (p->flags & ~(AV_PKT_FLAG_KEY | AV_PKT_FLAG_DISCARD))) {
        i->terminal = 1; av_packet_free(&p); raise_error(e, i, "Unsupported packet flags"); return NULL;
    }
    size_t header = typed ? 40 : 32;
    size_t side_size = 0;
    if (typed) for (int n = 0; n < p->side_data_elems; ++n) {
        if (p->side_data[n].size > MAX_EXTRA - 8 || side_size > MAX_EXTRA - 8 - p->side_data[n].size) {
            i->terminal = 1; av_packet_free(&p); raise_error(e, i, "Packet side data exceeds budget"); return NULL;
        }
        side_size += 8 + p->side_data[n].size;
    }
    size_t size = header + (size_t)p->size + side_size; uint8_t *buffer = av_malloc(size); if (!buffer) { i->terminal = 1; i->failure_reason = "Native packet copy allocation failed"; av_packet_free(&p); raise_error(e, i, i->failure_reason); return NULL; }
    memcpy(buffer, typed ? "UFP2" : "UFP1", 4); put64(buffer + 4, p->pts); put64(buffer + 12, p->dts); put64(buffer + 20, p->duration); put32(buffer + 28, p->size);
    if (typed) {
        put32(buffer + 32, p->side_data_elems);
        put32(buffer + 36, ((p->flags & AV_PKT_FLAG_KEY) ? 1u : 0u) | ((p->flags & AV_PKT_FLAG_DISCARD) ? 2u : 0u));
    }
    memcpy(buffer + header, p->data, p->size);
    size_t at = header + (size_t)p->size;
    if (typed) for (int n = 0; n < p->side_data_elems; ++n) {
        AVPacketSideData *side = &p->side_data[n];
        put32(buffer + at, side->type == AV_PKT_DATA_NEW_EXTRADATA ? 1 : 2); put32(buffer + at + 4, side->size);
        memcpy(buffer + at + 8, side->data, side->size); at += 8 + side->size;
    }
    jbyteArray out = (*e)->NewByteArray(e, (jsize)size); if (out) (*e)->SetByteArrayRegion(e, out, 0, (jsize)size, (jbyte *)buffer);
    av_free(buffer); av_packet_free(&p);
    if (!out || (*e)->ExceptionCheck(e)) { if ((*e)->ExceptionCheck(e)) capture(i, e); i->terminal = 1; i->failure_reason = "Native packet array allocation failed"; if (!(*e)->ExceptionCheck(e)) raise_error(e, i, i->failure_reason); return NULL; }
    return out;
}
static jbyteArray next_packet(JNIEnv *e, jclass ignored, jlong handle) { (void)ignored; return next_packet_common(e, handle, 0); }
static jbyteArray next_typed_packet(JNIEnv *e, jclass ignored, jlong handle) { (void)ignored; return next_packet_common(e, handle, 1); }
static void seek_input(JNIEnv *e, jclass ignored, jlong handle, jlong target) {
    (void)ignored; HostInput *i = (HostInput *)(intptr_t)handle;
    if (!i || !i->format || !i->seekable || i->terminal || target < 0) { raise_error(e, i, "Native source seek unavailable"); return; }
    if (i->codec == AV_CODEC_ID_TAK) { raise_error(e, i, "TAK requires verified replay seek"); return; }
    i->deadline = av_gettime_relative() + CALL_DEADLINE; i->consumed = 0;
    int result = avformat_seek_file(i->format, i->stream, INT64_MIN, target, target, AVSEEK_FLAG_BACKWARD); (void)interrupted(i); i->deadline = 0;
    if (result < 0 || i->terminal || i->error) { i->terminal = 1; if (!i->failure_reason) i->failure_reason = "Native source seek failed"; raise_error(e, i, i->failure_reason); }
}
static void close_input(JNIEnv *e, jclass ignored, jlong handle) { (void)ignored; dispose(e, (HostInput *)(intptr_t)handle); }
int register_ffmpeg_host_input(JNIEnv *e) {
    jclass cls = (*e)->FindClass(e, "dev/usbdac/formats/essential/FfmpegHostInput"); if (!cls) return JNI_ERR;
    const JNINativeMethod methods[] = {
        {"nativeOpen", "(Ldev/usbdac/formats/essential/NativeHostInput;Ljava/lang/String;Ljava/lang/String;ZZIJ)J", (void *)open_input},
        {"nativeDescriptor", "(J)[B", (void *)descriptor}, {"nativeNext", "(J)[B", (void *)next_packet}, {"nativeNextTyped", "(J)[B", (void *)next_typed_packet},
        {"nativeSeek", "(JJ)V", (void *)seek_input}, {"nativeClose", "(J)V", (void *)close_input}
    };
    int status = (*e)->RegisterNatives(e, cls, methods, 6); (*e)->DeleteLocalRef(e, cls); return status;
}
