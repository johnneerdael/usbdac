/* SPDX-License-Identifier: GPL-3.0-only
 * Authored metadata-only controls. No audio or decoder qualification. */
#include "area_inventory.h"
#include "program_table.h"
#include "access_list.h"
#include <stdint.h>
#include <stdio.h>
#include <stdlib.h>
#include <string.h>

enum { S = 2048, N = 8 };
static void signature(uint8_t *a, unsigned sector, const char *s)
{ memcpy(a + sector * S, s, 8); }
static int expect(const char *name, enum sacd_inventory_error got,
                  enum sacd_inventory_error wanted)
{
    if (got == wanted) return 0;
    fprintf(stderr, "%s: got %s, expected %s\n", name,
            sacd_inventory_error_name(got), sacd_inventory_error_name(wanted));
    return 1;
}
int main(void)
{
    uint8_t *a = calloc(N, S);
    struct sacd_inventory v;
    struct sacd_program_table table;
    int failed = 0;
    if (!a) return 2;
    memcpy(a, "TWOCHTOC", 8); a[0x0b] = N; a[0x14] = 4;
    a[0x15] = 0; a[0x20] = 2; a[0x42] = 6; a[0x45] = 2;
    a[0x4a] = 2; a[0x4b] = 0x22; a[0x4e] = 2; a[0x4f] = 0x30;
    a[0x81] = 1;
    signature(a, 1, "SACDTTxt"); signature(a, 2, "SACD_IGL");
    signature(a, 4, "SACDTRL1"); signature(a, 5, "SACDTRL2");
    a[4*S + 8 + 2] = 2; a[4*S + 8 + 3] = 0x22;
    a[4*S + 12 + 2] = 2; a[4*S + 12 + 3] = 0x27;
    a[4*S + 8 + 4*255 + 3] = 5;
    a[4*S + 8 + 4*255 + 4 + 3] = 5;
    a[5*S + 8 + 4 + 2] = 2;
    a[5*S + 8 + 4*255 + 2] = 2;
    a[5*S + 8 + 4*255 + 4 + 2] = 4;
    memcpy(a + 2*S + 8, "XXPYS2600001XXPYS2600002", 24);
    failed |= expect("legal_reordered", sacd_inventory_area(a, N*S, &v), SACD_INVENTORY_OK);
    if (sacd_program_table_read(a, N*S, &v, &table) || table.track_count != 2 ||
        table.tracks[1].start_frame != 2 || table.tracks[1].length_frames != 4 ||
        memcmp(table.tracks[1].isrc, "XXPYS2600002", 12)) {
        fprintf(stderr, "program_local_tracks: failed\n"); failed = 1;
    }
    {
        struct sacd_access_list absent;
        if (sacd_access_list_read(a, N*S, &v, &table, &absent) != SACD_ACCESS_MISSING) {
            fprintf(stderr, "no_index_refusal: failed\n"); failed = 1;
        }
    }
    {
        enum { FULL = 37 };
        uint8_t *b = calloc(FULL, S);
        struct sacd_access_list index;
        uint32_t lsn;
        unsigned frame, clip;
        if (!b) { free(a); return 2; }
        memcpy(b, a, S); b[0x0b] = FULL;
        memcpy(b + S, a + 2*S, 2*S);
        memcpy(b + 3*S, a + 4*S, 2*S);
        signature(b, 5, "SACD_ACC"); b[5*S + 9] = 6; b[5*S + 10] = 1;
        for (unsigned i = 0; i < 6; ++i) {
            b[5*S + 16 + 5*i + 3] = 2;
            b[5*S + 16 + 5*i + 4] = (uint8_t)(0x22 + i);
        }
        if (sacd_inventory_area(b, FULL*S, &v) != SACD_INVENTORY_OK ||
            v.access.sectors != 32 || sacd_program_table_read(b, FULL*S, &v, &table) ||
            sacd_access_list_read(b, FULL*S, &v, &table, &index) != SACD_ACCESS_OK ||
            sacd_access_seek(&table, &index, 4705, &lsn, &frame, &clip) != SACD_ACCESS_OK ||
            lsn != 547 || frame != 1 || clip != 1) {
            fprintf(stderr, "full_access_metadata_control: failed\n"); failed = 1;
        }
        b[5*S + 16 + 3] = 0;
        if (sacd_access_list_read(b, FULL*S, &v, &table, &index) != SACD_ACCESS_INVALID) {
            fprintf(stderr, "index_outside_selected_area: failed\n"); failed = 1;
        }
        free(b);
    }
    signature(a, 6, "SACDTRL2");
    failed |= expect("duplicate", sacd_inventory_area(a, N*S, &v), SACD_INVENTORY_DUPLICATE);
    memset(a + 6*S, 0, S);
    a[1*S + 8] = 0xff; a[1*S + 9] = 0xff;
    failed |= expect("text_pointer_overrun", sacd_inventory_area(a, N*S, &v), SACD_INVENTORY_POINTER);
    a[1*S + 8] = 0; a[1*S + 9] = 0;
    a[6*S] = 0x55;
    failed |= expect("unknown_sector", sacd_inventory_area(a, N*S, &v), SACD_INVENTORY_UNKNOWN);
    a[6*S] = 0;
#if SIZE_MAX > UINT32_MAX
    failed |= expect("size_before_narrowing", sacd_inventory_area(a,
        ((size_t)UINT32_MAX + 2) * S, &v), SACD_INVENTORY_SIZE);
#endif
    memset(a + 2*S, 0, 6*S);
    signature(a, 3, "SACD_IGL"); signature(a, 5, "SACDTRL1");
    signature(a, 6, "SACDTRL2");
    a[2*S + 40] = 0x55;
    failed |= expect("unknown_text_continuation", sacd_inventory_area(a, N*S, &v), SACD_INVENTORY_POINTER);
    free(a);
    return failed ? 1 : 0;
}
