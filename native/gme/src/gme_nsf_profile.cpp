#include "gme_internal.h"
#include <algorithm>
#include <cstring>
#include <utility>

namespace {
uint16_t le16(const unsigned char *p) {
  return uint16_t(p[0]) | uint16_t(p[1]) << 8;
}
uint32_t le32(const unsigned char *p) {
  return uint32_t(p[0]) | uint32_t(p[1]) << 8 | uint32_t(p[2]) << 16 |
         uint32_t(p[3]) << 24;
}
bool zero(const unsigned char *p, size_t n) {
  for (size_t i = 0; i < n; i++)
    if (p[i])
      return false;
  return true;
}
bool mapped(uint16_t load, uint16_t init, uint16_t play, size_t n) {
  return load >= 0x8000 && n > 0 && n <= 32768 &&
         uint32_t(load) + n <= 0x10000 && init >= load && play >= load &&
         uint32_t(init) < uint32_t(load) + n &&
         uint32_t(play) < uint32_t(load) + n;
}
ug_status strings(const unsigned char *p, size_t n, size_t max_count,
                  std::vector<std::string> &out, size_t &total) {
  size_t at = 0;
  while (at < n) {
    if (out.size() >= max_count)
      return UG_CORRUPT;
    size_t begin = at;
    while (at < n && p[at]) {
      if (p[at] > 0x7e || p[at] < 0x20)
        return UG_UNSUPPORTED;
      at++;
    }
    if (at == n)
      return UG_CORRUPT;
    size_t len = at - begin;
    if (len > 16384 || total > 1048576 - len)
      return UG_LIMIT;
    total += len;
    out.emplace_back(reinterpret_cast<const char *>(p + begin), len);
    at++;
  }
  return UG_OK;
}
ug_status finish(ug_session *s, const ug_source *source,
                 ug_clock::time_point deadline) {
  if (s->logical_to_physical.empty() || s->logical_to_physical.size() > 4096)
    return UG_LIMIT;
  s->table.logical_count = static_cast<uint32_t>(s->logical_to_physical.size());
  s->table.physical_count = static_cast<uint32_t>(s->physical.size());
  return ug_sha256(s->logical_to_physical.data(), s->logical_to_physical.size(),
                   s->table.map_sha256, s, source, deadline);
}
} // namespace

