/* SPDX-License-Identifier: GPL-3.0-only */
#ifndef USB_DAC_TRACKER_INVENTORY_H
#define USB_DAC_TRACKER_INVENTORY_H
#include <stddef.h>
#include <stdint.h>
typedef struct {
  int kind;
  unsigned channels, orders, patterns, rows, samples;
  unsigned char sample[2][32];
} tracker_inventory;
/* Only the documented starter control schema is admitted; no extensions. */
int tracker_inspect(const unsigned char *, size_t, tracker_inventory *);
#endif
