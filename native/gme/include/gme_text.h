#ifndef USBDAC_GME_TEXT_H
#define USBDAC_GME_TEXT_H
#include <stddef.h>
#include <stdint.h>
#ifdef __cplusplus
extern "C" {
#endif
/* Decode a bounded NUL-terminated UTF-8 byte string. Invalid bytes become
 * U+FFFD; valid supplementary characters become UTF-16 surrogate pairs.
 * Returns zero if input is unterminated or output capacity is insufficient. */
int ug_text_utf16(const char *input, size_t input_capacity, uint16_t *output,
                  size_t output_capacity, size_t *units);
#ifdef __cplusplus
}
#endif
#endif
