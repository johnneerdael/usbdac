/* SPDX-License-Identifier: GPL-3.0-only */
#define _POSIX_C_SOURCE 200809L
#define _FILE_OFFSET_BITS 64
#include "sf2_borrowed.h"
#include <errno.h>
#include <limits.h>
#include <stdio.h>
#include <stdlib.h>
#include <string.h>
#include <time.h>
#include <sys/resource.h>
#include <unistd.h>

#define FONT_SIZE INT64_C(215614036)
#define READ_LIMIT (3 * (uint64_t)FONT_SIZE)
#define STAGING_LIMIT (256u * 1024u * 1024u)
static _Thread_local sf2_borrowed *scope;
typedef struct { sf2_borrowed *owner; int64_t pos; } view;
static int now_ns(uint64_t *out) { struct timespec t; if (clock_gettime(CLOCK_MONOTONIC, &t) || t.tv_sec < 0 || (uint64_t)t.tv_sec > UINT64_MAX / UINT64_C(1000000000)) return 0; *out = (uint64_t)t.tv_sec * UINT64_C(1000000000) + (uint64_t)t.tv_nsec; return 1; }
static int fail(sf2_borrowed *o) { o->error = 1; return 0; }
int sf2_borrowed_resource_ok(sf2_borrowed *o) {
    struct rusage usage;
    if (getrusage(RUSAGE_SELF, &usage) || usage.ru_maxrss < 0 || (uint64_t)usage.ru_maxrss > UINT64_C(768) * 1024) { o->resource_limit = 1; return fail(o); }
    return 1;
}
static int check(sf2_borrowed *o) {
    uint64_t now = 0;
    if (o->error || atomic_load(o->generation) != o->expected_generation ||
        (o->budget_active && (o->operations > 400000 || o->bytes > READ_LIMIT || !now_ns(&now) || now > o->deadline_ns || !sf2_borrowed_resource_ok(o)))) return fail(o);
    return 1;
}
static int operation(sf2_borrowed *o) { if (o->budget_active) ++o->operations; return check(o); }
int sf2_borrowed_stable(sf2_borrowed *o) {
    struct stat s;
    if (!operation(o) || fstat(o->fd, &s)) return fail(o);
    if (s.st_dev != o->identity.st_dev || s.st_ino != o->identity.st_ino || s.st_size != o->identity.st_size ||
        s.st_mtim.tv_sec != o->identity.st_mtim.tv_sec || s.st_mtim.tv_nsec != o->identity.st_mtim.tv_nsec ||
        s.st_ctim.tv_sec != o->identity.st_ctim.tv_sec || s.st_ctim.tv_nsec != o->identity.st_ctim.tv_nsec) return fail(o);
    return check(o);
}
int sf2_borrowed_init(sf2_borrowed *o, int fd, int64_t base, int64_t length, const struct stat *verified_identity, atomic_uint_fast64_t *epoch, uint64_t gen, uint64_t lease) {
    memset(o, 0, sizeof(*o));
    if (fd < 0 || !verified_identity || !epoch || base < 0 || length != FONT_SIZE || base > INT64_MAX - length || atomic_load(epoch) != gen) return 0;
    o->fd = fd; o->base = base; o->length = length; o->generation = epoch; o->expected_generation = gen;
    if (fstat(fd, &o->identity) || !S_ISREG(o->identity.st_mode) || o->identity.st_size < base + length) return fail(o);
    struct stat actual = o->identity;
    o->identity = *verified_identity;
    if (actual.st_dev != o->identity.st_dev || actual.st_ino != o->identity.st_ino || actual.st_size != o->identity.st_size || actual.st_mtim.tv_sec != o->identity.st_mtim.tv_sec || actual.st_mtim.tv_nsec != o->identity.st_mtim.tv_nsec || actual.st_ctim.tv_sec != o->identity.st_ctim.tv_sec || actual.st_ctim.tv_nsec != o->identity.st_ctim.tv_nsec) return fail(o);
    snprintf(o->id, sizeof(o->id), "usbdac-sf2:ee51d2c4b1525e70f19a45909c4fd7a2e26d91d115fa89dbf5a6bc413d8b9bf3:%llu:%llu", (unsigned long long)gen, (unsigned long long)lease);
    return check(o);
}
static void *open_cb(const char *name) {
    sf2_borrowed *o = scope;
    if (!o || !operation(o) || strcmp(name, o->id)) return NULL;
    view *v = calloc(1, sizeof(*v));
    if (!v) { fail(o); return NULL; }
    v->owner = o; ++o->handles; ++o->opens; return v;
}
static int read_cb(void *dst, fluid_long_long_t count, void *handle) {
    view *v = handle; sf2_borrowed *o = v->owner;
    if (!operation(o) || count < 0 || count > o->length - v->pos) { fail(o); return FLUID_FAILED; }
    if ((uint64_t)count > STAGING_LIMIT) { o->resource_limit = 1; fail(o); return FLUID_FAILED; }
    unsigned char *tmp = malloc(count ? (size_t)count : 1);
    if (!tmp) { o->resource_limit = 1; fail(o); return FLUID_FAILED; }
    o->staging += (uint64_t)count;
    if (o->staging > o->staging_peak) o->staging_peak = o->staging;
    int64_t done = 0; int ok = 1;
    while (done < count) {
        size_t n = (size_t)((count - done) > 65536 ? 65536 : count - done);
        if (!check(o) || o->bytes > READ_LIMIT - n || !operation(o)) { ok = 0; break; }
        ssize_t got = pread(o->fd, tmp + done, n, (off_t)(o->base + v->pos + done));
        if (got < 0 && errno == EINTR) continue;
        if (got <= 0) { fail(o); ok = 0; break; }
        done += got; o->bytes += (uint64_t)got;
#ifdef USBDAC_SCOPED_PROBES
        if (o->probe_cancel_after_slice) { atomic_fetch_add(o->generation, 1); ok = 0; break; }
        if (o->probe_fail_after_slice) { fail(o); ok = 0; break; }
#endif
    }
    if (ok && check(o) && sf2_borrowed_stable(o) && check(o)) { memcpy(dst, tmp, (size_t)count); v->pos += count; }
    else ok = 0;
    o->staging -= (uint64_t)count; free(tmp); return ok ? FLUID_OK : FLUID_FAILED;
}
static int seek_cb(void *handle, fluid_long_long_t offset, int origin) {
    view *v = handle; sf2_borrowed *o = v->owner;
    if (!operation(o)) return FLUID_FAILED;
    int64_t base = origin == SEEK_SET ? 0 : origin == SEEK_CUR ? v->pos : origin == SEEK_END ? o->length : -1;
    if (base < 0 || (offset > 0 && base > INT64_MAX - offset) || (offset < 0 && base < INT64_MIN - offset) || base + offset < 0 || base + offset > o->length) { fail(o); return FLUID_FAILED; }
    v->pos = base + offset; return FLUID_OK;
}
static fluid_long_long_t tell_cb(void *handle) { view *v = handle; return operation(v->owner) ? v->pos : FLUID_FAILED; }
static int close_cb(void *handle) { view *v = handle; --v->owner->handles; ++v->owner->closes; free(v); return FLUID_OK; }
int sf2_borrowed_install(sf2_borrowed *o, fluid_settings_t *settings, fluid_synth_t *synth) {
    fluid_sfloader_t *loader = new_fluid_defsfloader(settings);
    if (!loader) return fail(o);
    if (fluid_sfloader_set_callbacks(loader, open_cb, read_cb, seek_cb, tell_cb, close_cb) != FLUID_OK) { delete_fluid_sfloader(loader); return fail(o); }
    fluid_synth_add_sfloader(synth, loader); return 1;
}
int sf2_borrowed_load(sf2_borrowed *o, fluid_synth_t *synth) {
    if (scope || !sf2_borrowed_stable(o) || !check(o)) return -1;
    uint64_t now;
    if (!now_ns(&now) || now > UINT64_MAX - UINT64_C(30000000000)) { fail(o); return -1; }
    o->deadline_ns = now + UINT64_C(30000000000); o->budget_active = 1; scope = o;
    int id = fluid_synth_sfload(synth, o->id, 1);
    scope = NULL;
    uint64_t finished;
    if (!now_ns(&finished) || finished < now) { fail(o); finished = now; }
    o->load_ns = finished - now;
    int ok = check(o) && sf2_borrowed_stable(o) && !o->error;
    o->budget_active = 0;
    return ok ? id : -1;
}
int sf2_borrowed_callbacks_quiescent(const sf2_borrowed *o) { return o->handles == 0 && o->staging == 0 && o->opens == o->closes; }

