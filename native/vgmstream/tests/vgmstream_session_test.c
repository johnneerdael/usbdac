#include "session.h"
#include <stdio.h>
#include <stdlib.h>
#define CHECK(x) do { if (!(x)) { fprintf(stderr, "%s:%d: %s\n", __FILE__, __LINE__, #x); abort(); } } while (0)
#include <stdint.h>
#include <string.h>
#include <stdatomic.h>
#include <pthread.h>
#include <time.h>

typedef struct { int retains, releases; } counts;
typedef struct { atomic_int refs; counts *observed; size_t size; int fail;
    pthread_mutex_t lock; pthread_cond_t cv; int calls, block_on, entered, proceed; uint8_t data[]; } capability;
static capability *new_cap(const uint8_t *data, size_t size, counts *seen) {
    capability *c = malloc(sizeof(*c) + size); CHECK(c);
    atomic_init(&c->refs, 1); c->observed = seen; c->size = size; c->fail = 0;
    CHECK(!pthread_mutex_init(&c->lock, NULL)); CHECK(!pthread_cond_init(&c->cv, NULL));
    c->calls = c->block_on = c->entered = c->proceed = 0;
    memcpy(c->data, data, size); return c;
}
static void cap_retain(void *v) { capability *c = v; c->observed->retains++; atomic_fetch_add(&c->refs, 1); }
static void cap_release(void *v) {
    capability *c = v; c->observed->releases++;
    if (atomic_fetch_sub(&c->refs, 1) == 1) { pthread_cond_destroy(&c->cv); pthread_mutex_destroy(&c->lock); free(c); }
}
static int cap_read(void *v, uint64_t off, void *dst, size_t n, size_t *actual) {
    capability *c = v; if (c->fail || off > c->size || n > c->size - (size_t)off) return -1;
    pthread_mutex_lock(&c->lock);
    if (++c->calls == c->block_on) {
        c->entered = 1; pthread_cond_signal(&c->cv);
        while (!c->proceed) pthread_cond_wait(&c->cv, &c->lock);
    }
    pthread_mutex_unlock(&c->lock);
    memcpy(dst, c->data + (size_t)off, n); *actual = n; return 0;
}
typedef struct { vgm_source_set *set; vgm_host_session *session; vgm_open_status status; } open_job;
static void *open_worker(void *opaque) {
    open_job *job = opaque; vgm_host_policy policy = {.ignore_loop = 1, .loop_count = 1};
    job->session = vgm_host_open_set(job->set, "main.fsb", 1, &policy, &job->status);
    return NULL;
}
static void check_cancel_during_open(const uint8_t *data, size_t size) {
    counts seen = {0}; capability *c = new_cap(data, size, &seen); c->block_on = 2;
    vgm_source_callbacks ops = {cap_retain, cap_release, cap_read, NULL};
    vgm_source_member member = {"main.fsb", 1, 1, 0, size, c, ops};
    vgm_source_set *set = NULL; CHECK(vgm_source_create(&member, 1, 1, &set) == VGM_SOURCE_OK);
    open_job job = {set, NULL, VGM_OPEN_OK}; pthread_t thread;
    CHECK(!pthread_create(&thread, NULL, open_worker, &job));
    struct timespec deadline; CHECK(!clock_gettime(CLOCK_REALTIME, &deadline)); deadline.tv_sec += 5;
    pthread_mutex_lock(&c->lock);
    while (!c->entered) if (pthread_cond_timedwait(&c->cv, &c->lock, &deadline)) break;
    int entered = c->entered;
    pthread_mutex_unlock(&c->lock);
    vgm_source_cancel(set);
    pthread_mutex_lock(&c->lock); c->proceed = 1; pthread_cond_signal(&c->cv); pthread_mutex_unlock(&c->lock);
    CHECK(!pthread_join(thread, NULL));
    CHECK(entered);
    CHECK(!job.session && job.status == VGM_OPEN_CANCELLED);
    CHECK(vgm_source_pending(set) == 0);
    vgm_source_release(set); CHECK(seen.retains == 1 && seen.releases == 1); cap_release(c);
}
static void check_sources(const uint8_t *main_data, size_t main_size) {
    const uint8_t sibling[] = {9, 8, 7, 6, 5, 4, 3, 2};
    counts a = {0}, b = {0};
    capability *ca = new_cap(main_data, main_size, &a), *cb = new_cap(sibling, sizeof(sibling), &b);
    vgm_source_callbacks ops = {cap_retain, cap_release, cap_read, NULL};
    vgm_source_member m[2] = {{"dir/main.fsb", 1, 1, 0, main_size, ca, ops},
                              {"dir/sibling.bin", 2, 1, 2, 4, cb, ops}};
    vgm_source_set *set = NULL;
    CHECK(vgm_source_create(m, 2, 11, &set) == VGM_SOURCE_OK);
    CHECK(a.retains == 1 && b.retains == 1);
    vgm_source_lease *child = NULL, *again = NULL;
    CHECK(vgm_source_open(set, "dir/main.fsb", "sibling.bin", &child) == VGM_SOURCE_OK);
    uint8_t bytes[8]; size_t n;
    CHECK(vgm_source_read(child, 1, bytes, sizeof(bytes), &n) == VGM_SOURCE_OK);
    CHECK(n == 3 && bytes[0] == 6 && bytes[1] == 5 && bytes[2] == 4);
    CHECK(vgm_source_open(set, vgm_source_name(child), "sibling.bin", &again) == VGM_SOURCE_OK);
    vgm_source_close(again);
    CHECK(vgm_source_open(set, "dir/main.fsb", "../../escape", &again) == VGM_SOURCE_DENIED);
    CHECK(vgm_source_open(set, "dir/main.fsb", "missing.fev", &again) == VGM_SOURCE_DENIED);
    CHECK(vgm_source_open(set, "dir/main.fsb", "secret.key", &again) == VGM_SOURCE_DENIED);
    CHECK(vgm_source_open(set, "dir/main.fsb", "main.adxkey", &again) == VGM_SOURCE_DENIED);
    CHECK(vgm_source_open(set, "dir/main.fsb", ".txtm", &again) == VGM_SOURCE_DENIED);
    vgm_host_policy policy = {.ignore_loop = 1, .loop_count = 1}; vgm_open_status status;
    unsigned previous_attempts = vgm_source_get_stats(set).attempts;
    vgm_host_session *s = vgm_host_open_set(set, "dir/main.fsb", 1, &policy, &status);
    CHECK(s && status == VGM_OPEN_OK);
    CHECK(vgm_source_get_stats(set).attempts >= previous_attempts + 2);
    CHECK(vgm_host_close(s) == 0);
    CHECK(vgm_source_pending(set) == 1);
    CHECK(vgm_source_read(child, 0, bytes, 2, &n) == VGM_SOURCE_OK && n == 2 && bytes[0] == 7);
    cb->fail = 1;
    CHECK(vgm_source_read(child, 0, bytes, 2, &n) == VGM_SOURCE_IO);
    CHECK(vgm_source_last_error(set) == VGM_SOURCE_IO);
    vgm_source_error detail = vgm_source_error_detail(set);
    CHECK(detail.status == VGM_SOURCE_IO && detail.identity == 2 && detail.version == 1 && detail.generation == 11);
    vgm_source_close(child);
    CHECK(vgm_source_pending(set) == 0);
    vgm_source_release(set);
    CHECK(a.releases == 1 && b.releases == 1);
    cap_release(ca); cap_release(cb);
}
static void check_source_limits(void) {
    const uint8_t bytes[4] = {1, 2, 3, 4}; counts seen = {0};
    capability *c = new_cap(bytes, sizeof(bytes), &seen);
    vgm_source_callbacks ops = {cap_retain, cap_release, cap_read, NULL};
    vgm_source_member members[2] = {{"root/a.bin", 1, 1, 0, 2, c, ops},
                                    {"root/A.bin", 2, 1, 2, 2, c, ops}};
    vgm_source_set *set = NULL;
    CHECK(vgm_source_create(members, 2, 1, &set) == VGM_SOURCE_INVALID && !set);
    CHECK(seen.retains == 1 && seen.releases == 1);
    members[1].name = "root/b.bin";
    CHECK(vgm_source_create(members, 2, 1, &set) == VGM_SOURCE_OK);
    vgm_source_lease *held[16], *extra = NULL; size_t n; uint8_t out[2];
    CHECK(vgm_source_open(set, NULL, "root/b.bin", &held[0]) == VGM_SOURCE_OK);
    CHECK(vgm_source_read(held[0], 0, out, 2, &n) == VGM_SOURCE_OK && n == 2 && out[0] == 3);
    for (int i = 1; i < 16; i++) CHECK(vgm_source_open(set, NULL, "root/a.bin", &held[i]) == VGM_SOURCE_OK);
    CHECK(vgm_source_open(set, NULL, "root/a.bin", &extra) == VGM_SOURCE_LIMIT);
    for (int i = 0; i < 16; i++) vgm_source_close(held[i]);
    /* Seventeen attempts were made above, including the refused lease. */
    for (int i = 17; i < 4096; i++)
        CHECK(vgm_source_open(set, NULL, "missing", &extra) == VGM_SOURCE_DENIED);
    CHECK(vgm_source_open(set, NULL, "root/a.bin", &extra) == VGM_SOURCE_LIMIT);
    vgm_source_retire(set); CHECK(vgm_source_pending(set) == 0);
    vgm_source_release(set); CHECK(seen.retains == 3 && seen.releases == 3); cap_release(c);
}

