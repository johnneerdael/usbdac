/* SPDX-License-Identifier: GPL-3.0-only */
#include "sector_geometry.h"
#include <string.h>

int sacd_sector_read(struct sacd_source_lease *lease, const struct sacd_geometry *g,
                     uint64_t lsn, uint8_t payload[2048],
                     const struct sacd_extent *allowed, size_t count)
{
    uint64_t offset;
    if (!lease || !g || !payload ||
        !((g->sector_size == 2048 && g->payload_offset == 0) ||
          (g->sector_size == 2064 && g->payload_offset == 12)) ||
        lsn > (UINT64_MAX - g->payload_offset) / g->sector_size ||
        lsn >= lease->grant_size / g->sector_size) return -1;
    offset = lsn * g->sector_size + g->payload_offset;
    return sacd_source_read(lease, offset, payload, 2048, allowed, count);
}

int sacd_geometry_probe(struct sacd_source_lease *lease, struct sacd_geometry *out)
{
    const struct sacd_geometry candidates[] = {{2048, 0}, {2064, 12}};
    uint8_t id[8];
    unsigned matches = 0;
    struct sacd_geometry found = {0};
    if (!lease || !out) return -1;
    for (size_t i = 0; i < sizeof(candidates) / sizeof(candidates[0]); ++i) {
        uint64_t offset = 510u * candidates[i].sector_size + candidates[i].payload_offset;
        struct sacd_extent allowed = {offset, offset + sizeof(id)};
        /* A short file cannot contain that candidate and is not an IO error. */
        if (offset > lease->grant_size || sizeof(id) > lease->grant_size - offset) continue;
        if (sacd_source_read(lease, offset, id, sizeof(id), &allowed, 1)) return -1;
        if (!memcmp(id, "SACDMTOC", 8)) { found = candidates[i]; ++matches; }
    }
    if (matches != 1) return -1;
    *out = found;
    return 0;
}