#ifdef USBDAC_SCOPED_PROBES
/* Bitmask: geometry, bounded seek, atomic read failure, atomic cancellation,
 * callback outside scope, readable-path name denial, identity/cancel rejection,
 * closed-FD failure. Test binary only. */
int sf2_borrowed_probe(int fd, int64_t base, int64_t length, const struct stat *identity) {
    int passed = 0;
    atomic_uint_fast64_t epoch; atomic_init(&epoch, 1);
    sf2_borrowed o;
    if (!sf2_borrowed_init(&o,fd,base,length-1,identity,&epoch,1,1)) passed |= 1;
    struct stat changed = *identity;
    changed.st_mtim.tv_sec ^= 1;
    if (!sf2_borrowed_init(&o,fd,base,length,&changed,&epoch,1,1)) passed |= 64;
    atomic_store(&epoch,2);
    if (!sf2_borrowed_init(&o,fd,base,length,identity,&epoch,1,1)) passed |= 128;
    atomic_store(&epoch,1);
    if (!sf2_borrowed_init(&o,fd,base,length,identity,&epoch,1,1)) return passed;
    if (!open_cb(o.id)) passed |= 16;
    scope = &o;
    if (!open_cb("/proc/self/fd/0")) passed |= 32;
    view *v = open_cb(o.id);
    scope = NULL;
    if (!v) return passed;
    if (seek_cb(v,1,SEEK_END) == FLUID_FAILED) passed |= 2;
    close_cb(v);
    o.error = 0;
    v = calloc(1,sizeof(*v));
    if (!v) return passed;
    v->owner = &o; ++o.handles; ++o.opens;
    unsigned char *out = malloc(131072);
    if (!out) { close_cb(v); return passed; }
    memset(out,0xa5,131072);
    o.probe_fail_after_slice = 1;
    int failed = read_cb(out,131072,v) == FLUID_FAILED;
    int intact = v->pos == 0;
    for (size_t i=0;i<131072;i++) if (out[i] != 0xa5) intact = 0;
    if (failed && intact && o.staging == 0) passed |= 4;
    o.error = 0; o.probe_fail_after_slice = 0; o.probe_cancel_after_slice = 1;
    failed = read_cb(out,131072,v) == FLUID_FAILED; intact = v->pos == 0;
    for (size_t i=0;i<131072;i++) if (out[i] != 0xa5) intact = 0;
    if (failed && intact && o.staging == 0) passed |= 8;
    free(out); close_cb(v);
    int duplicate = dup(fd);
    if (duplicate >= 0) {
        atomic_store(&epoch,1);
        if (sf2_borrowed_init(&o,duplicate,base,length,identity,&epoch,1,2)) {
            view local = {&o,0};
            unsigned char bytes[16]; memset(bytes,0xa5,sizeof(bytes));
            close(duplicate); duplicate = -1;
            int bad = read_cb(bytes,sizeof(bytes),&local) == FLUID_FAILED;
            for (size_t i=0;i<sizeof(bytes);i++) if (bytes[i] != 0xa5) bad = 0;
            if (bad && local.pos == 0 && o.staging == 0) passed |= 256;
        }
        if (duplicate >= 0) close(duplicate);
    }
    return passed;
}
#endif