static void le16(uint8_t *p, unsigned v) { p[0] = v; p[1] = v >> 8; }
static void le32(uint8_t *p, unsigned v) { le16(p, v); le16(p + 2, v >> 16); }

int main(void) {
    CHECK(vgm_host_buffer_status(0, 0, 4, 0) == VGM_HOST_NO_PROGRESS);
    CHECK(vgm_host_buffer_status(0, 0, 4, 1) == 0);
    CHECK(vgm_host_buffer_status(1, 3, 4, 0) == VGM_HOST_ERROR);
    /* Original FSB2, two PCM16LE programs with different rates and lengths. */
    uint8_t input[0xb0] = {0};
    memcpy(input, "FSB2", 4); le32(input + 4, 2); le32(input + 8, 0x80); le32(input + 12, 0x20);
    for (int p = 0; p < 2; p++) {
        uint8_t *h = input + 0x10 + 0x40 * p;
        le16(h, 0x40); le32(h + 0x20, 8); le32(h + 0x24, 16);
        le32(h + 0x30, 0x111); le32(h + 0x34, p ? 22050 : 32000); le16(h + 0x3e, 1);
        for (int i = 0; i < 8; i++) le16(input + 0x90 + p * 16 + i * 2, (uint16_t)(p ? -200 - i : 100 + i));
    }
    check_sources(input, sizeof(input));
    check_source_limits();
    check_cancel_during_open(input, sizeof(input));
    vgm_host_policy policy = {.ignore_loop = 1, .loop_count = 1};
    vgm_host_session *s = vgm_host_open("control.fsb", input, sizeof(input), 2, &policy);
    CHECK(s);
    const libvgmstream_format_t *format = vgm_host_format(s);
    CHECK(format->subsong_index == 2 && format->subsong_count == 2);
    CHECK(format->channels == 1 && format->sample_rate == 22050);
    int16_t pcm[8]; size_t bytes; int frames, done;
    CHECK(vgm_host_render(s, pcm, sizeof(pcm), &bytes, &frames, &done) == 0);
    CHECK(frames == 8 && done && bytes == sizeof(pcm));
    for (int i = 0; i < 8; i++) CHECK(pcm[i] == -200 - i);
    uint64_t old_epoch = vgm_host_generation(s);
    CHECK(vgm_host_select(s, 1) == 0);
    CHECK(vgm_host_generation(s) != old_epoch && format->sample_rate == 22050);
    CHECK(vgm_host_format(s)->sample_rate == 32000);
    CHECK(vgm_host_render_generation(s, old_epoch, pcm, sizeof(pcm), &bytes, &frames, &done) == VGM_HOST_CANCELLED);
    CHECK(vgm_host_render(s, pcm, sizeof(pcm), &bytes, &frames, &done) == 0);
    for (int i = 0; i < 8; i++) CHECK(pcm[i] == 100 + i);
    CHECK(vgm_host_close(s) == 0);
    s = vgm_host_open("control.fsb", input, sizeof(input), 1, &policy);
    CHECK(s && vgm_host_format(s)->sample_rate == 32000);
    CHECK(vgm_host_render(s, pcm, sizeof(pcm), &bytes, &frames, &done) == 0);
    for (int i = 0; i < 8; i++) CHECK(pcm[i] == 100 + i);
    CHECK(vgm_host_close(s) == 0);
    /* FSB2 loop points include the stored end sample; ignore_fade permits
     * the post-loop outro after two traversals. */
    le32(input + 0x10 + 0x28, 2);
    le32(input + 0x10 + 0x2c, 5);
    le32(input + 0x10 + 0x30, 0x112);
    policy.ignore_loop = 0; policy.ignore_fade = 1; policy.loop_count = 2;
    s = vgm_host_open("control.fsb", input, sizeof(input), 1, &policy);
    CHECK(s);
    int total = 0;
    do {
        CHECK(vgm_host_render(s, pcm, 2, &bytes, &frames, &done) == 0);
        if (frames) {
            int original = total < 6 ? total : total - 4;
            CHECK(original < 8 && pcm[0] == 100 + original);
            total++;
        }
        CHECK(total <= 12);
    } while (!done);
    CHECK(total == 12);
    CHECK(vgm_host_check_name(s, "other.fsb") == VGM_IO_DENIED);
    CHECK(vgm_host_check_name(s, "control.fsb") == VGM_IO_OK);
    CHECK(vgm_host_close(s) == 0);
    policy.ignore_fade = 0; policy.fade_time = 4.0 / 32000.0;
    s = vgm_host_open("control.fsb", input, sizeof(input), 1, &policy);
    CHECK(s);
    int16_t tail[4] = {0}; total = 0;
    do {
        CHECK(vgm_host_render(s, pcm, 2, &bytes, &frames, &done) == 0);
        if (frames) {
            if (total >= 10 && total < 14) tail[total - 10] = pcm[0];
            total++;
        }
        CHECK(total <= 14);
    } while (!done);
    CHECK(total == 14 && tail[0] > tail[3] && tail[3] >= 0);
    CHECK(vgm_host_close(s) == 0);
    input[0] = 'X';
    vgm_open_status status;
    CHECK(!vgm_host_open_checked("control.fsb", input, sizeof(input), 0, &policy, &status));
    CHECK(status == VGM_OPEN_UNSUPPORTED);
    uint8_t truncated[16] = {0}; memcpy(truncated, "RSTM", 4);
    CHECK(!vgm_host_open_checked("truncated.brstm", truncated, sizeof(truncated), 0, &policy, &status));
    CHECK(status == VGM_OPEN_MALFORMED);
    CHECK(!vgm_host_open_checked("../control.fsb", input, sizeof(input), 0, &policy, &status));
    CHECK(status == VGM_OPEN_UNSUPPORTED);
    policy.fade_time = -1;
    CHECK(!vgm_host_open_checked("control.fsb", input, sizeof(input), 0, &policy, &status));
    CHECK(status == VGM_OPEN_BAD_ARGUMENT);
    policy.fade_time = 0;
    memcpy(input, "HCA\0", 4);
    CHECK(!vgm_host_open_checked("protected.hca", input, sizeof(input), 0, &policy, &status));
    CHECK(status == VGM_OPEN_UNSUPPORTED);
    return 0;
}
