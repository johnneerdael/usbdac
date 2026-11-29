/* SPDX-License-Identifier: GPL-3.0-only */
#define _POSIX_C_SOURCE 200809L
#include "wavpack_host_io.h"
#include <errno.h>
#include <fcntl.h>
#include <limits.h>
#include <stdio.h>
#include <string.h>
#include <time.h>
#include <unistd.h>

uint64_t wh_now_ns(void) { struct timespec t; clock_gettime(CLOCK_MONOTONIC, &t); return (uint64_t)t.tv_sec * 1000000000u + t.tv_nsec; }
static int fail(wh_owner *o, wh_error e) { if (o->error == WH_OK) o->error = e; return 0; }
void wh_budget(wh_owner *o, uint64_t deadline, uint64_t operations, uint64_t bytes) { o->operations = o->bytes = 0; o->deadline_ns = deadline; o->operation_limit = operations; o->byte_limit = bytes; }
int wh_check(wh_owner *o) {
    if (o->error) return 0;
#ifdef WH_TEST_PROBES
    if (o->cancel_at_operation && o->operations+1>=o->cancel_at_operation) {
        o->cancel_at_operation=0;
        atomic_fetch_add(o->external_generation ? o->external_generation : &o->generation,1);
    }
#endif
    if (atomic_load(o->external_generation ? o->external_generation : &o->generation) != o->expected_generation) return fail(o, WH_CANCELLED);
    ++o->operations; ++o->total_operations;
    if (o->operations>o->peak_stage_operations) o->peak_stage_operations=o->operations;
    if (o->operations > o->operation_limit || wh_now_ns() > o->deadline_ns) return fail(o, WH_LIMIT);
    return 1;
}
int wh_open_lease(wh_lease *l, wh_owner *o, const char *path) {
    memset(l, 0, sizeof(*l)); l->fd = -1; l->pushback = -1; l->owner = o;
#ifdef WH_TEST_PROBES
    l->fault_at = -1;
#endif
    l->fd = open(path, O_RDONLY | O_NONBLOCK | O_CLOEXEC); if (l->fd < 0) return fail(o, WH_IO);
    if (fstat(l->fd, &l->initial) || !S_ISREG(l->initial.st_mode) || l->initial.st_size < 0) { wh_close_lease(l); return fail(o, WH_IO); }
    l->length = l->initial.st_size; return 1;
}
int wh_borrow_lease(wh_lease *l, wh_owner *o, const wh_borrowed_io *io) {
    memset(l, 0, sizeof(*l)); l->fd = -1; l->pushback = -1; l->owner = o;
#ifdef WH_TEST_PROBES
    l->fault_at = -1;
#endif
    if (!io || !io->read_at || !io->validate_identity || io->length < 0) return fail(o, WH_INVALID);
    l->borrowed = 1; l->io = *io; l->length = io->length;
    return wh_stable(l);
}
int wh_stable(wh_lease *l) {
    if (l->closed) return fail(l->owner, WH_IO);
    if (l->borrowed) {
        if (!wh_check(l->owner)) return 0;
        wh_error error = WH_OK;
        if (!l->io.validate_identity(l->io.context, &error)) return fail(l->owner, error == WH_OK ? WH_IO : error);
        return wh_check(l->owner);
    }
    struct stat s; if (fstat(l->fd, &s)) return fail(l->owner, WH_IO);
#if defined(__APPLE__)
#define MT(st) (st).st_mtimespec
#define CT(st) (st).st_ctimespec
#else
#define MT(st) (st).st_mtim
#define CT(st) (st).st_ctim
#endif
    if (s.st_dev != l->initial.st_dev || s.st_ino != l->initial.st_ino || s.st_size != l->initial.st_size || MT(s).tv_sec != MT(l->initial).tv_sec || MT(s).tv_nsec != MT(l->initial).tv_nsec || CT(s).tv_sec != CT(l->initial).tv_sec || CT(s).tv_nsec != CT(l->initial).tv_nsec) return fail(l->owner, WH_SOURCE_CHANGED);
    return 1;
}
void wh_close_lease(wh_lease *l) { if (!l->closed) { l->closed = 1; if (!l->borrowed && l->fd >= 0) close(l->fd); l->fd = -1; } }
int wh_read_at(wh_lease *l, int64_t pos, void *buf, int32_t n) {
    wh_owner *o = l->owner; if (!wh_check(o)) return -1;
    if (pos < 0 || n < 0 || pos > l->length) { fail(o, WH_INVALID); return -1; }
    if (n > l->length - pos) n = (int32_t)(l->length - pos);
    if (o->bytes > o->byte_limit || (uint64_t)n > o->byte_limit - o->bytes) { fail(o, WH_LIMIT); return -1; }
#ifdef WH_TEST_PROBES
    if (l->fault_at>=0 && n>0 && (pos>=l->fault_at || n>l->fault_at-pos)) { fail(o,WH_IO); return -1; }
#endif
    int done=0;
    while (done<n) {
        if (!wh_check(o)) return -1;
        ++o->total_reads;
        wh_error callback_error=WH_OK;
        int32_t request = l->borrowed && n-done > 65536 ? 65536 : n-done;
        ssize_t got=l->borrowed ? l->io.read_at(l->io.context, pos+done, (unsigned char *)buf+done, request, &callback_error) :
            pread(l->fd, (unsigned char *)buf+done, (size_t)(n-done), (off_t)(pos+done));
        if (l->borrowed && callback_error != WH_OK) { fail(o, callback_error); return -1; }
        if (l->borrowed && !wh_check(o)) return -1;
        if (got > request) { fail(o, WH_IO); return -1; }
        if (!l->borrowed && got<0 && errno==EINTR) continue;
        if (got<=0) { fail(o, WH_IO); return -1; }
        done+=(int)got; o->bytes+=(uint64_t)got; o->total_bytes+=(uint64_t)got;
        if(o->bytes>o->peak_stage_bytes) o->peak_stage_bytes=o->bytes;
    }
    return done;
}
static int32_t rd(void *id, void *p, int32_t n) {
    wh_lease *l=id; if (!wh_check(l->owner)) return 0; if (n < 0) { fail(l->owner, WH_INVALID); return 0; }
    int done=0; if (n && l->pushback >= 0) { *(unsigned char *)p=l->pushback; l->pushback=-1; l->pos++; done=1; }
    if (n > done) { int r=wh_read_at(l,l->pos,(unsigned char *)p+done,n-done); if (r<0) return 0; l->pos+=r; done+=r; } return done;
}
static int64_t pos(void *id) { wh_lease *l=id; return wh_check(l->owner) ? l->pos : -1; }
static int abspos(void *id,int64_t p) { wh_lease *l=id; l->owner->total_seeks++; if (!wh_check(l->owner)) return -1; if (p<0 || p>l->length) { fail(l->owner, WH_INVALID); return -1; } l->pos=p; l->pushback=-1; return 0; }
static int relpos(void *id,int64_t d,int mode) { wh_lease *l=id; int64_t base= mode==SEEK_SET?0:mode==SEEK_CUR?l->pos:mode==SEEK_END?l->length:-1; if (base<0 || (d>0 && base>INT64_MAX-d) || (d<0 && base<INT64_MIN-d)) { fail(l->owner,WH_INVALID); return -1; } return abspos(l,base+d); }
static int push(void *id,int c) { wh_lease *l=id; if (!wh_check(l->owner) || l->pushback>=0 || l->pos<=0 || c<0 || c>255) { fail(l->owner,WH_INVALID); return EOF; } l->pushback=c; l->pos--; return c; }
static int64_t len(void *id) { wh_lease *l=id; return wh_check(l->owner)?l->length:-1; }
static int seekable(void *id) { wh_lease *l=id; return wh_check(l->owner); }
static int32_t wr(void *id,void *p,int32_t n) { (void)id;(void)p;(void)n; return 0; }
static int truncation(void *id) { (void)id; return -1; }
WavpackStreamReader64 wh_reader={rd,wr,pos,abspos,relpos,push,len,seekable,truncation,NULL};