ug_status ug_parse_nsf_profile(ug_session *s, const ug_source *source,
                               ug_clock::time_point deadline) {
  const auto &v = s->image;
  if (v.size() >= 5 && std::memcmp(v.data(), "NESM\x1a", 5) == 0) {
    if (v.size() < 128)
      return UG_CORRUPT;
    if (v[5] != 1 || v[0x7a] != 0 || v[0x7b] != 0 ||
        !zero(v.data() + 0x70, 8) || !zero(v.data() + 0x7c, 4))
      return UG_UNSUPPORTED;
    if ((le16(v.data() + 0x6e) != 0 && le16(v.data() + 0x6e) != 0x411a) ||
        (le16(v.data() + 0x78) != 0 && le16(v.data() + 0x78) != 0x4e20))
      return UG_UNSUPPORTED;
    if (!v[6] || !v[7] || v[7] > v[6])
      return UG_CORRUPT;
    if (v.size() - 128 > 32768)
      return UG_LIMIT;
    if (!mapped(le16(v.data() + 8), le16(v.data() + 10), le16(v.data() + 12),
                v.size() - 128))
      return UG_CORRUPT;
    for (size_t field = 0; field < 3; field++) {
      for (size_t i = 0; i < 32 && v[14 + field * 32 + i]; i++) {
        if (v[14 + field * 32 + i] > 0x7e)
          return UG_UNSUPPORTED;
      }
    }
    s->table.profile = UG_PROFILE_NSF1;
    s->table.default_physical = v[7] - 1;
    std::memcpy(s->table.nsf_header_fields, v.data() + 0x0e, 96);
    s->physical.resize(v[6]);
    for (unsigned i = 0; i < v[6]; i++)
      s->logical_to_physical.push_back(static_cast<uint8_t>(i));
    return finish(s, source, deadline);
  }
  if (v.size() < 4 || std::memcmp(v.data(), "NSFE", 4) != 0)
    return UG_UNSUPPORTED;
  if (v.size() > 1048576)
    return UG_LIMIT;
  s->table.profile = UG_PROFILE_NSFE;
  bool info = false, data = false, end = false, bank = false, plst = false,
       time = false, labels = false, auth = false;
  uint16_t load = 0, init = 0, play = 0;
  size_t payload = 0, metadata = 0, at = 4, chunks = 0;
  std::vector<uint8_t> playlist;
  std::vector<std::string> label_values, auth_values;
  std::vector<int32_t> times;
  while (at < v.size()) {
    if (++chunks > 64)
      return UG_LIMIT;
    if (s->cancelled.load() ||
        (source->cancelled && source->cancelled(source->context)))
      return UG_CANCELLED;
    if (ug_deadline(deadline))
      return UG_LIMIT;
    if (v.size() - at < 8)
      return UG_CORRUPT;
    uint32_t n = le32(v.data() + at);
    const unsigned char *tag = v.data() + at + 4;
    at += 8;
    if (n > v.size() - at)
      return UG_CORRUPT;
    const unsigned char *p = v.data() + at;
    at += n;
    if (std::memcmp(tag, "INFO", 4) == 0) {
      if (info || data || n < 10 || n > 16)
        return UG_CORRUPT;
      if (p[6] || p[7] || !zero(p + 10, n - 10))
        return UG_UNSUPPORTED;
      if (!p[8] || p[9] >= p[8])
        return UG_CORRUPT;
      load = le16(p);
      init = le16(p + 2);
      play = le16(p + 4);
      s->physical.resize(p[8]);
      s->table.default_physical = p[9];
      info = true;
    } else if (std::memcmp(tag, "DATA", 4) == 0) {
      if (!info || data || n == 0)
        return UG_CORRUPT;
      if (n > 32768)
        return UG_LIMIT;
      payload = n;
      data = true;
    } else if (std::memcmp(tag, "NEND", 4) == 0) {
      if (!info || !data || end || n != 0 || at != v.size())
        return UG_CORRUPT;
      end = true;
      break;
    } else {
      if (!info)
        return UG_CORRUPT;
      if (std::memcmp(tag, "BANK", 4) == 0) {
        if (bank || data || n > 8)
          return UG_CORRUPT;
        if (!zero(p, n))
          return UG_UNSUPPORTED;
        bank = true;
      } else if (std::memcmp(tag, "plst", 4) == 0) {
        if (plst || !n || n > 4096)
          return n > 4096 ? UG_LIMIT : UG_CORRUPT;
        playlist.assign(p, p + n);
        plst = true;
      } else if (std::memcmp(tag, "time", 4) == 0) {
        if (time || n != s->physical.size() * 4)
          return UG_CORRUPT;
        for (size_t i = 0; i < n; i += 4) {
          uint32_t raw = le32(p + i);
          if (raw != UINT32_MAX && raw > 600000)
            return UG_UNSUPPORTED;
          times.push_back(raw == UINT32_MAX ? -1 : static_cast<int32_t>(raw));
        }
        time = true;
      } else if (std::memcmp(tag, "tlbl", 4) == 0) {
        if (labels)
          return UG_CORRUPT;
        ug_status status =
            strings(p, n, s->physical.size(), label_values, metadata);
        if (status != UG_OK)
          return status;
        if (label_values.size() != s->physical.size())
          return UG_CORRUPT;
        labels = true;
      } else if (std::memcmp(tag, "auth", 4) == 0) {
        if (auth)
          return UG_CORRUPT;
        ug_status status = strings(p, n, 4, auth_values, metadata);
        if (status != UG_OK)
          return status;
        auth = true;
      } else {
        return UG_UNSUPPORTED;
      }
    }
  }
  if (!info || !data || !end || !mapped(load, init, play, payload))
    return UG_CORRUPT;
  for (size_t i = 0; i < s->physical.size(); i++) {
    if (labels) {
      s->physical[i].label = label_values[i];
      s->physical[i].has_label = true;
    }
    if (time) {
      s->physical[i].time_ms = times[i];
      s->physical[i].has_time = true;
    }
  }
  for (size_t i = 0; i < auth_values.size(); i++)
    std::memcpy(s->table.source_auth[i], auth_values[i].c_str(),
                auth_values[i].size() + 1);
  s->table.auth_count = static_cast<uint32_t>(auth_values.size());
  if (plst) {
    for (uint8_t index : playlist)
      if (index >= s->physical.size())
        return UG_CORRUPT;
    s->logical_to_physical = std::move(playlist);
  } else {
    for (size_t i = 0; i < s->physical.size(); i++)
      s->logical_to_physical.push_back(static_cast<uint8_t>(i));
  }
  return finish(s, source, deadline);
}
