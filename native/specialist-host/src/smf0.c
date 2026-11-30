/* SPDX-License-Identifier: GPL-3.0-only */
#include "smf0.h"
#include <limits.h>
#include <stdlib.h>
#include <string.h>
static uint32_t be32(const uint8_t *p) {
  return (uint32_t)p[0] << 24 | (uint32_t)p[1] << 16 | (uint32_t)p[2] << 8 |
         p[3];
}
static unsigned be16(const uint8_t *p) { return (unsigned)p[0] << 8 | p[1]; }
static int vlq(const uint8_t *data, size_t end, size_t *pos, uint32_t *v) {
  *v = 0;
  for (int i = 0; i < 4; i++) {
    if (*pos >= end)
      return 0;
    uint8_t b = data[(*pos)++];
    *v = (*v << 7) | (b & 127);
    if (!(b & 128))
      return 1;
  }
  return 0;
}
void smf0_free(smf_score *s) {
  free(s->events);
  memset(s, 0, sizeof(*s));
}
int smf0_parse(const uint8_t *d, size_t n, unsigned q,
               const atomic_uint_fast64_t *epoch, uint64_t generation,
               smf_score *s) {
  memset(s, 0, sizeof(*s));
  if (!d || !q || n < 22 || n > 1048576 || memcmp(d, "MThd", 4) ||
      be32(d + 4) != 6 || be16(d + 8) != 0 || be16(d + 10) != 1 ||
      !be16(d + 12) || (be16(d + 12) & 0x8000) || memcmp(d + 14, "MTrk", 4) ||
      be32(d + 18) != n - 22)
    return 0;
  s->ppqn = be16(d + 12);
  s->events = calloc(8192, sizeof(*s->events));
  if (!s->events)
    return 0;
  size_t p = 22;
  uint64_t tick = 0, numer = 0, denom = (uint64_t)s->ppqn * 1000000;
  uint32_t tempo = 500000;
  uint8_t running = 0;
  int ended = 0;
  size_t parsed_events = 0;
  while (p < n) {
    if (!epoch || atomic_load(epoch) != generation || ++parsed_events > 8192)
      goto bad;
    uint32_t delta;
    if (!vlq(d, n, &p, &delta) || UINT64_MAX - tick < delta ||
        (uint64_t)delta > UINT64_MAX / (tempo * 48000ull))
      goto bad;
    tick += delta;
    uint64_t inc = (uint64_t)delta * tempo * 48000ull;
    if (UINT64_MAX - numer < inc)
      goto bad;
    numer += inc;
    if (p >= n)
      goto bad;
    uint8_t status = d[p];
    if (status & 128) {
      p++;
      if (status < 0xf0)
        running = status;
      else
        running = 0;
    } else {
      if (!running)
        goto bad;
      status = running;
    }
    if (status == 0xff) {
      if (p >= n)
        goto bad;
      uint8_t type = d[p++];
      uint32_t z;
      if (!vlq(d, n, &p, &z) || z > n - p)
        goto bad;
      if (type == 0x51) {
        if (z != 3)
          goto bad;
        tempo = (uint32_t)d[p] << 16 | (uint32_t)d[p + 1] << 8 | d[p + 2];
        if (!tempo)
          goto bad;
      } else if (type == 0x2f) {
        if (z || p != n)
          goto bad;
        ended = 1;
        s->final_frame = numer / denom + !!(numer % denom);
        break;
      } else if (!(type >= 1 && type <= 7) && type != 0x58 && type != 0x59)
        goto bad;
      p += z;
      continue;
    }
    if (status >= 0xf0)
      goto bad;
    int kind = status & 0xf0;
    int count = (kind == 0xc0 || kind == 0xd0) ? 1 : 2;
    if (kind < 0x80 || kind > 0xe0 || p + (size_t)count > n || s->count == 8192)
      goto bad;
    uint8_t x = d[p++], y = count == 2 ? d[p++] : 0;
    if (x & 128 || y & 128)
      goto bad;
    uint64_t desired = numer / denom + !!(numer % denom);
    if (desired > UINT64_MAX - (q - 1))
      goto bad;
    uint64_t effective = ((desired + q - 1) / q) * q;
    s->events[s->count++] =
        (smf_event){tick, numer, denom, desired, effective, status, x, y};
  }
  if (!ended)
    goto bad;
  return 1;
bad:
  smf0_free(s);
  return 0;
}
