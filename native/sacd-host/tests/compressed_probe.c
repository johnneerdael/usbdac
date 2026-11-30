/* SPDX-License-Identifier: GPL-3.0-only
 * CC0 image and published hashes are FFmpeg-lineage corroboration, not an
 * independent original-input-bit oracle or physical-disc evidence. */
#define _POSIX_C_SOURCE 200809L
#include "host_io.h"
#include <errno.h>
#include <fcntl.h>
#include <stdio.h>
#include <stdlib.h>
#include <string.h>
#include <unistd.h>
#include <libavcodec/avcodec.h>
#include <libavutil/sha.h>

static const char *expected[2][5] = {
 {"df6b6ee9fb1301b7003e4cb0f6e411a456abd44d6f052e6e238f31bf265890ad",
  "9d3ae02718c66148962a009e471e066a265d7cb7f3103633e4cf4a4a6acecdf1"},
 {"1bb78f914cd38cf17592224df4f65ad1ecfdfbd3b72eecb1f2563a003a210bfe",
  "af451a7644a34db331b3bae03aa849ba7056d59c2c56e9eb1c6016f152a0a799",
  "624438b1ba8a25c075d1ed20efda0c0f38444dce06d161d9753b63bde2f5b121",
  "4e0b5cfcab8c9ecdd74f9104fe569e8013518c280aa1add14a0b8748f0fe7d75",
  "fb815909f776107b8a8cb1d38c7df83b489777262cc97877b85d50c7ea1d9d25"}};
static const char *stereo_tracks[2][2] = {
 {"799f7b5f26caf6f213c167627a7b736d55b1b62a38c9f6fa9b5b981c9d21fa0a",
  "c1c5fe61e696df7b40d008aba1b1b944bb076df3b9cabf49fcf7a0c43ff8200f"},
 {"c4456dced78b7da9ea089173372eea42e4d7204ff9f87a5e94e39634ae5c39c4",
  "047f747d322a53fe110033c618d08e555128744495b505a0977948cd51061359"}};
