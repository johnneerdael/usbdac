/* GPL-3.0-only. Stable WAVE-bit to FFmpeg channel identities for this exact slice. */
#ifndef USBDAC_CHANNEL_LAYOUT_WIRE_H
#define USBDAC_CHANNEL_LAYOUT_WIRE_H
#include <stdint.h>
#include <libavutil/channel_layout.h>

_Static_assert(AV_CH_FRONT_LEFT == 0x0001ULL && AV_CH_FRONT_RIGHT == 0x0002ULL &&
               AV_CH_FRONT_CENTER == 0x0004ULL && AV_CH_LOW_FREQUENCY == 0x0008ULL &&
               AV_CH_BACK_LEFT == 0x0010ULL && AV_CH_BACK_RIGHT == 0x0020ULL &&
               AV_CH_SIDE_LEFT == 0x0200ULL && AV_CH_SIDE_RIGHT == 0x0400ULL,
               "FFmpeg speaker identities do not match the admitted WAVE domain");
static inline int usbdac_layout_channels(uint32_t wave_mask) {
    if (wave_mask == 0x003f || wave_mask == 0x060f) return 6;
    if (wave_mask == 0x063f) return 8;
    return 0;
}
#endif
