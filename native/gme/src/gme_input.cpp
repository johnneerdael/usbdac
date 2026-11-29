#include "gme_internal.h"
#include <algorithm>
#include <cstring>
#include <limits>
#include <zlib.h>

namespace {
constexpr size_t cap = 64u * 1024u * 1024u;
struct InflateOwner {
  z_stream stream{};
  bool initialized = false;
  ~InflateOwner() {
    if (initialized)
      inflateEnd(&stream);
  }
};
uint32_t u32(const unsigned char *p) {
  return uint32_t(p[0]) | uint32_t(p[1]) << 8 | uint32_t(p[2]) << 16 |
         uint32_t(p[3]) << 24;
}
ug_status check(const ug_source *source, ug_session *s,
                ug_clock::time_point end) {
  if (s->cancelled.load() ||
      (source->cancelled && source->cancelled(source->context)))
    return UG_CANCELLED;
  if (ug_deadline(end))
    return UG_LIMIT;
  int v = source->validate(source->context);
  return v == 0   ? UG_OK
         : v == 3 ? UG_CANCELLED
         : v == 4 ? UG_SOURCE_CHANGED
                  : UG_SOURCE_IO;
}
ug_status validate_vgm(const std::vector<unsigned char> &p,
                       const ug_source *source, ug_session *s,
                       ug_clock::time_point deadline) {
  if (p.size() < 4 || std::memcmp(p.data(), "Vgm ", 4))
    return UG_UNSUPPORTED;
  if (p.size() < 64)
    return UG_CORRUPT;
  const uint32_t psg_clock = u32(p.data() + 0x0c);
  const uint32_t ym_clock = u32(p.data() + 0x2c);
  if (u32(p.data() + 8) != 0x150 || u32(p.data() + 4) != p.size() - 4 ||
      (!psg_clock && !ym_clock))
    return UG_CORRUPT;
  if ((psg_clock & 0xc0000000u) != 0 || (ym_clock & 0xc0000000u) != 0 || u32(p.data() + 0x28) ||
      u32(p.data() + 0x38) || u32(p.data() + 0x3c))
    return UG_UNSUPPORTED;
  if (u32(p.data() + 0x10) || u32(p.data() + 0x14) || u32(p.data() + 0x1c) ||
      u32(p.data() + 0x30))
    return UG_UNSUPPORTED;
  const uint32_t relative = u32(p.data() + 0x34);
  const uint64_t begin = relative ? uint64_t(relative) + 0x34 : 0x40;
  if (begin < 0x40 || begin >= p.size())
    return UG_CORRUPT;
  size_t at = static_cast<size_t>(begin);
  size_t next_check = at;
  while (at < p.size()) {
    if (at >= next_check) {
      ug_status status = check(source, s, deadline);
      if (status != UG_OK)
        return status;
      next_check = at + 65536;
    }
    unsigned op = p[at++];
    size_t length = op == 0x50 || op == 0x4f ? 1 : op == 0x61 || op == 0x52 || op == 0x53 ? 2 : 0;
    if (op == 0x66)
      return at == p.size() ? UG_OK : UG_UNSUPPORTED;
    if (!((psg_clock && (op == 0x50 || op == 0x4f)) ||
          (ym_clock && (op == 0x52 || op == 0x53)) || op == 0x61 || op == 0x62 || op == 0x63 ||
          (op >= 0x70 && op <= 0x7f)))
      return UG_UNSUPPORTED;
    if (length > p.size() - at)
      return UG_CORRUPT;
    at += length;
  }
  return UG_CORRUPT;
}
} // namespace

