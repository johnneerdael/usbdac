/* SPDX-License-Identifier: GPL-3.0-only */
#define _POSIX_C_SOURCE 200809L
#include "openmpt_host.h"
#include <inttypes.h>
#include <libopenmpt/libopenmpt.h>
#include <stdio.h>
#include <stdlib.h>
#include <string.h>
#include <sys/resource.h>
#include <time.h>
static int unhex(const char *s, unsigned char hash[32]) {
  if (strlen(s) != 64)
    return 0;
  for (int i = 0; i < 32; i++) {
    unsigned x;
    if (sscanf(s + i * 2, "%2x", &x) != 1)
      return 0;
    hash[i] = x;
  }
  return 1;
}
static uint64_t now_ns(void) {
  struct timespec t;
  clock_gettime(CLOCK_MONOTONIC, &t);
  return (uint64_t)t.tv_sec * 1000000000ull + t.tv_nsec;
}
static int pull(om_session *s, size_t n, float *buf, size_t *got,
                uint64_t *max_ns) {
  uint32_t canary = 0x7fc12345;
  for (int i = 0; i < 4; i++)
    memcpy(&buf[2 * n + i], &canary, 4);
  uint64_t begin = now_ns();
  int r = om_render(s, n, buf, got);
  uint64_t elapsed = now_ns() - begin;
  if (elapsed > *max_ns)
    *max_ns = elapsed;
  for (int i = 0; i < 4; i++) {
    uint32_t observed;
    memcpy(&observed, &buf[2 * n + i], 4);
    if (observed != canary)
      return -3;
  }
  return r;
}
int main(int argc, char **argv) {
  if (argc != 7) {
    fprintf(stderr, "file sha output action chunk parameter\n");
    return 2;
  }
  unsigned char hash[32];
  if (!unhex(argv[2], hash))
    return 2;
  unsigned long chunk = strtoul(argv[5], NULL, 10);
  if (!chunk || chunk > 1024)
    return 2;
  atomic_uint_fast64_t epoch;
  atomic_init(&epoch, 1);
  om_error error;
  int probe = !strcmp(argv[4], "read-fail")     ? 1
              : !strcmp(argv[4], "cancel-open") ? 2
              : !strcmp(argv[4], "short")       ? 3
                                                : 0;
  uint64_t started = now_ns();
  om_session *s = om_probe_open(argv[1], hash, &epoch, 1, probe, &error);
  uint64_t create_ns = now_ns() - started;
  if (!s) {
    om_stats failed;
    om_probe_last_failure(&failed);
    printf("{\"phase\":\"open_failure\",\"error\":%d,\"source_closes\":%" PRIu64
           ",\"close_error\":%d}\n",
           error, failed.source_closes, failed.close_error);
    if (failed.source_closes != 1 || failed.close_error)
      return 1;
    return (!strcmp(argv[4], "read-fail") && error == OM_IO) ||
                   (!strcmp(argv[4], "cancel-open") && error == OM_CANCELLED) ||
                   (!strcmp(argv[4], "invalid") && error == OM_INVALID)
               ? 0
               : 1;
  }
  const char *version = openmpt_get_string("library_version");
  const char *build = openmpt_get_string("build");
  if (!version || !build) {
    if (version)
      openmpt_free_string(version);
    if (build)
      openmpt_free_string(build);
    om_close(s);
    return 1;
  }
  fprintf(stderr, "libopenmpt version=%s build=%s\n", version, build);
  openmpt_free_string(version);
  openmpt_free_string(build);
  printf("{\"phase\":\"settings\",\"sample_rate\":48000,\"channels\":2,"
         "\"mastergain_millibel\":0,\"separation_percent\":100,\"interpolation_"
         "length\":1,\"ramping\":0,\"amiga_emulation\":0,\"skip_plugins\":1,"
         "\"seek_sync_samples\":1,\"at_end\":\"stop\",\"subsong\":0,\"repeat_"
         "default\":0}\n");
  char type[32];
  int orders, patterns, channels;
  if (!om_describe(s, type, sizeof(type), &orders, &patterns, &channels)) {
    om_close(s);
    return 1;
  }
  printf("{\"phase\":\"metadata\",\"type\":\"%s\",\"orders\":%d,\"patterns\":%"
         "d,\"channels\":%d}\n",
         type, orders, patterns, channels);
  const om_stats *st = om_get_stats(s);
  printf("{\"phase\":\"source\",\"kind\":%d,\"channels\":%u,\"samples\":%u,"
         "\"opens\":1,\"reads\":%" PRIu64 ",\"bytes\":%" PRIu64
         ",\"create_ns\":%" PRIu64 ",\"version\":%u}\n",
         st->inventory.kind, st->inventory.channels, st->inventory.samples,
         st->reads, st->bytes, create_ns, openmpt_get_library_version());
  if (!strcmp(argv[4], "read-fail") || !strcmp(argv[4], "cancel-open") ||
      !strcmp(argv[4], "invalid")) {
    om_close(s);
    return 1;
  }
  if (!strcmp(argv[4], "mutate-recreate")) {
    FILE *f = fopen(argv[1], "r+b");
    if (!f || fseek(f, 4, SEEK_SET) || fputc(0x21, f) == EOF || fclose(f)) {
      om_close(s);
      return 2;
    }
    int ok = om_recreate(s, 2);
    om_error e = om_last_error(s);
    om_stats end;
    om_retire(s, &end);
    printf("{\"phase\":\"mutation\",\"recreate\":%d,\"error\":%d,\"closed\":"
           "%" PRIu64 "}\n",
           ok, e, end.source_closes);
    return !ok && e == OM_CHANGED && end.source_closes == 1 && !end.close_error
               ? 0
               : 1;
  }
  if (!strcmp(argv[4], "release-recreate")) {
    int released = om_release_source(s);
    int recreated = om_recreate(s, 2);
    om_error e = om_last_error(s);
    om_stats end;
    om_retire(s, &end);
    printf("{\"phase\":\"released_recreate\",\"released\":%d,\"recreated\":%d,"
           "\"error\":%d,\"closed\":%" PRIu64 "}\n",
           released, recreated, e, end.source_closes);
    return released && !recreated && e == OM_RELEASED &&
                   end.source_closes == 1 && !end.close_error
               ? 0
               : 1;
  }
  if (!strcmp(argv[4], "stale-seek")) {
    double actual;
    int order, row;
    int ok = om_seek(s, 0, 1, &actual, &order, &row);
    om_error e = om_last_error(s);
    om_stats end;
    om_retire(s, &end);
    printf("{\"phase\":\"stale_seek\",\"accepted\":%d,\"error\":%d,\"closed\":"
           "%" PRIu64 "}\n",
           ok, e, end.source_closes);
    return !ok && e == OM_INVALID && end.source_closes == 1 && !end.close_error
               ? 0
               : 1;
  }
  if (!strcmp(argv[4], "cancel-render")) {
    uint64_t cancel_start = now_ns();
    atomic_fetch_add(&epoch, 1);
    float b[12];
    memset(b, 0xa5, sizeof(b));
    size_t n = 99;
    int r = om_render(s, 4, b, &n);
    error = om_last_error(s);
    unsigned char *bytes = (unsigned char *)b;
    int intact = 1;
    for (size_t i = 0; i < sizeof(b); i++)
      if (bytes[i] != 0xa5)
        intact = 0;
    om_stats end;
    om_retire(s, &end);
    printf(
        "{\"phase\":\"cancel\",\"result\":%d,\"error\":%d,\"closed\":%" PRIu64
        ",\"buffer_intact\":%d,\"cancel_retire_ns\":%" PRIu64 "}\n",
        r, error, end.source_closes, intact, now_ns() - cancel_start);
    return r == -1 && n == 0 && error == OM_CANCELLED &&
                   end.source_closes == 1 && intact
               ? 0
               : 1;
  }
  if (!strcmp(argv[4], "repeat") && !om_set_repeat(s, 1)) {
    om_close(s);
    return 1;
  }
  if (!strcmp(argv[4], "released-seek") && !om_release_source(s)) {
    om_close(s);
    return 1;
  }
  if (!strcmp(argv[4], "seek") || !strcmp(argv[4], "released-seek")) {
    double actual;
    int order, row;
    double requested = strtod(argv[6], NULL);
    if (!om_seek(s, requested, 2, &actual, &order, &row)) {
      om_close(s);
      return 1;
    }
    printf("{\"phase\":\"seek\",\"requested\":%.9f,\"actual\":%.9f,\"order\":%"
           "d,\"row\":%d,\"precision\":\"approximate\"}\n",
           requested, actual, order, row);
  }
  float *buf = malloc((2 * chunk + 4) * sizeof(float));
  if (!buf) {
    om_close(s);
    return 2;
  }
  uint64_t max_ns = 0;
  if (!strcmp(argv[4], "recreate")) {
    float *first = malloc(2 * chunk * sizeof(float));
    size_t n = 0, m = 0;
    if (!first || pull(s, chunk, buf, &n, &max_ns) != 1) {
      free(first);
      free(buf);
      om_close(s);
      return 1;
    }
    memcpy(first, buf, 2 * n * sizeof(float));
    if (!om_recreate(s, 2) || pull(s, chunk, buf, &m, &max_ns) != 1 || n != m ||
        memcmp(first, buf, 2 * n * sizeof(float))) {
      free(first);
      free(buf);
      om_close(s);
      return 1;
    }
    free(first);
    printf("{\"phase\":\"recreate\",\"same_fd\":true,\"replayed_frames\":%zu,"
           "\"equal\":true}\n",
           n);
  }
  if (!strcmp(argv[4], "release") && !om_release_source(s)) {
    free(buf);
    om_close(s);
    return 1;
  }
  FILE *out = fopen(argv[3], "wb");
  if (!out) {
    free(buf);
    om_close(s);
    return 2;
  }
  int r = 0;
  size_t got = 0;
  uint64_t emitted = 0, reads_after_release = om_get_stats(s)->reads;
  int last_order = -999, last_row = -999;
  do {
    r = pull(s, chunk, buf, &got, &max_ns);
    if (r == 1) {
      if (fwrite(buf, sizeof(float), 2 * got, out) != 2 * got) {
        r = -3;
        break;
      }
      emitted += got;
      int order, row;
      double tempo;
      if ((emitted % 64 == 0 || got > 1) &&
          !om_position(s, &order, &row, &tempo)) {
        r = -3;
        break;
      }
      if ((emitted % 64 == 0 || got > 1) &&
          (order != last_order || row != last_row)) {
        printf("{\"phase\":\"position\",\"emitted\":%" PRIu64
               ",\"order\":%d,\"row\":%d,\"tempo\":%.9g}\n",
               emitted, order, row, tempo);
        last_order = order;
        last_row = row;
      }
    }
  } while (r == 1);
  int extra = -99;
  if (r == 0) {
    size_t extra_frames = 99;
    extra = pull(s, chunk, buf, &extra_frames, &max_ns);
    if (extra != 0 || extra_frames != 0)
      r = -3;
  }
  int out_close = fclose(out);
  const om_stats before = *om_get_stats(s);
  error = om_last_error(s);
  if ((!strcmp(argv[4], "release") || !strcmp(argv[4], "released-seek")) &&
      (before.reads != reads_after_release || before.late_callbacks))
    r = -3;
  om_stats end;
  uint64_t stop = now_ns();
  om_retire(s, &end);
  uint64_t retire_ns = now_ns() - stop;
  free(buf);
  struct rusage usage;
  if (getrusage(RUSAGE_SELF, &usage)) {
    memset(&usage, 0, sizeof(usage));
    r = -3;
  }
  printf(
      "{\"phase\":\"end\",\"result\":%d,\"error\":%d,\"frames\":%" PRIu64
      ",\"repeat_eof\":%d,\"calls\":%" PRIu64 ",\"reads\":%" PRIu64
      ",\"seeks\":%" PRIu64 ",\"tells\":%" PRIu64 ",\"bytes\":%" PRIu64
      ",\"late_callbacks\":%" PRIu64 ",\"source_closes\":%" PRIu64
      ",\"max_request\":%zu,\"max_call_ns\":%" PRIu64 ",\"retire_ns\":%" PRIu64
      ",\"out_close\":%d,\"source_close_error\":%d,\"preflight_reads\":%" PRIu64
      ",\"preflight_bytes\":%" PRIu64 ",\"max_rss\":%ld}\n",
      r, error, emitted, extra, end.render_calls, end.reads, end.seeks,
      end.tells, end.bytes, end.late_callbacks, end.source_closes,
      end.max_request, max_ns, retire_ns, out_close, end.close_error,
      end.preflight_reads, end.preflight_bytes, usage.ru_maxrss);
  return (r == 0 || r == -2) && !out_close && end.source_closes == 1 &&
                 !end.late_callbacks && !end.close_error
             ? 0
             : 1;
}
