/* SPDX-License-Identifier: GPL-3.0-only */
#ifndef SACD_HOST_SECTOR_GEOMETRY_H
#define SACD_HOST_SECTOR_GEOMETRY_H
#include "source_lease.h"
struct sacd_geometry { unsigned sector_size, payload_offset; };
/* Probe only the two fixed master locations; no pathname reopen or scan. */
int sacd_geometry_probe(struct sacd_source_lease *lease, struct sacd_geometry *out);
int sacd_sector_read(struct sacd_source_lease *lease, const struct sacd_geometry *g,
                     uint64_t lsn, uint8_t payload[2048],
                     const struct sacd_extent *allowed, size_t allowed_count);
#endif
