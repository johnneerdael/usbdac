#include "gme_internal.h"
#include "gme_text.h"
#include <cstdio>
#include <cstring>
int main() {
  ug_session session;
  unsigned char hash[32];
  ug_source source{};
  const unsigned char expected[32] = {
      0xba, 0x78, 0x16, 0xbf, 0x8f, 0x01, 0xcf, 0xea, 0x41, 0x41, 0x40,
      0xde, 0x5d, 0xae, 0x22, 0x23, 0xb0, 0x03, 0x61, 0xa3, 0x96, 0x17,
      0x7a, 0x9c, 0xb4, 0x10, 0xff, 0x61, 0xf2, 0x00, 0x15, 0xad};
  auto end = ug_clock::now() + std::chrono::seconds(1);
  if (ug_sha256(reinterpret_cast<const unsigned char *>("abc"), 3, hash,
                &session, &source, end) != UG_OK ||
      std::memcmp(hash, expected, 32))
    return 1;
  if (std::strcmp(ug_status_name(UG_INTERVAL_END), "policy_interval_end"))
    return 2;
  ug_cancel(&session);
  if (ug_render(&session, 1, nullptr, nullptr) != UG_BAD_ARGUMENT)
    return 3;
  uint16_t text[16]{};
  size_t count = 0;
  const char invalid[] = {char(0x9f), char(0xc9), 0};
  if (!ug_text_utf16(invalid, sizeof(invalid), text, 16, &count) ||
      count != 2 || text[0] != 0xfffd || text[1] != 0xfffd)
    return 4;
  const char valid[] = {'A',        char(0xc3), char(0xa9), char(0xf0),
                        char(0x9f), char(0x98), char(0x80), 0};
  if (!ug_text_utf16(valid, sizeof(valid), text, 16, &count) || count != 4 ||
      text[0] != 'A' || text[1] != 0x00e9 || text[2] != 0xd83d ||
      text[3] != 0xde00)
    return 5;
  const char unterminated[] = {'A', 'B'};
  if (ug_text_utf16(unterminated, sizeof(unterminated), text, 16, &count))
    return 6;
  if (ug_text_utf16(valid, sizeof(valid), text, 2, &count))
    return 7;
  const char malformed[] = {char(0xed), char(0xa0), char(0x80),
                            char(0xc0), char(0x80), 0};
  if (!ug_text_utf16(malformed, sizeof(malformed), text, 16, &count) ||
      count != 5)
    return 8;
  for (size_t i = 0; i < count; i++)
    if (text[i] != 0xfffd)
      return 9;
  std::puts("GME bounded identity and status units passed");
  return 0;
}
