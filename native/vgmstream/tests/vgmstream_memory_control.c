#include "session.h"
#include <stdio.h>
#include <stdlib.h>
#define CHECK(x) do { if (!(x)) { fprintf(stderr, "%s:%d: %s\n", __FILE__, __LINE__, #x); abort(); } } while (0)
#include <stdint.h>
#include <string.h>

static void be16(uint8_t *p, unsigned v) { p[0] = v >> 8; p[1] = v; }
static void be32(uint8_t *p, unsigned v) { be16(p, v >> 16); be16(p + 2, v); }
static void put16(uint8_t *p, unsigned v, int big) { if (big) be16(p, v); else { p[0] = v; p[1] = v >> 8; } }
static void put32(uint8_t *p, unsigned v, int big) { if (big) be32(p, v); else { put16(p, v, 0); put16(p + 2, v >> 16, 0); } }

static void check_pcm(const char *name, uint8_t *input, size_t length) {
    vgm_host_policy policy = {.ignore_loop = 1, .loop_count = 1};
    vgm_host_session *s = vgm_host_open(name, input, length, 0, &policy);
    CHECK(s);
    const libvgmstream_format_t *f = vgm_host_format(s);
    CHECK(f->channels == 2 && f->sample_rate == 32000 && f->stream_samples == 16);
    CHECK(f->sample_format == LIBVGMSTREAM_SFMT_PCM16 && f->sample_size == 2);
    if (strstr(name, ".wem")) {
        CHECK(strstr(f->meta_name, "Wwise") && f->channel_layout == 0);
        CHECK(vgm_host_profile(s) == (input[3] == 'X' ? VGM_PROFILE_WEM_PCM16BE : VGM_PROFILE_WEM_PCM16LE));
    } else if (strstr(name, ".bcstm")) CHECK(vgm_host_profile(s) == VGM_PROFILE_BCSTM_PCM16LE);
    else if (strstr(name, ".bfstm")) CHECK(vgm_host_profile(s) ==
        (input[4] == 0xfe ? VGM_PROFILE_BFSTM_PCM16BE : VGM_PROFILE_BFSTM_PCM16LE));
    int16_t pcm[32]; size_t bytes; int frames, done;
    CHECK(vgm_host_render(s, pcm, sizeof(pcm), &bytes, &frames, &done) == 0);
    CHECK(frames == 16 && bytes == sizeof(pcm) && done);
    for (int i = 0; i < 16; i++) CHECK(pcm[2*i] == 100+i && pcm[2*i+1] == -200-i);
    CHECK(vgm_host_seek(s, 7) == 7);
    CHECK(vgm_host_render(s, pcm, 4, &bytes, &frames, &done) == 0);
    CHECK(frames == 1 && pcm[0] == 107 && pcm[1] == -207);
    CHECK(vgm_host_close(s) == 0);
    if (strstr(name, ".bcstm") || strstr(name, ".bfstm")) {
        policy.ignore_loop = 0; policy.loop_count = 2;
        s = vgm_host_open(name, input, length, 0, &policy); CHECK(s);
        CHECK(vgm_host_format(s)->loop_flag && vgm_host_format(s)->loop_start == 4 && vgm_host_format(s)->loop_end == 16);
        int total = 0;
        do {
            CHECK(vgm_host_render(s, pcm, 4, &bytes, &frames, &done) == 0);
            if (frames) {
                int source = total < 16 ? total : total - 12;
                CHECK(source < 16 && pcm[0] == 100 + source && pcm[1] == -200 - source);
                total++;
            }
            CHECK(total <= 28);
        } while (!done);
        CHECK(total == 28 && vgm_host_close(s) == 0);
    }
}
static void check_nintendo(const char *name, int bcstm, int big) {
    uint8_t b[0x140] = {0};
    memcpy(b, bcstm ? "CSTM" : "FSTM", 4);
    put16(b + 4, 0xfeff, big); put16(b + 6, 0x40, big);
    put32(b + 8, 0x400, big); put32(b + 12, sizeof(b), big); put16(b + 0x10, 2, big);
    put16(b + 0x14, 0x4000, big); put32(b + 0x18, 0x40, big); put32(b + 0x1c, 0x80, big);
    put16(b + 0x20, 0x4002, big); put32(b + 0x24, 0xe0, big); put32(b + 0x28, 0x60, big);
    memcpy(b + 0x40, "INFO", 4); b[0x60] = 1; b[0x61] = 1; b[0x62] = 2;
    put32(b + 0x64, 32000, big); put32(b + 0x68, 4, big); put32(b + 0x6c, 16, big);
    put32(b + 0x74, 20, big); put32(b + 0x84, 12, big); memcpy(b + 0xe0, "DATA", 4);
    for (int i = 0; i < 16; i++) {
        size_t left = i < 10 ? 0x100 + i*2 : 0x128 + (i-10)*2;
        size_t right = i < 10 ? 0x114 + i*2 : 0x134 + (i-10)*2;
        put16(b + left, 100+i, big); put16(b + right, (uint16_t)(-200-i), big);
    }
    check_pcm(name, b, sizeof(b));
}
static void check_wem(int big) {
    uint8_t b[108] = {0}; memcpy(b, big ? "RIFX" : "RIFF", 4); put32(b+4, sizeof(b)-8, big);
    memcpy(b+8, "WAVEfmt ", 8); put32(b+16, 16, big); put16(b+20, 1, big); put16(b+22, 2, big);
    put32(b+24, 32000, big); put32(b+28, 128000, big); put16(b+32, 4, big); put16(b+34, 16, big);
    memcpy(b+36, "data", 4); put32(b+40, 64, big);
    for (int i = 0; i < 16; i++) {
        put16(b+44+4*i, 100+i, big); put16(b+46+4*i, (uint16_t)(-200-i), big);
    }
    check_pcm("control.wem", b, sizeof(b));
}
static void check_adx(int encoding) {
    uint8_t b[0x32] = {0}; be16(b, 0x8000); be16(b+2, 0x1c);
    b[4] = encoding; b[5] = 0x12; b[6] = 4; b[7] = 1;
    be32(b+8, 32000); be32(b+12, 17); be16(b+16, 500); be16(b+18, 0x0300);
    memcpy(b+0x1a, "(c)CRI", 6); be16(b+0x20, 3);
    for (int i = 0; i < 16; i++) b[0x22+i] = 0x78;
    /* For encoding 3, cutoff 500 Hz / 32000 Hz gives quantized predictor
     * coefficients 7034 and -3020 at Q12; start history is zero. Applying
     * the two separately shifted terms to alternating +7/-8 nibbles at
     * scale 4 gives this analytical recurrence, including the 17th sample. */
    static const int16_t expected3[17] = {28,16,34,14,26,1,9,-18,-10,-37,-29,-55,-46,-71,-61,-85,-74};
    vgm_host_policy policy = {.ignore_loop = 1, .loop_count = 1};
    vgm_host_session *s = vgm_host_open("control.adx", b, sizeof(b), 0, &policy); CHECK(s);
    CHECK(vgm_host_profile(s) == (encoding == 2 ? VGM_PROFILE_ADX_FIXED2 : VGM_PROFILE_ADX_STANDARD3));
    CHECK(vgm_host_format(s)->sample_rate == 32000 && vgm_host_format(s)->stream_samples == 17);
    int16_t pcm[17]; size_t bytes; int frames, done;
    CHECK(vgm_host_render(s, pcm, sizeof(pcm), &bytes, &frames, &done) == 0);
    CHECK(frames == 17 && done);
    for (int i = 0; i < 17; i++) CHECK(pcm[i] == (encoding == 2 ? (i % 2 ? -32 : 28) : expected3[i]));
    vgm_host_reset(s);
    CHECK(vgm_host_render(s, pcm, 2, &bytes, &frames, &done) == 0 && frames == 1 && pcm[0] == 28);
    CHECK(vgm_host_seek(s, 0) == 0);
    CHECK(vgm_host_render(s, pcm, 2, &bytes, &frames, &done) == 0 && pcm[0] == 28);
    CHECK(vgm_host_close(s) == 0);
    b[0x12] = 4; b[0x13] = 8;
    vgm_open_status status;
    CHECK(!vgm_host_open_checked("control.adx", b, sizeof(b), 0, &policy, &status));
    CHECK(status == VGM_OPEN_ENCRYPTED);
}

