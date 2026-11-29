/* SPDX-License-Identifier: GPL-3.0-only */
#ifndef USB_DAC_WAVPACK_INVENTORY_H
#define USB_DAC_WAVPACK_INVENTORY_H
#include "wavpack_host_io.h"
#include <stddef.h>
typedef struct { int64_t offset, start; uint32_t size, frames, flags; } wh_group;
typedef struct { wh_group *groups; size_t count, capacity; int64_t total; } wh_inventory;
/* Initial profile admits one audio stream per group, contiguous known totals,
   and no nonaudio blocks or tags. A refusal does not imply corrupt media. */
int wh_inventory_build(wh_lease *, wh_inventory *, size_t max_headers);
int wh_inventory_build_dsd(wh_lease *, wh_inventory *, size_t max_headers);
int wh_inventory_pair(wh_owner *, const wh_inventory *, const wh_inventory *);
void wh_inventory_free(wh_inventory *);
#endif
