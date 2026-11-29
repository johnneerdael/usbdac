/* GPL-3.0-only. FFmpeg is separately licensed as described in its source archive. */
#include <jni.h>
#include <stdint.h>
#include <errno.h>
#include <string.h>
#include <stdio.h>
#include <libavcodec/avcodec.h>
#include <libavcodec/codec_desc.h>
#include <libavutil/channel_layout.h>
#include <libavutil/error.h>
#include <libavutil/intreadwrite.h>
#include <libavutil/mem.h>
#include <libavutil/opt.h>
#include <libavutil/samplefmt.h>
#include <libavutil/avutil.h>
#include "pcm_normalize.h"
#include "channel_layout_wire.h"
#include "ffmpeg_codec_allowlist.h"
#include <libavcodec/usbdac_eac3_presentation.h>

#if __BYTE_ORDER__ != __ORDER_LITTLE_ENDIAN__
#error AAC float wire requires little endian
#endif
_Static_assert(sizeof(float) == 4, "AAC requires binary32 float");

#define MAX_EXTRADATA (1024 * 1024)
#define MAX_PACKET (8 * 1024 * 1024)
#define MAX_OUTPUT (4 * 1024 * 1024)
#define MAX_SAMPLES 1048576

typedef struct Decoder { AVCodecContext *codec; AVFrame *frame; int channels; int rate; int bits; int eos; int float_output; int generic; int allow_tak_unspecified; int typed_general; enum AVCodecID codec_id; uint32_t layout_mask; uint32_t layout_revision; uint64_t typed_revision; int typed_rate; int typed_channels; int typed_kind; uint8_t typed_roles[16]; uint8_t *output; UsbDacEac3Presentation *presentation; } Decoder;
static uint32_t read32(const uint8_t *p) { return (uint32_t)p[0] | (uint32_t)p[1] << 8 | (uint32_t)p[2] << 16 | (uint32_t)p[3] << 24; }
static uint64_t read64(const uint8_t *p) { return read32(p) | (uint64_t)read32(p + 4) << 32; }
static void write32(uint8_t *p, uint32_t value) { for (unsigned i = 0; i < 4; i++) p[i] = (uint8_t)(value >> (8 * i)); }
static void write64(uint8_t *p, uint64_t value) { for (unsigned i = 0; i < 8; i++) p[i] = (uint8_t)(value >> (8 * i)); }
static void io_error(JNIEnv *env, const char *message) {
    jclass cls = (*env)->FindClass(env, "dev/usbdac/formats/essential/NativeFormatException");
    if (cls) { (*env)->ThrowNew(env, cls, message); (*env)->DeleteLocalRef(env, cls); }
}
static void decoder_free(Decoder *decoder) {
    if (!decoder) return;
    ff_usbdac_eac3_presentation_free(&decoder->presentation);
    av_frame_free(&decoder->frame); avcodec_free_context(&decoder->codec); av_free(decoder->output); av_free(decoder);
}
static jlong create_aac(JNIEnv *env, const uint8_t *data, int length) {
    int streaming = !memcmp(data, "UFA2", 4);
    if (length < 50 || (!streaming && memcmp(data, "UFA1", 4))) { io_error(env, "Invalid AAC descriptor"); return 0; }
    uint32_t channels = read32(data + 4), rate = read32(data + 8), extra = read32(data + 40);
    int64_t coded = (int64_t)read64(data + 12), start = (int64_t)read64(data + 20), audible = (int64_t)read64(data + 28);
    uint32_t packets = read32(data + 36), frame_size = read32(data + 44);
    if (channels < 1 || channels > 2 || rate != 48000 || extra < 2 || extra > 64 || extra != (uint32_t)(length - 48) ||
        frame_size != 1024 || (streaming ? (packets != 0 || coded != -1 || start != 0 || audible != -1) :
        (packets == 0 || packets > 131072 || coded != (int64_t)packets * 1024 || start < 0 || audible <= 0 || start > coded || audible > coded - start))) { io_error(env, "Invalid AAC ledger"); return 0; }
    if (data[48] != 0x11 || data[49] != (uint8_t)(0x80 | (channels << 3)) ||
        (extra != 2 && (extra != 5 || data[50] != 0x56 || data[51] != 0xe5 || data[52] != 0))) {
        io_error(env, "Unsupported AAC AudioSpecificConfig"); return 0;
    }
    const AVCodec *codec = avcodec_find_decoder(AV_CODEC_ID_AAC);
    Decoder *decoder = av_mallocz(sizeof(*decoder));
    if (!codec || !decoder) { decoder_free(decoder); io_error(env, "AAC decoder unavailable"); return 0; }
    decoder->codec = avcodec_alloc_context3(codec); decoder->frame = av_frame_alloc(); decoder->output = av_malloc(MAX_OUTPUT);
    if (!decoder->codec || !decoder->frame || !decoder->output) goto fail_aac;
    decoder->channels = channels; decoder->rate = rate; decoder->bits = 32; decoder->float_output = 1;
    decoder->codec->sample_rate = rate; decoder->codec->pkt_timebase = (AVRational){1, rate};
    av_channel_layout_default(&decoder->codec->ch_layout, channels);
    decoder->codec->thread_count = 1; decoder->codec->max_samples = MAX_SAMPLES;
    decoder->codec->flags2 |= AV_CODEC_FLAG2_SKIP_MANUAL;
    decoder->codec->extradata = av_mallocz(extra + AV_INPUT_BUFFER_PADDING_SIZE);
    if (!decoder->codec->extradata) goto fail_aac;
    decoder->codec->extradata_size = extra; memcpy(decoder->codec->extradata, data + 48, extra);
    if (avcodec_open2(decoder->codec, codec, NULL) < 0) goto fail_aac;
    return (jlong)(intptr_t)decoder;
fail_aac:
    decoder_free(decoder); io_error(env, "AAC decoder initialization failed"); return 0;
}
/* UFG2 is constructed only after format-specific metadata/packet admission. */
static jlong create_general(JNIEnv *env, const uint8_t *data, int length) {
    if (length < 80 || memcmp(data, "UFG2", 4)) { io_error(env, "Invalid general codec descriptor"); return 0; }
    enum AVCodecID id = (enum AVCodecID)read32(data + 4);
    uint32_t rate = read32(data + 8), channels = read32(data + 12), bits = read32(data + 16);
    int32_t num = (int32_t)read32(data + 20), den = (int32_t)read32(data + 24);
    uint32_t extra = read32(data + 36), numeric = read32(data + 40);
    int32_t block_align = (int32_t)read32(data + 44), coded_bits = (int32_t)read32(data + 48), profile = (int32_t)read32(data + 52);
    uint32_t tag = read32(data + 56); int32_t initial = (int32_t)read32(data + 60), trailing = (int32_t)read32(data + 64);
    int64_t bitrate = (int64_t)read64(data + 68); uint32_t unnamed = read32(data + 76);
    if (!allowed_general_codec(id) || rate < 1 || rate > 384000 || channels < 1 || channels > 2 || num <= 0 || den <= 0 ||
        (numeric != 1 && numeric != 2) || (numeric == 1 && bits != 8 && bits != 12 && bits != 16 && bits != 20 && bits != 24 && bits != 32) ||
        (numeric == 2 && bits != 32) || block_align < 0 || block_align > MAX_PACKET || coded_bits < 0 || coded_bits > 64 || initial != 0 || trailing != 0 || bitrate < 0 || unnamed > 1 || (unnamed && (id != AV_CODEC_ID_TAK || channels > 2)) || extra > MAX_EXTRADATA || extra != (uint32_t)(length - 80)) {
        io_error(env, "Unsupported general codec geometry"); return 0;
    }
    const AVCodec *codec = avcodec_find_decoder(id);
    Decoder *decoder = av_mallocz(sizeof(*decoder));
    if (!codec || !decoder) { decoder_free(decoder); io_error(env, "General decoder unavailable"); return 0; }
    decoder->codec = avcodec_alloc_context3(codec); decoder->frame = av_frame_alloc(); decoder->output = av_malloc(MAX_OUTPUT);
    if (!decoder->codec || !decoder->frame || !decoder->output) goto fail_general;
    decoder->channels = channels; decoder->rate = rate; decoder->bits = bits; decoder->float_output = numeric == 2; decoder->generic = 1; decoder->codec_id = id; decoder->allow_tak_unspecified = unnamed;
    decoder->codec->sample_rate = rate; decoder->codec->pkt_timebase = (AVRational){num, den};
    av_channel_layout_default(&decoder->codec->ch_layout, channels); decoder->codec->bits_per_raw_sample = bits;
    decoder->codec->thread_count = 1; decoder->codec->max_samples = MAX_SAMPLES; decoder->codec->flags2 |= AV_CODEC_FLAG2_SKIP_MANUAL;
    decoder->codec->err_recognition = AV_EF_CRCCHECK | AV_EF_EXPLODE;
    decoder->codec->block_align = block_align; decoder->codec->bits_per_coded_sample = coded_bits; decoder->codec->profile = profile; decoder->codec->codec_tag = tag; decoder->codec->bit_rate = bitrate;
    if (extra) {
        decoder->codec->extradata = av_mallocz(extra + AV_INPUT_BUFFER_PADDING_SIZE);
        if (!decoder->codec->extradata) goto fail_general;
        decoder->codec->extradata_size = extra; memcpy(decoder->codec->extradata, data + 80, extra);
    }
    if (avcodec_open2(decoder->codec, codec, NULL) < 0) goto fail_general;
    return (jlong)(intptr_t)decoder;
fail_general:
    decoder_free(decoder); io_error(env, "General decoder initialization failed"); return 0;
}
/* UFG3 leaves channel order unspecified until the decoder supplies a frame.
 * Only decoders whose pinned implementation establishes output roles are admitted. */
