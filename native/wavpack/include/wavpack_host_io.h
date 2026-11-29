/* SPDX-License-Identifier: GPL-3.0-only */
#ifndef USB_DAC_WAVPACK_HOST_IO_H
#define USB_DAC_WAVPACK_HOST_IO_H
#include <stdatomic.h>
#include <stdint.h>
#include <sys/stat.h>
#include "wavpack.h"

typedef enum { WH_OK, WH_IO, WH_CANCELLED, WH_SOURCE_CHANGED, WH_LIMIT, WH_INVALID, WH_ASSOCIATION, WH_INTEGRITY, WH_MISSING_CORRECTION } wh_error;
/* Borrowed resource: the source owner keeps it alive until all bridge callbacks retire. */
typedef struct {
    void *context;
    int64_t length;
    int (*read_at)(void *context, int64_t offset, void *buffer, int32_t count, wh_error *error);
    int (*validate_identity)(void *context, wh_error *error);
} wh_borrowed_io;
typedef struct {
    atomic_uint_fast64_t generation;
    atomic_uint_fast64_t *external_generation;
    uint64_t expected_generation;
    wh_error error;
    uint64_t operations, bytes, deadline_ns, operation_limit, byte_limit;
    uint64_t total_operations, total_reads, total_seeks, total_bytes, peak_stage_operations, peak_stage_bytes;
#ifdef WH_TEST_PROBES
    uint64_t cancel_at_operation;
#endif
} wh_owner;
typedef struct {
    int fd;
    int64_t length, pos;
    struct stat initial;
    int pushback, closed;
    int borrowed;
    wh_borrowed_io io;
#ifdef WH_TEST_PROBES
    int64_t fault_at;
#endif
    wh_owner *owner;
} wh_lease;
int wh_open_lease(wh_lease *, wh_owner *, const char *path);
int wh_borrow_lease(wh_lease *, wh_owner *, const wh_borrowed_io *);
int wh_stable(wh_lease *);
void wh_close_lease(wh_lease *);
int wh_read_at(wh_lease *, int64_t, void *, int32_t);
void wh_budget(wh_owner *, uint64_t deadline_ns, uint64_t operation_limit, uint64_t byte_limit);
uint64_t wh_now_ns(void);
int wh_check(wh_owner *);
extern WavpackStreamReader64 wh_reader;
#endif