int main(void) {
    /* Original planar PCM16BE, two distinct signed channels, 16 frames. */
    uint8_t input[0x140] = {0};
    memcpy(input, "RSTM", 4); be16(input + 4, 0xfeff); be16(input + 6, 1);
    be32(input + 8, sizeof(input)); be16(input + 12, 0x40);
    memcpy(input + 0x40, "HEAD", 4);
    uint8_t *info = input + 0x48;
    info[0] = 1; info[1] = 1; info[2] = 2; be16(info + 4, 32000);
    be32(info + 8, 4); be32(info + 12, 16); be32(info + 16, 0x100);
    be32(info + 24, 32); be32(info + 40, 32);
    for (int i = 0; i < 16; i++) {
        be16(input + 0x100 + i * 2, (uint16_t)(100 + i));
        be16(input + 0x120 + i * 2, (uint16_t)(-200 - i));
    }
    vgm_host_policy policy = {.ignore_loop = 1, .loop_count = 1};
    vgm_host_session *s = vgm_host_open("control.brstm", input, sizeof(input), 0, &policy);
    CHECK(s);
    /* The session owns its bytes, including after bootstrap reopen. */
    uint8_t saved[sizeof(input)];
    memcpy(saved, input, sizeof(saved));
    memset(input, 0, sizeof(input));
    int16_t pcm[32]; size_t bytes; int frames, done, total = 0;
    CHECK(vgm_host_render(s, pcm, 0, &bytes, &frames, &done) < 0);
    CHECK(vgm_host_render(s, pcm, 3, &bytes, &frames, &done) < 0);
    do {
        CHECK(vgm_host_render(s, pcm + total * 2, 4, &bytes, &frames, &done) == 0);
        CHECK(frames == 1 && bytes == 4);
        CHECK(pcm[total * 2] == 100 + total);
        CHECK(pcm[total * 2 + 1] == -200 - total);
        total += frames;
        CHECK(total <= 16);
    } while (!done);
    CHECK(total == 16);
    CHECK(vgm_host_render(s, pcm, sizeof(pcm), &bytes, &frames, &done) == 0);
    CHECK(done && !bytes && !frames);
    uint64_t previous = vgm_host_generation(s);
    CHECK(vgm_host_seek(s, 5) == 5);
    CHECK(vgm_host_generation(s) != previous);
    CHECK(vgm_host_render_generation(s, previous, pcm, 4, &bytes, &frames, &done) == VGM_HOST_CANCELLED);
    CHECK(vgm_host_render(s, pcm, 4, &bytes, &frames, &done) == 0);
    CHECK(frames == 1 && pcm[0] == 105 && pcm[1] == -205);
    previous = vgm_host_generation(s);
    CHECK(vgm_host_reset_checked(s) == 0 && vgm_host_generation(s) != previous);
    CHECK(vgm_host_render(s, pcm, 4, &bytes, &frames, &done) == 0);
    CHECK(pcm[0] == 100 && pcm[1] == -200);
    uint64_t generation = vgm_host_generation(s);
    vgm_host_cancel(s);
    CHECK(vgm_host_generation(s) != generation);
    CHECK(vgm_host_render_generation(s, generation, pcm, sizeof(pcm), &bytes, &frames, &done) == VGM_HOST_CANCELLED);
    CHECK(vgm_host_render(s, pcm, sizeof(pcm), &bytes, &frames, &done) == VGM_HOST_CANCELLED);
    CHECK(vgm_host_close(s) == 0);

    /* Two full loop traversals: intro [0,4), then [4,16) twice. */
    policy.ignore_loop = 0; policy.loop_count = 2; policy.fade_time = 0;
    s = vgm_host_open("control.brstm", saved, sizeof(saved), 0, &policy);
    CHECK(s);
    total = 0;
    do {
        CHECK(vgm_host_render(s, pcm, 4, &bytes, &frames, &done) == 0);
        if (frames) {
            int original = total < 16 ? total : total - 12;
            CHECK(original < 16 && pcm[0] == 100 + original && pcm[1] == -200 - original);
            total++;
        }
        CHECK(total <= 28);
    } while (!done);
    CHECK(total == 28);
    CHECK(vgm_host_close(s) == 0);
    check_nintendo("control.bcstm", 1, 0);
    check_nintendo("control.bfstm", 0, 0);
    check_nintendo("control.bfstm", 0, 1);
    check_wem(0); check_wem(1);
    check_adx(2); check_adx(3);
    return 0;
}
