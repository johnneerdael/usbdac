/* SPDX-License-Identifier: GPL-3.0-only */
#define _POSIX_C_SOURCE 200809L
#include "source_lease.h"
#include <limits.h>
#include <string.h>
#include <unistd.h>

static int identity_equal(const struct stat *a, const struct stat *b)
{
#ifdef __APPLE__
    const struct timespec am = a->st_mtimespec, bm = b->st_mtimespec;
    const struct timespec ac = a->st_ctimespec, bc = b->st_ctimespec;
#else
    const struct timespec am = a->st_mtim, bm = b->st_mtim;
    const struct timespec ac = a->st_ctim, bc = b->st_ctim;
#endif
    return a->st_dev == b->st_dev && a->st_ino == b->st_ino &&
           a->st_size == b->st_size && am.tv_sec == bm.tv_sec &&
           am.tv_nsec == bm.tv_nsec && ac.tv_sec == bc.tv_sec && ac.tv_nsec == bc.tv_nsec;
}
int sacd_source_init(struct sacd_source_lease *s, int fd, uint64_t start,
                     uint64_t size, const _Atomic uint64_t *generation,
                     uint64_t expected, uint64_t max_bytes,
                     unsigned max_operations, struct timespec deadline)
{
    struct stat st;
    if (!s || fd < 0 || !generation || !max_operations || size > 64u * 1024u * 1024u ||
        fstat(fd, &st) || !S_ISREG(st.st_mode) || st.st_size < 0 ||
        start > (uint64_t)st.st_size || size > (uint64_t)st.st_size - start ||
        start > INT64_MAX || size > (uint64_t)INT64_MAX - start ||
        (off_t)(start + size) < 0 || (uint64_t)(off_t)(start + size) != start + size)
        return -1;
    memset(s, 0, sizeof(*s));
    s->borrowed_fd = fd; s->identity = st;
    s->grant_start = start; s->grant_size = size;
    s->generation = generation; s->expected_generation = expected;
    s->max_bytes = max_bytes; s->max_operations = max_operations; s->operations = 1;
    s->deadline = deadline;
    return 0;
}
int sacd_source_init_borrowed(struct sacd_source_lease *s, void *context,
                     int (*read_at)(void *, uint64_t, void *, size_t),
                     enum sacd_io_status (*validate)(void *), uint64_t size,
                     const _Atomic uint64_t *generation, uint64_t expected,
                     uint64_t max_bytes, unsigned max_operations, struct timespec deadline)
{
    if (!s || !context || !read_at || !validate || !generation || !max_operations || size > INT64_MAX) return -1;
    memset(s, 0, sizeof(*s));
    s->borrowed_fd = -1; s->borrowed_context = context; s->borrowed_read = read_at; s->borrowed_validate = validate;
    s->grant_size = size; s->generation = generation; s->expected_generation = expected;
    s->max_bytes = max_bytes; s->max_operations = max_operations; s->deadline = deadline;
    return 0;
}
int sacd_source_rearm(struct sacd_source_lease *s, uint64_t max_bytes,
                      unsigned max_operations, struct timespec deadline)
{
    if (!s || s->status != SACD_IO_OK || !max_operations) return -1;
    s->bytes = 0; s->operations = 0; s->max_bytes = max_bytes;
    s->max_operations = max_operations; s->deadline = deadline;
    return 0;
}
static int check_live(struct sacd_source_lease *s)
{
    struct timespec now;
    if (atomic_load_explicit(s->generation, memory_order_acquire) != s->expected_generation) {
        s->status = SACD_IO_CANCELLED; return -1;
    }
    if (clock_gettime(CLOCK_MONOTONIC, &now)) { s->status = SACD_IO_ERROR; return -1; }
    if (now.tv_sec > s->deadline.tv_sec ||
        (now.tv_sec == s->deadline.tv_sec && now.tv_nsec >= s->deadline.tv_nsec)) {
        s->status = SACD_IO_BUDGET; return -1;
    }
    return 0;
}
int sacd_source_read(struct sacd_source_lease *s, uint64_t offset, void *buffer,
                     size_t size, const struct sacd_extent *allowed, size_t count)
{
    struct stat st;
    size_t i;
    int admitted = 0;
    if (!s || s->status != SACD_IO_OK) return -1;
    if (check_live(s)) return -1;
    if (!buffer || !allowed || offset > s->grant_size || size > s->grant_size - offset) {
        s->status = SACD_IO_BOUNDS; return -1;
    }
    for (i = 0; i < count; ++i)
        if (allowed[i].begin <= offset && offset <= allowed[i].end &&
            size <= allowed[i].end - offset) { admitted = 1; break; }
    if (!admitted) { s->status = SACD_IO_BOUNDS; return -1; }
    /* Three syscalls per read: pre-read fstat, pread, post-read fstat.
     * EINTR and short reads fail closed rather than escaping the budget. */
    if (s->operations > s->max_operations || s->max_operations - s->operations < 3 ||
        size > s->max_bytes - s->bytes) {
        s->status = SACD_IO_BUDGET; return -1;
    }
    if (s->borrowed_read) {
        enum sacd_io_status status;
        ++s->operations; status = s->borrowed_validate(s->borrowed_context);
        if (status != SACD_IO_OK) { s->status = status; return -1; }
        ++s->operations; s->bytes += size;
        int read_result = s->borrowed_read(s->borrowed_context, offset, buffer, size);
        if (read_result) {
            s->status = read_result == 1 ? SACD_IO_CANCELLED : read_result == 2 ? SACD_IO_MUTATED : SACD_IO_ERROR;
            return -1;
        }
        if (check_live(s)) return -1;
        ++s->operations; status = s->borrowed_validate(s->borrowed_context);
        if (status != SACD_IO_OK) { s->status = status; return -1; }
        return check_live(s);
    }
    ++s->operations;
    if (fstat(s->borrowed_fd, &st)) { s->status = SACD_IO_ERROR; return -1; }
    if (!identity_equal(&s->identity, &st)) {
        s->status = SACD_IO_MUTATED; return -1;
    }
    ++s->operations; s->bytes += size;
    if (size > (size_t)SSIZE_MAX || pread(s->borrowed_fd, buffer, size,
        (off_t)(s->grant_start + offset)) != (ssize_t)size) {
        s->status = SACD_IO_ERROR; return -1;
    }
    if (check_live(s)) return -1;
    ++s->operations;
    if (fstat(s->borrowed_fd, &st)) { s->status = SACD_IO_ERROR; return -1; }
    if (!identity_equal(&s->identity, &st)) {
        s->status = SACD_IO_MUTATED; return -1;
    }
    return check_live(s);
}
