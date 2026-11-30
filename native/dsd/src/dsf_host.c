/* SPDX-License-Identifier: GPL-3.0-only */
#define _POSIX_C_SOURCE 200809L
#include "dsf_host.h"
#include <errno.h>
#include <fcntl.h>
#include <libavcodec/avcodec.h>
#include <libavformat/avformat.h>
#include <libavutil/channel_layout.h>
#include <libavutil/samplefmt.h>
#include <libavutil/sha.h>
#include <limits.h>
#include <stdlib.h>
#include <string.h>
#include <sys/stat.h>
#include <time.h>
#include <unistd.h>

struct dsf_host {
  int fd;
  dsf_borrowed_source borrowed;
  int has_borrowed, padding_pending;
  struct stat initial;
  int64_t length, cursor;
  dsf_error error;
  dsf_error transient_error;
  atomic_uint_fast64_t *token;
  uint64_t generation, deadline, ops, bytes;
  AVIOContext *io;
  AVFormatContext *format;
  AVCodecContext *codec;
  AVPacket *packet;
  AVFrame *frame;
  dsf_ledger l;
  uint64_t next_group, skip_bytes, header_bytes, padding_bytes;
  uint8_t header_digest[32];
  int first_pending, done, header_active, padding_active, activated;
};
static uint64_t now_ns(void) {
  struct timespec t;
  clock_gettime(CLOCK_MONOTONIC, &t);
  return (uint64_t)t.tv_sec * 1000000000ull + t.tv_nsec;
}
static int fail(dsf_host *h, dsf_error e) {
  if (!h->error)
    h->error = e;
  return 0;
}
static int check(dsf_host *h) {
  if (h->error)
    return 0;
  if (atomic_load(h->token) != h->generation)
    return fail(h, DSF_CANCELLED);
  if (++h->ops > 8192 || h->bytes > 33554432 || now_ns() > h->deadline)
    return fail(h, DSF_LIMIT);
  return 1;
}
static void budget(dsf_host *h, uint64_t ns) {
  h->ops = h->bytes = 0;
  h->deadline = now_ns() + ns;
}
static int stable(dsf_host *h) {
  if (h->has_borrowed) {
    if (!check(h)) return 0;
    dsf_error e = h->borrowed.validate(h->borrowed.opaque);
    if (!check(h)) return 0;
    if (e < DSF_OK || e > DSF_LAYOUT) e = DSF_IO;
    return e == DSF_OK ? 1 : fail(h, e);
  }
  struct stat s;
  if (fstat(h->fd, &s))
    return fail(h, DSF_IO);
#if defined(__APPLE__)
#define MT(x) (x).st_mtimespec
#define CT(x) (x).st_ctimespec
#else
#define MT(x) (x).st_mtim
#define CT(x) (x).st_ctim
#endif
  if (s.st_dev != h->initial.st_dev || s.st_ino != h->initial.st_ino ||
      s.st_size != h->initial.st_size ||
      MT(s).tv_sec != MT(h->initial).tv_sec ||
      MT(s).tv_nsec != MT(h->initial).tv_nsec ||
      CT(s).tv_sec != CT(h->initial).tv_sec ||
      CT(s).tv_nsec != CT(h->initial).tv_nsec)
    return fail(h, DSF_CHANGED);
  return 1;
}
static int read_at(dsf_host *h, int64_t pos, uint8_t *dst, int n) {
  if (!check(h))
    return -1;
  if (pos < 0 || n < 0 || n > 65536 || pos > h->length) {
    fail(h, DSF_INVALID);
    return -1;
  }
  if (n > h->length - pos)
    n = (int)(h->length - pos);
  if (h->header_active && (uint64_t)n > 1048576 - h->header_bytes) {
    fail(h, DSF_LIMIT);
    return -1;
  }
  int done = 0;
  while (done < n) {
    if (!check(h))
      return -1;
    if (h->has_borrowed && !stable(h)) return -1;
    h->l.reads++;
    ssize_t r = h->has_borrowed ? h->borrowed.read_at(h->borrowed.opaque,
                        (uint64_t)pos + done, dst + done, n - done)
                               : pread(h->fd, dst + done, n - done, (off_t)(pos + done));
    if (h->has_borrowed && r < 0) {
      dsf_error e = r >= -(ssize_t)DSF_LAYOUT && r <= -(ssize_t)DSF_INVALID
                        ? (dsf_error)(-(int)r) : DSF_IO;
      if (!check(h) || !stable(h)) return -1;
      fail(h, e);
      return -1;
    }
    if (h->has_borrowed && (!check(h) || !stable(h))) return -1;
    if (r > n - done) { fail(h, DSF_IO); return -1; }
    if (r < 0 && errno == EINTR)
      continue;
    if (r <= 0) {
      fail(h, DSF_IO);
      return -1;
    }
    done += (int)r;
    h->bytes += r;
    h->l.bytes += r;
    if (h->header_active) {
      h->header_bytes += r;
      h->l.header_bytes += r;
      if (h->header_bytes > 1048576) {
        fail(h, DSF_LIMIT);
        return -1;
      }
    }
    if (h->padding_active) {
      h->padding_bytes += r;
      h->l.padding_bytes += r;
    }
    if ((uint64_t)r > h->l.max_read)
      h->l.max_read = r;
  }
  return done;
}
static int io_read(void *opaque, uint8_t *buf, int n) {
  dsf_host *h = opaque;
  if (n > 65536)
    n = 65536;
  if (h->header_active && h->l.payload_start) {
    if (h->cursor >= (int64_t)h->l.payload_start &&
        h->cursor < (int64_t)h->l.payload_end) {
      h->l.header_media_denials++;
      fail(h, DSF_INVALID);
      return AVERROR(EIO);
    }
    if (h->cursor < (int64_t)h->l.payload_start &&
        n > (int64_t)h->l.payload_start - h->cursor)
      n = (int)(h->l.payload_start - h->cursor);
  }
  int64_t start = h->cursor;
  int r = read_at(h, h->cursor, buf, n);
  if (r > 0 && h->header_active && start < (int64_t)h->l.payload_end &&
      start + r > (int64_t)h->l.payload_start) {
    int64_t lo =
        start > (int64_t)h->l.payload_start ? start : h->l.payload_start;
    int64_t hi =
        start + r < (int64_t)h->l.payload_end ? start + r : h->l.payload_end;
    h->l.header_media_bytes += hi - lo;
  }
  if (r < 0)
    return AVERROR(EIO);
  if (!r)
    return AVERROR_EOF;
  h->cursor += r;
  return r;
}
static int64_t io_seek(void *opaque, int64_t off, int whence) {
  dsf_host *h = opaque;
  if (!check(h))
    return AVERROR(EIO);
  if (whence == AVSEEK_SIZE)
    return h->length;
  whence &= ~AVSEEK_FORCE;
  int64_t base = whence == SEEK_SET   ? 0
                 : whence == SEEK_CUR ? h->cursor
                 : whence == SEEK_END ? h->length
                                      : -1;
  if (base < 0 || (off > 0 && base > INT64_MAX - off) ||
      (off < 0 && base < INT64_MIN - off) || base + off < 0 ||
      base + off > h->length) {
    fail(h, DSF_INVALID);
    return AVERROR(EINVAL);
  }
  h->l.seeks++;
  return h->cursor = base + off;
}
static uint32_t u32(const uint8_t *p) {
  return (uint32_t)p[0] | (uint32_t)p[1] << 8 | (uint32_t)p[2] << 16 |
         (uint32_t)p[3] << 24;
}
static uint64_t u64(const uint8_t *p) {
  return (uint64_t)u32(p) | (uint64_t)u32(p + 4) << 32;
}
static int digest_header(dsf_host *h, const uint8_t *bytes,
                         uint8_t digest[32]) {
  struct AVSHA *sha = av_sha_alloc();
  if (!sha)
    return fail(h, DSF_LIMIT);
  int ok = av_sha_init(sha, 256) == 0;
  if (ok) {
    av_sha_update(sha, bytes, 92);
    av_sha_final(sha, digest);
  }
  av_free(sha);
  return ok ? 1 : fail(h, DSF_NATIVE);
}
static int revalidate_header(dsf_host *h) {
  uint8_t header[92], digest[32];
  if (read_at(h, 0, header, 92) != 92 || !digest_header(h, header, digest))
    return 0;
  return memcmp(digest, h->header_digest, 32) == 0 ? 1 : fail(h, DSF_CHANGED);
}
static int admit(dsf_host *h) {
  uint8_t b[92];
  budget(h, 2000000000ull);
  h->header_active = 1;
  if (read_at(h, 0, b, 92) != 92 || !digest_header(h, b, h->header_digest))
    return fail(h, DSF_INVALID);
  if (memcmp(b, "DSD ", 4) || u64(b + 4) != 28 ||
      u64(b + 12) != (uint64_t)h->length || memcmp(b + 28, "fmt ", 4) ||
      u64(b + 32) != 52 || u32(b + 40) != 1 || u32(b + 44) != 0 ||
      memcmp(b + 80, "data", 4))
    return fail(h, DSF_INVALID);
  uint32_t type = u32(b + 48), ch = u32(b + 52), rate = u32(b + 56),
           order = u32(b + 60);
  uint64_t bits = u64(b + 64), data_size = u64(b + 84), tag = u64(b + 20);
  if (!bits || bits > INT64_MAX || type < 1 || type > 7 ||
      ch != (type == 1 ? 1u : type == 2 ? 2u : type == 3 ? 3u :
             type == 4 || type == 5 ? 4u : type == 6 ? 5u : 6u) ||
      (rate != 2822400 && rate != 3072000 && rate != 5644800 && rate != 6144000 &&
       rate != 11289600 && rate != 12288000 && rate != 22579200 && rate != 24576000) ||
      (order != 1 && order != 8) || u32(b + 72) != 4096 || u32(b + 76))
    return fail(h, DSF_INVALID);
  uint64_t v = bits / 8 + !!(bits % 8), groups = v / 4096 + !!(v % 4096);
  if (groups > INT64_MAX / (4096 * ch))
    return fail(h, DSF_LIMIT);
  uint64_t payload = groups * 4096 * ch;
  if (payload > INT64_MAX - 92 || data_size != payload + 12 ||
      92 + payload > (uint64_t)h->length)
    return fail(h, DSF_INVALID);
  uint64_t end = 92 + payload;
  if (!tag) {
    if (end != (uint64_t)h->length)
      return fail(h, DSF_INVALID);
  } else {
    uint8_t id3[10];
    if (h->has_borrowed && tag == end && h->length - (int64_t)tag > 1048576)
      return fail(h, DSF_LIMIT);
    if (tag != end || h->length - (int64_t)tag < 10 ||
        h->length - (int64_t)tag > 1048576 || read_at(h, tag, id3, 10) != 10 ||
        memcmp(id3, "ID3", 3) || (id3[6] | id3[7] | id3[8] | id3[9]) & 0x80)
      return fail(h, DSF_INVALID);
    uint64_t size = ((uint64_t)id3[6] << 21) | ((uint64_t)id3[7] << 14) |
                    ((uint64_t)id3[8] << 7) | id3[9];
    if (size + 10 != (uint64_t)h->length - tag || id3[5] & 0x10)
      return fail(h, DSF_INVALID);
  }
  h->header_active = 0;
  h->l.valid_bits = bits;
  h->l.bit_rate = rate;
  h->l.byte_frames = v;
  h->l.groups = groups;
  h->l.payload_start = 92;
  h->l.payload_end = end;
  h->l.channels = ch;
  h->l.channel_type = type;
  h->l.order = order;
  h->l.final_valid_bits = bits % 8 ? bits % 8 : 8;
  memcpy(h->l.header_sha256, h->header_digest, 32);
  if (h->has_borrowed) { h->padding_pending = 1; return stable(h); }
  h->padding_active = 1;
  uint32_t remain = (uint32_t)(v - (groups - 1) * 4096);
  uint8_t pad[4096];
  for (uint32_t c = 0; c < ch; c++) {
    int n = 4096 - remain;
    int64_t p = 92 + (int64_t)((groups - 1) * 4096 * ch + c * 4096 + remain);
    if (n && read_at(h, p, pad, n) != n)
      return fail(h, DSF_IO);
    for (int i = 0; i < n; i++)
      if (pad[i])
        return fail(h, DSF_INVALID);
  }
  h->padding_active = 0;
  return stable(h);
}
static int validate_borrowed_padding(dsf_host *h) {
  uint64_t remaining = h->l.byte_frames - (h->l.groups - 1) * 4096;
  uint8_t pad[4096];
  h->padding_active = 1;
  for (uint32_t c = 0; c < h->l.channels; ++c) {
    int n = 4096 - (int)remaining;
    int64_t p = 92 + (int64_t)((h->l.groups - 1) * 4096 * h->l.channels + c * 4096 + remaining);
    if (n && read_at(h, p, pad, n) != n) return 0;
    for (int i = 0; i < n; ++i) if (pad[i]) return fail(h, DSF_INVALID);
  }
  h->padding_active = 0;
  h->padding_pending = 0;
  return stable(h);
}
static int channel_layout_ok(dsf_host *h, const AVChannelLayout *layout) {
  AVChannelLayout expected;
  if (h->l.channel_type == 1)
    expected = (AVChannelLayout)AV_CHANNEL_LAYOUT_MONO;
  else if (h->l.channel_type == 2)
    expected = (AVChannelLayout)AV_CHANNEL_LAYOUT_STEREO;
  else if (h->l.channel_type == 3)
    expected = (AVChannelLayout)AV_CHANNEL_LAYOUT_SURROUND;
  else if (h->l.channel_type == 4)
    expected = (AVChannelLayout)AV_CHANNEL_LAYOUT_QUAD;
  else if (h->l.channel_type == 5)
    expected = (AVChannelLayout)AV_CHANNEL_LAYOUT_3POINT1;
  else if (h->l.channel_type == 6)
    expected = (AVChannelLayout)AV_CHANNEL_LAYOUT_5POINT0_BACK;
  else
    expected = (AVChannelLayout)AV_CHANNEL_LAYOUT_5POINT1_BACK;
  return av_channel_layout_compare(layout, &expected) == 0;
}
static int activate(dsf_host *h) {
  if (h->activated) return 1;
  if (!check(h) || !stable(h) || !revalidate_header(h)) return 0;
  if (h->padding_pending && !validate_borrowed_padding(h)) return 0;
  AVCodecParameters *p = h->format->streams[0]->codecpar;
  const AVCodec *codec = avcodec_find_decoder(p->codec_id);
  h->codec = codec ? avcodec_alloc_context3(codec) : NULL;
  if (!h->codec || avcodec_parameters_to_context(h->codec, p) < 0)
    return fail(h, DSF_NATIVE);
  h->codec->request_sample_fmt = AV_SAMPLE_FMT_DSD;
  if (avcodec_open2(h->codec, codec, NULL) < 0 || h->codec->sample_fmt != AV_SAMPLE_FMT_DSD)
    return fail(h, DSF_NATIVE);
  h->packet = av_packet_alloc(); h->frame = av_frame_alloc();
  if (!h->packet || !h->frame) return fail(h, DSF_LIMIT);
  if (!check(h) || !stable(h)) return 0;
  h->activated = 1;
  return 1;
}
static dsf_host *open_impl(const char *path, const dsf_borrowed_source *source,
                           atomic_uint_fast64_t *token, uint64_t generation,
                           dsf_error *error) {
  dsf_host *h = calloc(1, sizeof(*h));
  if (!h) {
    if (error)
      *error = DSF_LIMIT;
    return NULL;
  }
  h->fd = -1;
  h->token = token;
  h->generation = generation;
  if ((!path && !source) || !token || atomic_load(token) != generation) {
    fail(h, DSF_CANCELLED);
    goto bad;
  }
  if (source) {
    if (!source->read_at || !source->validate || source->length > INT64_MAX) {
      fail(h, DSF_INVALID); goto bad;
    }
    h->borrowed = *source; h->has_borrowed = 1; h->length = (int64_t)source->length;
  } else {
    h->fd = open(path, O_RDONLY | O_NONBLOCK | O_CLOEXEC);
    if (h->fd < 0 || fstat(h->fd, &h->initial) || !S_ISREG(h->initial.st_mode) ||
        h->initial.st_size < 0) {
      fail(h, DSF_IO); goto bad;
    }
    h->length = h->initial.st_size;
  }
  if (!admit(h))
    goto bad;
  uint8_t *buffer = av_malloc(4096);
  if (!buffer) {
    fail(h, DSF_LIMIT);
    goto bad;
  }
  h->io = avio_alloc_context(buffer, 4096, 0, h, io_read, NULL, io_seek);
  if (!h->io) {
    av_free(buffer);
    fail(h, DSF_LIMIT);
    goto bad;
  }
  h->format = avformat_alloc_context();
  if (!h->format) {
    fail(h, DSF_LIMIT);
    goto bad;
  }
  h->format->pb = h->io;
  h->format->flags |= AVFMT_FLAG_CUSTOM_IO;
  h->io->direct = 1;
  h->header_active = 1;
  budget(h, 2000000000ull);
  const AVInputFormat *fmt = av_find_input_format("dsf");
  if (!fmt || avformat_open_input(&h->format, NULL, fmt, NULL) < 0 ||
      h->error) {
    fail(h, DSF_NATIVE);
    goto bad;
  }
  h->header_active = 0;
  if (h->format->nb_streams != 1) {
    fail(h, DSF_INVALID);
    goto bad;
  }
  AVCodecParameters *p = h->format->streams[0]->codecpar;
  if (p->extradata_size || p->sample_rate != (int)(h->l.bit_rate / 8) ||
      p->format != AV_SAMPLE_FMT_DSD ||
      p->codec_id != (h->l.order == 1 ? AV_CODEC_ID_DSD_LSBF_PLANAR
                                      : AV_CODEC_ID_DSD_MSBF_PLANAR)) {
    fail(h, DSF_NATIVE);
    goto bad;
  }
  if (!channel_layout_ok(h, &p->ch_layout)) {
    fail(h, DSF_LAYOUT);
    goto bad;
  }
  if (!check(h) || !stable(h) || !revalidate_header(h))
    goto bad;
  if (!source && !activate(h)) goto bad;
  h->first_pending = 1;
  if (error)
    *error = DSF_OK;
  return h;
bad:
  if (error)
    *error = h->error ? h->error : DSF_NATIVE;
  dsf_close(h);
  return NULL;
}
dsf_host *dsf_open(const char *path, atomic_uint_fast64_t *token,
                   uint64_t generation, dsf_error *error) {
  return open_impl(path, NULL, token, generation, error);
}
dsf_host *dsf_open_borrowed(const dsf_borrowed_source *source,
                            atomic_uint_fast64_t *token, uint64_t generation,
                            dsf_error *error) {
  return open_impl(NULL, source, token, generation, error);
}
static int seek_current(dsf_host *h, uint64_t bit) {
  if (!stable(h) || !revalidate_header(h) || !activate(h))
    return 0;
  h->l.first_bit = bit;
  h->l.first_valid_bit = bit % 8;
  h->l.emitted_valid_bits = 0;
  h->l.masked_unused_bits = 0;
  memset(h->l.final_raw_unused, 0, sizeof(h->l.final_raw_unused));
  h->next_group = (bit / 8) / 4096;
  h->skip_bytes = (bit / 8) % 4096;
  h->first_pending = 1;
  h->done = 0;
  av_packet_unref(h->packet);
  av_frame_unref(h->frame);
  avcodec_flush_buffers(h->codec);
  if (avformat_flush(h->format) < 0)
    return fail(h, DSF_NATIVE);
  if (bit == h->l.valid_bits) {
    h->next_group = h->l.groups;
    h->done = 1;
    return 1;
  }
  uint64_t pos = h->l.payload_start + h->next_group * 4096 * h->l.channels;
  if (avio_seek(h->io, pos, SEEK_SET) != (int64_t)pos || !check(h))
    return fail(h, DSF_NATIVE);
  return 1;
}
int dsf_activate_worker(dsf_host *h, uint64_t generation, uint64_t bit) {
  if (!h || h->error || !h->has_borrowed || h->activated ||
      bit > h->l.valid_bits || generation < h->generation) return 0;
  h->transient_error = DSF_OK;
  uint_fast64_t old = h->generation;
  if (!atomic_compare_exchange_strong(h->token, &old, generation))
    return fail(h, DSF_CANCELLED);
  h->generation = generation;
  budget(h, 2000000000ull);
  return seek_current(h, bit);
}
int dsf_seek(dsf_host *h, uint64_t bit, uint64_t generation) {
  if (h && h->has_borrowed && !h->activated && !h->error) {
    h->transient_error = DSF_NOT_ACTIVATED;
    return 0;
  }
  if (!h || h->error || bit > h->l.valid_bits || generation <= h->generation)
    return 0;
  uint_fast64_t old = h->generation;
  if (!atomic_compare_exchange_strong(h->token, &old, generation))
    return fail(h, DSF_CANCELLED);
  h->generation = generation;
  budget(h, 1000000000ull);
  return seek_current(h, bit);
}
int dsf_next(dsf_host *h, const uint8_t **data, int *count) {
  if (!h || !data || !count || h->error)
    return -1;
  *data = NULL; *count = 0;
  if (h->has_borrowed && !h->activated) {
    h->transient_error = DSF_NOT_ACTIVATED;
    return -1;
  }
  h->transient_error = DSF_OK;
  budget(h, 1000000000ull);
  if (!check(h))
    return -1;
  if (!activate(h)) return -1;
  if (h->done || h->next_group == h->l.groups) {
    if (!stable(h) ||
        h->l.emitted_valid_bits != h->l.valid_bits - h->l.first_bit)
      return fail(h, DSF_INVALID), -1;
    if (!h->done) {
      int r = av_read_frame(h->format, h->packet);
      if (r != AVERROR_EOF || h->error)
        return fail(h, DSF_INVALID), -1;
      if (avcodec_send_packet(h->codec, NULL) < 0)
        return fail(h, DSF_NATIVE), -1;
      r = avcodec_receive_frame(h->codec, h->frame);
      if (r != AVERROR_EOF)
        return fail(h, DSF_NATIVE), -1;
    }
    h->done = 1;
    return 0;
  }
  uint64_t g = h->next_group, expected = h->l.byte_frames - g * 4096;
  if (expected > 4096)
    expected = 4096;
  uint64_t pos = h->l.payload_start + g * 4096 * h->l.channels;
  av_packet_unref(h->packet);
  av_frame_unref(h->frame);
  int r = av_read_frame(h->format, h->packet);
  if (r < 0 || !check(h) ||
      h->packet->size != (int)(expected * h->l.channels) ||
      h->packet->pos != (int64_t)pos || h->packet->pts != (int64_t)(g * 4096) ||
      h->packet->duration != (int64_t)expected)
    return fail(h, DSF_NATIVE), -1;
  h->l.last_packet_pos = h->packet->pos;
  h->l.last_packet_pts = h->packet->pts;
  h->l.last_packet_duration = h->packet->duration;
  h->l.packet_count++;
  if (avcodec_send_packet(h->codec, h->packet) < 0 || !check(h) ||
      avcodec_receive_frame(h->codec, h->frame) < 0 || !check(h))
    return fail(h, DSF_NATIVE), -1;
  AVFrame *f = h->frame;
  if (f->format != AV_SAMPLE_FMT_DSD || f->nb_samples != (int)expected ||
      f->sample_rate != (int)(h->l.bit_rate / 8) ||
      !channel_layout_ok(h, &f->ch_layout) || !f->data[0] ||
      f->linesize[0] < (int)(expected * h->l.channels) ||
      av_frame_make_writable(f) < 0)
    return fail(h, DSF_NATIVE), -1;
  h->l.frame_count++;
  size_t channels = h->l.channels;
  uint64_t skip = h->first_pending ? h->skip_bytes : 0;
  if (skip >= expected)
    return fail(h, DSF_INVALID), -1;
  uint8_t *out = f->data[0] + skip * channels;
  uint64_t frames = expected - skip;
  uint64_t valid = frames * 8;
  if (h->first_pending && h->l.first_valid_bit) {
    uint8_t mask = (uint8_t)(0xffu >> h->l.first_valid_bit);
    for (size_t c = 0; c < channels; c++)
      out[c] &= mask;
    valid -= h->l.first_valid_bit;
  }
  if (g + 1 == h->l.groups && h->l.final_valid_bits < 8) {
    uint8_t mask = (uint8_t)(0xffu << (8 - h->l.final_valid_bits));
    for (size_t c = 0; c < channels; c++) {
      uint8_t *p = out + (frames - 1) * channels + c;
      h->l.final_raw_unused[c] = *p & (uint8_t)~mask;
      *p &= mask;
    }
    valid -= 8 - h->l.final_valid_bits;
    h->l.masked_unused_bits = (8 - h->l.final_valid_bits) * channels;
  }
  if (!check(h) || !stable(h) ||
      valid > h->l.valid_bits - h->l.first_bit - h->l.emitted_valid_bits)
    return fail(h, DSF_INVALID), -1;
  h->l.emitted_valid_bits += valid;
  h->first_pending = 0;
  h->next_group++;
  *data = out;
  *count = (int)(frames * channels);
  if ((uint64_t)*count > h->l.max_output)
    h->l.max_output = *count;
  return 1;
}
const dsf_ledger *dsf_get_ledger(const dsf_host *h) { return &h->l; }
int dsf_is_activated(const dsf_host *h) { return h && h->activated; }
dsf_error dsf_get_error(const dsf_host *h) { return h->error ? h->error : h->transient_error; }
void dsf_close(dsf_host *h) {
  if (!h)
    return;
  av_frame_free(&h->frame);
  av_packet_free(&h->packet);
  avcodec_free_context(&h->codec);
  avformat_close_input(&h->format);
  if (h->io) {
    av_freep(&h->io->buffer);
    avio_context_free(&h->io);
  }
  if (h->fd >= 0)
    close(h->fd);
  free(h);
}
