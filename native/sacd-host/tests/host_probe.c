/* SPDX-License-Identifier: GPL-3.0-only */
#define _POSIX_C_SOURCE 200809L
#include "host_io.h"
#include <fcntl.h>
#include <stdio.h>
#include <stdlib.h>
#include <string.h>
#include <unistd.h>
#include <libavcodec/avcodec.h>
#include <libavutil/samplefmt.h>

static int collect(struct sacd_host_io *io, AVFormatContext *fmt, AVCodecContext *codec, int stream,
                   int64_t first_pts, uint8_t *out, size_t capacity, size_t *written)
{
    AVPacket *pkt = av_packet_alloc();
    AVFrame *frame = av_frame_alloc();
    int ret = 0;
    *written = 0;
    if (!pkt || !frame) { ret = -1; goto done; }
    while ((ret = av_read_frame(fmt, pkt)) >= 0) {
        if (atomic_load_explicit(io->lease.generation, memory_order_acquire) != io->lease.expected_generation ||
            pkt->stream_index != stream || pkt->duration != 4704 ||
            pkt->pts != first_pts + (int64_t)(*written / (4704 * 2)) * 4704 ||
            avcodec_send_packet(codec, pkt) < 0) { ret = -1; goto done; }
        av_packet_unref(pkt);
        while ((ret = avcodec_receive_frame(codec, frame)) >= 0) {
            size_t n = (size_t)frame->nb_samples * frame->ch_layout.nb_channels;
            if (atomic_load_explicit(io->lease.generation, memory_order_acquire) != io->lease.expected_generation ||
                frame->format != AV_SAMPLE_FMT_DSD || frame->nb_samples != 4704 ||
                frame->ch_layout.nb_channels != 2 || n > capacity - *written) {
                ret = -1; goto done;
            }
            memcpy(out + *written, frame->data[0], n);
            *written += n;
            av_frame_unref(frame);
        }
        if (ret != AVERROR(EAGAIN)) goto done;
    }
    if (ret == AVERROR_EOF) ret = 0;
done:
    av_packet_free(&pkt); av_frame_free(&frame); return ret;
}
int main(int argc, char **argv)
{
    struct sacd_host_io io;
    struct stat st;
    _Atomic uint64_t generation = 1;
    AVFormatContext *fmt = NULL;
    AVCodecContext *codec = NULL;
    FILE *expected_file = NULL;
    uint8_t *expected = NULL, *actual = NULL;
    size_t size, got;
    int fd = -1, rc = 1, opened = 0;
    if (argc != 4) return 2;
    fd = open(argv[1], O_RDONLY | O_NONBLOCK | O_CLOEXEC);
    if (fd < 0 || fstat(fd, &st)) goto done;
    uint64_t grant_start = !strcmp(argv[3], "subrange") ? 16 : 0;
    if (st.st_size < (off_t)grant_start ||
        sacd_host_prepare(&io, fd, grant_start, st.st_size - grant_start, &generation, 1)) {
        if (!strcmp(argv[3], "refuse_open") && io.lease.status == SACD_IO_BOUNDS) rc = 0;
        goto done;
    }
    if (!strcmp(argv[3], "refuse_open")) goto retire;
    if (!strcmp(argv[3], "baseline") && sacd_host_baseline_master_probe(&io)) goto retire;
    fmt = avformat_alloc_context();
    if (!fmt) goto retire;
    fmt->pb = io.avio; fmt->flags |= AVFMT_FLAG_CUSTOM_IO;
    const AVInputFormat *input = av_find_input_format("sacd");
    if (!input) goto retire;
    int open_result = avformat_open_input(&fmt, NULL, input, NULL);
    if (open_result < 0) {
        if (!strcmp(argv[3], "baseline") && open_result == AVERROR_INVALIDDATA &&
            io.lease.status == SACD_IO_OK && io.audio_reads == 0) {
            fprintf(stderr, "baseline: admitted metadata, demux invalid-data; fixed-offset cause remains source inference\n");
            rc = 0;
        }
        goto retire;
    }
    opened = 1;
    if (!strcmp(argv[3], "baseline") || fmt->nb_streams != 1 || io.audio_reads) goto retire;
    const AVCodec *decoder = avcodec_find_decoder(fmt->streams[0]->codecpar->codec_id);
    if (!decoder || !(codec = avcodec_alloc_context3(decoder)) ||
        avcodec_parameters_to_context(codec, fmt->streams[0]->codecpar) < 0) goto retire;
    codec->request_sample_fmt = AV_SAMPLE_FMT_DSD;
    if (avcodec_open2(codec, decoder, NULL) < 0 || fmt->nb_programs != 1 ||
        sacd_host_enable_audio(&io, fmt->programs[0]->id)) goto retire;
    expected_file = fopen(argv[2], "rb");
    if (!expected_file || fseek(expected_file, 0, SEEK_END) || ftell(expected_file) < 0) goto retire;
    size = (size_t)ftell(expected_file);
    if (fseek(expected_file, 0, SEEK_SET) || !(expected = malloc(size)) || !(actual = malloc(size)) ||
        fread(expected, 1, size, expected_file) != size) goto retire;
    int result = collect(&io, fmt, codec, 0, 0, actual, size, &got);
    if (!strcmp(argv[3], "short")) {
        if (result < 0 && got == 0) rc = 0;
        goto retire;
    }
    if (result || io.lease.status != SACD_IO_OK || got != size || memcmp(actual, expected, size)) goto retire;
    if (!strcmp(argv[3], "indexed")) {
        const int64_t targets[] = {0, 1, 4705, 9408, 6*4704-1, 4705, 0};
        for (unsigned i = 0; i < sizeof(targets)/sizeof(targets[0]); ++i) {
            int64_t q = targets[i];
            size_t frame_offset = (size_t)(q / 4704) * 4704 * 2;
            size_t clip = (size_t)(q % 4704) * 2;
            struct timespec until;
            if (clock_gettime(CLOCK_MONOTONIC, &until)) goto retire;
            until.tv_sec += 2;
            if (sacd_source_rearm(&io.lease, 64u*2064u, 8192, until) ||
                avformat_seek_file(fmt, 0, INT64_MIN, q, q, AVSEEK_FLAG_BACKWARD) < 0) goto retire;
            avcodec_flush_buffers(codec);
            if (collect(&io, fmt, codec, 0, (q / 4704) * 4704, actual, size, &got) || io.lease.status != SACD_IO_OK ||
                got != size - frame_offset || memcmp(actual + clip, expected + 2*q, got - clip)) goto retire;
        }
        AVPacket *end_packet = av_packet_alloc();
        if (!end_packet || avformat_seek_file(fmt, 0, INT64_MIN, 6*4704, 6*4704,
                AVSEEK_FLAG_BACKWARD) < 0 || av_read_frame(fmt, end_packet) != AVERROR_EOF) {
            av_packet_free(&end_packet); goto retire;
        }
        av_packet_free(&end_packet);
    }
    rc = 0;
retire:
    if (opened) avformat_close_input(&fmt); else avformat_free_context(fmt);
    avcodec_free_context(&codec);
    sacd_host_retire(&io);
done:
    if (expected_file) fclose(expected_file);
    free(expected); free(actual);
    if (fd >= 0) close(fd);
    return rc;
}
