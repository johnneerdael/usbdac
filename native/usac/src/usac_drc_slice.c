/* Private same-call copy of the patched decoder's bounded metadata view. */
#include "usac_drc_slice.h"
#include <string.h>
extern int usbdac_xaac_slice_metadata(void *, int, int *, int *, const unsigned char **, int *,
                                       const unsigned char **, int *, const unsigned char **, int *, int *, int *, int *);
int usac_drc_slice_capture(void *decoder, uint64_t access_unit, uint64_t sequence,
                           unsigned slice, int preroll, usac_drc_slice *out) {
    if (!decoder || !out || slice > 3 || (preroll != 0 && preroll != 1)) return 0;
    const unsigned char *config = NULL, *loudness = NULL, *gain = NULL;
    int state = 0, element = -1, cn = 0, ln = 0, gn = 0, rate = 0, channels = 0, layout = 0;
    if (usbdac_xaac_slice_metadata(decoder, (int)slice, &state, &element, &config, &cn,
                                   &loudness, &ln, &gain, &gn, &rate, &channels, &layout) ||
        element < 0 || state < 1 || state > 2 || cn <= 0 || cn > USAC_DRC_CONFIG_LIMIT ||
        ln <= 0 || ln > USAC_DRC_CONFIG_LIMIT || gn < 0 || gn > USAC_DRC_GAIN_LIMIT ||
        rate < 1 || rate > 96000 || channels < 1 || channels > 2 || layout != channels ||
        !config || !loudness || (state == 2 && (!gain || !gn)) || (state == 1 && gn)) return 0;
    memset(out, 0, sizeof(*out));
    out->access_unit = access_unit; out->sequence = sequence; out->slice = slice;
    out->preroll = preroll; out->element = element;
    out->sample_rate = (unsigned)rate; out->channels = (unsigned)channels; out->channel_layout = (unsigned)layout;
    out->gain_state = state == 2 ? USAC_DRC_GAIN_PRESENT : USAC_DRC_GAIN_ABSENT;
    out->config_bytes = (size_t)cn; out->loudness_bytes = (size_t)ln; out->gain_bytes = (size_t)gn;
    memcpy(out->config, config, out->config_bytes); memcpy(out->loudness, loudness, out->loudness_bytes);
    if (gn) memcpy(out->gain, gain, out->gain_bytes);
    return 1;
}
