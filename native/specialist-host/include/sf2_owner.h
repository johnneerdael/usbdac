/* SPDX-License-Identifier: GPL-3.0-only */
#ifndef USB_DAC_SF2_OWNER_H
#define USB_DAC_SF2_OWNER_H
#include <fluidsynth.h>
#include <stdatomic.h>
#include <stdint.h>
#include <sys/stat.h>
typedef enum {
  SF_OK,
  SF_IO,
  SF_CANCEL,
  SF_LIMIT,
  SF_CHANGED,
  SF_IDENTITY,
  SF_NATIVE
} sf_error;
typedef struct {
  int fd, closed, close_error, close_count, handles, callback_open,
      callback_close, denied, force_open_failure, force_read_failure,
      force_cancel_read;
  uint64_t bytes, operations, max_request, staging_peak, deadline_ns,
      generation;
#ifdef USBDAC_HOST_PROBES
  uint64_t probe_fail_after;
#endif
  uint64_t polls, callback_reads, kernel_reads, fstats, callback_seeks,
      callback_tells;
  int budget_active;
  atomic_uint_fast64_t *epoch;
  struct stat identity;
  sf_error error;
  char virtual_id[160];
} sf_owner;
int sf_owner_open(sf_owner *, const char *path, atomic_uint_fast64_t *,
                  uint64_t);
int sf_install_loader(sf_owner *, fluid_settings_t *, fluid_synth_t *);
int sf_owner_load(sf_owner *, fluid_synth_t *, const char *name);
int sf_owner_stable(sf_owner *);
void sf_owner_close(sf_owner *);
#ifdef USBDAC_HOST_PROBES
int sf_test_partial_failure_atomic(sf_owner *);
#endif
#endif