static jlong create_typed_general(JNIEnv *env, const uint8_t *data, int length) {
    if (length < 88) { io_error(env, "Truncated typed codec descriptor"); return 0; }
    enum AVCodecID id = (enum AVCodecID)read32(data + 4);
    uint32_t rate = read32(data + 8), channels = read32(data + 12);
    int32_t num = (int32_t)read32(data + 20), den = (int32_t)read32(data + 24);
    uint32_t extra = read32(data + 36), schema = read32(data + 80), options = read32(data + 84);
    int32_t block_align = (int32_t)read32(data + 44), coded_bits = (int32_t)read32(data + 48);
    int32_t profile = (int32_t)read32(data + 52), initial = (int32_t)read32(data + 60), trailing = (int32_t)read32(data + 64);
    int64_t bitrate = (int64_t)read64(data + 68);
    if (!(id == AV_CODEC_ID_AC3 || id == AV_CODEC_ID_EAC3 || id == AV_CODEC_ID_DTS ||
          id == AV_CODEC_ID_TRUEHD || id == AV_CODEC_ID_MLP) || rate > 384000 ||
        channels > ((id == AV_CODEC_ID_EAC3 && options) ? 16u : 8u) ||
        num <= 0 || den <= 0 || schema != 1 || options > 4 || (options && id != AV_CODEC_ID_EAC3) || block_align < 0 || block_align > MAX_PACKET ||
        coded_bits < 0 || coded_bits > 64 || initial != 0 || trailing != 0 || bitrate < 0 ||
        extra > MAX_EXTRADATA || extra != (uint32_t)(length - 88)) {
        io_error(env, "Unsupported typed codec descriptor"); return 0;
    }
    const AVCodec *codec = avcodec_find_decoder(id);
    Decoder *decoder = av_mallocz(sizeof(*decoder));
    if (!codec || !decoder) { decoder_free(decoder); io_error(env, "Typed decoder unavailable"); return 0; }
    decoder->codec = avcodec_alloc_context3(codec); decoder->frame = av_frame_alloc(); decoder->output = av_malloc(MAX_OUTPUT);
    if (!decoder->codec || !decoder->frame || !decoder->output) goto fail_typed;
    decoder->typed_general = 1; decoder->codec_id = id;
    decoder->codec->sample_rate = rate; decoder->codec->pkt_timebase = (AVRational){num, den};
    decoder->codec->ch_layout.order = AV_CHANNEL_ORDER_UNSPEC; decoder->codec->ch_layout.nb_channels = channels;
    decoder->codec->thread_count = 1; decoder->codec->max_samples = MAX_SAMPLES;
    decoder->codec->flags2 |= AV_CODEC_FLAG2_SKIP_MANUAL;
    decoder->codec->err_recognition = AV_EF_CRCCHECK | AV_EF_EXPLODE;
    decoder->codec->block_align = block_align; decoder->codec->bits_per_coded_sample = coded_bits;
    decoder->codec->profile = profile; decoder->codec->codec_tag = read32(data + 56); decoder->codec->bit_rate = bitrate;
    UsbDacEac3Config config = {0};
    const uint8_t *codec_extra = data + 88, *presentation_config = data + 88;
    uint32_t codec_extra_size = extra, presentation_config_size = extra;
    if (options == 1) {
        if (extra <= 56 || memcmp(codec_extra, "E3IS", 4)) goto fail_typed;
        config.source_generation = read64(codec_extra + 4); config.track_id = read64(codec_extra + 12);
        config.description_index = read32(codec_extra + 20);
        memcpy(config.initialization_digest, codec_extra + 24, 32);
        codec_extra += 56; codec_extra_size -= 56;
        presentation_config = codec_extra; presentation_config_size = codec_extra_size;
    } else if (options == 2) {
        // The TS receipt is source authority, not codec extradata.
        codec_extra_size = 0;
    } else if (options == 3 || options == 4) {
        if (extra < 68 || memcmp(codec_extra, "E3IB", 4) || read32(codec_extra + 4) != 1) goto fail_typed;
        uint32_t members = read32(codec_extra + 56), metadata = read32(codec_extra + 64);
        if (!members || members > 9 || 68u + members * 12u > extra || metadata != extra - 68u - members * 12u) goto fail_typed;
        config.source_generation = read64(codec_extra + 8); config.track_id = read64(codec_extra + 16);
        memcpy(config.initialization_digest, codec_extra + 24, 32);
        codec_extra += 68 + members * 12; codec_extra_size = metadata;
    }
    if (codec_extra_size) {
        decoder->codec->extradata = av_mallocz(codec_extra_size + AV_INPUT_BUFFER_PADDING_SIZE);
        if (!decoder->codec->extradata) goto fail_typed;
        decoder->codec->extradata_size = codec_extra_size; memcpy(decoder->codec->extradata, codec_extra, codec_extra_size);
    }
    if (options) {
        config.source_config = presentation_config; config.source_config_size = presentation_config_size;
        config.config_kind = options; config.program_id = 0;
        if (ff_usbdac_eac3_presentation_create(decoder->codec, &config, &decoder->presentation) < 0) goto fail_typed;
        return (jlong)(intptr_t)decoder;
    }
    if ((id == AV_CODEC_ID_AC3 || id == AV_CODEC_ID_EAC3) && av_opt_set_double(decoder->codec->priv_data, "drc_scale", 0, 0) < 0) goto fail_typed;
    if (avcodec_open2(decoder->codec, codec, NULL) < 0) goto fail_typed;
    return (jlong)(intptr_t)decoder;
fail_typed:
    decoder_free(decoder); io_error(env, "Typed decoder initialization failed"); return 0;
}
static jlong create(JNIEnv *env, jclass cls, jbyteArray bytes) {
    (void)cls;
    int length = (*env)->GetArrayLength(env, bytes);
    if (length < 44 || length > MAX_EXTRADATA + 88) { io_error(env, "Invalid native descriptor length"); return 0; }
    uint8_t *data = av_malloc(length);
    if (!data) { io_error(env, "Descriptor allocation failed"); return 0; }
    (*env)->GetByteArrayRegion(env, bytes, 0, length, (jbyte *)data);
    if ((*env)->ExceptionCheck(env)) { av_free(data); return 0; }
    if (!memcmp(data, "UFG3", 4)) { jlong result = create_typed_general(env, data, length); av_free(data); return result; }
    if (!memcmp(data, "UFG2", 4)) { jlong result = create_general(env, data, length); av_free(data); return result; }
    if (!memcmp(data, "UFA1", 4) || !memcmp(data, "UFA2", 4)) { jlong result = create_aac(env, data, length); av_free(data); return result; }
    if (length < 56) { av_free(data); io_error(env, "Truncated native descriptor"); return 0; }
    unsigned codec_id = read32(data + 4), container = read32(data + 8), rate = read32(data + 12), channels = read32(data + 16), bits = read32(data + 20), extra = read32(data + 52);
    int multi = !memcmp(data, "UFD5", 4);
    unsigned header = multi ? 64 : 56;
    if (length < (int)header) { av_free(data); io_error(env, "Truncated native descriptor"); return 0; }
    uint32_t mask = multi ? read32(data + 56) : 0, revision = multi ? read32(data + 60) : 0;
    int32_t time_num = (int32_t)read32(data + 24), time_den = (int32_t)read32(data + 28);
    int64_t duration = (int64_t)read64(data + 32), valid_frames = (int64_t)read64(data + 40);
    int32_t remainder = (int32_t)read32(data + 48);
    int allowed_bits = bits == 16 || bits == 20 || bits == 24 || bits == 32 || (codec_id == 1 && (bits == 8 || bits == 12));
    if ((!multi && memcmp(data, "UFD4", 4)) || (codec_id != 1 && codec_id != 2) || rate == 0 || rate > 384000 || channels < 1 ||
        (multi ? (codec_id != 1 || container != 1 || usbdac_layout_channels(mask) != (int)channels) : channels > 2) || !allowed_bits || time_num <= 0 || time_den <= 0 || container < 1 || container > 3 ||
        (container == 1 && codec_id != 1) || (container == 2 && codec_id != 2) ||
        (container == 3 && (codec_id != 2 || valid_frames <= 0 || duration != valid_frames || remainder < 0 || time_num != 1 || time_den != (int32_t)rate)) ||
        (container != 3 && (valid_frames != -1 || remainder != 0)) || extra == 0 || extra != (unsigned)(length - header)) {
        av_free(data); io_error(env, "Invalid native descriptor"); return 0;
    }
    const AVCodec *codec = avcodec_find_decoder(codec_id == 1 ? AV_CODEC_ID_FLAC : AV_CODEC_ID_ALAC);
    Decoder *decoder = av_mallocz(sizeof(*decoder));
    if (!codec || !decoder) { av_free(data); decoder_free(decoder); io_error(env, "Native decoder unavailable"); return 0; }
    decoder->codec = avcodec_alloc_context3(codec);
    decoder->frame = av_frame_alloc();
    decoder->output = av_malloc(MAX_OUTPUT);
    if (!decoder->codec || !decoder->frame || !decoder->output) goto fail;
    decoder->channels = (int)channels; decoder->rate = (int)rate; decoder->bits = (int)bits;
    decoder->layout_mask = mask; decoder->layout_revision = revision;
    decoder->codec->sample_rate = rate;
    decoder->codec->pkt_timebase = (AVRational){ time_num, time_den };
    if (multi) { if (av_channel_layout_from_mask(&decoder->codec->ch_layout, mask) < 0) goto fail; }
    else { decoder->codec->ch_layout.order = AV_CHANNEL_ORDER_UNSPEC; decoder->codec->ch_layout.nb_channels = channels; }
    decoder->codec->bits_per_raw_sample = bits;
    decoder->codec->flags2 |= AV_CODEC_FLAG2_SKIP_MANUAL;
    decoder->codec->thread_count = 1;
    decoder->codec->max_samples = MAX_SAMPLES;
    decoder->codec->extradata = av_mallocz(extra + AV_INPUT_BUFFER_PADDING_SIZE);
    if (!decoder->codec->extradata) goto fail;
    decoder->codec->extradata_size = extra;
    memcpy(decoder->codec->extradata, data + header, extra);
    av_free(data);
    if (avcodec_open2(decoder->codec, codec, NULL) < 0) { decoder_free(decoder); io_error(env, "Native decoder open failed"); return 0; }
    return (jlong)(intptr_t)decoder;
fail:
    av_free(data); decoder_free(decoder); io_error(env, "Native decoder allocation failed"); return 0;
}
/* Versioned private IDs are independent of FFmpeg enum values and Android masks. */
static int typed_channel_id(enum AVChannel channel) {
    switch (channel) {
    case AV_CHAN_FRONT_LEFT: return 1; case AV_CHAN_FRONT_RIGHT: return 2;
    case AV_CHAN_FRONT_CENTER: return 3; case AV_CHAN_LOW_FREQUENCY: return 4;
    case AV_CHAN_BACK_LEFT: return 5; case AV_CHAN_BACK_RIGHT: return 6;
    case AV_CHAN_FRONT_LEFT_OF_CENTER: return 7; case AV_CHAN_FRONT_RIGHT_OF_CENTER: return 8;
    case AV_CHAN_BACK_CENTER: return 9; case AV_CHAN_SIDE_LEFT: return 10; case AV_CHAN_SIDE_RIGHT: return 11;
    default: return 0;
    }
}

