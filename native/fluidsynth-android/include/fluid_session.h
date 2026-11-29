/* SPDX-License-Identifier: GPL-3.0-only */
#ifndef USBDAC_FLUID_SESSION_H
#define USBDAC_FLUID_SESSION_H
#include "sf2_borrowed.h"
#include <stddef.h>
typedef struct fluid_session fluid_session;
/* Caller has authenticated the FD and holds the process residency permit. All
 * calls except generation cancellation must run on one worker. */
/* On failure, *out may still own partially constructed state and must be
 * destroyed on the worker before releasing the permit or borrowed FD. */
int fluid_session_create(fluid_session **out, int, int64_t, int64_t, const struct stat *,
                         atomic_uint_fast64_t *, uint64_t, uint64_t,
                         const uint8_t *, size_t);
/* Returns remaining interleaved frames in the single owned block; 0 is EOS,
 * -1 is failure/cancellation. Pointer is valid until ack or close. */
int fluid_session_pull(fluid_session *, const float **);
int fluid_session_ack(fluid_session *, unsigned);
uint64_t fluid_session_emitted(const fluid_session *);
int fluid_session_resource_limit(const fluid_session *);
void fluid_session_timeline(const fluid_session *, uint64_t out[4]);
/* Worker-only discarded voice cleanup, outside the playable/emitted cursor. */
int fluid_session_retire_voices(fluid_session *, uint64_t *discarded, int *voices_before);
#ifdef USBDAC_SESSION_PROBES
#include "smf0.h"
size_t fluid_session_dispatched(const fluid_session *);
const smf_event *fluid_session_event_at(const fluid_session *, size_t);
uint64_t fluid_session_event_frame(const fluid_session *, size_t);
const sf2_borrowed *fluid_session_owner_stats(const fluid_session *);
#endif
/* Worker only. Returns success only after synth/loader and callbacks retire. */
int fluid_session_destroy(fluid_session *);
#endif
