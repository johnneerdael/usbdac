#ifndef USBDAC_USAC_DRC_SLICE_H
#define USBDAC_USAC_DRC_SLICE_H
#include <stddef.h>
#include <stdint.h>
#include "usac_drc_frame.h"
enum { USAC_DRC_CONFIG_LIMIT = 768, USAC_DRC_GAIN_LIMIT = 2304 };
typedef struct {
    uint64_t access_unit, sequence;
    unsigned slice, sample_rate, channels, frames, channel_layout;
    int preroll, element, config_changed, crossfade;
    usac_drc_gain_state gain_state;
    size_t gain_bytes, config_bytes, loudness_bytes, pcm_bytes;
    uint8_t gain[USAC_DRC_GAIN_LIMIT];
    uint8_t config[USAC_DRC_CONFIG_LIMIT];
    uint8_t loudness[USAC_DRC_CONFIG_LIMIT];
    /* Owned packed PCM must be supplied by the caller with the exact extent;
     * none of the decoder's stateful pointers survive this transaction. */
    uint8_t *pcm;
} usac_drc_slice;
/* Capture a single slice before the decoder's output-length getter advances
 * its cursor. Extent is independently bounded by the patched producer. */
int usac_drc_slice_capture(void *decoder, uint64_t access_unit, uint64_t sequence,
                           unsigned slice, int preroll, usac_drc_slice *out);
#endif
