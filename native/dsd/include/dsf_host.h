/* SPDX-License-Identifier: GPL-3.0-only */
#ifndef USB_DAC_DSF_HOST_H
#define USB_DAC_DSF_HOST_H
#include <stdatomic.h>
#include <stdint.h>
#include <stdio.h>

typedef enum {
  DSF_OK,
  DSF_INVALID,
  DSF_IO,
  DSF_CHANGED,
  DSF_CANCELLED,
  DSF_LIMIT,
  DSF_NATIVE,
  DSF_LAYOUT,
  DSF_NOT_ACTIVATED
} dsf_error;
typedef struct {
  uint64_t valid_bits, bit_rate, byte_frames, groups, payload_start,
      payload_end;
  uint32_t channels, channel_type, order, first_valid_bit, final_valid_bits;
  uint64_t first_bit, emitted_valid_bits, packet_count, frame_count;
  int64_t last_packet_pos, last_packet_pts, last_packet_duration;
  uint64_t reads, seeks, bytes, max_read, max_output, masked_unused_bits;
  uint64_t header_bytes, padding_bytes, header_media_bytes,
      header_media_denials;
  uint8_t header_sha256[32];
  unsigned final_raw_unused[6];
} dsf_ledger;
typedef struct dsf_host dsf_host;
/* The caller retains the one source owner through dsf_close. read_at returns
   positive byte count or negative dsf_error; validate returns DSF_OK or a
   typed error. No callback closes or transfers the owner. */
typedef struct {
  void *opaque;
  int (*read_at)(void *opaque, uint64_t offset, uint8_t *dst, int count);
  dsf_error (*validate)(void *opaque);
  uint64_t length;
} dsf_borrowed_source;
/* Caller owns the generation token until close; increment to cancel. Sole
   worker opens, seeks and decodes. Callbacks never close the owned descriptor.
 */
dsf_host *dsf_open(const char *path, atomic_uint_fast64_t *token,
                   uint64_t generation, dsf_error *error);
/* Typed DSF 1..6 lanes, supported converter bit rates. Admission opens no codec and reads no
   media. First worker seek/next activates the codec after validating padding. */
dsf_host *dsf_open_borrowed(const dsf_borrowed_source *source,
                            atomic_uint_fast64_t *token, uint64_t generation,
                            dsf_error *error);
/* Activate on the admitted worker epoch, including initial queued seek. */
int dsf_activate_worker(dsf_host *, uint64_t generation, uint64_t first_bit);
int dsf_seek(dsf_host *, uint64_t target, uint64_t generation);
int dsf_is_activated(const dsf_host *);
/* Borrowed packed MSB-first bytes; count is interleaved bytes. Ledger describes
   initial valid-bit offset and final mask. Return 1 data, 0 verified EOS, -1
   error. */
int dsf_next(dsf_host *, const uint8_t **data, int *count);
const dsf_ledger *dsf_get_ledger(const dsf_host *);
dsf_error dsf_get_error(const dsf_host *);
void dsf_close(dsf_host *);
#endif
