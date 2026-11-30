/* SPDX-License-Identifier: GPL-3.0-only */
#include "smf0.h"
#include <stdio.h>
#define CHECK(expr)                                                            \
  do {                                                                         \
    if (!(expr)) {                                                             \
      fprintf(stderr, "CHECK failed: %s at line %d\n", #expr, __LINE__);       \
      return 1;                                                                \
    }                                                                          \
  } while (0)
#include <stdlib.h>
#include <string.h>
int main(void) {
  /* 32767 PPQN, tempo 500001: tick 88 = 64.455... frames. */
  unsigned char midi[] = {
      'M',  'T',  'h',  'd',  0,    0,    0,    6,    0,   0,    0,    1,
      0x7f, 0xff, 'M',  'T',  'r',  'k',  0,    0,    0,   0x17, 0,    0xff,
      0x51, 3,    0x07, 0xa1, 0x21, 0,    0x90, 60,   100, 88,   0xb0, 11,
      80,   1,    0xff, 0x51, 3,    0x03, 0xd0, 0x90, 0,   0xff, 0x2f, 0};
  /* Fill the track extent from the authored bytes. */
  midi[21] = sizeof(midi) - 22;
  atomic_uint_fast64_t epoch;
  atomic_init(&epoch, 1);
  smf_score s = {0};
  CHECK(smf0_parse(midi, sizeof(midi), 64, &epoch, 1, &s));
  CHECK(s.count == 2 && s.events[1].tick == 88 && s.events[1].desired == 65 &&
        s.events[1].effective == 128);
  CHECK(s.events[1].numerator > 64 * s.events[1].denominator);
  smf0_free(&s);
  midi[9] = 1;
  CHECK(!smf0_parse(midi, sizeof(midi), 64, &epoch, 1, &s));
  midi[9] = 0;
  midi[24] = 0x54;
  CHECK(!smf0_parse(midi, sizeof(midi), 64, &epoch, 1, &s));
  midi[24] = 0x51;
  atomic_fetch_add(&epoch, 1);
  CHECK(!smf0_parse(midi, sizeof(midi), 64, &epoch, 1, &s));
  return 0;
}
