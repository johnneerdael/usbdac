/* SPDX-License-Identifier: GPL-3.0-only */
#ifndef SACD_HOST_AREA_INVENTORY_H
#define SACD_HOST_AREA_INVENTORY_H

#include <stddef.h>
#include <stdint.h>

enum sacd_inventory_error {
    SACD_INVENTORY_OK = 0,
    SACD_INVENTORY_SIZE,
    SACD_INVENTORY_UNKNOWN,
    SACD_INVENTORY_DUPLICATE,
    SACD_INVENTORY_OVERLAP,
    SACD_INVENTORY_MISSING,
    SACD_INVENTORY_POINTER,
    SACD_INVENTORY_ACCESS
};

struct sacd_section { uint16_t sector, sectors; };
struct sacd_inventory {
    struct sacd_section text, igl, trl1, trl2, access;
};

/* area is a borrowed complete area TOC, starting at its header sector.
 * Callers must admit and read the declared extent before calling this.
 * No pointers into area are retained; no audio sectors are inspected. */
enum sacd_inventory_error sacd_inventory_area(const uint8_t *area,
                                               size_t bytes,
                                               struct sacd_inventory *out);
const char *sacd_inventory_error_name(enum sacd_inventory_error error);
#endif