/* One UFB4 record owns all PCM bytes and describes the frame that produced them. */
static int append_typed_frame(Decoder *d, AVFrame *f, uint8_t *out, size_t *written) {
    int channels = f->ch_layout.nb_channels;
    int is_float = f->format == AV_SAMPLE_FMT_FLT || f->format == AV_SAMPLE_FMT_FLTP;
    int is8 = f->format == AV_SAMPLE_FMT_U8 || f->format == AV_SAMPLE_FMT_U8P;
    int is16 = f->format == AV_SAMPLE_FMT_S16 || f->format == AV_SAMPLE_FMT_S16P;
    int is32 = f->format == AV_SAMPLE_FMT_S32 || f->format == AV_SAMPLE_FMT_S32P;
    int planar = av_sample_fmt_is_planar((enum AVSampleFormat)f->format);
    if (channels < 1 || channels > 8 || !av_channel_layout_check(&f->ch_layout) ||
        (f->ch_layout.order != AV_CHANNEL_ORDER_NATIVE && f->ch_layout.order != AV_CHANNEL_ORDER_CUSTOM) ||
        (!is_float && !is8 && !is16 && !is32) || f->sample_rate < 1 || f->sample_rate > 384000 ||
        f->nb_samples <= 0 || (int64_t)f->nb_samples * channels > MAX_SAMPLES ||
        (f->flags & AV_FRAME_FLAG_CORRUPT) || f->decode_error_flags)
        return AVERROR_INVALIDDATA;
    const AVFrameSideData *trim = av_frame_get_side_data(f, AV_FRAME_DATA_SKIP_SAMPLES);
    if (trim && (!trim->data || trim->size != 10)) return AVERROR_INVALIDDATA;
    uint8_t roles[8] = {0};
    unsigned seen = 0;
    for (int i = 0; i < channels; ++i) {
        int role = typed_channel_id(av_channel_layout_channel_from_index(&f->ch_layout, i));
        if (!role || (seen & (1u << role))) return AVERROR_INVALIDDATA;
        roles[i] = (uint8_t)role; seen |= 1u << role;
    }
    int input_bytes = is8 ? 1 : is16 ? 2 : 4;
    size_t plane_bytes = (size_t)f->nb_samples * input_bytes * (planar ? 1 : channels);
    if (!f->extended_data || f->linesize[0] < 0 || (size_t)f->linesize[0] < plane_bytes) return AVERROR_INVALIDDATA;
    for (int i = 0; i < (planar ? channels : 1); ++i) {
        AVBufferRef *owner = av_frame_get_plane_buffer(f, i);
        uintptr_t base = owner ? (uintptr_t)owner->data : 0, data = (uintptr_t)f->extended_data[i];
        if (!owner || !f->extended_data[i] || data < base || data - base > owner->size || plane_bytes > owner->size - (size_t)(data - base))
            return AVERROR_INVALIDDATA;
    }
    size_t bytes = (size_t)f->nb_samples * channels * 4;
    const size_t header = 96;
    if (*written > MAX_OUTPUT || header > MAX_OUTPUT - *written || bytes > MAX_OUTPUT - *written - header) return AVERROR(ENOBUFS);
    int kind = is_float ? 2 : 1;
    if (d->typed_revision == 0 || d->typed_rate != f->sample_rate || d->typed_channels != channels ||
        d->typed_kind != kind || memcmp(d->typed_roles, roles, sizeof(roles))) {
        if (d->typed_revision == UINT64_MAX) return AVERROR_INVALIDDATA;
        d->typed_revision++; d->typed_rate = f->sample_rate; d->typed_channels = channels; d->typed_kind = kind;
        memcpy(d->typed_roles, roles, sizeof(roles));
    }
    uint8_t *record = out + *written;
    /* Decoders can supply a frame time base. Otherwise FFmpeg's decoder packet
     * timing contract expresses copied packet PTS in pkt_timebase units. */
    AVRational time_base = f->time_base;
    if (time_base.num <= 0 || time_base.den <= 0) time_base = d->codec->pkt_timebase;
    if (time_base.num <= 0 || time_base.den <= 0) return AVERROR_INVALIDDATA;
    write64(record, (uint64_t)f->pts); write32(record + 8, time_base.num); write32(record + 12, time_base.den);
    write32(record + 16, f->sample_rate); write32(record + 20, f->nb_samples); write32(record + 24, kind);
    /* Preserve the entire integer storage word until profile-specific precision is authoritative. */
    write32(record + 28, 0); write32(record + 32, channels); write64(record + 36, d->typed_revision);
    write32(record + 44, (uint32_t)bytes); write32(record + 48, (f->flags & AV_FRAME_FLAG_DISCARD) ? 1u : 0u);
    for (int i = 0; i < 8; ++i) write32(record + 52 + i * 4, roles[i]);
    write32(record + 84, trim ? AV_RL32(trim->data) : 0);
    write32(record + 88, trim ? AV_RL32(trim->data + 4) : 0);
    write32(record + 92, trim ? ((uint32_t)trim->data[8] | ((uint32_t)trim->data[9] << 8) | (1u << 16)) : 0);
    *written += header;
    if (is_float || is8) {
        for (int frame = 0; frame < f->nb_samples; ++frame) for (int ch = 0; ch < channels; ++ch) {
            const uint8_t *sample = f->extended_data[planar ? ch : 0] + (size_t)(planar ? frame : frame * channels + ch) * input_bytes;
            uint8_t *target = out + *written + ((size_t)frame * channels + ch) * 4;
            if (is_float) memcpy(target, sample, 4); else write32(target, ((uint32_t)(*sample ^ 0x80)) << 24);
        }
    } else if (normalize_s16_s32((const uint8_t *const *)f->extended_data, f->nb_samples, channels, input_bytes, planar, out + *written, MAX_OUTPUT - *written) < 0)
        return AVERROR_INVALIDDATA;
    *written += bytes;
    return 0;
}
/* Append exact S32 words. Never pass through swresample or float. */
static int drain_frames(Decoder *d, uint8_t *out, size_t *written, unsigned *frame_count) {
    int result;
    while ((result = avcodec_receive_frame(d->codec, d->frame)) >= 0) {
        AVFrame *f = d->frame;
        if (d->typed_general) {
            if (*frame_count >= 64) { av_frame_unref(f); return AVERROR(ENOBUFS); }
            int status = append_typed_frame(d, f, out, written);
            av_frame_unref(f);
            if (status < 0) return status;
            ++*frame_count;
            continue;
        }
        int channels = f->ch_layout.nb_channels;
        int is_float = f->format == AV_SAMPLE_FMT_FLT || f->format == AV_SAMPLE_FMT_FLTP;
        int is8 = f->format == AV_SAMPLE_FMT_U8 || f->format == AV_SAMPLE_FMT_U8P;
        int is16 = f->format == AV_SAMPLE_FMT_S16 || f->format == AV_SAMPLE_FMT_S16P;
        int is32 = f->format == AV_SAMPLE_FMT_S32 || f->format == AV_SAMPLE_FMT_S32P;
        int planar = f->format == AV_SAMPLE_FMT_S16P || f->format == AV_SAMPLE_FMT_S32P || f->format == AV_SAMPLE_FMT_FLTP || f->format == AV_SAMPLE_FMT_U8P;
        if (d->float_output || d->generic) {
            AVChannelLayout expected = {0};
            av_channel_layout_default(&expected, d->channels);
            int mismatch = av_channel_layout_compare(&expected, &f->ch_layout);
            av_channel_layout_uninit(&expected);
            /* Pinned TTA explicitly emits an unspecified one-lane layout for mono. */
            int tta_mono = d->generic && d->codec_id == AV_CODEC_ID_TTA && d->channels == 1 &&
                f->ch_layout.order == AV_CHANNEL_ORDER_UNSPEC && f->ch_layout.nb_channels == 1;
            int tak_unnamed = d->generic && d->codec_id == AV_CODEC_ID_TAK && d->allow_tak_unspecified &&
                f->ch_layout.order == AV_CHANNEL_ORDER_UNSPEC && f->ch_layout.nb_channels == d->channels;
            if ((mismatch != 0 && !tta_mono && !tak_unnamed) || (f->flags & AV_FRAME_FLAG_CORRUPT) || f->decode_error_flags) { av_frame_unref(f); return AVERROR_INVALIDDATA; }
        }
        if (d->layout_mask) {
            AVChannelLayout expected = {0};
            if (av_channel_layout_from_mask(&expected, d->layout_mask) < 0 || av_channel_layout_compare(&expected, &f->ch_layout) != 0 ||
                d->codec->bits_per_raw_sample != d->bits) { av_channel_layout_uninit(&expected); av_frame_unref(f); return AVERROR_INVALIDDATA; }
            av_channel_layout_uninit(&expected);
        }
        if ((!d->generic && is8) || (d->float_output ? !is_float : ((!is8 && !is16 && !is32) || (d->bits <= 8 && !is8 && !is16) || (d->bits > 8 && d->bits <= 16 && !is16) || (d->bits > 16 && !is32))) || channels != d->channels ||
            (d->layout_mask && ((f->flags & AV_FRAME_FLAG_CORRUPT) || f->decode_error_flags)) ||
            f->sample_rate != d->rate || f->nb_samples <= 0 ||
            (int64_t)f->nb_samples * channels > MAX_SAMPLES ||
            av_frame_get_side_data(f, AV_FRAME_DATA_SKIP_SAMPLES)) { av_frame_unref(f); return AVERROR_INVALIDDATA; }
        size_t bytes = (size_t)f->nb_samples * channels * sizeof(int32_t);
        size_t frame_header = d->layout_mask ? 24 : 16;
        if (bytes > MAX_OUTPUT - *written || frame_header > MAX_OUTPUT - *written - bytes) { av_frame_unref(f); return AVERROR(ENOBUFS); }
        int input_bytes = is8 ? 1 : is16 ? 2 : 4;
        int plane_bytes = f->nb_samples * input_bytes * (planar ? 1 : channels);
        if (f->linesize[0] < plane_bytes || !f->extended_data || !f->extended_data[0]) {
            av_frame_unref(f); return AVERROR_INVALIDDATA;
        }
        if (planar) for (int channel = 0; channel < channels; channel++) if (!f->extended_data[channel]) { av_frame_unref(f); return AVERROR_INVALIDDATA; }
        if (d->layout_mask || d->float_output || d->generic) {
            int planes = planar ? channels : 1;
            for (int plane = 0; plane < planes; plane++) {
                AVBufferRef *owner = av_frame_get_plane_buffer(f, plane);
                uintptr_t base = owner ? (uintptr_t)owner->data : 0, data = (uintptr_t)f->extended_data[plane];
                if (!owner || data < base || data - base > owner->size || (size_t)plane_bytes > owner->size - (size_t)(data - base)) {
                    av_frame_unref(f); return AVERROR_INVALIDDATA;
                }
            }
        }
        write64(out + *written, (uint64_t)f->pts);
        write32(out + *written + 8, f->nb_samples);
        write32(out + *written + 12, (uint32_t)bytes);
        if (d->layout_mask) { write32(out + *written + 16, d->layout_mask); write32(out + *written + 20, d->layout_revision); }
        *written += frame_header;
        ++*frame_count;
        if (d->float_output) {
            for (int frame = 0; frame < f->nb_samples; frame++) for (int ch = 0; ch < channels; ch++) {
                const uint8_t *sample = f->extended_data[planar ? ch : 0] + (planar ? frame : frame * channels + ch) * 4;
                memcpy(out + *written + ((size_t)frame * channels + ch) * 4, sample, 4);
            }
        } else if (is8) {
            for (int frame = 0; frame < f->nb_samples; ++frame) for (int ch = 0; ch < channels; ++ch) {
                const uint8_t *plane = f->extended_data[planar ? ch : 0];
                uint8_t sample = plane[planar ? frame : frame * channels + ch];
                write32(out + *written + ((size_t)frame * channels + ch) * 4, ((uint32_t)(sample ^ 0x80)) << 24);
            }
        } else if (normalize_s16_s32((const uint8_t *const *)f->extended_data, f->nb_samples, channels,
                input_bytes, planar, out + *written, MAX_OUTPUT - *written) < 0) {
            av_frame_unref(f); return AVERROR_INVALIDDATA;
        }
        *written += bytes;
        av_frame_unref(f);
    }
    return result;
}
static jbyteArray decode(JNIEnv *env, jclass cls, jlong handle, jbyteArray bytes) {
    (void)cls;
    Decoder *d = (Decoder *)(intptr_t)handle;
    if (!d || d->eos || d->presentation) { io_error(env, "Decoder closed, drained or requires presentation plan"); return NULL; }
    AVPacket *packet = NULL;
    if (bytes) {
        int length = (*env)->GetArrayLength(env, bytes);
        if (length <= 32 || length > MAX_PACKET + MAX_EXTRADATA + 40) { io_error(env, "Invalid packet length"); return NULL; }
        uint8_t header[40];
        (*env)->GetByteArrayRegion(env, bytes, 0, 32, (jbyte *)header);
        if ((*env)->ExceptionCheck(env)) return NULL;
        int typed = !memcmp(header, "UFP2", 4);
        if ((!typed && memcmp(header, "UFP1", 4)) || (typed && length < 40)) { io_error(env, "Invalid packet envelope"); return NULL; }
        int header_size = typed ? 40 : 32;
        if (typed) {
            (*env)->GetByteArrayRegion(env, bytes, 32, 8, (jbyte *)(header + 32));
            if ((*env)->ExceptionCheck(env)) return NULL;
        }
        uint32_t payload_size = read32(header + 28), side_count = typed ? read32(header + 32) : 0;
        if (!payload_size || payload_size > MAX_PACKET || payload_size > (uint32_t)(length - header_size) || side_count > 2 || (typed && (read32(header + 36) & ~3u)) ||
            (!typed && payload_size != (uint32_t)(length - header_size))) { io_error(env, "Invalid packet geometry"); return NULL; }
        packet = av_packet_alloc();
        if (!packet || av_new_packet(packet, payload_size) < 0) { av_packet_free(&packet); io_error(env, "Packet allocation failed"); return NULL; }
        (*env)->GetByteArrayRegion(env, bytes, header_size, payload_size, (jbyte *)packet->data);
        if ((*env)->ExceptionCheck(env)) { av_packet_free(&packet); return NULL; }
        size_t offset = (size_t)header_size + payload_size;
        unsigned seen = 0;
        for (uint32_t n = 0; n < side_count; ++n) {
            uint8_t side_header[8];
            if (offset > (size_t)length || (size_t)length - offset < sizeof(side_header)) goto bad_packet;
            (*env)->GetByteArrayRegion(env, bytes, (jsize)offset, sizeof(side_header), (jbyte *)side_header);
            if ((*env)->ExceptionCheck(env)) { av_packet_free(&packet); return NULL; }
            uint32_t type = read32(side_header), size = read32(side_header + 4);
            if (type < 1 || type > 2 || (seen & (1u << type)) || !size || size > MAX_EXTRADATA ||
                (type == 2 && size != 10) || size > (size_t)length - offset - sizeof(side_header)) goto bad_packet;
            seen |= 1u << type;
            uint8_t *side = av_packet_new_side_data(packet, type == 1 ? AV_PKT_DATA_NEW_EXTRADATA : AV_PKT_DATA_SKIP_SAMPLES, size);
            if (!side) goto bad_packet;
            offset += sizeof(side_header);
            (*env)->GetByteArrayRegion(env, bytes, (jsize)offset, size, (jbyte *)side);
            if ((*env)->ExceptionCheck(env)) { av_packet_free(&packet); return NULL; }
            offset += size;
        }
        if (offset != (size_t)length) goto bad_packet;
        packet->pts = (int64_t)read64(header + 4); packet->dts = (int64_t)read64(header + 12); packet->duration = (int64_t)read64(header + 20);
        if (typed) packet->flags = (read32(header + 36) & 1 ? AV_PKT_FLAG_KEY : 0) | (read32(header + 36) & 2 ? AV_PKT_FLAG_DISCARD : 0);
        goto packet_ready;
bad_packet:
        av_packet_free(&packet); io_error(env, "Invalid packet side data"); return NULL;
packet_ready:;
    }
    uint8_t *output = d->output;
    size_t written = 8;
    unsigned frame_count = 0;
    memcpy(output, d->typed_general ? "UFB4" : d->float_output ? "UFB3" : d->layout_mask ? "UFB2" : "UFB1", 4);
    int result = avcodec_send_packet(d->codec, packet);
    if (result == AVERROR(EAGAIN)) {
        result = drain_frames(d, output, &written, &frame_count);
        if (result == AVERROR(EAGAIN)) result = avcodec_send_packet(d->codec, packet);
    }
    av_packet_free(&packet);
    if (result >= 0) result = drain_frames(d, output, &written, &frame_count);
    if (!bytes && result == AVERROR_EOF) d->eos = 1;
    else if (bytes && result == AVERROR(EAGAIN)) { /* Decoder accepted the packet and needs input. */ }
    else { io_error(env, "Native decode or incomplete drain failed"); return NULL; }
    write32(output + 4, frame_count);
    jbyteArray decoded = (*env)->NewByteArray(env, (jsize)written);
    if (decoded && written) (*env)->SetByteArrayRegion(env, decoded, 0, (jsize)written, (jbyte *)output);
    return decoded;
}
/* UEP3 is a bounded identity-bound plan for one untouched original AU. Each 48-byte frame
 * record carries offset,length,type,id,blocks,rate,acmod,lfe,bsid,chanmape,
 * chanmap,channels as LE u32; each 16-byte slice carries first,count,PTS us. */