ug_status ug_load_input(const ug_source *source, ug_session *s) {
  if (!source || !source->read || !source->validate || source->length == 0)
    return UG_BAD_ARGUMENT;
  if (source->length > cap)
    return UG_LIMIT;
  auto end = ug_clock::now() + std::chrono::seconds(30);
  std::vector<unsigned char> raw(static_cast<size_t>(source->length));
  size_t offset = 0;
  while (offset < raw.size()) {
    ug_status status = check(source, s, end);
    if (status != UG_OK)
      return status;
    size_t count = std::min<size_t>(65536, raw.size() - offset);
    int64_t n =
        source->read(source->context, offset, raw.data() + offset, count);
    if (n <= 0 || uint64_t(n) > count) {
      status = check(source, s, end);
      return status == UG_OK ? UG_SOURCE_IO : status;
    }
    offset += static_cast<size_t>(n);
  }
  ug_status status = check(source, s, end);
  if (status != UG_OK)
    return status;
  status =
      ug_sha256(raw.data(), raw.size(), s->info.source_sha256, s, source, end);
  if (status != UG_OK)
    return status;
  s->info.compressed = raw.size() >= 2 && raw[0] == 0x1f && raw[1] == 0x8b;
  if (s->info.compressed) {
    InflateOwner owner;
    z_stream &z = owner.stream;
    if (inflateInit2(&z, 15 + 16) != Z_OK)
      return UG_CORRUPT;
    owner.initialized = true;
    z.next_in = raw.data();
    z.avail_in = static_cast<uInt>(raw.size());
    auto deadline = ug_clock::now() + std::chrono::seconds(30);
    int result = Z_OK;
    while (result == Z_OK) {
      status = check(source, s, deadline);
      if (status != UG_OK)
        break;
      size_t before = s->image.size();
      if (before == cap) {
        unsigned char extra = 0;
        z.next_out = &extra;
        z.avail_out = 1;
        result = inflate(&z, Z_NO_FLUSH);
        if (z.avail_out == 0)
          status = UG_LIMIT;
        else if (result != Z_STREAM_END)
          status = UG_CORRUPT;
        break;
      }
      size_t chunk = std::min<size_t>(65536, cap - before);
      s->image.resize(before + chunk);
      z.next_out = s->image.data() + before;
      z.avail_out = static_cast<uInt>(chunk);
      uInt input_before = z.avail_in;
      result = inflate(&z, Z_NO_FLUSH);
      size_t made = chunk - z.avail_out;
      s->image.resize(before + made);
      if (result == Z_OK && made == 0 && input_before == z.avail_in) {
        status = UG_CORRUPT;
        break;
      }
    }
    if (status == UG_OK && (result != Z_STREAM_END || z.avail_in != 0))
      status = UG_CORRUPT;
    if (status != UG_OK)
      return status;
  } else
    s->image.swap(raw);
  status = check(source, s, end);
  if (status != UG_OK)
    return status;
  status = ug_sha256(s->image.data(), s->image.size(), s->info.inner_sha256, s,
                     source, end);
  if (status != UG_OK)
    return status;
  if (!s->info.compressed && s->image.size() >= 4 &&
      (!std::memcmp(s->image.data(), "NESM", 4) ||
       !std::memcmp(s->image.data(), "NSFE", 4)))
    return ug_parse_nsf_profile(s, source, end);
  if (!s->info.compressed) {
    const auto &v = s->image;
    auto starts = [&](const char *signature, size_t length) {
      return v.size() >= length && std::memcmp(v.data(), signature, length) == 0;
    };
    if (starts("SNES-SPC700 Sound File Data v0.30", 33)) {
      if (v.size() < 0x10200) return UG_CORRUPT;
      s->table.profile = UG_PROFILE_SPC;
      return UG_OK;
    }
    if (starts("GBS", 3)) {
      if (v.size() <= 0x70 || v[3] != 1 || v[4] == 0 || v[5] == 0 || v[5] > v[4]) return UG_CORRUPT;
      s->table.profile = UG_PROFILE_GBS;
      s->table.default_physical = v[5] - 1;
      return UG_OK;
    }
    if (starts("HESM", 4)) {
      if (v.size() < 0x20 || v[4] != 0 || std::memcmp(v.data() + 16, "DATA", 4)) return UG_UNSUPPORTED;
      s->table.profile = UG_PROFILE_HES;
      s->table.default_physical = v[5];
      return UG_OK;
    }
    if (starts("ZXAYEMUL", 8)) {
      if (v.size() < 20 || v[8] > 2 || v[17] > v[16]) return UG_UNSUPPORTED;
      s->table.profile = UG_PROFILE_AY;
      s->table.default_physical = v[17];
      return UG_OK;
    }
    if (starts("KSCC", 4) || starts("KSSX", 4)) {
      if (v.size() < 16 || v[14] > 16 || (v[15] & 0x09)) return UG_UNSUPPORTED;
      s->table.profile = UG_PROFILE_KSS;
      return UG_OK;
    }
    if (starts("SAP\r\n", 5)) {
      if (v.size() < 16) return UG_CORRUPT;
      s->table.profile = UG_PROFILE_SAP;
      return UG_OK;
    }
  }
  ug_status profile = validate_vgm(s->image, source, s, end);
  if (profile != UG_OK)
    return profile;
  s->table.profile = u32(s->image.data() + 0x2c) ? UG_PROFILE_VGM_YM2612 : UG_PROFILE_VGM_PSG;
  s->table.physical_count = 1;
  s->table.logical_count = 1;
  s->physical.resize(1);
  s->logical_to_physical.push_back(0);
  return ug_sha256(s->logical_to_physical.data(), 1, s->table.map_sha256, s,
                   source, end);
}
