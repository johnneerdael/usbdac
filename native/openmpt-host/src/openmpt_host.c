/* SPDX-License-Identifier: GPL-3.0-only */
#define _POSIX_C_SOURCE 200809L
#include "openmpt_host.h"
#ifndef OPENMPT_BORROWED_ONLY
#include <CommonCrypto/CommonDigest.h>
#endif
#include <errno.h>
#include <fcntl.h>
#include <libopenmpt/libopenmpt.h>
#include <limits.h>
#include <math.h>
#include <stdlib.h>
#include <string.h>
#include <sys/stat.h>
#include <time.h>
#include <unistd.h>
#ifdef OPENMPT_HOST_PROBES
static _Thread_local om_stats failed_open_stats;
#endif
struct om_session {
  int fd, closed;
  int borrowed;
  om_borrowed_io io;
  tracker_plain_info plain;
  struct stat initial;
  int64_t length, pos;
  atomic_uint_fast64_t *epoch;
  uint64_t generation, deadline;
  uint64_t phase_operations, phase_bytes;
  om_error error;
  om_stats stats;
  openmpt_module *module;
  int lib_error, log_count;
  int repeat_count;
#ifdef OPENMPT_HOST_PROBES
  int fault_on_read;
#endif
};
static uint64_t now_ns(void) {
  struct timespec t;
  clock_gettime(CLOCK_MONOTONIC, &t);
  return (uint64_t)t.tv_sec * 1000000000ull + t.tv_nsec;
}
static int fail(om_session *s, om_error e) {
  if (!s->error)
    s->error = e;
  return 0;
}
static int check(om_session *s) {
  if (s->error)
    return 0;
  if (atomic_load(s->epoch) != s->generation)
    return fail(s, OM_CANCELLED);
  if (s->phase_operations > 100000 || s->phase_bytes > 16777216 ||
      now_ns() > s->deadline)
    return fail(s, OM_LIMIT);
  return 1;
}
static void phase(om_session *s,uint64_t budget_ns) {
  s->phase_operations=0; s->phase_bytes=0; s->deadline=now_ns()+budget_ns;
}
static int operation(om_session *s) { s->stats.operations++; s->phase_operations++; return check(s); }
static int stable(om_session *s) {
  if (s->borrowed) {
    if (s->closed) return fail(s, OM_RELEASED);
    if (!operation(s)) return 0;
    om_error error=OM_OK;
    if (!s->io.validate_identity(s->io.context,&error)) return fail(s,error==OM_OK?OM_IO:error);
    return check(s);
  }
  struct stat st;
  if (s->fd < 0)
    return fail(s, OM_RELEASED);
  if (fstat(s->fd, &st))
    return fail(s, OM_IO);
#if defined(__APPLE__)
#define MT(x) (x).st_mtimespec
#define CT(x) (x).st_ctimespec
#else
#define MT(x) (x).st_mtim
#define CT(x) (x).st_ctim
#endif
  if (st.st_dev != s->initial.st_dev || st.st_ino != s->initial.st_ino ||
      st.st_size != s->initial.st_size ||
      MT(st).tv_sec != MT(s->initial).tv_sec ||
      MT(st).tv_nsec != MT(s->initial).tv_nsec ||
      CT(st).tv_sec != CT(s->initial).tv_sec ||
      CT(st).tv_nsec != CT(s->initial).tv_nsec)
    return fail(s, OM_CHANGED);
  return 1;
}
static size_t read_cb(void *ctx, void *dst, size_t n) {
  om_session *s = ctx;
  s->stats.operations++; s->phase_operations++;
  if ((!s->borrowed && s->fd < 0) || s->closed) {
    s->stats.late_callbacks++;
    fail(s, OM_RELEASED);
    return 0;
  }
  if (!check(s))
    return 0;
#ifdef OPENMPT_HOST_PROBES
  if (s->fault_on_read == 1) {
    fail(s, OM_IO);
    return 0;
  }
  if (s->fault_on_read == 2) {
    atomic_fetch_add(s->epoch, 1);
    fail(s, OM_CANCELLED);
    return 0;
  }
  if (s->fault_on_read == 3 && n > 3)
    n = 3;
#endif
  if (n > 65536)
    n = 65536;
  if ((int64_t)n > s->length - s->pos)
    n = (size_t)(s->length - s->pos);
  if (!n)
    return 0;
  if (s->phase_bytes > 16777216 || n > 16777216 - s->phase_bytes) {
    fail(s, OM_LIMIT);
    return 0;
  }
  if (n > s->stats.max_request)
    s->stats.max_request = n;
  ssize_t got;
  do {
    if (!check(s))
      return 0;
    if (s->borrowed) {
      om_error error=OM_OK;
      got=s->io.read_at(s->io.context,s->pos,dst,(int)n,&error);
      if(error!=OM_OK) { fail(s,error); return 0; }
    } else got = pread(s->fd, dst, n, s->pos);
  } while (!s->borrowed && got < 0 && errno == EINTR);
  if (!check(s)) return 0;
  if (got > (ssize_t)n) { fail(s,OM_IO); return 0; }
  if (got <= 0) {
    fail(s, OM_IO);
    return 0;
  }
  s->stats.reads++;
  s->stats.bytes += got;
  s->phase_bytes += got;
  s->pos += got;
  return (size_t)got;
}
static int seek_cb(void *ctx, int64_t off, int whence) {
  om_session *s = ctx;
  s->stats.operations++; s->phase_operations++;
  if ((!s->borrowed && s->fd < 0) || s->closed) {
    s->stats.late_callbacks++;
    fail(s, OM_RELEASED);
    return -1;
  }
  if (!check(s))
    return -1;
  int64_t base = whence == OPENMPT_STREAM_SEEK_SET   ? 0
                 : whence == OPENMPT_STREAM_SEEK_CUR ? s->pos
                 : whence == OPENMPT_STREAM_SEEK_END ? s->length
                                                     : -1;
  if (base < 0 || (off > 0 && base > INT64_MAX - off) ||
      (off < 0 && base < INT64_MIN - off) || base + off < 0 ||
      base + off > s->length)
    return -1;
  s->pos = base + off;
  s->stats.seeks++;
  return 0;
}
static int64_t tell_cb(void *ctx) {
  om_session *s = ctx;
  s->stats.operations++; s->phase_operations++;
  if ((!s->borrowed && s->fd < 0) || s->closed) {
    s->stats.late_callbacks++;
    fail(s, OM_RELEASED);
    return -1;
  }
  if (!check(s))
    return -1;
  s->stats.tells++;
  return s->pos;
}
static void log_cb(const char *message, void *user) {
  om_session *s = user;
  (void)message;
  if (s->log_count < 1024)
    s->log_count++;
}
static int error_cb(int error, void *user) {
  om_session *s = user;
  s->lib_error = error;
  return OPENMPT_ERROR_FUNC_RESULT_STORE;
}
static int configure(om_session *s) {
  int value;
  const int params[] = {OPENMPT_MODULE_RENDER_MASTERGAIN_MILLIBEL,
                        OPENMPT_MODULE_RENDER_STEREOSEPARATION_PERCENT,
                        OPENMPT_MODULE_RENDER_INTERPOLATIONFILTER_LENGTH,
                        OPENMPT_MODULE_RENDER_VOLUMERAMPING_STRENGTH};
  const int values[] = {0, 100, 1, 0};
  if (openmpt_module_get_num_subsongs(s->module) < 1 ||
      !openmpt_module_select_subsong(s->module, 0) ||
      !openmpt_module_set_repeat_count(s->module, 0) ||
      !openmpt_module_ctl_set_text(s->module, "play.at_end", "stop") ||
      !openmpt_module_ctl_set_boolean(s->module, "seek.sync_samples", 1) ||
      !openmpt_module_ctl_set_boolean(s->module,
                                      "render.resampler.emulate_amiga", 0))
    return fail(s, OM_NATIVE);
  for (size_t i = 0; i < 4; i++)
    if (!openmpt_module_set_render_param(s->module, params[i], values[i]) ||
        !openmpt_module_get_render_param(s->module, params[i], &value) ||
        value != values[i])
      return fail(s, OM_NATIVE);
  const char *mode = openmpt_module_ctl_get_text(s->module, "play.at_end");
  int ok = mode && !strcmp(mode, "stop");
  if (mode)
    openmpt_free_string(mode);
  if (!ok ||
      openmpt_module_ctl_get_boolean(s->module, "load.skip_plugins") != 1 ||
      openmpt_module_ctl_get_boolean(s->module, "seek.sync_samples") != 1 ||
      openmpt_module_ctl_get_boolean(s->module,
                                     "render.resampler.emulate_amiga") != 0)
    return fail(s, OM_NATIVE);
  return 1;
}
static int create(om_session *s) {
  openmpt_stream_callbacks cb = {read_cb, seek_cb, tell_cb};
  openmpt_module_initial_ctl ctls[] = {{"load.skip_plugins", "1"},
                                       {NULL, NULL}};
  int err = 0;
  const char *msg = NULL;
  s->pos = 0;
  s->lib_error = 0;
  s->module =
      openmpt_module_create2(cb, s, log_cb, s, error_cb, s, &err, &msg, ctls);
  if (msg)
    openmpt_free_string(msg);
  if (!check(s) || !s->module || err || s->lib_error || !stable(s)) {
    if (s->module) {
      openmpt_module_destroy(s->module);
      s->module = NULL;
    }
    return fail(s, OM_NATIVE);
  }
  if (!configure(s)) return 0;
  if (s->repeat_count && !openmpt_module_set_repeat_count(s->module,s->repeat_count)) return fail(s,OM_NATIVE);
  return 1;
}
#ifndef OPENMPT_BORROWED_ONLY
static om_session *open_impl(const char *path, const unsigned char expected[32],
                             atomic_uint_fast64_t *epoch, uint64_t generation,
                             int probe, om_error *error) {
  om_session *s = calloc(1, sizeof(*s));
  if (!s) {
    if (error)
      *error = OM_LIMIT;
    return NULL;
  }
  s->fd = -1;
#ifdef OPENMPT_HOST_PROBES
  s->fault_on_read = probe;
#else
  (void)probe;
#endif
  s->epoch = epoch;
  s->generation = generation;
  phase(s,2000000000ull);
  if (!path || !expected || !epoch || atomic_load(epoch) != generation) {
    fail(s, OM_CANCELLED);
    goto bad;
  }
  s->fd = open(path, O_RDONLY | O_CLOEXEC | O_NONBLOCK);
  if (s->fd < 0 || fstat(s->fd, &s->initial) || !S_ISREG(s->initial.st_mode) ||
      s->initial.st_size <= 0 || s->initial.st_size > 1048576) {
    fail(s, OM_INVALID);
    goto bad;
  }
  s->length = s->initial.st_size;
  unsigned char *all = malloc((size_t)s->length);
  if (!all) {
    fail(s, OM_LIMIT);
    goto bad;
  }
  size_t pos = 0;
  while (pos < (size_t)s->length) {
    if (!check(s)) {
      free(all);
      goto bad;
    }
    size_t want = (size_t)s->length - pos;
    if (want > 65536)
      want = 65536;
    s->stats.preflight_reads++;
    ssize_t got = pread(s->fd, all + pos, want, pos);
    if (got < 0 && errno == EINTR)
      continue;
    if (got <= 0) {
      free(all);
      fail(s, OM_IO);
      goto bad;
    }
    pos += got;
    s->stats.preflight_bytes += got;
  }
  unsigned char digest[CC_SHA256_DIGEST_LENGTH];
  CC_SHA256(all, (CC_LONG)s->length, digest);
  int ok = !memcmp(digest, expected, 32) &&
           tracker_inspect(all, (size_t)s->length, &s->stats.inventory);
  free(all);
  if (!ok) {
    fail(s, OM_INVALID);
    goto bad;
  }
  if (!stable(s) || !create(s))
    goto bad;
  if (error)
    *error = OM_OK;
  return s;
bad:
  if (error)
    *error = s->error ? s->error : OM_NATIVE;
#ifdef OPENMPT_HOST_PROBES
  om_retire(s, &failed_open_stats);
#else
  om_close(s);
#endif
  return NULL;
}
om_session *om_open(const char *path, const unsigned char hash[32],
                    atomic_uint_fast64_t *epoch, uint64_t generation,
                    om_error *error) {
  return open_impl(path, hash, epoch, generation, 0, error);
}
#ifdef OPENMPT_HOST_PROBES
void om_probe_last_failure(om_stats *out) {
  if (out)
    *out = failed_open_stats;
}
void om_probe_expire_deadline(om_session *s) { if(s)s->deadline=1; }
om_session *om_probe_open(const char *path, const unsigned char hash[32],
                          atomic_uint_fast64_t *epoch, uint64_t generation,
                          int probe, om_error *error) {
  return open_impl(path, hash, epoch, generation, probe, error);
}
#endif
#endif /* !OPENMPT_BORROWED_ONLY */
om_session *om_open_io(const om_borrowed_io *io, atomic_uint_fast64_t *epoch,
                       uint64_t generation, om_error *error) {
  om_session *s=calloc(1,sizeof(*s));
  if(!s) { if(error)*error=OM_LIMIT; return NULL; }
  s->fd=-1; s->borrowed=1; s->epoch=epoch; s->generation=generation;
  phase(s,2000000000ull);
  if(!io || !io->read_at || !io->validate_identity || io->length<=0) { fail(s,OM_INVALID); goto bad_io; }
  if(io->length>1048576) { fail(s,OM_LIMIT); goto bad_io; }
  if(!epoch || atomic_load(epoch)!=generation) { fail(s,OM_CANCELLED); goto bad_io; }
  s->io=*io; s->length=io->length;
  if(!stable(s))goto bad_io;
  unsigned char *data=malloc((size_t)s->length); if(!data) { fail(s,OM_LIMIT); goto bad_io; }
  size_t at=0;
  while(at<(size_t)s->length) {
    if(!operation(s)) { free(data); goto bad_io; }
    int count=(int)(((size_t)s->length-at)>65536?65536:(size_t)s->length-at); om_error callback=OM_OK;
    int n=io->read_at(io->context,(int64_t)at,data+at,count,&callback);
    if(callback!=OM_OK) { free(data); fail(s,callback); goto bad_io; }
    if(!check(s)) { free(data); goto bad_io; }
    if(n<=0 || n>count) { free(data); fail(s,OM_IO); goto bad_io; }
    at+=(size_t)n; s->phase_bytes+=(unsigned)n; s->stats.preflight_reads++; s->stats.preflight_bytes+=(unsigned)n;
  }
  tracker_plain_result result=tracker_plain_inspect(data,(size_t)s->length,&s->plain);
  free(data);
  if(result!=TRACKER_PLAIN_OK) {
    fail(s,result==TRACKER_PLAIN_LIMIT?OM_LIMIT:result==TRACKER_PLAIN_UNQUALIFIED?OM_UNQUALIFIED:OM_INVALID);
    goto bad_io;
  }
  if(!stable(s))goto bad_io;
  if(error)*error=OM_OK; return s;
bad_io:
  if(error)*error=s->error?s->error:OM_NATIVE; om_close(s); return NULL;
}
const tracker_plain_info *om_plain_info(const om_session *s) { return s && s->borrowed ? &s->plain : NULL; }
int om_activate(om_session *s) { if(!s || !s->borrowed || s->closed || s->module || s->error)return 0; phase(s,2000000000ull); s->stats.frames=0; s->stats.render_calls=0; return stable(s) && create(s); }
int om_engine_version(om_session *s,char *buffer,size_t capacity) {
  if(!s || !s->module || !buffer || !capacity || s->error)return 0;
  const char *value=openmpt_get_string("library_version"); if(!value)return fail(s,OM_NATIVE);
  size_t length=strlen(value); if(length>=capacity) { openmpt_free_string(value); return fail(s,OM_LIMIT); }
  memcpy(buffer,value,length+1); openmpt_free_string(value); return 1;
}
int om_retire_module(om_session *s) {
  if(!s || !s->borrowed || s->closed)return 0;
  if(s->module) { openmpt_module_destroy(s->module); s->module=NULL; }
  return 1;
}
int om_release_source(om_session *s) {
  if (!s || s->error || s->closed)
    return 0;
  if (s->borrowed) return 0;
  if (!stable(s))
    return 0;
  if (close(s->fd)) {
    s->stats.close_error = errno;
    s->fd = -1;
    s->closed = 1;
    s->stats.source_closes++;
    return fail(s, OM_IO);
  }
  s->fd = -1;
  s->closed = 1;
  s->stats.source_closes++;
  return 1;
}
static int advance(om_session *s, uint64_t generation) {
  if (!s || s->error)
    return 0;
  if (generation <= s->generation)
    return fail(s, OM_INVALID);
  uint_fast64_t old = s->generation;
  if (!atomic_compare_exchange_strong(s->epoch, &old, generation))
    return fail(s, OM_CANCELLED);
  s->generation = generation;
  s->stats.frames = 0;
  s->stats.render_calls = 0;
  return 1;
}
int om_recreate(om_session *s, uint64_t generation) {
  if (!s || s->closed || !s->module)
    return s ? fail(s, OM_RELEASED) : 0;
  phase(s,2000000000ull);
  if (!advance(s, generation) || !stable(s))
    return 0;
  openmpt_module_destroy(s->module);
  s->module = NULL;
  return create(s);
}
int om_seek(om_session *s, double seconds, uint64_t generation, double *actual,
            int *order, int *row) {
  if (!s || !s->module || !actual || !order || !row || !isfinite(seconds) ||
      !advance(s, generation))
    return 0;
  phase(s,1000000000ull);
  openmpt_module_error_clear(s->module);
  *actual = openmpt_module_set_position_seconds(s->module, seconds);
  *order = openmpt_module_get_current_order(s->module);
  *row = openmpt_module_get_current_row(s->module);
  if (!check(s) || openmpt_module_error_get_last(s->module) != OPENMPT_ERROR_OK)
    return fail(s, OM_NATIVE);
  return 1;
}
int om_set_repeat(om_session *s, int repeat) {
  if (!s || !s->module || s->error || repeat < 0 || repeat > 1)
    return 0;
  if (!openmpt_module_set_repeat_count(s->module, repeat)) return fail(s, OM_NATIVE);
  s->repeat_count=repeat; return 1;
}
static int render_in_phase(om_session *s, size_t requested, float *stereo, size_t *frames) {
  if (frames)
    *frames = 0;
  if (!s || !s->module || !stereo || !frames || requested == 0 || requested > 1024)
    return -1;
  if (!check(s))
    return -1;
  if (s->stats.frames >= 1440000 || s->stats.render_calls >= 1500000) {
    fail(s, OM_POLICY_STOPPED);
    return -2;
  }
  if (requested > 1440000 - s->stats.frames)
    requested = (size_t)(1440000 - s->stats.frames);
  openmpt_module_error_clear(s->module);
  size_t n = openmpt_module_read_interleaved_float_stereo(s->module, 48000,
                                                          requested, stereo);
  if (!check(s) || n > requested ||
      openmpt_module_error_get_last(s->module) != OPENMPT_ERROR_OK)
    return fail(s, OM_NATIVE), -1;
  for (size_t i = 0; i < n * 2; i++)
    if (!isfinite(stereo[i]))
      return fail(s, OM_NATIVE), -1;
  s->stats.frames += n;
  s->stats.render_calls++;
  *frames = n;
  return n ? 1 : 0;
}
int om_render(om_session *s, size_t requested, float *stereo, size_t *frames) {
  if(!s)return -1;
  phase(s,1000000000ull);
  if(s->borrowed && !stable(s))return -1;
  int result=render_in_phase(s,requested,stereo,frames);
  if(result>=0 && s->borrowed && !stable(s))return -1;
  return result;
}
int om_replay_to(om_session *s,int64_t target,uint64_t generation,int64_t *actual,int *at_end) {
  if(!s || !actual || !at_end || target<0 || target>1440000 || !s->module || s->error)return 0;
  uint64_t deadline=now_ns()+2000000000ull;
  if(!om_recreate(s,generation))return 0;
  s->deadline=deadline; float scratch[2048]; *at_end=0;
  while(s->stats.frames<(uint64_t)target) {
    size_t want=(size_t)((uint64_t)target-s->stats.frames); if(want>1024)want=1024;
    size_t got=0; int result=render_in_phase(s,want,scratch,&got);
    if(result<0)return 0;
    if(result==0) { *at_end=1; break; }
  }
  *actual=(int64_t)s->stats.frames; return check(s) && (!s->borrowed || stable(s));
}
int om_describe(om_session *s, char *type, size_t capacity, int *orders,
                int *patterns, int *channels) {
  if (!s || !s->module || s->error || !type || capacity == 0 || !orders || !patterns ||
      !channels)
    return 0;
  const char *value = openmpt_module_get_metadata(s->module, "type");
  if (!value)
    return fail(s, OM_NATIVE);
  size_t n = strlen(value);
  if (n >= capacity) {
    openmpt_free_string(value);
    return fail(s, OM_LIMIT);
  }
  memcpy(type, value, n + 1);
  openmpt_free_string(value);
  *orders = openmpt_module_get_num_orders(s->module);
  *patterns = openmpt_module_get_num_patterns(s->module);
  *channels = openmpt_module_get_num_channels(s->module);
  return openmpt_module_error_get_last(s->module) == OPENMPT_ERROR_OK;
}
int om_position(om_session *s, int *order, int *row, double *tempo) {
  if (!s || !s->module || s->error || !order || !row || !tempo)
    return 0;
  *order = openmpt_module_get_current_order(s->module);
  *row = openmpt_module_get_current_row(s->module);
  *tempo = openmpt_module_get_current_tempo2(s->module);
  return isfinite(*tempo) &&
         openmpt_module_error_get_last(s->module) == OPENMPT_ERROR_OK;
}
om_error om_last_error(const om_session *s) { return s->error; }
const om_stats *om_get_stats(const om_session *s) { return &s->stats; }
void om_retire(om_session *s, om_stats *out) {
  if (!s)
    return;
  if (s->module)
    openmpt_module_destroy(s->module);
  if (!s->borrowed && s->fd >= 0) {
    if (close(s->fd) != 0) {
      s->stats.close_error = errno;
      if (!s->error)
        s->error = OM_IO;
    }
    s->stats.source_closes++;
  }
  if (out)
    *out = s->stats;
  free(s);
}
void om_close(om_session *s) { om_retire(s, NULL); }