static jbyteArray decode_presentation(JNIEnv *env, jclass cls, jlong handle, jbyteArray bytes, jbyteArray plan_bytes) {
    (void)cls;
    Decoder *d = (Decoder *)(intptr_t)handle;
    UsbDacEac3DecodedAu decoded;
    UsbDacEac3AuPlan plan = {0};
    int64_t pts[USBDAC_EAC3_MAX_SLICES] = {0};
    AVPacket *packet = NULL;
    uint8_t *plan_wire = NULL;
    int status, submitted = 0;
    if (!d || !d->presentation || d->eos) { io_error(env, "Presentation decoder unavailable"); return NULL; }
    if (!bytes) {
        if (plan_bytes || ff_usbdac_eac3_presentation_finish(d->presentation, &decoded) < 0) {
            io_error(env, "Presentation finish failed"); return NULL;
        }
        d->eos = 1;
        memcpy(d->output, "UFB5", 4); write32(d->output + 4, 0);
        jbyteArray result = (*env)->NewByteArray(env, 8);
        if (result) (*env)->SetByteArrayRegion(env, result, 0, 8, (jbyte *)d->output);
        return result;
    }
    if (!plan_bytes) { io_error(env, "Missing presentation plan"); return NULL; }
    int size = (*env)->GetArrayLength(env, bytes), plan_size = (*env)->GetArrayLength(env, plan_bytes);
    if (size <= 0 || size > 221184 || plan_size < 72 || plan_size > 72 + 54*48 + 6*16) {
        io_error(env, "Presentation input bounds"); return NULL;
    }
    plan_wire = av_malloc(plan_size);
    packet = av_packet_alloc();
    if (!plan_wire || !packet || av_new_packet(packet, size) < 0) goto fail;
    (*env)->GetByteArrayRegion(env, plan_bytes, 0, plan_size, (jbyte *)plan_wire);
    (*env)->GetByteArrayRegion(env, bytes, 0, size, (jbyte *)packet->data);
    if ((*env)->ExceptionCheck(env)) goto fail;
    uint32_t frames = read32(plan_wire + 4), slices = read32(plan_wire + 8);
    uint32_t time_num = read32(plan_wire + 12), time_den = read32(plan_wire + 16);
    if (memcmp(plan_wire, "UEP3", 4) || !time_num || !time_den || time_num > INT32_MAX || time_den > INT32_MAX || !frames || frames > 54 || !slices || slices > 6 ||
        (uint32_t)plan_size != 72u + frames * 48u + slices * 16u) goto fail;
    plan.frame_count = frames; plan.slice_count = slices;
    plan.source_generation = read64(plan_wire + 20); plan.track_id = read64(plan_wire + 28);
    plan.description_index = read32(plan_wire + 36); memcpy(plan.initialization_digest, plan_wire + 40, 32);
    for (uint32_t i = 0; i < frames; i++) {
        const uint8_t *p = plan_wire + 72 + i*48;
        UsbDacEac3FramePlan *f = &plan.frames[i];
        uint32_t type=read32(p+8), id=read32(p+12), blocks=read32(p+16), acmod=read32(p+24),
            lfe=read32(p+28), bsid=read32(p+32), chanmape=read32(p+36), chanmap=read32(p+40), channels=read32(p+44);
        if (type > 1 || id > 7 || blocks > 6 || acmod > 7 || lfe > 1 || bsid > 31 ||
            chanmape > 1 || chanmap > 65535 || channels < 1 || channels > 6 || (!chanmape && chanmap)) goto fail;
        f->offset=read32(p); f->length=read32(p+4); f->type=type; f->id=id; f->blocks=blocks;
        f->rate=read32(p+20); f->acmod=acmod; f->lfe=lfe; f->bsid=bsid;
        f->chanmape=chanmape; f->chanmap=chanmap; f->channels=channels;
    }
    for (uint32_t i = 0; i < slices; i++) {
        const uint8_t *p = plan_wire + 72 + frames*48 + i*16;
        uint32_t first=read32(p), count=read32(p+4);
        if (first >= frames || !count || count > 9 || count > frames - first) goto fail;
        plan.slices[i].first_frame=first; plan.slices[i].frame_count=count; pts[i]=(int64_t)read64(p+8);
    }
    submitted = 1;
    status = ff_usbdac_eac3_presentation_decode(d->presentation, packet, &plan, &decoded);
    av_packet_free(&packet); av_freep(&plan_wire);
    if (status < 0 || decoded.slice_count != slices || decoded.channels < 1 || decoded.channels > 16 ||
        !decoded.samples || decoded.samples > 1536 || decoded.sample_rate < 1 || decoded.sample_rate > 384000) goto fail;
    unsigned seen = 0;
    for (unsigned i=0; i<decoded.channels; i++) {
        if (!decoded.planes[i] || !decoded.roles[i] || decoded.roles[i] > 22 || (seen & (1u << decoded.roles[i]))) goto fail;
        seen |= 1u << decoded.roles[i];
    }
    if (!d->typed_revision || d->typed_rate != (int)decoded.sample_rate || d->typed_channels != (int)decoded.channels ||
        memcmp(d->typed_roles, decoded.roles, 16)) {
        if (d->typed_revision == UINT64_MAX) goto fail;
        d->typed_revision++; d->typed_rate=decoded.sample_rate; d->typed_channels=decoded.channels;
        d->typed_kind=2; memcpy(d->typed_roles, decoded.roles, 16);
    }
    size_t written=8; unsigned sample_offset=0;
    memcpy(d->output, "UFB5", 4); write32(d->output+4, slices);
    for (unsigned si=0; si<slices; si++) {
        unsigned n=decoded.slice_samples[si]; size_t pcm=(size_t)n * decoded.channels * 4;
        if (!n || n > decoded.samples - sample_offset || written > MAX_OUTPUT || 128 + pcm > MAX_OUTPUT - written) goto fail;
        uint8_t *record=d->output+written; memset(record, 0, 128);
        write64(record, pts[si]); write32(record+8, time_num); write32(record+12, time_den);
        write32(record+16, decoded.sample_rate); write32(record+20, n); write32(record+24, 2);
        write32(record+28, 0); write32(record+32, decoded.channels); write64(record+36, d->typed_revision);
        write32(record+44, pcm);
        for (unsigned ch=0; ch<16; ch++) write32(record+52+ch*4, decoded.roles[ch]);
        written += 128;
        for (unsigned frame=0; frame<n; frame++) for (unsigned ch=0; ch<decoded.channels; ch++)
            memcpy(d->output+written+((size_t)frame*decoded.channels+ch)*4, decoded.planes[ch]+sample_offset+frame, 4);
        written += pcm; sample_offset += n;
    }
    if (sample_offset != decoded.samples) goto fail;
    jbyteArray result=(*env)->NewByteArray(env, written);
    if (!result) { d->eos = 1; return NULL; }
    (*env)->SetByteArrayRegion(env, result, 0, written, (jbyte *)d->output);
    if ((*env)->ExceptionCheck(env)) { d->eos = 1; return NULL; }
    return result;
fail:
    av_packet_free(&packet); av_free(plan_wire);
    if (submitted) d->eos = 1;
    if (!(*env)->ExceptionCheck(env)) io_error(env, "Invalid or failed E-AC-3 presentation decode");
    return NULL;
}

