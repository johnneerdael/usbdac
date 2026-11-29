/* SPDX-License-Identifier: GPL-3.0-only */
#include "tracker_inventory.h"
#include <string.h>
static unsigned l16(const unsigned char *p) {
  return p[0] | (unsigned)p[1] << 8;
}
static uint32_t l32(const unsigned char *p) {
  return l16(p) | (uint32_t)l16(p + 2) << 16;
}
static unsigned b16(const unsigned char *p) {
  return (unsigned)p[0] << 8 | p[1];
}
static int fit(size_t pos, size_t amount, size_t n) {
  return pos <= n && amount <= n - pos;
}
static int fx_ok(unsigned fx, unsigned arg) {
  return fx == 0    ? (arg == 0)
         : fx == 12 ? (arg == 0)
         : fx == 15 ? (arg == 150)
         : fx == 14 ? (arg == 0x60 || arg == 0x62)
         : fx == 11 ? (arg == 0)
                    : 0;
}
static int mod(const unsigned char *p, size_t n, tracker_inventory *o) {
  if (n != 1084 + 1024 + 64 || memcmp(p + 1080, "M.K.", 4) || p[950] != 1 ||
      p[952] != 0)
    return 0;
  for (unsigned i = 0; i < 31; i++) {
    const unsigned char *h = p + 20 + i * 30;
    unsigned length = b16(h + 22) * 2, start = b16(h + 26) * 2,
             loop = b16(h + 28) * 2;
    if (i < 2) {
      if (length != 32 || start || loop != 32 || (h[24] != 0 || h[25] != 64))
        return 0;
    } else if (length || start || loop)
      return 0;
  }
  for (unsigned i = 0; i < 64 * 4; i++) {
    const unsigned char *v = p + 1084 + i * 4;
    unsigned smp = (v[0] & 0xf0) | (v[2] >> 4),
             period = ((v[0] & 15) << 8) | v[1];
    if (smp > 2 || (period && period != 428) || !fx_ok(v[2] & 15, v[3]))
      return 0;
  }
  memcpy(o->sample[0], p + 2108, 32);
  memcpy(o->sample[1], p + 2140, 32);
  *o = (tracker_inventory){.kind = 1,
                           .channels = 4,
                           .orders = 1,
                           .patterns = 1,
                           .rows = 64,
                           .samples = 2,
                           .sample = {{0}}};
  memcpy(o->sample[0], p + 2108, 32);
  memcpy(o->sample[1], p + 2140, 32);
  return 1;
}
static int xm(const unsigned char *p, size_t n, tracker_inventory *o) {
  if (n < 345 || memcmp(p, "Extended Module: ", 17) || p[37] != 0x1a ||
      l16(p + 58) != 0x104 || l32(p + 60) != 276 || l16(p + 64) != 1 ||
      l16(p + 68) != 4 || l16(p + 70) != 1 || l16(p + 72) != 2 ||
      l16(p + 76) != 6 || l16(p + 78) != 125 || p[80] != 0)
    return 0;
  size_t pos = 336;
  if (!fit(pos, 9, n) || l32(p + pos) != 9 || p[pos + 4] ||
      l16(p + pos + 5) != 64 || l16(p + pos + 7) != 64 * 4 * 5)
    return 0;
  pos += 9;
  if (!fit(pos, 1280, n))
    return 0;
  for (unsigned i = 0; i < 256; i++) {
    const unsigned char *v = p + pos + i * 5;
    if (v[0] > 96 || v[1] > 2 || v[2] != 0 || !fx_ok(v[3], v[4]))
      return 0;
  }
  pos += 1280;
  *o = (tracker_inventory){.kind = 2,
                           .channels = 4,
                           .orders = 1,
                           .patterns = 1,
                           .rows = 64,
                           .samples = 2,
                           .sample = {{0}}};
  for (int i = 0; i < 2; i++) {
    if (!fit(pos, 263 + 40 + 32, n) || l32(p + pos) != 263 ||
        l16(p + pos + 27) != 1 || l32(p + pos + 29) != 40)
      return 0;
    for (unsigned j = 33; j < 263; j++)
      if (p[pos + j])
        return 0;
    pos += 263;
    if (l32(p + pos) != 32 || l32(p + pos + 4) != 0 || l32(p + pos + 8) != 32 ||
        p[pos + 14] != 1)
      return 0;
    pos += 40;
    unsigned char v = 0;
    for (int j = 0; j < 32; j++) {
      v = (unsigned char)(v + p[pos + j]);
      o->sample[i][j] = v;
    }
    pos += 32;
  }
  return pos == n;
}
static int it(const unsigned char *p, size_t n, tracker_inventory *o) {
  if (n < 206 + 160 + 8 + 64 || memcmp(p, "IMPM", 4) || l16(p + 32) != 2 ||
      l16(p + 34) != 0 || l16(p + 36) != 2 || l16(p + 38) != 1 ||
      l16(p + 42) != 0x214 || l16(p + 44) != 1 || l16(p + 46) != 0 ||
      p[50] != 6 || p[51] != 125 || p[192] != 0 || p[193] != 255)
    return 0;
  size_t h0 = l32(p + 194), h1 = l32(p + 198), pat = l32(p + 202);
  if (h0 != 206 || h1 != 286 || pat != 366 || !fit(pat, 8, n))
    return 0;
  size_t plen = l16(p + pat), data = pat + 8;
  if (l16(p + pat + 2) != 64 || !fit(data, plen, n))
    return 0;
  *o = (tracker_inventory){.kind = 3,
                           .channels = 4,
                           .orders = 1,
                           .patterns = 1,
                           .rows = 64,
                           .samples = 2,
                           .sample = {{0}}};
  for (int i = 0; i < 2; i++) {
    size_t h = i ? h1 : h0;
    const unsigned char *q = p + h;
    if (memcmp(q, "IMPS", 4) || q[18] != 0x11 || q[46] != 1 ||
        l32(q + 48) != 32 || l32(q + 52) != 0 || l32(q + 56) != 32 ||
        l32(q + 60) != 8363 || l32(q + 72) != data + plen + (size_t)i * 32 ||
        !fit(data + plen + (size_t)i * 32, 32, n))
      return 0;
    memcpy(o->sample[i], p + data + plen + (size_t)i * 32, 32);
  }
  if (data + plen + 64 != n)
    return 0;
  size_t x = data, end = data + plen;
  unsigned rows = 0;
  while (x < end) {
    unsigned ch = p[x++];
    if (!ch) {
      rows++;
      continue;
    }
    if (!(ch & 0x80) || (ch & 0x7f) < 1 || (ch & 0x7f) > 4 || x >= end)
      return 0;
    unsigned mask = p[x++];
    if (mask == 3) {
      if (!fit(x, 2, end) || p[x] > 119 || p[x + 1] < 1 || p[x + 1] > 2)
        return 0;
      x += 2;
    } else if (mask == 4) {
      if (!fit(x, 1, end) || p[x++] != 0)
        return 0;
    } else if (mask == 8) {
      if (!fit(x, 2, end))
        return 0;
      unsigned fx = p[x++], arg = p[x++];
      if (!((fx == 20 && arg == 150) ||
            (fx == 19 && (arg == 0xb0 || arg == 0xb2)) || (fx == 2 && !arg)))
        return 0;
    } else
      return 0;
  }
  return rows == 64;
}
int tracker_inspect(const unsigned char *p, size_t n, tracker_inventory *out) {
  if (!p || !out || n > 1048576)
    return 0;
  memset(out, 0, sizeof(*out));
  if (n >= 1084 && !memcmp(p + 1080, "M.K.", 4))
    return mod(p, n, out);
  if (n >= 17 && !memcmp(p, "Extended Module: ", 17))
    return xm(p, n, out);
  if (n >= 4 && !memcmp(p, "IMPM", 4))
    return it(p, n, out);
  return 0;
}
