/* SPDX-License-Identifier: GPL-3.0-only */
#include "area_inventory.h"

#include <string.h>

enum { SECTOR = 2048, MAX_TOC = 64, MAX_TEXT = 32 };

static unsigned be16(const uint8_t *p) { return ((unsigned)p[0] << 8) | p[1]; }
static int zero_sector(const uint8_t *p)
{
    size_t i;
    for (i = 0; i < SECTOR; ++i)
        if (p[i]) return 0;
    return 1;
}

static struct sacd_section *header(struct sacd_inventory *v, const uint8_t *p)
{
    if (!memcmp(p, "SACDTTxt", 8)) return &v->text;
    if (!memcmp(p, "SACD_IGL", 8)) return &v->igl;
    if (!memcmp(p, "SACDTRL1", 8)) return &v->trl1;
    if (!memcmp(p, "SACDTRL2", 8)) return &v->trl2;
    if (!memcmp(p, "SACD_ACC", 8)) return &v->access;
    return NULL;
}

/* The admitted text form is a pointer table followed by counted, padded
 * track items. Every nonzero byte must belong to that structure. Unknown
 * continuations are refused, including apparently plausible text sectors. */
static int validate_text(const uint8_t *p, size_t size, unsigned tracks)
{
    uint8_t used[MAX_TEXT * SECTOR] = {0};
    size_t table_end = 8 + 2 * (size_t)tracks;
    unsigned i, j;
    if (table_end > size) return -1;
    memset(used, 1, table_end);
    for (i = 0; i < tracks; ++i) {
        size_t pos = be16(p + 8 + 2 * i), start;
        unsigned items;
        if (!pos) continue;
        if (pos < table_end || pos > size - 4) return -1;
        start = pos;
        items = p[pos];
        pos += 4;
        for (j = 0; j < items; ++j) {
            size_t text_start;
            if (pos > size - 3) return -1;
            pos += 2;
            text_start = pos;
            while (pos < size && p[pos] && pos - text_start < 4096) ++pos;
            if (pos - text_start == 4096 && pos < size && p[pos]) return -1;
            if (pos == size) return -1;
            ++pos;
            if (j + 1 < items)
                while (pos < size && !p[pos]) ++pos;
        }
        while (start < pos) {
            if (used[start]) return -1;
            used[start++] = 1;
        }
    }
    for (size_t n = 0; n < size; ++n)
        if (!used[n] && p[n]) return -1;
    return 0;
}

enum sacd_inventory_error sacd_inventory_area(const uint8_t *area,
                                               size_t bytes,
                                               struct sacd_inventory *out)
{
    struct sacd_inventory v = {0};
    uint8_t claimed[MAX_TOC] = {0};
    unsigned count, i, j, text_end;
    if (!area || !out || bytes < SECTOR || bytes % SECTOR)
        return SACD_INVENTORY_SIZE;
    if (bytes / SECTOR > MAX_TOC) return SACD_INVENTORY_SIZE;
    count = (unsigned)(bytes / SECTOR);
    if (count != be16(area + 0x0a) || count < 2)
        return SACD_INVENTORY_SIZE;
    if (memcmp(area, "TWOCHTOC", 8) && memcmp(area, "MULCHTOC", 8))
        return SACD_INVENTORY_SIZE;

    /* Identify all sector-aligned signatures before claiming any extent.
     * A section-looking continuation is ambiguous and rejected below. */
    for (i = 1; i < count; ++i) {
        const uint8_t *p = area + (size_t)i * SECTOR;
        struct sacd_section *section = header(&v, p);
        if (!section) continue;
        if (section->sector) return SACD_INVENTORY_DUPLICATE;
        section->sector = (uint16_t)i;
        if (section == &v.igl) section->sectors = 2;
        else if (section == &v.access) {
            unsigned entries = be16(p + 8);
            if (!entries || !p[10]) return SACD_INVENTORY_ACCESS;
            if (16u + 5u * entries > 32u * SECTOR) return SACD_INVENTORY_ACCESS;
            section->sectors = 32;
        } else section->sectors = 1;
    }
    if (!v.igl.sector || !v.trl1.sector || !v.trl2.sector) return SACD_INVENTORY_MISSING;

    if (v.text.sector) {
        text_end = count;
        const struct sacd_section *others[] = {&v.igl, &v.trl1, &v.trl2, &v.access};
        for (i = 0; i < sizeof(others) / sizeof(others[0]); ++i)
            if (others[i]->sector > v.text.sector && others[i]->sector < text_end)
                text_end = others[i]->sector;
        v.text.sectors = (uint16_t)(text_end - v.text.sector);
        if (v.text.sectors > MAX_TEXT) return SACD_INVENTORY_SIZE;
        if (validate_text(area + (size_t)v.text.sector * SECTOR,
                          (size_t)v.text.sectors * SECTOR, area[0x45]))
            return SACD_INVENTORY_POINTER;
    }
    const struct sacd_section *sections[] = {&v.text, &v.igl, &v.trl1, &v.trl2, &v.access};
    for (i = 0; i < sizeof(sections) / sizeof(sections[0]); ++i) {
        const struct sacd_section *s = sections[i];
        if (!s->sector) continue;
        if ((unsigned)s->sector + s->sectors > count) return SACD_INVENTORY_SIZE;
        for (j = s->sector; j < (unsigned)s->sector + s->sectors; ++j) {
            if (claimed[j] || (j != s->sector && header(&v, area + (size_t)j * SECTOR)))
                return SACD_INVENTORY_OVERLAP;
            claimed[j] = 1;
        }
    }
    for (i = 1; i < count; ++i)
        if (!claimed[i] && !zero_sector(area + (size_t)i * SECTOR))
            return SACD_INVENTORY_UNKNOWN;
    *out = v;
    return SACD_INVENTORY_OK;
}

const char *sacd_inventory_error_name(enum sacd_inventory_error error)
{
    static const char *const names[] = {"ok", "size", "unknown_section", "duplicate_section",
        "overlapping_section", "missing_section", "invalid_pointer", "invalid_access_list"};
    return (unsigned)error < sizeof(names) / sizeof(names[0]) ? names[error] : "unknown_error";
}
