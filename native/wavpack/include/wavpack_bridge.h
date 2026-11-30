/* SPDX-License-Identifier: GPL-3.0-only */
#ifndef USB_DAC_WAVPACK_BRIDGE_H
#define USB_DAC_WAVPACK_BRIDGE_H
#include "wavpack_inventory.h"
#include <stddef.h>
typedef enum { WH_EXACT, WH_EXPLICIT_LOSSY } wh_policy;
typedef struct wh_bridge wh_bridge;
/* A trusted host verifier hashes the existing lease and checks stable identity. */
typedef int (*wh_verify_digest)(wh_lease *, const unsigned char expected_sha256[32]);
typedef struct {
    uint64_t operations, read_calls, seek_calls, bytes_read, peak_stage_operations, peak_stage_bytes;
    size_t bridge_allocated_bytes; /* excludes libwavpack, OpenSSL and allocator overhead */
} wh_stats;
typedef void (*wh_group_observer)(void *user, int64_t start, uint32_t frames, int verified, wh_error error);
typedef struct {
    uint32_t rate, channels, bits; int float_data, float_norm_exp, mode;
    int64_t total_frames; unsigned char identities[3];
    int64_t dsd_valid_bits; /* DSD source bits per lane, never padded bytes. */
} wh_format;
/* This first host API is restricted to preidentified pairs: expected hashes
   come from a trusted pair manifest, not filenames. Full-file SHA-256 is an
   explicit separately budgeted association pass, not a default Android policy. For exact
   hybrid, both are mandatory. The caller retains the generation token through close; cancel by
   incrementing it, then let the sole worker return before closing. */
wh_bridge *wh_bridge_open(const char *main_path, const char *correction_path,
                          const unsigned char main_sha256[32],
                          const unsigned char correction_sha256[32],
                          wh_policy policy, wh_verify_digest verify, atomic_uint_fast64_t *generation_token,
                          uint64_t generation, wh_error *error);
/* Borrow views only. A pure non-hybrid source may omit hashes/verifier; an
   exact hybrid still requires both trusted hashes and a verifier over these leases. */
wh_bridge *wh_bridge_open_io(const wh_borrowed_io *main, const wh_borrowed_io *correction,
                             const unsigned char main_sha256[32], const unsigned char correction_sha256[32],
                             wh_policy policy, wh_verify_digest verify, atomic_uint_fast64_t *generation_token,
                             uint64_t generation, wh_error *error);
/* Prepares main inventory only; never constructs a decoder or owns/opens a correction. */
wh_bridge *wh_bridge_prepare_io(const wh_borrowed_io *main, atomic_uint_fast64_t *generation_token,
                                uint64_t generation, wh_error *error);
/* Dedicated DSD profile: byte-frame counters, low eight bits per decoded slot. */
wh_bridge *wh_bridge_prepare_dsd_io(const wh_borrowed_io *, atomic_uint_fast64_t *, uint64_t, wh_error *);
int wh_bridge_prepared_hybrid(const wh_bridge *);
/* Finishes exactly once. Explicit lossy is a separate caller plan, not a retry
   of failed correction. Bridge close retires its views but never the borrowed roots. */
int wh_bridge_finish_io(wh_bridge *, const wh_borrowed_io *correction,
                        const unsigned char main_sha256[32], const unsigned char correction_sha256[32],
                        wh_policy policy, wh_verify_digest verify, wh_error *error);
void wh_bridge_cancel(wh_bridge *);
const wh_format *wh_bridge_format(const wh_bridge *);
void wh_bridge_set_observer(wh_bridge *, wh_group_observer, void *);
void wh_bridge_get_stats(const wh_bridge *, wh_stats *);
/* Output is MSB-aligned int32 or unchanged IEEE-754 float bits. The returned
   pointer remains owned by the bridge; consume it before the next call.
   A chunk is at most 65536 bytes and is released only after its full coding
   group passed validation. 1=data, 0=verified EOF, -1=error. */
int wh_bridge_next(wh_bridge *, const int32_t **samples, uint32_t *frames, int64_t *source_start);
int wh_bridge_seek(wh_bridge *, int64_t target, uint64_t new_generation);
wh_error wh_bridge_error(const wh_bridge *);
void wh_bridge_close(wh_bridge *);
#ifdef WH_TEST_PROBES
void wh_bridge_test_fail_correction_at(wh_bridge *, int64_t offset);
void wh_bridge_test_cancel_at_operation(wh_bridge *, uint64_t operation);
void wh_bridge_test_expire_deadline(wh_bridge *);
#endif
#endif
