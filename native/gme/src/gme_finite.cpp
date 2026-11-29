#include "gme_internal.h"
#include <cstring>
namespace {
thread_local char detail[1025] = {};
}
void ug_error_set(const char *text) {
  size_t n = 0;
  if (text)
    while (n < sizeof(detail) - 1 && text[n])
      ++n;
  if (n)
    std::memcpy(detail, text, n);
  detail[n] = 0;
}
const char *ug_error_detail(void) { return detail; }
bool ug_deadline(ug_clock::time_point deadline) {
  return ug_clock::now() >= deadline;
}
const char *ug_status_name(ug_status status) {
  static const char *const names[] = {"ok",
                                      "policy_interval_end",
                                      "source_io",
                                      "source_changed",
                                      "unsupported_profile",
                                      "invalid_subsong",
                                      "corrupt_data",
                                      "resource_limit",
                                      "cancelled",
                                      "seek_unavailable",
                                      "render_failure",
                                      "retirement_failed",
                                      "invalid_argument"};
  unsigned n = static_cast<unsigned>(status);
  return n < sizeof(names) / sizeof(names[0]) ? names[n] : "invalid_status";
}
