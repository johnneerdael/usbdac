#ifndef USBDAC_USAC_DRC_H
#define USBDAC_USAC_DRC_H
#include <stddef.h>
#include <stdint.h>

typedef struct usac_drc usac_drc;
/* effect is -1..8, target_loudness is -63..0 dB. */
usac_drc *usac_drc_open(unsigned rate, unsigned channels, unsigned frames,
                         int effect, int target_loudness, int loudness_normalization, size_t allocation_budget);
size_t usac_drc_allocation(const usac_drc *drc);
int usac_drc_configure(usac_drc *drc, const uint8_t *const *loudness,
                       const size_t *loudness_sizes, unsigned loudness_count,
                       const uint8_t *const *configs, const size_t *config_sizes,
                       unsigned config_count);
int usac_drc_gain(usac_drc *drc, const uint8_t *gain, size_t size);
int usac_drc_process(usac_drc *drc, const uint8_t *input, size_t bytes,
                     unsigned frames, int config_changed, int crossfade,
                     const uint8_t **output, size_t *output_bytes);
void usac_drc_close(usac_drc *drc);
#ifdef USBDAC_DRC_FRAMED_INPUT
#include "usac_drc_frame.h"
#include "usac_drc_slice.h"
usac_drc_frame_status usac_drc_process_frame(usac_drc *, const usac_drc_frame_input *, usac_drc_frame_output *);
usac_drc_frame_status usac_drc_process_slice(usac_drc *, const usac_drc_slice *, int, usac_drc_frame_output *);
int usac_drc_effective_snapshot(const usac_drc *, usac_drc_effective_status *);
#endif
#endif
