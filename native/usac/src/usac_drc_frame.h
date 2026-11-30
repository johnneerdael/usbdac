#ifndef USBDAC_USAC_DRC_FRAME_H
#define USBDAC_USAC_DRC_FRAME_H
#include <stddef.h>
#include <stdint.h>

typedef enum { USAC_DRC_GAIN_PRESENT, USAC_DRC_GAIN_ABSENT, USAC_DRC_GAIN_UNAVAILABLE } usac_drc_gain_state;
typedef enum { USAC_DRC_FRAME_OK, USAC_DRC_FRAME_UNSUPPORTED, USAC_DRC_FRAME_FAILED } usac_drc_frame_status;
typedef struct {
    void *object;
    uint8_t *input, *output;
    size_t input_capacity, output_capacity;
    unsigned rate, channels, nominal_frames;
    uint64_t next_sequence;
    int have_gain_history, failed;
} usac_drc_frame_owner;
typedef struct {
    uint64_t sequence;
    usac_drc_gain_state gain_state;
    const uint8_t *gain, *pcm;
    size_t gain_bytes, pcm_bytes;
    unsigned frames;
    int configuration_changed, crossfade;
} usac_drc_frame_input;
typedef struct {
    const uint8_t *pcm;
    size_t pcm_bytes;
    unsigned frames, channels, rate;
    size_t consumed_gain_bits;
} usac_drc_frame_output;
typedef struct {
    unsigned rate, input_channels, output_channels, pcm_bits, nominal_frames;
    int configured_effect, configured_target_loudness, configured_normalization;
    int limiter, downmix, delay_frames;
    int selected_count, selected_drc[3], selected_downmix[3];
    float boost, compress, applied_loudness_gain;
} usac_drc_effective_status;
int usac_drc_frame_status_snapshot(const usac_drc_frame_owner *, usac_drc_effective_status *);
/* Caller must initialize the pinned object and bind actual owned memory slots.
 * Each transaction is single-owner and any error permanently fails the owner. */
usac_drc_frame_status usac_drc_frame(usac_drc_frame_owner *, const usac_drc_frame_input *, usac_drc_frame_output *);
#endif
