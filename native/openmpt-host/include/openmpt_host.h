/* SPDX-License-Identifier: GPL-3.0-only */
#ifndef USB_DAC_OPENMPT_HOST_H
#define USB_DAC_OPENMPT_HOST_H
#include "tracker_inventory.h"
#include "tracker_plain.h"
#include <stdatomic.h>
#include <stddef.h>
#include <stdint.h>
typedef enum {
  OM_OK,
  OM_INVALID,
  OM_IO,
  OM_CANCELLED,
  OM_CHANGED,
  OM_LIMIT,
  OM_NATIVE,
  OM_RELEASED,
  OM_POLICY_STOPPED,
  OM_UNQUALIFIED
} om_error;
typedef struct om_session om_session;
typedef struct {
  void *context;
  int64_t length;
  int (*read_at)(void *context, int64_t offset, void *buffer, int count, om_error *error);
  int (*validate_identity)(void *context, om_error *error);
} om_borrowed_io;
typedef struct {
  uint64_t reads, seeks, tells, bytes, operations, late_callbacks,
      source_closes, frames, render_calls;
  size_t max_request;
  uint64_t preflight_reads, preflight_bytes;
  int close_error;
  tracker_inventory inventory;
} om_stats;
/* expected_sha256 is an explicitly authorized fixture digest. The owner and
   log/error callbacks live through module destruction. Single worker only. */
om_session *om_open(const char *, const unsigned char expected_sha256[32],
                    atomic_uint_fast64_t *, uint64_t generation, om_error *);
/* Bounded schema preparation only; borrowed root remains caller-owned. */
om_session *om_open_io(const om_borrowed_io *, atomic_uint_fast64_t *, uint64_t generation, om_error *);
const tracker_plain_info *om_plain_info(const om_session *);
/* Decoder creation is deferred until the existing renderer activation gate. */
int om_activate(om_session *);
int om_engine_version(om_session *, char *buffer, size_t capacity);
int om_retire_module(om_session *);
int om_replay_to(om_session *, int64_t target_frame, uint64_t generation, int64_t *actual_frame, int *at_end);
int om_release_source(om_session *);
int om_recreate(om_session *, uint64_t generation);
int om_seek(om_session *, double seconds, uint64_t generation, double *actual,
            int *order, int *row);
int om_set_repeat(om_session *, int repeat);
/* 1=data, 0=natural EOF, -1=failure, -2=policy cap. 2*requested float capacity.
 */
int om_render(om_session *, size_t requested, float *stereo, size_t *frames);
int om_position(om_session *, int *order, int *row, double *tempo);
int om_describe(om_session *, char *type, size_t capacity, int *orders,
                int *patterns, int *channels);
om_error om_last_error(const om_session *);
const om_stats *om_get_stats(const om_session *);
void om_close(om_session *);
void om_retire(om_session *, om_stats *);
#ifdef OPENMPT_HOST_PROBES
void om_probe_last_failure(om_stats *);
void om_probe_expire_deadline(om_session *);
om_session *om_probe_open(const char *, const unsigned char[32],
                          atomic_uint_fast64_t *, uint64_t, int, om_error *);
#endif
#endif
