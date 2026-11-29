/* SPDX-License-Identifier: GPL-3.0-only */
#ifndef SACD_HOST_PROGRAM_TABLE_H
#define SACD_HOST_PROGRAM_TABLE_H
#include "area_inventory.h"

enum { SACD_HOST_MAX_TRACKS = 255, SACD_HOST_FRAME_BYTES = 4704 };
struct sacd_track {
    unsigned ordinal;
    unsigned start_frame, length_frames, end_frame;
    uint32_t start_lsn, length_sectors;
    uint8_t isrc[12];
};
struct sacd_program_table {
    unsigned channels, topology_raw, frame_format, first_frame, end_frame, track_count;
    uint32_t audio_start_lsn, audio_end_lsn;
    struct sacd_track tracks[SACD_HOST_MAX_TRACKS];
};
/* Decode one admitted TOC without retaining pointers or allocating memory.
 * Overlapping, empty, or out-of-program tracks are refused. Gaps remain gaps. */
int sacd_program_table_read(const uint8_t *area, size_t bytes,
                            const struct sacd_inventory *inventory,
                            struct sacd_program_table *out);
#endif
