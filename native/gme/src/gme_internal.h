#ifndef USBDAC_GME_INTERNAL_H
#define USBDAC_GME_INTERNAL_H
#include "gme_session.h"
#include <gme/gme.h>
#include <atomic>
#include <chrono>
#include <string>
#include <vector>
struct Music_Emu;
struct ug_physical_program {
  std::string label;
  int32_t time_ms = -1;
  bool has_label = false;
  bool has_time = false;
};
struct ug_session {
  std::atomic<bool> cancelled{false};
  std::vector<unsigned char> image;
  Music_Emu *emu = nullptr;
  ug_info info{};
  std::vector<int16_t> pending;
  size_t pending_offset = 0;
  size_t offered = 0;
  bool ready = false;
  uint64_t prepared_interval = 0;
  bool configuration_open = false;
  ug_end_policy policy = UG_FIXED_INTERVAL;
  ug_end_reason end_reason = UG_END_NONE;
  bool observed_end = false;
  uint64_t observation_start = 0, observation_end = 0;
  bool cached_endpoint = false, cached_endpoint_ack = false;
  uint64_t cache_endpoint = 0, cache_observation_start = 0, cache_observation_end = 0;
  ug_end_reason cache_reason = UG_END_NONE;
  ug_program_table table{};
  std::vector<ug_physical_program> physical;
  std::vector<uint8_t> logical_to_physical;
};
using ug_clock = std::chrono::steady_clock;
ug_status ug_load_input(const ug_source *, ug_session *);
ug_status ug_parse_nsf_profile(ug_session *, const ug_source *,
                               ug_clock::time_point);
ug_status ug_crosscheck_programs(ug_session *, Music_Emu *, const ug_source *,
                                 ug_clock::time_point);
ug_status ug_read_program_metadata(ug_session *, Music_Emu *, uint32_t,
                                   ug_info *);
ug_status ug_open_track(ug_session *, uint32_t);
gme_type_t ug_expected_type(uint32_t profile);
bool ug_deadline(ug_clock::time_point deadline);
void ug_error_set(const char *text);
ug_status ug_sha256(const unsigned char *, size_t, unsigned char out[32],
                    ug_session *, const ug_source *, ug_clock::time_point);
#endif
