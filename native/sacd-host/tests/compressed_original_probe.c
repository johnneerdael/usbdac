/* SPDX-License-Identifier: GPL-3.0-only
 * One separately bound, genuinely coded stereo DST access unit. The expected
 * bits are retained before the pinned offline test encoder runs. */
#define _POSIX_C_SOURCE 200809L
#include "host_io.h"
#include <fcntl.h>
#include <stdio.h>
#include <stdlib.h>
#include <string.h>
#include <unistd.h>
#include <libavcodec/avcodec.h>
#include <libavutil/mem.h>
#include <libavutil/sha.h>

enum { PACKET_BYTES = 3490, DSD_BYTES = 9408, GUARD = 32 };
static const char *const packet_hash = "433dab709792fff1d231b1c1b094e819b9c585c9e1e659ea2d662d1f5ae9d7b3";
static const char *const input_hash = "84f3ba12332463d8e0100d68fc6da9a6024c6f381a40ec14cf478408319aea9a";
static const char *const lane_hash[] = {
    "fc2c285523ef222c10c23b04bb3905e077a34d8eabdeb31dfb5f1c8c4691c412",
    "57c40470d77f10a7ed0b25779a8173150a4c943f6b2f40c2a362551b22a8d8df"};

static int hash_matches(const uint8_t *data, size_t n, const char *expected)
{
    struct AVSHA *sha = av_sha_alloc();
    uint8_t digest[32]; char hex[65];
    if (!sha || av_sha_init(sha, 256) < 0) { av_free(sha); return 0; }
    av_sha_update(sha, data, n); av_sha_final(sha, digest); av_free(sha);
    for (int i = 0; i < 32; ++i) snprintf(hex + 2*i, 3, "%02x", digest[i]);
    return !strcmp(hex, expected);
}
static int load_exact(const char *path, uint8_t *data, size_t size)
{
    FILE *f = fopen(path, "rb");
    if (!f) return -1;
    int ok = fread(data, 1, size, f) == size && fgetc(f) == EOF && !ferror(f);
    return fclose(f) || !ok ? -1 : 0;
}
static int guards(const uint8_t *data, size_t size)
{
    for (unsigned i = 0; i < GUARD; ++i)
        if (data[i] != 0xa5 || data[GUARD+size+i] != 0xa5) return 0;
    return 1;
}
int main(int argc, char **argv)
{
    struct sacd_host_io io = {0};
    struct stat st;
    _Atomic uint64_t generation = 1;
    AVFormatContext *fmt = NULL;
    AVCodecContext *codec = NULL;
    AVPacket *packet = NULL, *strict = NULL, *bad = NULL;
    AVFrame *frame = NULL;
    uint8_t input[GUARD+DSD_BYTES+GUARD], coded[GUARD+PACKET_BYTES+GUARD];
    uint8_t output[GUARD+DSD_BYTES+GUARD], lanes[2][DSD_BYTES/2];
    int fd = -1, opened = 0, rc = 1, chosen = -1;
    if (argc != 4) return 2;
    memset(input, 0xa5, sizeof(input)); memset(coded, 0xa5, sizeof(coded));
    memset(output, 0xa5, sizeof(output));
    if (load_exact(argv[2], coded+GUARD, PACKET_BYTES) ||
        load_exact(argv[3], input+GUARD, DSD_BYTES) ||
        !(coded[GUARD] & 0x80) || !hash_matches(coded+GUARD, PACKET_BYTES, packet_hash) ||
        !hash_matches(input+GUARD, DSD_BYTES, input_hash)) goto done;
    fd = open(argv[1], O_RDONLY | O_NONBLOCK | O_CLOEXEC);
    if (fd < 0 || fstat(fd, &st) || sacd_host_prepare(&io, fd, 0, st.st_size, &generation, 1)) goto done;
    fmt = avformat_alloc_context();
    if (!fmt) goto done;
    fmt->pb = io.avio; fmt->flags |= AVFMT_FLAG_CUSTOM_IO;
    const AVInputFormat *format = av_find_input_format("sacd");
    if (!format || avformat_open_input(&fmt, NULL, format, NULL) < 0) goto done;
    opened = 1;
    if (io.audio_reads) goto done;
    for (unsigned i = 0; i < fmt->nb_programs; ++i)
        if (fmt->programs[i]->id == 2 && fmt->programs[i]->nb_stream_indexes == 1)
            chosen = fmt->programs[i]->stream_index[0];
    if (chosen < 0) goto done;
    for (unsigned i = 0; i < fmt->nb_streams; ++i)
        fmt->streams[i]->discard = (int)i == chosen ? AVDISCARD_DEFAULT : AVDISCARD_ALL;
    AVStream *stream = fmt->streams[chosen];
    if (stream->codecpar->codec_id != AV_CODEC_ID_DST || stream->codecpar->sample_rate != 352800 ||
        stream->codecpar->ch_layout.nb_channels != 2 ||
        stream->codecpar->ch_layout.order != AV_CHANNEL_ORDER_NATIVE ||
        stream->codecpar->ch_layout.u.mask != AV_CH_LAYOUT_STEREO) goto done;
    const AVCodec *decoder = avcodec_find_decoder(AV_CODEC_ID_DST);
    if (!decoder || !(codec = avcodec_alloc_context3(decoder)) ||
        avcodec_parameters_to_context(codec, stream->codecpar) < 0) goto done;
    codec->request_sample_fmt = AV_SAMPLE_FMT_DSD;
    if (avcodec_open2(codec, decoder, NULL) < 0 || sacd_host_enable_audio(&io, 2)) goto done;
    struct timespec until;
    if (clock_gettime(CLOCK_MONOTONIC, &until)) goto done;
    until.tv_sec += 2;
    if (sacd_source_rearm(&io.lease, 64u * 2064u, 8192, until)) goto done;
    packet = av_packet_alloc(); strict = av_packet_alloc(); frame = av_frame_alloc(); bad = av_packet_alloc();
    if (!packet || !strict || !frame || !bad || av_read_frame(fmt, packet) < 0 ||
        io.lease.status != SACD_IO_OK || packet->stream_index != chosen || packet->pts != 0 ||
        packet->duration != 4704 || packet->size != PACKET_BYTES ||
        memcmp(packet->data, coded+GUARD, PACKET_BYTES)) goto done;
    uint8_t *decoder_input = av_malloc(PACKET_BYTES + AV_INPUT_BUFFER_PADDING_SIZE + GUARD);
    if (!decoder_input) goto done;
    memcpy(decoder_input, packet->data, PACKET_BYTES);
    memset(decoder_input + PACKET_BYTES, 0, AV_INPUT_BUFFER_PADDING_SIZE);
    memset(decoder_input + PACKET_BYTES + AV_INPUT_BUFFER_PADDING_SIZE, 0xa5, GUARD);
    if (av_packet_from_data(strict, decoder_input, PACKET_BYTES) < 0) { av_free(decoder_input); goto done; }
    if (atomic_load_explicit(&generation, memory_order_acquire) != 1 ||
        avcodec_send_packet(codec, strict) < 0 || avcodec_receive_frame(codec, frame) < 0 ||
        atomic_load_explicit(&generation, memory_order_acquire) != 1 ||
        frame->format != AV_SAMPLE_FMT_DSD || frame->nb_samples != 4704 ||
        frame->ch_layout.nb_channels != 2 || frame->ch_layout.order != AV_CHANNEL_ORDER_NATIVE ||
        frame->ch_layout.u.mask != AV_CH_LAYOUT_STEREO || !frame->data[0] ||
        frame->linesize[0] < DSD_BYTES) goto done;
    memcpy(output+GUARD, frame->data[0], DSD_BYTES);
    for (unsigned i = 0; i < GUARD; ++i)
        if (decoder_input[PACKET_BYTES + AV_INPUT_BUFFER_PADDING_SIZE + i] != 0xa5) goto done;
    if (memcmp(output+GUARD, input+GUARD, DSD_BYTES)) goto done;
    for (unsigned i = 0; i < DSD_BYTES/2; ++i)
        for (unsigned ch = 0; ch < 2; ++ch) lanes[ch][i] = output[GUARD + 2*i + ch];
    for (unsigned bit = 0; bit < 4704u*8u; ++bit)
        for (unsigned ch = 0; ch < 2; ++ch)
            if (((lanes[ch][bit/8] >> (7-bit%8)) & 1) !=
                ((input[GUARD + (bit/8)*2 + ch] >> (7-bit%8)) & 1)) goto done;
    if (!hash_matches(lanes[0], sizeof(lanes[0]), lane_hash[0]) ||
        !hash_matches(lanes[1], sizeof(lanes[1]), lane_hash[1])) goto done;
    av_frame_unref(frame);
    if (avcodec_send_packet(codec, NULL) < 0 || avcodec_receive_frame(codec, frame) != AVERROR_EOF) goto done;

    /* Structurally invalid truncated AU: no synthetic/padded frame may pass. */
    avcodec_flush_buffers(codec);
    if (av_new_packet(bad, 1) < 0) goto done;
    bad->data[0] = coded[GUARD];
    int invalid = avcodec_send_packet(codec, bad);
    if (invalid >= 0) invalid = avcodec_receive_frame(codec, frame);
    if (invalid != AVERROR_INVALIDDATA || frame->data[0]) goto done;

    /* Cancellation is checked by the same borrowed owner before another read. */
    atomic_fetch_add_explicit(&generation, 1, memory_order_release);
    uint8_t refused = 0x5a;
    if (!sacd_source_read(&io.lease, io.extents[io.metadata_count].begin, &refused, 1,
                          io.extents, io.extent_count) ||
        io.lease.status != SACD_IO_CANCELLED || refused != 0x5a ||
        !guards(input, DSD_BYTES) || !guards(coded, PACKET_BYTES) || !guards(output, DSD_BYTES)) goto done;
    printf("stored_packet_sha256=%s bytes=%d pts=0\n", packet_hash, PACKET_BYTES);
    printf("pre_encode_input_sha256=%s bytes=%d\n", input_hash, DSD_BYTES);
    printf("lane0=%s lane1=%s bit_order=chronological_msb\n", lane_hash[0], lane_hash[1]);
    printf("single_coded_frame=matched truncated=invalid_data cancellation=latched eos=empty\n");
    rc = 0;
done:
    if (rc) fprintf(stderr, "compressed_original_probe failed; lease=%d\n", io.lease.status);
    av_packet_free(&packet); av_packet_free(&strict); av_packet_free(&bad); av_frame_free(&frame); avcodec_free_context(&codec);
    if (opened) avformat_close_input(&fmt); else avformat_free_context(fmt);
    sacd_host_retire(&io);
    if (fd >= 0) close(fd);
    return rc;
}
