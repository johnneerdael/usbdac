/* SPDX-License-Identifier: GPL-3.0-only */
#ifndef SACD_HOST_ACCESS_LIST_H
#define SACD_HOST_ACCESS_LIST_H
#include "program_table.h"
enum sacd_access_status { SACD_ACCESS_OK, SACD_ACCESS_MISSING, SACD_ACCESS_INVALID, SACD_ACCESS_EOF };
struct sacd_access_list { unsigned step, count; const uint8_t *entries; };
/* Returned entries are borrowed from the caller's immutable TOC buffer. */
enum sacd_access_status sacd_access_list_read(const uint8_t *area, size_t bytes,
    const struct sacd_inventory *inventory, const struct sacd_program_table *program,
    struct sacd_access_list *out);
/* Select the indexed interval start, never an interpolated position after the
 * requested frame. The caller must decode and clip and enforce seek budgets. */
enum sacd_access_status sacd_access_seek(const struct sacd_program_table *program,
    const struct sacd_access_list *index, uint64_t local_byte_frame,
    uint32_t *lsn, unsigned *target_frame, unsigned *clip_bytes);
#endif
