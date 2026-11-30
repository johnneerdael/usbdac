#ifndef USBDAC_USAC_SESSION_H
#define USBDAC_USAC_SESSION_H

#include <stddef.h>
#include <stdint.h>

#ifdef __cplusplus
extern "C" {
#endif

typedef struct usac_session usac_session;
typedef struct usac_settings {
    int drc_enabled;
    int drc_effect;
    int target_loudness;
    int loudness_normalization;
    const uint8_t *drc_config, *drc_loudness;
    size_t drc_config_bytes, drc_loudness_bytes;
} usac_settings;
typedef enum usac_status {
    USAC_OK, USAC_NEED_INPUT, USAC_FINISHED, USAC_UNSUPPORTED,
    USAC_INVALID, USAC_LIMIT, USAC_DECODER_ERROR
} usac_status;

typedef struct usac_output {
    const int32_t *samples;
    size_t frames;
    unsigned sample_rate;
    unsigned channels;
    unsigned preroll_slices;
    size_t preroll_frames;
    int initialized;
    int drc_applied;
    int drc_effect, drc_target_loudness, drc_normalization;
    int drc_selected_count, drc_selected[3], drc_downmix[3];
    float drc_boost, drc_compress, drc_loudness_gain;
} usac_output;

/* One owner serializes calls. Input is the admitted ASC followed by original
 * access units. Returned MSB-aligned 24-bit values remain valid until the next
 * call. The caller retains any unconsumed input and owns container trimming. */
usac_status usac_open(const usac_settings *settings, usac_session **out);
size_t usac_input_capacity(const usac_session *session);
/* Reserve transient JNI copies under the same session allocation ceiling. */
int usac_reserve_temporary(usac_session *session, size_t bytes);
void usac_release_temporary(usac_session *session, size_t bytes);
usac_status usac_feed(usac_session *session, const uint8_t *input, size_t bytes,
                      int input_over, size_t *consumed, usac_output *output);
void usac_close(usac_session *session);

#ifdef __cplusplus
}
#endif
#endif
