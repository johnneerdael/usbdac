/* SPDX-License-Identifier: GPL-3.0-only */
#include "access_list.h"
#include <string.h>
static unsigned be16(const uint8_t *p) { return ((unsigned)p[0] << 8) | p[1]; }
static uint32_t be24(const uint8_t *p)
{ return ((uint32_t)p[0] << 16) | ((uint32_t)p[1] << 8) | p[2]; }
enum sacd_access_status sacd_access_list_read(const uint8_t *area, size_t bytes,
    const struct sacd_inventory *inventory, const struct sacd_program_table *program,
    struct sacd_access_list *out)
{
    const uint8_t *p;
    unsigned count, step, i;
    uint32_t previous = 0;
    size_t size;
    if (!area || !inventory || !program || !out) return SACD_ACCESS_INVALID;
    if (!inventory->access.sector) return SACD_ACCESS_MISSING;
    if ((size_t)inventory->access.sector * 2048 > bytes ||
        (size_t)inventory->access.sectors * 2048 > bytes - (size_t)inventory->access.sector * 2048)
        return SACD_ACCESS_INVALID;
    p = area + (size_t)inventory->access.sector * 2048;
    size = (size_t)inventory->access.sectors * 2048;
    if (size < 16 || memcmp(p, "SACD_ACC", 8)) return SACD_ACCESS_INVALID;
    count = be16(p + 8); step = p[10];
    if (!step || !count || !program->end_frame || count != (program->end_frame - 1) / step + 1 ||
        count > (size - 16) / 5) return SACD_ACCESS_INVALID;
    for (i = 0; i < count; ++i) {
        const uint8_t *entry = p + 16 + 5 * i;
        uint32_t lsn = be24(entry + 2);
        if (lsn < program->audio_start_lsn || lsn > program->audio_end_lsn ||
            (i && lsn < previous)) return SACD_ACCESS_INVALID;
        previous = lsn;
    }
    out->step = step; out->count = count; out->entries = p + 16;
    return SACD_ACCESS_OK;
}
enum sacd_access_status sacd_access_seek(const struct sacd_program_table *program,
    const struct sacd_access_list *index, uint64_t local_byte_frame,
    uint32_t *lsn, unsigned *target_frame, unsigned *clip_bytes)
{
    uint64_t local_frame = local_byte_frame / SACD_HOST_FRAME_BYTES;
    uint64_t frame;
    unsigned entry;
    if (!program || !lsn || !target_frame || !clip_bytes ||
        program->first_frame >= program->end_frame) return SACD_ACCESS_INVALID;
    if (local_byte_frame == (uint64_t)(program->end_frame - program->first_frame) * SACD_HOST_FRAME_BYTES)
        return SACD_ACCESS_EOF;
    if (local_frame >= program->end_frame - program->first_frame) return SACD_ACCESS_INVALID;
    if (!index || !index->entries || !index->step) return SACD_ACCESS_MISSING;
    frame = program->first_frame + local_frame;
    entry = (unsigned)(frame / index->step);
    if (entry >= index->count) return SACD_ACCESS_INVALID;
    *lsn = be24(index->entries + 5 * entry + 2);
    if (*lsn < program->audio_start_lsn || *lsn > program->audio_end_lsn)
        return SACD_ACCESS_INVALID;
    *target_frame = (unsigned)frame;
    *clip_bytes = (unsigned)(local_byte_frame % SACD_HOST_FRAME_BYTES);
    return SACD_ACCESS_OK;
}
