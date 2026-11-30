/* SPDX-License-Identifier: GPL-3.0-only */
#ifndef USB_DAC_TRACKER_PLAIN_H
#define USB_DAC_TRACKER_PLAIN_H
#include <stddef.h>
#include <stdint.h>
typedef enum { TRACKER_PLAIN_UNKNOWN, TRACKER_PLAIN_MOD, TRACKER_PLAIN_XM, TRACKER_PLAIN_IT } tracker_plain_kind;
typedef enum { TRACKER_PLAIN_OK, TRACKER_PLAIN_NOT_CANDIDATE, TRACKER_PLAIN_UNQUALIFIED, TRACKER_PLAIN_CORRUPT, TRACKER_PLAIN_LIMIT } tracker_plain_result;
typedef struct { tracker_plain_kind kind; unsigned tracker_channels, samples, patterns, rows, orders; char title[65]; } tracker_plain_info;
/* General bounded grammar, never a fixture/digest check; decoder is not called. */
tracker_plain_result tracker_plain_inspect(const uint8_t *, size_t, tracker_plain_info *);
#endif
