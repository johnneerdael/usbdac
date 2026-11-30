/* SPDX-License-Identifier: GPL-3.0-only */
#include "program_table.h"
#include <string.h>

static uint32_t be32(const uint8_t *p)
{
    return ((uint32_t)p[0] << 24) | ((uint32_t)p[1] << 16) |
           ((uint32_t)p[2] << 8) | p[3];
}
static int frame_code(const uint8_t *p, unsigned *out)
{
    if (p[1] >= 60 || p[2] >= 75) return -1;
    *out = ((unsigned)p[0] * 60 + p[1]) * 75 + p[2];
    return 0;
}
int sacd_program_table_read(const uint8_t *area, size_t bytes,
                            const struct sacd_inventory *inventory,
                            struct sacd_program_table *out)
{
    struct sacd_program_table v = {0};
    const uint8_t *tracks, *track_lsns, *igl;
    unsigned i, previous_end = 0;
    if (!area || !inventory || !out || bytes < 2048 ||
        !inventory->trl1.sector || !inventory->trl2.sector || !inventory->igl.sector ||
        ((size_t)inventory->trl1.sector + 1) * 2048 > bytes ||
        ((size_t)inventory->trl2.sector + 1) * 2048 > bytes ||
        ((size_t)inventory->igl.sector + 2) * 2048 > bytes)
        return -1;
    tracks = area + (size_t)inventory->trl2.sector * 2048;
    track_lsns = area + (size_t)inventory->trl1.sector * 2048;
    igl = area + (size_t)inventory->igl.sector * 2048;
    if (memcmp(tracks, "SACDTRL2", 8) || memcmp(track_lsns, "SACDTRL1", 8) ||
        memcmp(igl, "SACD_IGL", 8)) return -1;
    v.channels = area[0x20];
    v.topology_raw = area[0x21];
    v.frame_format = area[0x15] & 15;
    v.track_count = area[0x45];
    v.audio_start_lsn = be32(area + 0x48);
    v.audio_end_lsn = be32(area + 0x4c);
    if (area[0x14] != 4 || !v.track_count || v.audio_start_lsn > v.audio_end_lsn ||
        (v.channels != 2 && v.channels != 5 && v.channels != 6) ||
        (v.frame_format != 0 && v.frame_format != 2 && v.frame_format != 3) ||
        (v.frame_format && v.channels != 2) || frame_code(area + 0x40, &v.end_frame))
        return -1;
    for (i = 0; i < v.track_count; ++i) {
        struct sacd_track *t = &v.tracks[i];
        t->start_lsn = be32(track_lsns + 8 + 4 * i);
        t->length_sectors = be32(track_lsns + 8 + 4 * SACD_HOST_MAX_TRACKS + 4 * i);
        if (frame_code(tracks + 8 + 4 * i, &t->start_frame) ||
            frame_code(tracks + 8 + 4 * SACD_HOST_MAX_TRACKS + 4 * i, &t->length_frames) ||
            !t->length_frames || t->start_frame >= v.end_frame ||
            t->length_frames > v.end_frame - t->start_frame ||
            (i && t->start_frame < previous_end) || !t->length_sectors ||
            t->start_lsn < v.audio_start_lsn || t->start_lsn > v.audio_end_lsn ||
            (uint64_t)t->length_sectors > (uint64_t)v.audio_end_lsn - t->start_lsn + 1 ||
            (i && t->start_lsn < (uint64_t)v.tracks[i-1].start_lsn + v.tracks[i-1].length_sectors))
            return -1;
        t->ordinal = i + 1;
        t->end_frame = t->start_frame + t->length_frames;
        memcpy(t->isrc, igl + 8 + 12 * i, sizeof(t->isrc));
        previous_end = t->end_frame;
    }
    v.first_frame = v.tracks[0].start_frame;
    *out = v;
    return 0;
}
