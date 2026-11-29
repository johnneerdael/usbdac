#include "gme_session.h"
#include <algorithm>
#include <chrono>
#include <cstdint>
#include <cstdio>
#include <cstdlib>
#include <cstring>
#include <iterator>
#include <sys/resource.h>
#include <vector>
#include <zlib.h>
#define CHECK(x)                                                               \
  do {                                                                         \
    if (!(x)) {                                                                \
      std::fprintf(stderr, "check failed: %s:%d: %s\n", __FILE__, __LINE__,    \
                   #x);                                                        \
      std::exit(1);                                                            \
    }                                                                          \
  } while (0)
struct Memory {
  std::vector<unsigned char> bytes;
  int calls = 0;
  int reads = 0;
  uint64_t read_bytes = 0;
  int cancel_after = -1;
  int change_after = -1;
  bool read_error = false;
};
static int64_t read_at(void *p, uint64_t offset, void *out, size_t count) {
  auto &m = *static_cast<Memory *>(p);
  m.reads++;
  if (m.read_error || offset >= m.bytes.size())
    return 0;
  size_t n = std::min<size_t>(
      {count, m.bytes.size() - static_cast<size_t>(offset), 1021});
  std::memcpy(out, m.bytes.data() + offset, n);
  m.read_bytes += n;
  return static_cast<int64_t>(n);
}
static int validate(void *p) {
  auto &m = *static_cast<Memory *>(p);
  ++m.calls;
  return m.change_after >= 0 && m.calls >= m.change_after ? 4 : 0;
}
static int cancelled(void *p) {
  auto &m = *static_cast<Memory *>(p);
  return m.cancel_after >= 0 && m.calls >= m.cancel_after;
}
static void put32(std::vector<unsigned char> &v, size_t at, uint32_t x) {
  for (unsigned i = 0; i < 4; i++)
    v[at + i] = static_cast<unsigned char>(x >> (8 * i));
}
static Memory vgm() {
  Memory m;
  m.bytes.resize(64);
  std::memcpy(m.bytes.data(), "Vgm ", 4);
  put32(m.bytes, 8, 0x150);
  put32(m.bytes, 0x0c, 3579545);
  put32(m.bytes, 0x18, 132300);
  put32(m.bytes, 0x34, 12);
  const unsigned char commands[] = {0x4f, 0xf0, 0x50, 0x84, 0x50, 0x10,
                                    0x50, 0x90, 0x61, 0x44, 0xac, 0x61,
                                    0x44, 0xac, 0x61, 0x44, 0xac, 0x66};
  m.bytes.insert(m.bytes.end(), std::begin(commands), std::end(commands));
  put32(m.bytes, 4, static_cast<uint32_t>(m.bytes.size() - 4));
  return m;
}
static Memory gzip(const Memory &m) {
  z_stream z{};
  CHECK(deflateInit2(&z, 6, Z_DEFLATED, 15 + 16, 8, Z_DEFAULT_STRATEGY) ==
        Z_OK);
  Memory out;
  out.bytes.resize(compressBound(m.bytes.size()) + 64);
  z.next_in = const_cast<Bytef *>(m.bytes.data());
  z.avail_in = static_cast<uInt>(m.bytes.size());
  z.next_out = out.bytes.data();
  z.avail_out = static_cast<uInt>(out.bytes.size());
  CHECK(deflate(&z, Z_FINISH) == Z_STREAM_END);
  out.bytes.resize(z.total_out);
  deflateEnd(&z);
  return out;
}
static uint64_t wait_ledger(const Memory &m) {
  size_t pos = 64;
  uint64_t total = 0;
  while (pos < m.bytes.size()) {
    unsigned op = m.bytes[pos++];
    if (op == 0x66)
      return total;
    if (op == 0x50 || op == 0x4f) {
      if (pos >= m.bytes.size())
        return UINT64_MAX;
      pos++;
    } else if (op == 0x61) {
      if (pos + 2 > m.bytes.size())
        return UINT64_MAX;
      total += uint64_t(m.bytes[pos]) | (uint64_t(m.bytes[pos + 1]) << 8);
      pos += 2;
    } else if (op == 0x62)
      total += 735;
    else if (op == 0x63)
      total += 882;
    else if (op >= 0x70 && op <= 0x7f)
      total += (op & 15) + 1;
    else
      return UINT64_MAX;
  }
  return UINT64_MAX;
}
static ug_status prepare(Memory &m, ug_session **out) {
  ug_source source{&m, m.bytes.size(), read_at, validate, cancelled};
  return ug_prepare(&source, 96000, out);
}
static int64_t max_render_us = 0;
static std::vector<int16_t> render(ug_session *s, size_t chunk) {
  std::vector<int16_t> result;
  for (;;) {
    const int16_t *p = nullptr;
    size_t n = 0;
    auto start = std::chrono::steady_clock::now();
    ug_status status = ug_render(s, chunk, &p, &n);
    max_render_us =
        std::max(max_render_us,
                 static_cast<int64_t>(
                     std::chrono::duration_cast<std::chrono::microseconds>(
                         std::chrono::steady_clock::now() - start)
                         .count()));
    if (status == UG_INTERVAL_END)
      break;
    CHECK(status == UG_OK && n > 0 && n <= chunk);
    result.insert(result.end(), p, p + n * 2);
    CHECK(ug_consume(s, n) == UG_OK);
  }
  return result;
}
void ug_nsf_goal();
int main() {
  Memory raw = vgm(), compressed = gzip(raw);
  ug_session *a = nullptr, *b = nullptr;
  CHECK(wait_ledger(raw) == 132300 && wait_ledger(raw) > 2 * 44100);
  Memory wrong_wait = raw;
  wrong_wait.bytes[73]++;
  CHECK(wait_ledger(wrong_wait) != 132300);
  CHECK(prepare(raw, &a) == UG_OK);
  CHECK(prepare(compressed, &b) == UG_OK);
  ug_info ia{}, ib{};
  CHECK(ug_inspect(a, &ia) == UG_OK && ug_inspect(b, &ib) == UG_OK);
  CHECK(ia.programs == 1 && ib.compressed == 1);
  CHECK(std::memcmp(ia.inner_sha256, ib.inner_sha256, 32) == 0);
  CHECK(std::memcmp(ia.source_sha256, ib.source_sha256, 32) != 0);
  CHECK(ug_select(a, 0, 1) == UG_OK && ug_select(b, 0, 1) == UG_OK);
  auto reference = render(a, 4096), other = render(b, 257);
  CHECK(reference.size() == 192000 && reference == other);
  uint64_t energy[2] = {};
  size_t crossings = 0;
  int previous = 0;
  for (size_t i = 4096; i < 48000; i++)
    for (size_t c = 0; c < 2; c++)
      energy[c] += static_cast<uint64_t>(std::abs(int(reference[2 * i + c])));
  size_t dominant = energy[0] >= energy[1] ? 0 : 1;
  for (size_t i = 4096; i < 48000; i++) {
    int sample = reference[2 * i + dominant];
    if ((sample < 0 && previous >= 0) || (sample >= 0 && previous < 0))
      crossings++;
    previous = sample;
  }
  // SN76489 tone period 0x104 gives 3579545/(32*260) = 430.2 Hz.
  // The 43,904-frame window contains about 787 crossings; allow filter edges
  // and phase while still rejecting octave-scale timing/reference errors.
  CHECK(std::max(energy[0], energy[1]) > 100000);
  CHECK(std::max(energy[0], energy[1]) > 2 * std::min(energy[0], energy[1]));
  CHECK(crossings > 650 && crossings < 950);
  CHECK(ug_seek(a, 12345, 2) == UG_OK);
  const int16_t *p = nullptr;
  size_t n = 0;
  CHECK(ug_render(a, 63, &p, &n) == UG_OK && n == 63);
  CHECK(std::equal(p, p + n * 2, reference.begin() + 12345 * 2));
  CHECK(ug_consume(a, 0) == UG_OK);
  CHECK(ug_render(a, 63, &p, &n) == UG_OK && n == 63);
  CHECK(ug_consume(a, 17) == UG_OK);
  CHECK(ug_render(a, 63, &p, &n) == UG_OK && n == 46);
  CHECK(std::equal(p, p + n * 2, reference.begin() + (12345 + 17) * 2));
  CHECK(ug_seek(a, 96000, 3) == UG_OK);
  CHECK(ug_render(a, 63, &p, &n) == UG_INTERVAL_END);
  CHECK(ug_select(a, 1, 4) == UG_INVALID_PROGRAM);
  ug_cancel(a);
  CHECK(ug_render(a, 63, &p, &n) == UG_CANCELLED);
  ug_close(a);
  ug_close(b);
  Memory bad = compressed;
  bad.bytes[bad.bytes.size() - 8] ^= 1; // gzip CRC, not merely ISIZE
  ug_session *none = nullptr;
  CHECK(prepare(bad, &none) == UG_CORRUPT && none == nullptr);
  bad = compressed;
  bad.bytes.pop_back();
  CHECK(prepare(bad, &none) == UG_CORRUPT && none == nullptr);
  bad = compressed;
  bad.bytes.insert(bad.bytes.end(), compressed.bytes.begin(),
                   compressed.bytes.end());
  CHECK(prepare(bad, &none) == UG_CORRUPT && none == nullptr);
  bad = raw;
  bad.bytes[64] = 0x52;
  CHECK(prepare(bad, &none) == UG_UNSUPPORTED && none == nullptr);
  bad = raw;
  bad.cancel_after = 1;
  CHECK(prepare(bad, &none) == UG_CANCELLED && none == nullptr);
  bad = raw;
  bad.change_after = 2;
  CHECK(prepare(bad, &none) == UG_SOURCE_CHANGED && none == nullptr);
  bad = raw;
  bad.read_error = true;
  CHECK(prepare(bad, &none) == UG_SOURCE_IO && none == nullptr);
  Memory expanded;
  expanded.bytes.resize(64u * 1024u * 1024u + 1, 0);
  Memory bomb = gzip(expanded);
  expanded.bytes.clear();
  CHECK(prepare(bomb, &none) == UG_LIMIT && none == nullptr);
  struct rusage usage{};
  CHECK(getrusage(RUSAGE_SELF, &usage) == 0);
#ifdef __APPLE__
  const char *rss_unit = "bytes";
#else
  const char *rss_unit = "kibibytes";
#endif
  std::printf("frames=96000 source_waits=132300 source_reads=%d "
              "source_bytes=%llu vgz_reads=%d vgz_bytes=%llu "
              "max_render_us=%lld ru_maxrss=%ld ru_maxrss_unit=%s\n",
              raw.reads, static_cast<unsigned long long>(raw.read_bytes),
              compressed.reads,
              static_cast<unsigned long long>(compressed.read_bytes),
              static_cast<long long>(max_render_us), usage.ru_maxrss, rss_unit);
  std::puts("gme in-memory VGM/VGZ policy interval and replay passed");
  ug_nsf_goal();
}
