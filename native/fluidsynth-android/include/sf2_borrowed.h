/* SPDX-License-Identifier: GPL-3.0-only */
#ifndef USBDAC_SF2_BORROWED_H
#define USBDAC_SF2_BORROWED_H
#include <fluidsynth.h>
#include <stdatomic.h>
#include <stdint.h>
#include <sys/stat.h>

typedef struct sf2_borrowed {
    int fd; /* borrowed; never closed here */
    int64_t base, length;
    struct stat identity;
    atomic_uint_fast64_t *generation;
    uint64_t expected_generation, deadline_ns, operations, bytes, handles, opens, closes, staging, staging_peak, load_ns;
    int error, budget_active, resource_limit;
#ifdef USBDAC_SCOPED_PROBES
    int probe_fail_after_slice, probe_cancel_after_slice;
#endif
    char id[128];
} sf2_borrowed;

/* Caller must first authenticate precisely this FD subrange; keep it alive through
 * synth and installed-loader destruction. Generation must outlive the owner. */
int sf2_borrowed_init(sf2_borrowed *, int fd, int64_t base, int64_t length,
                      const struct stat *verified_identity, atomic_uint_fast64_t *,
                      uint64_t generation, uint64_t lease_id);
int sf2_borrowed_stable(sf2_borrowed *);
int sf2_borrowed_resource_ok(sf2_borrowed *);
int sf2_borrowed_install(sf2_borrowed *, fluid_settings_t *, fluid_synth_t *);
int sf2_borrowed_load(sf2_borrowed *, fluid_synth_t *);
/* Does not prove synth or loader destruction; caller must establish those separately. */
int sf2_borrowed_callbacks_quiescent(const sf2_borrowed *);
#ifdef USBDAC_SCOPED_PROBES
int sf2_borrowed_probe(int fd, int64_t base, int64_t length, const struct stat *identity);
#endif
#endif
