#include "gme_text.h"

int ug_text_utf16(const char *input, size_t input_capacity, uint16_t *output,
                  size_t output_capacity, size_t *units) {
  if (!input || !output || !units)
    return 0;
  *units = 0;
  size_t length = 0;
  while (length < input_capacity && input[length])
    ++length;
  if (length == input_capacity)
    return 0;
  size_t at = 0;
  while (at < length) {
    const auto *bytes = reinterpret_cast<const unsigned char *>(input);
    unsigned c = bytes[at], code = 0xfffd, count = 1;
    auto continuation = [&](size_t i) {
      return i < length && (bytes[i] & 0xc0) == 0x80;
    };
    if (c < 0x80)
      code = c;
    else if (c >= 0xc2 && c <= 0xdf && continuation(at + 1)) {
      code = ((c & 0x1f) << 6) | (bytes[at + 1] & 0x3f);
      count = 2;
    } else if (c >= 0xe0 && c <= 0xef && continuation(at + 1) &&
               continuation(at + 2) && (c != 0xe0 || bytes[at + 1] >= 0xa0) &&
               (c != 0xed || bytes[at + 1] < 0xa0)) {
      code =
          ((c & 15) << 12) | ((bytes[at + 1] & 63) << 6) | (bytes[at + 2] & 63);
      count = 3;
    } else if (c >= 0xf0 && c <= 0xf4 && continuation(at + 1) &&
               continuation(at + 2) && continuation(at + 3) &&
               (c != 0xf0 || bytes[at + 1] >= 0x90) &&
               (c != 0xf4 || bytes[at + 1] <= 0x8f)) {
      code = ((c & 7) << 18) | ((bytes[at + 1] & 63) << 12) |
             ((bytes[at + 2] & 63) << 6) | (bytes[at + 3] & 63);
      count = 4;
    }
    size_t needed = code > 0xffff ? 2 : 1;
    if (needed > output_capacity - *units)
      return 0;
    if (needed == 1)
      output[(*units)++] = static_cast<uint16_t>(code);
    else {
      code -= 0x10000;
      output[(*units)++] = static_cast<uint16_t>(0xd800 + (code >> 10));
      output[(*units)++] = static_cast<uint16_t>(0xdc00 + (code & 0x3ff));
    }
    at += count;
  }
  return 1;
}
