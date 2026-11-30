/* Task-specific exact-integer regression; no codec output is used as the expected oracle. */
#include <assert.h>
#include <stdint.h>
#include <string.h>
#include "pcm_normalize.h"
int main(void) {
    const int16_t left[] = {-32768, -1, 1, 32767, 123};
    const int16_t right[] = {32767, 1, -1, -32768, 456};
    const uint8_t *planes[] = {(const uint8_t *)left, (const uint8_t *)right};
    uint8_t out[32] = {0};
    const uint8_t expected[] = {
        0,0,0,128, 0,0,255,127, 0,0,255,255, 0,0,1,0,
        0,0,1,0, 0,0,255,255, 0,0,255,127, 0,0,0,128
    };
    assert(normalize_s16_s32(planes, 4, 2, 2, 1, out, sizeof(out)) == 0);
    assert(memcmp(out, expected, sizeof(out)) == 0);
    const uint32_t packed[] = {0x01000001, 0x01000002};
    const uint8_t *interleaved[] = {(const uint8_t *)packed};
    const uint8_t exact[] = {1,0,0,1,2,0,0,1};
    assert(normalize_s16_s32(interleaved, 1, 2, 4, 0, out, sizeof(out)) == 0);
    assert(memcmp(out, exact, sizeof(exact)) == 0);
    assert(normalize_s16_s32(interleaved, 1, 2, 4, 0, out, 7) < 0);
    const uint32_t six[6][3] = {
        {0x80000000u, 0x01000001u, 0xdeadbeefu}, {0x7fffffffu, 0x01000002u, 0xdeadbeefu},
        {1u, 0xffffffffu, 0xdeadbeefu}, {0xffffffffu, 1u, 0xdeadbeefu},
        {0x11223344u, 0x88776655u, 0xdeadbeefu}, {0x55667788u, 0x44332211u, 0xdeadbeefu}
    };
    const uint8_t *six_planes[6];
    uint8_t mapped[48];
    for (int channel = 0; channel < 6; channel++) six_planes[channel] = (const uint8_t *)six[channel];
    assert(normalize_s16_s32(six_planes, 2, 6, 4, 1, mapped, sizeof(mapped)) == 0);
    for (int frame = 0; frame < 2; frame++) for (int channel = 0; channel < 6; channel++) {
        uint32_t expected_word = six[channel][frame];
        for (int byte = 0; byte < 4; byte++) assert(mapped[(frame * 6 + channel) * 4 + byte] == (uint8_t)(expected_word >> (byte * 8)));
    }
    six_planes[5] = NULL;
    assert(normalize_s16_s32(six_planes, 2, 6, 4, 1, mapped, sizeof(mapped)) < 0);
    const uint32_t eight[8] = {0x80000000u, 0x7fffffffu, 1u, 0xffffffffu, 0x01000001u, 0x01000002u, 0x12345678u, 0x87654321u};
    const uint8_t *eight_planes[8]; uint8_t eight_out[32];
    for (int channel = 0; channel < 8; channel++) eight_planes[channel] = (const uint8_t *)&eight[channel];
    assert(normalize_s16_s32(eight_planes, 1, 8, 4, 1, eight_out, sizeof(eight_out)) == 0);
    for (int channel = 0; channel < 8; channel++) for (int byte = 0; byte < 4; byte++)
        assert(eight_out[channel * 4 + byte] == (uint8_t)(eight[channel] >> (byte * 8)));
    eight_planes[7] = NULL;
    assert(normalize_s16_s32(eight_planes, 1, 8, 4, 1, eight_out, sizeof(eight_out)) < 0);
    return 0;
}
