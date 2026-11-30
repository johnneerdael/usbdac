/* GPL-3.0-only. Header index evidence is captured before any packet parsing. */
#ifndef USBDAC_FLAC_SEEK_POLICY_H
#define USBDAC_FLAC_SEEK_POLICY_H
#include <stdint.h>
static inline int prefer_bounded_flac_rewind(int container, int header_index_entries,
    int64_t length, int64_t target_us, int64_t max_bytes, int64_t max_preroll_us) {
    return container == 1 && header_index_entries == 0 && length >= 0 && length <= max_bytes &&
        target_us >= 0 && target_us <= max_preroll_us;
}
#endif
