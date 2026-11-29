/* SPDX-License-Identifier: GPL-3.0-only */
#define _POSIX_C_SOURCE 200809L
#include "dsf_host.h"
#include <inttypes.h>
#include <stdio.h>
#include <stdlib.h>
#include <string.h>
int main(int argc, char **argv) {
  if (argc != 5) {
    fprintf(stderr, "input target|- output action\n");
    return 2;
  }
  atomic_uint_fast64_t token;
  atomic_init(&token, 1);
  dsf_error error;
  dsf_host *h = dsf_open(argv[1], &token, 1, &error);
  if (!h) {
    printf("{\"phase\":\"open\",\"error\":%d}\n", error);
    return 3;
  }
  const dsf_ledger *initial = dsf_get_ledger(h);
  printf("{\"phase\":\"header\",\"sha256\":\"");
  for (int i = 0; i < 32; i++)
    printf("%02x", initial->header_sha256[i]);
  printf("\",\"header_bytes\":%" PRIu64 ",\"padding_bytes\":%" PRIu64
         ",\"header_media_bytes\":%" PRIu64 ",\"header_media_denials\":%" PRIu64
         ",\"codec_format\":\"dsd\",\"extradata_size\":0,\"layout\":%u}\n",
         initial->header_bytes, initial->padding_bytes,
         initial->header_media_bytes, initial->header_media_denials,
         initial->channel_type);
  if (!strcmp(argv[4], "reseek")) {
    uint64_t n = initial->valid_bits;
    uint64_t targets[] = {n - 1, 1, n / 2, 0, n};
    for (size_t i = 0; i < sizeof(targets) / sizeof(targets[0]); i++) {
      if (!dsf_seek(h, targets[i], i + 2)) {
        printf("{\"phase\":\"reseek-failure\",\"target\":%" PRIu64
               ",\"error\":%d}\n",
               targets[i], dsf_get_error(h));
        dsf_close(h);
        return 4;
      }
      char path[4096];
      if (snprintf(path, sizeof(path), "%s.%zu", argv[3], i) >=
          (int)sizeof(path)) {
        dsf_close(h);
        return 2;
      }
      FILE *f = fopen(path, "wb");
      if (!f) {
        dsf_close(h);
        return 2;
      }
      const uint8_t *p;
      int count, rc;
      while ((rc = dsf_next(h, &p, &count)) == 1)
        if (fwrite(p, 1, count, f) != (size_t)count) {
          fclose(f);
          dsf_close(h);
          return 2;
        }
      fclose(f);
      const dsf_ledger *ledger = dsf_get_ledger(h);
      printf("{\"phase\":\"reseek\",\"target\":%" PRIu64
             ",\"valid_emitted\":%" PRIu64 ",\"error\":%d}\n",
             targets[i], ledger->emitted_valid_bits, dsf_get_error(h));
      if (rc != 0 || ledger->emitted_valid_bits != n - targets[i]) {
        dsf_close(h);
        return 1;
      }
    }
    dsf_close(h);
    return 0;
  }
  if (strcmp(argv[2], "-")) {
    uint64_t t = strtoull(argv[2], NULL, 10);
    if (!dsf_seek(h, t, 2)) {
      printf("{\"phase\":\"seek\",\"error\":%d}\n", dsf_get_error(h));
      dsf_close(h);
      return 4;
    }
  }
  if (!strcmp(argv[4], "mutate")) {
    FILE *f = fopen(argv[1], "r+b");
    if (!f || fseek(f, 76, SEEK_SET) || fputc(1, f) == EOF || fclose(f)) {
      dsf_close(h);
      return 2;
    }
  }
  if (!strcmp(argv[4], "cancel"))
    atomic_fetch_add(&token, 1);
  if (!strcmp(argv[4], "stale")) {
    int ok = dsf_seek(h, 0, 1);
    printf("{\"phase\":\"stale\",\"accepted\":%d}\n", ok);
    dsf_close(h);
    return ok ? 1 : 0;
  }
  FILE *out = fopen(argv[3], "wb");
  if (!out) {
    dsf_close(h);
    return 2;
  }
  const uint8_t *data;
  int size, r;
  uint64_t published = 0;
  while ((r = dsf_next(h, &data, &size)) == 1) {
    const dsf_ledger *l = dsf_get_ledger(h);
    printf("{\"phase\":\"packet_frame\",\"packet\":%" PRIu64
           ",\"frame\":%" PRIu64 ",\"bytes\":%d,\"valid_total\":%" PRIu64
           ",\"packet_pos\":%" PRId64 ",\"packet_pts\":%" PRId64
           ",\"packet_duration\":%" PRId64 "}\n",
           l->packet_count, l->frame_count, size, l->emitted_valid_bits,
           l->last_packet_pos, l->last_packet_pts, l->last_packet_duration);
    if (fwrite(data, 1, size, out) != (size_t)size) {
      fclose(out);
      dsf_close(h);
      return 2;
    }
    published += size;
  }
  const dsf_ledger *l = dsf_get_ledger(h);
  printf("{\"phase\":\"end\",\"error\":%d,\"bits\":%" PRIu64
         ",\"rate\":%" PRIu64 ",\"bytes_per_channel\":%" PRIu64
         ",\"channels\":%u,\"type\":%u,\"order\":%u,\"first_bit\":%" PRIu64
         ",\"first_valid_bit\":%u,\"final_valid_bits\":%u,\"valid_emitted\":"
         "%" PRIu64 ",\"published_bytes\":%" PRIu64 ",\"packets\":%" PRIu64
         ",\"frames\":%" PRIu64 ",\"reads\":%" PRIu64 ",\"seeks\":%" PRIu64
         ",\"read_bytes\":%" PRIu64 ",\"max_read\":%" PRIu64
         ",\"max_output\":%" PRIu64 ",\"masked_unused_bits\":%" PRIu64
         ",\"raw_unused\":[%u,%u,%u,%u,%u,%u]}\n",
         dsf_get_error(h), l->valid_bits, l->bit_rate, l->byte_frames,
         l->channels, l->channel_type, l->order, l->first_bit,
         l->first_valid_bit, l->final_valid_bits, l->emitted_valid_bits,
         published, l->packet_count, l->frame_count, l->reads, l->seeks,
         l->bytes, l->max_read, l->max_output, l->masked_unused_bits,
         l->final_raw_unused[0], l->final_raw_unused[1], l->final_raw_unused[2],
         l->final_raw_unused[3], l->final_raw_unused[4],
         l->final_raw_unused[5]);
  fclose(out);
  dsf_error e = dsf_get_error(h);
  dsf_close(h);
  if (!strcmp(argv[4], "mutate")) {
    FILE *f = fopen(argv[1], "r+b");
    if (!f || fseek(f, 76, SEEK_SET) || fputc(1, f) == EOF || fclose(f)) {
      dsf_close(h);
      return 2;
    }
  }
  if (!strcmp(argv[4], "cancel"))
    return r == -1 && e == DSF_CANCELLED ? 0 : 1;
  if (!strcmp(argv[4], "mutate"))
    return r == -1 && e == DSF_CHANGED && published == 0 ? 0 : 1;
  return r == 0 ? 0 : 1;
}
