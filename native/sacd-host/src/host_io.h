/* SPDX-License-Identifier: GPL-3.0-only */
#ifndef SACD_HOST_IO_H
#define SACD_HOST_IO_H
#include "source_lease.h"
#include "sector_geometry.h"
#include "program_table.h"
#include "access_list.h"
#include <libavformat/avformat.h>
struct sacd_host_io {
    struct sacd_source_lease lease;
    struct sacd_geometry geometry;
    struct sacd_extent extents[9];
    unsigned extent_count, metadata_count, area_count, audio_reads;
    unsigned program_ids[2];
    enum sacd_access_status access_status[2];
    struct sacd_program_table areas[2];
    uint64_t cursor;
    AVIOContext *avio;
};
int sacd_host_prepare(struct sacd_host_io *io, int fd, uint64_t start, uint64_t size,
                      const _Atomic uint64_t *generation, uint64_t epoch);
int sacd_host_prepare_borrowed(struct sacd_host_io *io, void *context,
                      int (*read_at)(void *, uint64_t, void *, size_t),
                      enum sacd_io_status (*validate)(void *), uint64_t size,
                      const _Atomic uint64_t *generation, uint64_t epoch);
int sacd_host_enable_audio(struct sacd_host_io *io, unsigned area);
/* Typed selected-program result, independent of libavformat's seek errno. */
enum sacd_access_status sacd_host_seek_admission(const struct sacd_host_io *io,
                                                 unsigned program_id);
/* Pristine candidate compatibility probe only: admit the unmatched full
 * master location after checking that it overlaps no admitted audio range. */
int sacd_host_baseline_master_probe(struct sacd_host_io *io);
void sacd_host_retire(struct sacd_host_io *io);
#endif
