/* SPDX-License-Identifier: GPL-3.0-only */
#ifndef USB_DAC_SMF0_H
#define USB_DAC_SMF0_H
#include <stdatomic.h>
#include <stddef.h>
#include <stdint.h>
typedef struct {
  uint64_t tick, numerator, denominator, desired, effective;
  uint8_t status, a, b;
} smf_event;
typedef struct {
  smf_event *events;
  size_t count;
  uint16_t ppqn;
  uint64_t final_frame;
} smf_score;
int smf0_parse(const uint8_t *, size_t, unsigned quantum,
               const atomic_uint_fast64_t *, uint64_t generation, smf_score *);
void smf0_free(smf_score *);
#endif
