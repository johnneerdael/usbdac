/* SPDX-License-Identifier: GPL-3.0-only; scoped macOS host probe only. */
#include "path_probe.h"
#include <stdio.h>
#include <string.h>
#include <sys/stat.h>
static _Thread_local const char *real_target, *opaque_target;
static _Thread_local unsigned fopen_hits, stat_hits;
static int watched(const char *path) {
  return path && ((real_target && !strcmp(path, real_target)) ||
                  (opaque_target && !strcmp(path, opaque_target)));
}
void path_probe_begin(const char *real_path, const char *opaque_id) {
  real_target = real_path;
  opaque_target = opaque_id;
  fopen_hits = stat_hits = 0;
}
void path_probe_end(void) { real_target = opaque_target = NULL; }
unsigned path_probe_fopen_count(void) { return fopen_hits; }
unsigned path_probe_stat_count(void) { return stat_hits; }
#if defined(__APPLE__)
extern FILE *plain_fopen(const char *, const char *) __asm("_fopen");
static FILE *watched_plain_fopen(const char *path, const char *mode) {
  if (watched(path))
    fopen_hits++;
  return plain_fopen(path, mode);
}
static FILE *watched_fopen(const char *path, const char *mode) {
  if (watched(path))
    fopen_hits++;
  return fopen(path, mode);
}
static int watched_stat(const char *path, struct stat *s) {
  if (watched(path))
    stat_hits++;
  return stat(path, s);
}
#define INTERPOSE(replacement, original)                                       \
  __attribute__((used)) static struct {                                        \
    const void *replacement;                                                   \
    const void *original;                                                      \
  } interpose_##original __attribute__((section("__DATA,__interpose"))) = {    \
      (const void *)(unsigned long)&replacement,                               \
      (const void *)(unsigned long)&original}
INTERPOSE(watched_fopen, fopen);
INTERPOSE(watched_plain_fopen, plain_fopen);
INTERPOSE(watched_stat, stat);
#else
#error The scoped native pathname interposer is qualified on macOS only.
#endif
