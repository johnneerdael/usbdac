/* GPL-3.0-only. */
#ifndef USBDAC_PCM_NORMALIZE_H
#define USBDAC_PCM_NORMALIZE_H
#include <stdint.h>
#include <stddef.h>
#include <string.h>

/* S16 is already MSB-aligned to its source valid bits; widen its container, not the source twice. */
static inline int normalize_s16_s32(const uint8_t *const *planes, int frames, int channels,
    int input_bytes, int planar, uint8_t *out, size_t capacity) {
    if (!planes || !out || frames <= 0 || channels < 1 || channels > 8 || (input_bytes != 2 && input_bytes != 4)) return -1;
    if ((size_t)frames > SIZE_MAX / ((size_t)channels * 4)) return -1;
    size_t needed = (size_t)frames * (size_t)channels * 4;
    if (needed > capacity || !planes[0]) return -1;
    if (planar) for (int channel = 0; channel < channels; channel++) if (!planes[channel]) return -1;
    size_t at = 0;
    for (int frame = 0; frame < frames; frame++) for (int channel = 0; channel < channels; channel++) {
        const uint8_t *sample = planar ? planes[channel] + (size_t)frame * input_bytes :
            planes[0] + ((size_t)frame * channels + channel) * input_bytes;
        uint32_t word;
        if (input_bytes == 2) { uint16_t value; memcpy(&value, sample, 2); word = (uint32_t)value << 16; }
        else memcpy(&word, sample, 4);
        for (int b = 0; b < 4; b++) out[at++] = (uint8_t)(word >> (8 * b));
    }
    return 0;
}
#endif