static void flush_decoder(JNIEnv *env, jclass cls, jlong handle) {
    (void)cls;
    Decoder *decoder = (Decoder *)(intptr_t)handle;
    if (!decoder) { io_error(env, "Decoder is closed"); return; }
    if (decoder->presentation) ff_usbdac_eac3_presentation_flush(decoder->presentation);
    else avcodec_flush_buffers(decoder->codec);
    av_frame_unref(decoder->frame);
    decoder->eos = 0;
    decoder->typed_rate = 0; /* The first frame of a new seek generation must reconfirm its tuple. */
}
static void close_decoder(JNIEnv *env, jclass cls, jlong handle) { (void)env; (void)cls; decoder_free((Decoder *)(intptr_t)handle); }
static jint codec_id(JNIEnv *env, jclass cls, jstring name) {
    (void)cls;
    const char *value = (*env)->GetStringUTFChars(env, name, NULL); if (!value) return 0;
    const AVCodecDescriptor *descriptor = avcodec_descriptor_get_by_name(value);
    enum AVCodecID id = descriptor ? descriptor->id : AV_CODEC_ID_NONE;
    (*env)->ReleaseStringUTFChars(env, name, value);
    return allowed_general_codec(id) && avcodec_find_decoder(id) ? id : 0;
}
static jstring presentation_identity(JNIEnv *env, jclass cls) {
    (void)cls;
    char identity[160];
    int length = snprintf(identity, sizeof(identity), "FFmpeg %s; eac3-presentation sha256:%s",
                          av_version_info(), USBDAC_EAC3_PATCH_SHA256);
    if (length < 0 || (size_t)length >= sizeof(identity)) { io_error(env, "Native version identity overflow"); return NULL; }
    return (*env)->NewStringUTF(env, identity);
}
int register_decoder(JNIEnv *env) {
    jclass cls = (*env)->FindClass(env, "dev/usbdac/formats/essential/NativeDecoder");
    if (!cls) return JNI_ERR;
    const JNINativeMethod methods[] = {
        {"nativeCreate", "([B)J", (void *)create}, {"nativeCodecId", "(Ljava/lang/String;)I", (void *)codec_id}, {"nativeDecode", "(J[B)[B", (void *)decode}, {"nativeClose", "(J)V", (void *)close_decoder}, {"nativeFlush", "(J)V", (void *)flush_decoder}, {"nativeDecodePresentation", "(J[B[B)[B", (void *)decode_presentation},
        {"nativePresentationIdentity", "()Ljava/lang/String;", (void *)presentation_identity}
    };
    int result = (*env)->RegisterNatives(env, cls, methods, 7);
    (*env)->DeleteLocalRef(env, cls);
    return result;
}