int main(int argc, char **argv)
{
    struct sacd_host_io io;
    struct stat st;
    _Atomic uint64_t generation = 1;
    AVFormatContext *fmt = NULL;
    AVCodecContext *codec = NULL;
    AVPacket *pkt = NULL;
    AVFrame *frame = NULL;
    struct AVSHA *hash[5] = {0};
    struct AVSHA *track_hash[2][2] = {{0}};
    int fd = -1, rc = 1, open_fmt = 0, chosen = -1, frames = 0;
    int id, channels, expected_frames, err;
    if (argc != 3) return 2;
    id = atoi(argv[2]);
    if (id != 1 && id != 2) return 2;
    channels = id == 2 ? 2 : 5; expected_frames = id == 2 ? 6 : 4;
    fd = open(argv[1], O_RDONLY | O_NONBLOCK | O_CLOEXEC);
    if (fd < 0 || fstat(fd, &st) || sacd_host_prepare(&io, fd, 0, st.st_size, &generation, 1)) goto done;
    fmt = avformat_alloc_context();
    if (!fmt) goto retire;
    fmt->pb = io.avio; fmt->flags |= AVFMT_FLAG_CUSTOM_IO;
    const AVInputFormat *input = av_find_input_format("sacd");
    if (!input || avformat_open_input(&fmt, NULL, input, NULL) < 0) goto retire;
    open_fmt = 1;
    if (io.audio_reads) goto retire;
    for (unsigned i = 0; i < fmt->nb_programs; ++i) {
        AVProgram *p = fmt->programs[i];
        if (p->id == id && p->nb_stream_indexes == 1) {
            const AVDictionaryEntry *t1 = av_dict_get(p->metadata, "sacd.track.1", NULL, 0);
            const AVDictionaryEntry *t2 = av_dict_get(p->metadata, "sacd.track.2", NULL, 0);
            const char *first = id == 2 ? "0,2,546,3,585850595332363030303031" :
                                          "0,4,569,19,585850595332363030303031";
            if (!t1 || strcmp(t1->value, first) ||
                (id == 2 && (!t2 || strcmp(t2->value, "2,4,549,8,585850595332363030303032"))) ||
                (id == 1 && t2)) goto retire;
            chosen = p->stream_index[0];
        }
    }
    if (chosen < 0) goto retire;
    for (unsigned i = 0; i < fmt->nb_streams; ++i)
        fmt->streams[i]->discard = (int)i == chosen ? AVDISCARD_DEFAULT : AVDISCARD_ALL;
    const AVCodec *decoder = avcodec_find_decoder(fmt->streams[chosen]->codecpar->codec_id);
    if (!decoder || !(codec = avcodec_alloc_context3(decoder)) ||
        avcodec_parameters_to_context(codec, fmt->streams[chosen]->codecpar) < 0) goto retire;
    codec->request_sample_fmt = AV_SAMPLE_FMT_DSD;
    if (avcodec_open2(codec, decoder, NULL) < 0 || sacd_host_enable_audio(&io, id)) goto retire;
    if (sacd_host_seek_admission(&io, id) != SACD_ACCESS_MISSING ||
        avformat_seek_file(fmt, chosen, INT64_MIN, 4704, 4704, AVSEEK_FLAG_BACKWARD) >= 0 ||
        io.lease.status != SACD_IO_OK)
        goto retire;
    pkt = av_packet_alloc(); frame = av_frame_alloc();
    if (!pkt || !frame) goto retire;
    for (int i = 0; i < channels; ++i) {
        hash[i] = av_sha_alloc();
        if (!hash[i] || av_sha_init(hash[i], 256) < 0) goto retire;
    }
    if (id == 2) for (int track = 0; track < 2; ++track)
        for (int ch = 0; ch < 2; ++ch) {
            track_hash[track][ch] = av_sha_alloc();
            if (!track_hash[track][ch] || av_sha_init(track_hash[track][ch], 256) < 0) goto retire;
        }
    while ((err = av_read_frame(fmt, pkt)) >= 0) {
        if (atomic_load_explicit(io.lease.generation, memory_order_acquire) != io.lease.expected_generation ||
            pkt->stream_index != chosen || pkt->pts != (int64_t)frames*4704 ||
            pkt->duration != 4704 || avcodec_send_packet(codec, pkt) < 0) goto retire;
        printf("program=%d frame=%d pos=%lld coded_bytes=%d pts=%lld\n", id, frames,
               (long long)pkt->pos, pkt->size, (long long)pkt->pts);
        av_packet_unref(pkt);
        if (avcodec_receive_frame(codec, frame) < 0 ||
            atomic_load_explicit(io.lease.generation, memory_order_acquire) != io.lease.expected_generation ||
            frame->format != AV_SAMPLE_FMT_DSD ||
            frame->nb_samples != 4704 || frame->ch_layout.nb_channels != channels) goto retire;
        for (int sample = 0; sample < 4704; ++sample)
            for (int ch = 0; ch < channels; ++ch)
                av_sha_update(hash[ch], frame->data[0] + sample*channels + ch, 1);
        if (id == 2) for (int sample = 0; sample < 4704; ++sample)
            for (int ch = 0; ch < 2; ++ch)
                av_sha_update(track_hash[frames < 2 ? 0 : 1][ch], frame->data[0] + sample*2 + ch, 1);
        av_frame_unref(frame);
        ++frames;
    }
    if (id == 2) for (int track = 0; track < 2; ++track)
        for (int ch = 0; ch < 2; ++ch) {
            uint8_t digest[32]; char hex[65];
            av_sha_final(track_hash[track][ch], digest);
            for (int j = 0; j < 32; ++j) snprintf(hex+2*j, 3, "%02x", digest[j]);
            printf("program=%d track=%d lane=%d sha256=%s\n", id, track+1, ch, hex);
            if (strcmp(hex, stereo_tracks[track][ch])) goto retire;
        }
    if (err != AVERROR_EOF || io.lease.status != SACD_IO_OK || frames != expected_frames) goto retire;
    for (int ch = 0; ch < channels; ++ch) {
        uint8_t digest[32]; char hex[65];
        av_sha_final(hash[ch], digest);
        for (int j = 0; j < 32; ++j) snprintf(hex+2*j, 3, "%02x", digest[j]);
        printf("program=%d lane=%d sha256=%s\n", id, ch, hex);
        if (strcmp(hex, expected[id == 2 ? 0 : 1][ch])) goto retire;
    }
    rc = 0;
retire:
    for (int i = 0; i < 5; ++i) av_free(hash[i]);
    for (int track = 0; track < 2; ++track)
        for (int ch = 0; ch < 2; ++ch) av_free(track_hash[track][ch]);
    av_packet_free(&pkt); av_frame_free(&frame); avcodec_free_context(&codec);
    if (open_fmt) avformat_close_input(&fmt); else avformat_free_context(fmt);
    sacd_host_retire(&io);
done:
    if (fd >= 0) close(fd);
    return rc;
}
