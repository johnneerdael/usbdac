#include "gme_session.h"
#include <algorithm>
#include <array>
#include <cmath>
#include <cstdint>
#include <cstdio>
#include <cstdlib>
#include <cstring>
#include <gme/gme.h>
#include <iterator>
#include <vector>
#define CHECK(x)                                                               \
  do {                                                                         \
    if (!(x)) {                                                                \
      std::fprintf(stderr, "NSF goal failure %s:%d %s\n", __FILE__, __LINE__,  \
                   #x);                                                        \
      std::exit(1);                                                            \
    }                                                                          \
  } while (0)
namespace {
struct Memory {
  std::vector<uint8_t> data;
};
int64_t read_at(void *p, uint64_t offset, void *out, size_t count) {
  auto &data = static_cast<Memory *>(p)->data;
  if (offset >= data.size())
    return 0;
  size_t n = std::min<size_t>(count, data.size() - static_cast<size_t>(offset));
  std::memcpy(out, data.data() + offset, n);
  return static_cast<int64_t>(n);
}
int validate(void *) { return 0; }
int cancelled(void *) { return 0; }
void word(std::vector<uint8_t> &v, size_t off, uint16_t n) {
  v[off] = n & 255;
  v[off + 1] = n >> 8;
}
void u32(std::vector<uint8_t> &v, uint32_t n) {
  for (int i = 0; i < 4; i++)
    v.push_back(static_cast<uint8_t>(n >> (8 * i)));
}
std::vector<uint8_t> code() {
  std::vector<uint8_t> v(0x120, 0xea);
  const uint8_t init[] = {0xaa, 0xa9, 0x00, 0x85, 0x00, 0xa9, 0x01, 0x8d, 0x15,
                          0x40, 0xa9, 0xbf, 0x8d, 0x00, 0x40, 0x8a, 0xf0, 0x04,
                          0xa9, 0x7e, 0xd0, 0x02, 0xa9, 0xfd, 0x8d, 0x02, 0x40,
                          0xa9, 0x00, 0x8d, 0x03, 0x40, 0x60};
  const uint8_t play[] = {0xe6, 0x00, 0xa5, 0x00, 0xc9, 0x1e, 0xd0, 0x06,
                          0xa9, 0xb0, 0x8d, 0x00, 0x40, 0x60, 0xc9, 0x2d,
                          0xd0, 0x05, 0xa9, 0xbf, 0x8d, 0x00, 0x40, 0x60};
  std::copy(std::begin(init), std::end(init), v.begin());
  std::copy(std::begin(play), std::end(play), v.begin() + 0x100);
  // Independent instruction ledger: source program uses only these opcodes,
  // branches land on the timer selection and the later compare/return, and
  // all writes address pulse 1 / channel enable.
  CHECK(v[0] == 0xaa && v[0x10] == 0xf0 && v[0x11] == 4 && v[0x16] == 0xa9 &&
        v[0x17] == 0xfd);
  CHECK(v[0x100] == 0xe6 && v[0x104] == 0xc9 && v[0x105] == 30 &&
        v[0x10e] == 0xc9 && v[0x10f] == 45);
  CHECK(v[0x107] == 6 && v[0x111] == 5 && v[0x10a] == 0x8d && v[0x113] == 0xbf);
  return v;
}
Memory nsf() {
  Memory m;
  m.data.resize(128);
  std::memcpy(m.data.data(), "NESM\x1a", 5);
  m.data[5] = 1;
  m.data[6] = 2;
  m.data[7] = 2;
  word(m.data, 8, 0x8000);
  word(m.data, 10, 0x8000);
  word(m.data, 12, 0x8100);
  std::memcpy(m.data.data() + 14, "Original goal", 13);
  word(m.data, 0x6e, 0x411a);
  auto image = code();
  m.data.insert(m.data.end(), image.begin(), image.end());
  return m;
}
void chunk(std::vector<uint8_t> &out, const char *tag,
           const std::vector<uint8_t> &data) {
  u32(out, static_cast<uint32_t>(data.size()));
  out.insert(out.end(), tag, tag + 4);
  out.insert(out.end(), data.begin(), data.end());
}
Memory nsfe(const std::vector<uint8_t> &playlist, unsigned auth_fields = 2) {
  Memory m;
  m.data = {'N', 'S', 'F', 'E'};
  chunk(m.data, "INFO", {0, 0x80, 0, 0x80, 0, 0x81, 0, 0, 2, 1});
  chunk(m.data, "DATA", code());
  std::vector<uint8_t> times;
  u32(times, 1200);
  u32(times, 1600);
  chunk(m.data, "time", times);
  chunk(m.data, "tlbl", {'L', 'o', 'w', 0, 'H', 'i', 'g', 'h', 0});
  if (auth_fields) {
    const char *fields[] = {"Goal", "Author", "Rights", "Dumper"};
    std::vector<uint8_t> auth;
    for (unsigned i = 0; i < auth_fields; ++i) {
      const char *field = fields[i];
      auth.insert(auth.end(), field, field + std::strlen(field));
      auth.push_back(0);
    }
    chunk(m.data, "auth", auth);
  }
  if (!playlist.empty())
    chunk(m.data, "plst", playlist);
  chunk(m.data, "NEND", {});
  return m;
}
size_t find_chunk(const Memory &m, const char *tag) {
  size_t pos = 4;
  while (pos + 8 <= m.data.size()) {
    uint32_t n = uint32_t(m.data[pos]) | uint32_t(m.data[pos + 1]) << 8 |
                 uint32_t(m.data[pos + 2]) << 16 |
                 uint32_t(m.data[pos + 3]) << 24;
    if (!std::memcmp(m.data.data() + pos + 4, tag, 4))
      return pos;
    pos += 8 + n;
  }
  return m.data.size();
}
ug_status open(Memory &m, ug_session **out) {
  ug_source source{&m, m.data.size(), read_at, validate, cancelled};
  return ug_prepare(&source, 96000, out);
}
std::vector<int16_t> render(ug_session *s, uint32_t logical, uint64_t epoch,
                            size_t chunkFrames) {
  CHECK(ug_select(s, logical, epoch) == UG_OK);
  std::vector<int16_t> output;
  for (;;) {
    const int16_t *data = nullptr;
    size_t frames = 0;
    ug_status status = ug_render(s, chunkFrames, &data, &frames);
    if (status == UG_INTERVAL_END)
      break;
    CHECK(status == UG_OK && frames > 0);
    output.insert(output.end(), data, data + frames * 2);
    CHECK(ug_consume(s, frames) == UG_OK);
  }
  CHECK(output.size() == 192000);
  return output;
}
bool oracle(const std::vector<int16_t> &pcm, int timer) {
  auto energy = [&](size_t a, size_t b) {
    uint64_t sum = 0;
    for (size_t f = a; f < b; f++)
      sum += std::abs(int(pcm[f * 2]));
    return sum / (b - a);
  };
  uint64_t early = energy(4800, 16800), quiet = energy(28800, 32640),
           late = energy(48000, 72000);
  if (!(early > 50 && late > 50 && quiet * 4 < early))
    return false;
  size_t crossings = 0;
  int old = 0;
  for (size_t f = 48000; f < 72000; f++) {
    int value = pcm[f * 2];
    if ((old < 0 && value >= 0) || (old >= 0 && value < 0))
      crossings++;
    old = value;
  }
  double hz = double(crossings);
  double expected = 1789772.72727 / (16.0 * (timer + 1));
  return std::abs(hz - expected) <= expected * 0.02;
}
void hash(const char *tag, ug_session *s) {
  ug_info i{};
  CHECK(ug_inspect(s, &i) == UG_OK);
  std::printf("%s_sha256=", tag);
  for (auto b : i.source_sha256)
    std::printf("%02x", b);
  std::printf("\n");
}
} // namespace
void ug_nsf_goal() {
  Memory n = nsf(), identity = nsfe({}), reverse = nsfe({1, 0}),
         duplicate = nsfe({1, 0, 1});
  ug_session *a = nullptr, *b = nullptr, *c = nullptr, *d = nullptr;
  CHECK(open(n, &a) == UG_OK && open(identity, &b) == UG_OK &&
        open(reverse, &c) == UG_OK && open(duplicate, &d) == UG_OK);
  const char *expected_auth[] = {"Goal", "Author", "Rights", "Dumper"};
  for (unsigned count = 0; count <= 4; ++count) {
    Memory partial = nsfe({}, count);
    Music_Emu *info = nullptr;
    CHECK(!gme_open_data(partial.data.data(),
                         static_cast<long>(partial.data.size()), &info,
                         gme_info_only) &&
          info);
    gme_info_t *track = nullptr;
    CHECK(!gme_track_info(info, &track, 0) && track);
    const char *fields[] = {track->game, track->author, track->copyright,
                            track->dumper};
    for (unsigned field = 0; field < 4; ++field)
      CHECK(!std::strcmp(fields[field],
                         field < count ? expected_auth[field] : ""));
    gme_free_info(track);
    gme_delete(info);
    ug_session *candidate = nullptr;
    CHECK(open(partial, &candidate) == UG_OK);
    CHECK(ug_select(candidate, 0, 1) == UG_OK);
    ug_info metadata{};
    CHECK(ug_inspect(candidate, &metadata) == UG_OK);
    const char *observed[] = {metadata.game, metadata.author,
                              metadata.copyright, metadata.dumper};
    for (unsigned field = 0; field < 4; ++field)
      CHECK(!std::strcmp(observed[field],
                         field < count ? expected_auth[field] : ""));
    CHECK(ug_seek(candidate, 1, 2) == UG_OK);
    CHECK(ug_inspect(candidate, &metadata) == UG_OK);
    for (unsigned field = 0; field < 4; ++field)
      CHECK(!std::strcmp(observed[field],
                         field < count ? expected_auth[field] : ""));
    ug_close(candidate);
  }
  {
    Memory full = nsfe({}, 4), empty = nsfe({}, 0);
    Music_Emu *info = nullptr;
    CHECK(!gme_open_data(full.data.data(), static_cast<long>(full.data.size()),
                         &info, gme_info_only) &&
          info);
    CHECK(!gme_load_data(info, empty.data.data(),
                         static_cast<long>(empty.data.size())));
    gme_info_t *track = nullptr;
    CHECK(!gme_track_info(info, &track, 0) && track);
    CHECK(!std::strcmp(track->game, "") && !std::strcmp(track->author, "") &&
          !std::strcmp(track->copyright, "") &&
          !std::strcmp(track->dumper, ""));
    gme_free_info(track);
    gme_delete(info);
  }
  ug_info nsf_info{}, nsfe_info{};
  ug_program_table nsf_table{};
  CHECK(ug_inspect(a, &nsf_info) == UG_OK &&
        !std::strcmp(nsf_info.game, "Original goal"));
  CHECK(ug_programs(a, &nsf_table) == UG_OK &&
        nsf_table.profile == UG_PROFILE_NSF1 &&
        nsf_table.default_physical == 1 &&
        std::memcmp(nsf_table.nsf_header_fields, "Original goal", 13) == 0);
  CHECK(ug_inspect(b, &nsfe_info) == UG_OK &&
        !std::strcmp(nsfe_info.game, "Goal") &&
        !std::strcmp(nsfe_info.author, "Author"));
  CHECK(ug_inspect(c, &nsfe_info) == UG_OK &&
        !std::strcmp(nsfe_info.song, "High") && nsfe_info.length_ms == 1600);
  hash("authored_nsf", a);
  hash("authored_nsfe_identity", b);
  hash("authored_nsfe_reverse", c);
  hash("authored_nsfe_duplicate", d);
  ug_program_table table{};
  CHECK(ug_programs(d, &table) == UG_OK && table.logical_count == 3 &&
        table.physical_count == 2 && table.default_physical == 1);
  ug_program_info p0{}, p2{};
  CHECK(ug_program(d, 0, &p0) == UG_OK && ug_program(d, 2, &p2) == UG_OK);
  CHECK(p0.physical == 1 && p2.physical == 1 && p0.logical != p2.logical &&
        p0.source_time_ms == 1600 && !std::strcmp(p0.label, "High"));
  auto low = render(a, 0, 1, 4096), high = render(a, 1, 2, 257);
  CHECK(oracle(low, 253));
  CHECK(oracle(high, 126));
  CHECK(!oracle(low, 126));
  CHECK(!oracle(high, 253));
  CHECK(render(b, 0, 1, 63) == low);
  CHECK(render(b, 1, 2, 4096) == high);
  CHECK(render(c, 0, 1, 257) == high);
  CHECK(render(c, 1, 2, 63) == low);
  CHECK(render(d, 0, 1, 4096) == high);
  CHECK(render(d, 1, 2, 257) == low);
  CHECK(render(d, 2, 3, 63) == high);
  ug_info selected{};
  CHECK(ug_inspect(d, &selected) == UG_OK && selected.selected_program == 2 &&
        selected.length_ms == 1600 && !std::strcmp(selected.song, "High") &&
        !selected.engine_ended_early);
  for (uint64_t frame : std::array<uint64_t, 9>{0, 1, 479, 480, 1023, 1024,
                                                10001, 95999, 96000}) {
    static uint64_t epoch = 3;
    CHECK(ug_seek(d, frame, ++epoch) == UG_OK);
    const int16_t *samples = nullptr;
    size_t count = 0;
    ug_status status = ug_render(d, 63, &samples, &count);
    if (frame == 96000)
      CHECK(status == UG_INTERVAL_END);
    else {
      CHECK(status == UG_OK && count == std::min<uint64_t>(63, 96000 - frame));
      CHECK(std::equal(samples, samples + count * 2, high.begin() + frame * 2));
    }
  }
  CHECK(ug_seek(d, 97000, 13) == UG_OK);
  const int16_t *samples = nullptr;
  size_t count = 0;
  CHECK(ug_render(d, 63, &samples, &count) == UG_INTERVAL_END);
  CHECK(ug_seek(d, 0, 14) == UG_OK);
  CHECK(ug_render(d, 257, &samples, &count) == UG_OK && count == 257);
  CHECK(ug_consume(d, 0) == UG_OK);
  CHECK(ug_render(d, 257, &samples, &count) == UG_OK && count == 257);
  CHECK(ug_consume(d, 17) == UG_OK);
  CHECK(ug_render(d, 257, &samples, &count) == UG_OK && count == 240);
  CHECK(ug_select(d, 9, 15) == UG_INVALID_PROGRAM);
  ug_info before{};
  CHECK(ug_inspect(d, &before) == UG_OK && before.selected_program == 2 &&
        !std::strcmp(before.song, "High"));
  CHECK(ug_select(d, 1, 15) == UG_OK);
  CHECK(ug_render(d, 63, &samples, &count) == UG_OK &&
        std::equal(samples, samples + count * 2, low.begin()));
  ug_close(a);
  ug_close(b);
  ug_close(c);
  ug_close(d);
  Memory wrong_gate = n;
  wrong_gate.data[128 + 0x105] = 90;
  ug_session *wrong = nullptr;
  CHECK(open(wrong_gate, &wrong) == UG_OK);
  auto bad_audio = render(wrong, 0, 1, 4096);
  CHECK(!oracle(bad_audio, 253));
  ug_close(wrong);
  ug_session *invalid = nullptr;
  Memory bad = n;
  bad.data[6] = 0;
  CHECK(open(bad, &invalid) == UG_CORRUPT);
  bad = n;
  bad.data[7] = 0;
  CHECK(open(bad, &invalid) == UG_CORRUPT);
  bad = n;
  bad.data[5] = 2;
  CHECK(open(bad, &invalid) == UG_UNSUPPORTED);
  bad = n;
  bad.data[0x7a] = 1;
  CHECK(open(bad, &invalid) == UG_UNSUPPORTED);
  bad = n;
  bad.data[0x7b] = 1;
  CHECK(open(bad, &invalid) == UG_UNSUPPORTED);
  bad = n;
  bad.data[0x70] = 1;
  CHECK(open(bad, &invalid) == UG_UNSUPPORTED);
  bad = n;
  word(bad.data, 8, 0x7fff);
  CHECK(open(bad, &invalid) == UG_CORRUPT);
  bad = n;
  word(bad.data, 10, 0x9000);
  CHECK(open(bad, &invalid) == UG_CORRUPT);
  bad = n;
  word(bad.data, 12, 0xffff);
  CHECK(open(bad, &invalid) == UG_CORRUPT);
  bad = nsfe({2});
  CHECK(open(bad, &invalid) == UG_CORRUPT);
  bad = identity;
  bad.data.push_back(0);
  CHECK(open(bad, &invalid) == UG_CORRUPT);
  bad = identity;
  bad.data.resize(bad.data.size() - 1);
  CHECK(open(bad, &invalid) == UG_CORRUPT);
  bad = identity;
  bad.data.insert(bad.data.end() - 8, {'X', 'X', 'X', 'X'});
  CHECK(open(bad, &invalid) == UG_CORRUPT);
  bad = identity;
  bad.data[4] = 0xff;
  bad.data[5] = 0xff;
  bad.data[6] = 0xff;
  bad.data[7] = 0x7f;
  CHECK(open(bad, &invalid) == UG_CORRUPT);
  bad = identity;
  std::memcpy(bad.data.data() + find_chunk(bad, "DATA") + 4, "INFO", 4);
  CHECK(open(bad, &invalid) == UG_CORRUPT);
  bad = identity;
  std::memcpy(bad.data.data() + find_chunk(bad, "DATA") + 4, "ZZZZ", 4);
  CHECK(open(bad, &invalid) == UG_UNSUPPORTED);
  bad = identity;
  bad.data[find_chunk(bad, "time")] = 7;
  CHECK(open(bad, &invalid) == UG_CORRUPT);
  bad = identity;
  {
    size_t pos = find_chunk(bad, "DATA");
    std::memcpy(bad.data.data() + pos + 4, "NEND", 4);
  }
  CHECK(open(bad, &invalid) == UG_CORRUPT);
  bad = identity;
  {
    size_t pos = find_chunk(bad, "tlbl");
    bad.data[pos + 8 + 8] = 'X';
  }
  CHECK(open(bad, &invalid) == UG_CORRUPT);
  bad.data = {'N', 'S', 'F', 'E'};
  chunk(bad.data, "INFO", {0, 0x80, 0, 0x80, 0, 0x81, 0, 0, 2, 1});
  chunk(bad.data, "DATA", code());
  {
    std::vector<uint8_t> long_labels(16385, 'A');
    long_labels.push_back(0);
    long_labels.push_back(0);
    chunk(bad.data, "tlbl", long_labels);
  }
  chunk(bad.data, "NEND", {});
  CHECK(open(bad, &invalid) == UG_LIMIT);
  std::puts("original analytical NSF/NSFE APU timer/gate controls passed; "
            "interval=96000, engine=GME 0.6.5");
}
