/* SPDX-License-Identifier: GPL-3.0-only
 * Compile this translation unit alone: clock injection proves expiration
 * after pread without adding a clock hook to production state. */
#define _POSIX_C_SOURCE 200809L
#include <time.h>
static int fake_clock(clockid_t id, struct timespec *value);
#define clock_gettime fake_clock
#include "source_lease.c"
#undef clock_gettime
#include <stdio.h>
#include <stdlib.h>

static int clocks, expire_after_read;
static int fake_clock(clockid_t id, struct timespec *value)
{
    (void)id;
    value->tv_sec = (expire_after_read && ++clocks >= 2) ? 2 : 0;
    value->tv_nsec = 0;
    return 0;
}
int main(void)
{
    FILE *file = tmpfile();
    struct sacd_source_lease lease;
    struct timespec deadline = {1, 0};
    struct sacd_extent extent = {0, 1};
    _Atomic uint64_t generation = 3;
    char byte;
    int failed = 0;
    if (!file || fputs("xA", file) == EOF || fflush(file)) return 2;
    if (sacd_source_init(&lease, fileno(file), 1, 1, &generation, 3, 1, 4, deadline)) return 2;
    if (sacd_source_read(&lease, 0, &byte, 1, &extent, 1) || byte != 'A') {
        fprintf(stderr, "nonzero_granted_subrange: failed\n"); failed = 1;
    }
    if (sacd_source_rearm(&lease, 1, 3, deadline)) return 2;
    atomic_store(&generation, 4);
    if (!sacd_source_read(&lease, 0, &byte, 1, &extent, 1) ||
        lease.status != SACD_IO_CANCELLED ||
        !sacd_source_rearm(&lease, 1, 3, deadline)) {
        fprintf(stderr, "cancel_latched: failed\n"); failed = 1;
    }
    atomic_store(&generation, 3);
    if (sacd_source_init(&lease, fileno(file), 1, 1, &generation, 3, 1, 4, deadline)) return 2;
    clocks = 0; expire_after_read = 1;
    if (!sacd_source_read(&lease, 0, &byte, 1, &extent, 1) ||
        lease.status != SACD_IO_BUDGET || lease.operations != 3) {
        fprintf(stderr, "expired_after_read: failed\n"); failed = 1;
    }
    fclose(file);
    return failed ? 1 : 0;
}
