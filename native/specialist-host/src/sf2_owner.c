/* SPDX-License-Identifier: GPL-3.0-only */
#define _POSIX_C_SOURCE 200809L
#include "sf2_owner.h"
#include <CommonCrypto/CommonDigest.h>
#include <errno.h>
#include <fcntl.h>
#include <limits.h>
#include <stdio.h>
#include <stdlib.h>
#include <string.h>
#include <time.h>
#include <unistd.h>
#define SF_BYTES 215614036ull
#define EXPECTED                                                               \
  "ee51d2c4b1525e70f19a45909c4fd7a2e26d91d115fa89dbf5a6bc413d8b9bf3"
static _Thread_local sf_owner *scope;
static atomic_uint_fast64_t lease_serial = 1;
typedef struct {
  sf_owner *owner;
  int64_t pos;
} logical_file;
static uint64_t now(void) {
  struct timespec t;
  clock_gettime(CLOCK_MONOTONIC, &t);
  return (uint64_t)t.tv_sec * 1000000000ull + t.tv_nsec;
}
static int fail(sf_owner *o, sf_error e) {
  if (!o->error)
    o->error = e;
  return 0;
}
static int check(sf_owner *o) {
  o->polls++;
  if (o->error)
    return 0;
  if (atomic_load(o->epoch) != o->generation)
    return fail(o, SF_CANCEL);
  if (o->operations > 400000 || o->bytes > 3 * SF_BYTES ||
      now() > o->deadline_ns)
    return fail(o, SF_LIMIT);
  return 1;
}
static int operation(sf_owner *o) {
  if (o->budget_active && ++o->operations > 400000)
    return fail(o, SF_LIMIT);
  return check(o);
}
int sf_owner_stable(sf_owner *o) {
  if (o->budget_active) {
    if (!operation(o))
      return 0;
    o->fstats++;
  }
  struct stat s;
  if (fstat(o->fd, &s))
    return fail(o, SF_IO);
#if defined(__APPLE__)
#define MT(x) (x).st_mtimespec
#define CT(x) (x).st_ctimespec
#else
#define MT(x) (x).st_mtim
#define CT(x) (x).st_ctim
#endif
  if (s.st_dev != o->identity.st_dev || s.st_ino != o->identity.st_ino ||
      s.st_size != o->identity.st_size ||
      MT(s).tv_sec != MT(o->identity).tv_sec ||
      MT(s).tv_nsec != MT(o->identity).tv_nsec ||
      CT(s).tv_sec != CT(o->identity).tv_sec ||
      CT(s).tv_nsec != CT(o->identity).tv_nsec)
    return fail(o, SF_CHANGED);
  return 1;
}
int sf_owner_open(sf_owner *o, const char *path, atomic_uint_fast64_t *epoch,
                  uint64_t generation) {
  memset(o, 0, sizeof(*o));
  o->fd = -1;
  o->epoch = epoch;
  o->generation = generation;
  if (!epoch || atomic_load(epoch) != generation)
    goto cancelled;
  o->fd = open(path, O_RDONLY | O_CLOEXEC | O_NONBLOCK);
  if (o->fd < 0 || fstat(o->fd, &o->identity) ||
      !S_ISREG(o->identity.st_mode) ||
      (uint64_t)o->identity.st_size != SF_BYTES)
    goto identity;
  CC_SHA256_CTX ctx;
  CC_SHA256_Init(&ctx);
  unsigned char buf[65536], hash[CC_SHA256_DIGEST_LENGTH];
  int64_t pos = 0;
  uint64_t end = now() + 60000000000ull;
  while (pos < (int64_t)SF_BYTES) {
    if (atomic_load(epoch) != generation)
      goto cancelled;
    if (now() > end)
      goto limit;
    size_t n = (size_t)((SF_BYTES - pos) > sizeof(buf) ? sizeof(buf)
                                                       : (SF_BYTES - pos));
    ssize_t got = pread(o->fd, buf, n, pos);
    if (got < 0 && errno == EINTR)
      continue;
    if (got <= 0)
      goto io;
    CC_SHA256_Update(&ctx, buf, (CC_LONG)got);
    pos += got;
  }
  CC_SHA256_Final(hash, &ctx);
  char hex[65];
  for (int i = 0; i < 32; i++)
    sprintf(hex + i * 2, "%02x", hash[i]);
  if (strcmp(hex, EXPECTED))
    goto identity;
  if (!sf_owner_stable(o))
    goto bad;
  snprintf(o->virtual_id, sizeof(o->virtual_id), "usbdac-sf2:%s:%llu:%llu", hex,
           (unsigned long long)generation,
           (unsigned long long)atomic_fetch_add(&lease_serial, 1));
  o->deadline_ns = now() + 30000000000ull;
  return 1;
cancelled:
  fail(o, SF_CANCEL);
  goto bad;
identity:
  fail(o, SF_IDENTITY);
  goto bad;
limit:
  fail(o, SF_LIMIT);
  goto bad;
io:
  fail(o, SF_IO);
bad:
  sf_owner_close(o);
  return 0;
}
static void *open_cb(const char *name) {
  sf_owner *o = scope;
  if (!o)
    return NULL;
  if (!operation(o))
    return NULL;
  if (strcmp(name, o->virtual_id)) {
    o->denied++;
    return NULL;
  }
  if (o->force_open_failure) {
    fail(o, SF_IO);
    return NULL;
  }
  logical_file *f = calloc(1, sizeof(*f));
  if (!f) {
    fail(o, SF_LIMIT);
    return NULL;
  }
  f->owner = o;
  o->handles++;
  o->callback_open++;
  return f;
}
static int read_cb(void *dst, fluid_long_long_t count, void *handle) {
  logical_file *f = handle;
  sf_owner *o = f->owner;
  o->callback_reads++;
  if (!operation(o) || count < 0 || (uint64_t)count > 268435456ull ||
      count > o->identity.st_size - f->pos)
    return fail(o, SF_LIMIT), FLUID_FAILED;
  if (o->force_cancel_read) {
    atomic_fetch_add(o->epoch, 1);
    return check(o), FLUID_FAILED;
  }
  if (o->force_read_failure)
    return fail(o, SF_IO), FLUID_FAILED;
  if ((uint64_t)count > o->max_request)
    o->max_request = count;
  unsigned char *tmp = malloc(count ? (size_t)count : 1);
  if (!tmp)
    return fail(o, SF_LIMIT), FLUID_FAILED;
  if ((uint64_t)count > o->staging_peak)
    o->staging_peak = count;
  int64_t done = 0;
  while (done < count) {
    if (!check(o)) {
      free(tmp);
      return FLUID_FAILED;
    }
    size_t n = (size_t)((count - done) > 65536 ? 65536 : count - done);
    if (o->bytes > 3 * SF_BYTES || n > 3 * SF_BYTES - o->bytes) {
      free(tmp);
      return fail(o, SF_LIMIT), FLUID_FAILED;
    }
    if (!operation(o)) {
      free(tmp);
      return FLUID_FAILED;
    }
    o->kernel_reads++;
    ssize_t got = pread(o->fd, tmp + done, n, f->pos + done);
    if (got < 0 && errno == EINTR)
      continue;
    if (got <= 0) {
      free(tmp);
      return fail(o, SF_IO), FLUID_FAILED;
    }
    done += got;
    o->bytes += got;
#ifdef USBDAC_HOST_PROBES
    if (o->probe_fail_after && (uint64_t)done >= o->probe_fail_after) {
      free(tmp);
      return fail(o, SF_IO), FLUID_FAILED;
    }
#endif
  }
  if (!check(o) || !sf_owner_stable(o) || !check(o)) {
    free(tmp);
    return FLUID_FAILED;
  }
  memcpy(dst, tmp, (size_t)count);
  free(tmp);
  f->pos += count;
  return FLUID_OK;
}
static int seek_cb(void *handle, fluid_long_long_t offset, int origin) {
  logical_file *f = handle;
  sf_owner *o = f->owner;
  o->callback_seeks++;
  if (!operation(o))
    return FLUID_FAILED;
  int64_t base = origin == SEEK_SET   ? 0
                 : origin == SEEK_CUR ? f->pos
                 : origin == SEEK_END ? o->identity.st_size
                                      : -1;
  if (base < 0 || (offset > 0 && base > INT64_MAX - offset) ||
      (offset < 0 && base < INT64_MIN - offset) || base + offset < 0 ||
      base + offset > o->identity.st_size)
    return fail(o, SF_IO), FLUID_FAILED;
  f->pos = base + offset;
  return FLUID_OK;
}
static fluid_long_long_t tell_cb(void *handle) {
  logical_file *f = handle;
  f->owner->callback_tells++;
  return operation(f->owner) ? f->pos : FLUID_FAILED;
}
static int close_cb(void *handle) {
  logical_file *f = handle;
  sf_owner *o = f->owner;
  o->handles--;
  o->callback_close++;
  if (o->budget_active) {
    ++o->operations;
    if (o->operations > 400000)
      fail(o, SF_LIMIT);
  }
  free(f);
  return FLUID_OK;
}
int sf_install_loader(sf_owner *o, fluid_settings_t *settings,
                      fluid_synth_t *synth) {
  fluid_sfloader_t *l = new_fluid_defsfloader(settings);
  if (!l)
    return fail(o, SF_NATIVE);
  if (fluid_sfloader_set_callbacks(l, open_cb, read_cb, seek_cb, tell_cb,
                                   close_cb) != FLUID_OK) {
    delete_fluid_sfloader(l);
    return fail(o, SF_NATIVE);
  }
  fluid_synth_add_sfloader(synth, l);
  return 1;
}
int sf_owner_load(sf_owner *o, fluid_synth_t *synth, const char *name) {
  if (scope || !sf_owner_stable(o) || !check(o))
    return -1;
  o->deadline_ns = now() + 30000000000ull;
  o->budget_active = 1;
  scope = o;
  int id = fluid_synth_sfload(synth, name, 1);
  scope = NULL;
  if (!check(o) || !sf_owner_stable(o) || o->error)
    return -1;
  return id;
}
void sf_owner_close(sf_owner *o) {
  if (!o->closed) {
    o->closed = 1;
    if (o->fd >= 0) {
      o->close_count++;
      if (close(o->fd) != 0)
        o->close_error = errno;
    }
    o->fd = -1;
  }
}

#ifdef USBDAC_HOST_PROBES
int sf_test_partial_failure_atomic(sf_owner *o) {
  logical_file f = {o, 0};
  unsigned char *buf = malloc(131072);
  if (!buf)
    return 0;
  memset(buf, 0xa5, 131072);
  o->probe_fail_after = 65536;
  int r = read_cb(buf, 131072, &f), intact = 1;
  for (size_t i = 0; i < 131072; i++)
    if (buf[i] != 0xa5) {
      intact = 0;
      break;
    }
  free(buf);
  return r == FLUID_FAILED && intact && f.pos == 0 && o->error == SF_IO;
}
#endif
