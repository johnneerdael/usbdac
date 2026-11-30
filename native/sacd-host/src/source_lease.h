/* SPDX-License-Identifier: GPL-3.0-only */
#ifndef SACD_HOST_SOURCE_LEASE_H
#define SACD_HOST_SOURCE_LEASE_H
#include <stddef.h>
#include <stdint.h>
#include <stdatomic.h>
#include <sys/stat.h>
#include <time.h>

enum sacd_io_status { SACD_IO_OK, SACD_IO_BOUNDS, SACD_IO_BUDGET,
    SACD_IO_CANCELLED, SACD_IO_MUTATED, SACD_IO_ERROR };
struct sacd_extent { uint64_t begin, end; }; /* half-open, relative to grant */
struct sacd_source_lease {
    int borrowed_fd;
    void *borrowed_context;
    int (*borrowed_read)(void *, uint64_t, void *, size_t);
    enum sacd_io_status (*borrowed_validate)(void *);
    struct stat identity;
    uint64_t grant_start, grant_size, bytes, max_bytes;
    unsigned operations, max_operations;
    struct timespec deadline;
    const _Atomic uint64_t *generation;
    uint64_t expected_generation;
    enum sacd_io_status status;
};
/* The owner keeps fd open and generation stable until all calls retire.
 * This object neither duplicates nor closes fd. Generation is atomic;
 * lease status and budget counters have one owner. */
int sacd_source_init(struct sacd_source_lease *s, int borrowed_fd,
                     uint64_t grant_start, uint64_t grant_size,
                     const _Atomic uint64_t *generation, uint64_t expected,
                     uint64_t max_bytes, unsigned max_operations,
                     struct timespec deadline);
/* Borrow an existing owner without duplicating a descriptor or opening another source.
 * read_at returns 0 on success, 1 on cancellation, 2 on owner mutation and 3 on IO failure. */
int sacd_source_init_borrowed(struct sacd_source_lease *s, void *context,
                     int (*read_at)(void *, uint64_t, void *, size_t),
                     enum sacd_io_status (*validate)(void *), uint64_t size,
                     const _Atomic uint64_t *generation, uint64_t expected,
                     uint64_t max_bytes, unsigned max_operations, struct timespec deadline);
/* Reset a successful phase's counters/deadline; terminal failures remain latched. */
int sacd_source_rearm(struct sacd_source_lease *s, uint64_t max_bytes,
                      unsigned max_operations, struct timespec deadline);
int sacd_source_read(struct sacd_source_lease *s, uint64_t offset, void *buffer,
                     size_t size, const struct sacd_extent *allowed,
                     size_t allowed_count);
#endif
