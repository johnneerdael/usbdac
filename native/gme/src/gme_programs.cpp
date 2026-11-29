#include "gme_internal.h"
#include <algorithm>
#include <cstring>
#include <gme/gme.h>

namespace {
ug_status copy(char *dst, size_t capacity, const char *src) {
  if (!src) {
    dst[0] = 0;
    return UG_OK;
  }
  size_t n = 0;
  while (n < capacity && src[n])
    n++;
  if (n == capacity)
    return UG_LIMIT;
  std::memcpy(dst, src, n);
  dst[n] = 0;
  return UG_OK;
}
void gme_field(const char *source, size_t limit, char result[256]) {
  size_t size = 0;
  while (size < limit && source[size])
    size++;
  size_t begin = 0;
  while (begin < size && static_cast<unsigned char>(source[begin]) <= 32)
    begin++;
  size_t end = std::min<size_t>(size, begin + 255);
  while (end > begin && static_cast<unsigned char>(source[end - 1]) <= 32)
    end--;
  size_t length = end - begin;
  std::memcpy(result, source + begin, length);
  result[length] = 0;
  if (!std::strcmp(result, "?") || !std::strcmp(result, "<?>") ||
      !std::strcmp(result, "< ? >"))
    result[0] = 0;
}
} // namespace
gme_type_t ug_expected_type(uint32_t profile) {
  switch (profile) {
  case UG_PROFILE_VGM_PSG: return gme_vgm_type;
  case UG_PROFILE_VGM_YM2612: return gme_vgm_type;
  case UG_PROFILE_NSF1: return gme_nsf_type;
  case UG_PROFILE_NSFE: return gme_nsfe_type;
  case UG_PROFILE_SPC: return gme_spc_type;
  case UG_PROFILE_GBS: return gme_gbs_type;
  case UG_PROFILE_HES: return gme_hes_type;
  case UG_PROFILE_AY: return gme_ay_type;
  case UG_PROFILE_KSS: return gme_kss_type;
  case UG_PROFILE_SAP: return gme_sap_type;
  default: return nullptr;
  }
}
ug_status ug_read_program_metadata(ug_session *s, Music_Emu *emu,
                                   uint32_t logical, ug_info *out) {
  if (logical >= s->logical_to_physical.size())
    return UG_INVALID_PROGRAM;
  gme_info_t *track = nullptr;
  const char *error = gme_track_info(emu, &track, static_cast<int>(logical));
  if (error || !track) {
    ug_error_set(error);
    if (track)
      gme_free_info(track);
    return UG_CORRUPT;
  }
  const ug_physical_program &physical =
      s->physical[s->logical_to_physical[logical]];
  ug_status status = UG_OK;
  char expected_label[256];
  gme_field(physical.label.c_str(), physical.label.size(), expected_label);
  if (physical.has_label &&
      std::strcmp(expected_label, track->song ? track->song : ""))
    status = UG_CORRUPT;
  if (physical.has_time &&
      track->length != (physical.time_ms > 0 ? physical.time_ms : -1))
    status = UG_CORRUPT;
  const char *actual[] = {track->game, track->author, track->copyright,
                          track->dumper};
  if (s->table.profile == UG_PROFILE_NSF1) {
    for (size_t i = 0; i < 3; i++) {
      char expected[256];
      gme_field(
          reinterpret_cast<const char *>(s->table.nsf_header_fields + i * 32),
          32, expected);
      if (std::strcmp(expected, actual[i] ? actual[i] : ""))
        status = UG_CORRUPT;
    }
  } else if (s->table.profile == UG_PROFILE_NSFE) {
    for (size_t i = 0; i < s->table.auth_count; i++) {
      char expected[256];
      gme_field(s->table.source_auth[i], 255, expected);
      if (std::strcmp(expected, actual[i] ? actual[i] : ""))
        status = UG_CORRUPT;
    }
  }
  ug_info next = *out;
  next.length_ms = track->length;
  next.intro_ms = track->intro_length;
  next.loop_ms = track->loop_length;
  next.estimated_play_ms = track->play_length;
  if (status == UG_OK)
    status = copy(next.system, sizeof(next.system), track->system);
  if (status == UG_OK) {
    if (s->table.profile == UG_PROFILE_NSFE && s->table.auth_count < 1)
      next.game[0] = 0;
    else
      status = copy(next.game, sizeof(next.game), track->game);
  }
  if (status == UG_OK)
    status = copy(next.song, sizeof(next.song), track->song);
  if (status == UG_OK) {
    if (s->table.profile == UG_PROFILE_NSFE && s->table.auth_count < 2)
      next.author[0] = 0;
    else
      status = copy(next.author, sizeof(next.author), track->author);
  }
  if (status == UG_OK) {
    if (s->table.profile == UG_PROFILE_NSFE && s->table.auth_count < 3)
      next.copyright[0] = 0;
    else
      status = copy(next.copyright, sizeof(next.copyright), track->copyright);
  }
  if (status == UG_OK)
    status = copy(next.comment, sizeof(next.comment), track->comment);
  if (status == UG_OK) {
    if (s->table.profile == UG_PROFILE_NSFE && s->table.auth_count < 4)
      next.dumper[0] = 0;
    else
      status = copy(next.dumper, sizeof(next.dumper), track->dumper);
  }
  gme_free_info(track);
  if (status == UG_OK)
    *out = next;
  else if (status == UG_CORRUPT)
    ug_error_set("source program metadata does not match GME logical track");
  return status;
}
ug_status ug_crosscheck_programs(ug_session *s, Music_Emu *emu,
                                 const ug_source *source,
                                 ug_clock::time_point deadline) {
  gme_type_t expected = ug_expected_type(s->table.profile);
  if (!expected || gme_type(emu) != expected)
    return UG_CORRUPT;
  if (s->logical_to_physical.empty()) {
    int count = gme_track_count(emu);
    if (count < 1 || count > 256 || s->table.default_physical >= static_cast<uint32_t>(count))
      return UG_UNSUPPORTED;
    s->table.physical_count = s->table.logical_count = static_cast<uint32_t>(count);
    s->physical.resize(count);
    for (int i = 0; i < count; ++i)
      s->logical_to_physical.push_back(static_cast<uint8_t>(i));
    ug_status status = ug_sha256(s->logical_to_physical.data(), s->logical_to_physical.size(),
                                 s->table.map_sha256, s, source, deadline);
    if (status != UG_OK) return status;
  }
  if (
      gme_track_count(emu) != static_cast<int>(s->logical_to_physical.size()))
    return UG_CORRUPT;
  ug_info scratch = s->info;
  for (uint32_t i = 0; i < s->logical_to_physical.size(); i++) {
    if (s->cancelled.load() ||
        (source->cancelled && source->cancelled(source->context)))
      return UG_CANCELLED;
    if (ug_deadline(deadline))
      return UG_LIMIT;
    ug_status status = ug_read_program_metadata(s, emu, i, &scratch);
    if (status != UG_OK)
      return status;
    const char *warning = gme_warning(emu);
    if (warning) {
      ug_error_set(warning);
      return UG_CORRUPT;
    }
  }
  return UG_OK;
}
ug_status ug_programs(const ug_session *s, ug_program_table *out) {
  if (!s || !out)
    return UG_BAD_ARGUMENT;
  if (s->cancelled.load())
    return UG_CANCELLED;
  *out = s->table;
  return UG_OK;
}
ug_status ug_program(const ug_session *s, uint32_t logical,
                     ug_program_info *out) {
  if (!s || !out)
    return UG_BAD_ARGUMENT;
  if (s->cancelled.load())
    return UG_CANCELLED;
  if (logical >= s->logical_to_physical.size())
    return UG_INVALID_PROGRAM;
  const uint32_t index = s->logical_to_physical[logical];
  const auto &p = s->physical[index];
  *out = {};
  out->logical = logical;
  out->physical = index;
  out->default_physical = s->table.default_physical;
  out->source_time_ms = p.time_ms;
  out->has_label = p.has_label;
  out->has_time = p.has_time;
  std::memcpy(out->label, p.label.c_str(), p.label.size() + 1);
  return UG_OK;
}
