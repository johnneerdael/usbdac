// SPDX-License-Identifier: GPL-3.0-only
// Copyright (C) 2026 android-usbdac contributors.
// Checked adaptation of the attributed Kodi/Nuvio sources listed in source-receipts.json.
#include "iec_internal.hpp"
#include <array>
#include <limits>
#include <numeric>
#include <utility>

namespace usbdac::iec::detail {
namespace {
constexpr std::array<unsigned, 19> BITRATES{32,40,48,56,64,80,96,112,128,160,192,224,256,320,384,448,512,576,640};
constexpr std::array<unsigned, 4> BLOCKS{1,2,3,6};
bool validPts(Rational p) { return p.denominator > 0 && p.denominator <= 1000000000U; }
void word(std::vector<std::uint8_t>& out, std::size_t i, unsigned v) { out[i] = v & 255U; out[i+1] = (v >> 8U) & 255U; }
}
bool follows(Rational start, std::uint32_t rate, unsigned samples, Rational next) {
  if (!validPts(start) || !validPts(next) || rate == 0 || rate > 48000 || samples > 1536) return false;
  auto parts = [](Rational value) {
    const auto den = static_cast<std::int64_t>(value.denominator);
    auto whole = value.numerator / den;
    auto rem = value.numerator % den;
    if (rem < 0) { --whole; rem += den; }
    return std::pair<std::int64_t, std::uint64_t>{whole, static_cast<std::uint64_t>(rem)};
  };
  const auto a = parts(start), b = parts(next);
  const std::uint64_t den = std::uint64_t(start.denominator) * rate;
  const std::uint64_t sum = a.second * rate + std::uint64_t(samples) * start.denominator;
  const auto wholeIncrement = sum / den;
  if (a.first > std::numeric_limits<std::int64_t>::max() - static_cast<std::int64_t>(wholeIncrement)) return false;
  if (a.first + static_cast<std::int64_t>(wholeIncrement) != b.first) return false;
  const auto rem = sum % den;
  const auto g1 = std::gcd(rem, den), g2 = std::gcd(b.second, std::uint64_t(next.denominator));
  return rem / g1 == b.second / g2 && den / g1 == std::uint64_t(next.denominator) / g2;
}
Status parse(const AdmittedCodedAu& au, Parsed& out) {
  const auto& d = au.bytes;
  if (d.size() < 8 || (d.size() & 1U) || d[0] != 0x0b || d[1] != 0x77 || !validPts(au.pts)) return Status::InvalidHeader;
  const unsigned bsid = d[5] >> 3U;
  if (bsid <= 10) {
    if (au.codec != Codec::Ac3) return Status::WrongCodec;
    // AC3 bsid 9/10 apply sample-rate shifts and are not qualified by fscod alone.
    if (bsid > 8) return Status::UnqualifiedProfile;
    const unsigned fscod = d[4] >> 6U, fsizecod = d[4] & 63U;
    if (fscod == 3 || fsizecod > 37) return Status::InvalidHeader;
    if (fscod != 0 || au.sample_rate != 48000) return Status::UnsupportedRate;
    if (d.size() != BITRATES[fsizecod >> 1U] * 4U) return Status::InvalidHeader;
    if (au.duration_samples != 1536) return Status::InvalidHeader;
    out = {Codec::Ac3, 48000, 6, unsigned(d[5] & 7U), 0, 0}; return Status::Accepted;
  }
  if (bsid < 11 || bsid > 16) return Status::InvalidHeader;
  if (au.codec != Codec::Eac3) return Status::WrongCodec;
  const unsigned type = d[2] >> 6U, substream = (d[2] >> 3U) & 7U;
  if (type == 3) return Status::InvalidHeader;
  const std::size_t frameSize = (std::size_t(((d[2] & 7U) << 8U) | d[3]) + 1U) * 2U;
  if (frameSize < 8 || frameSize > d.size()) return Status::InvalidHeader;
  if (type != 0 || substream != 0 || frameSize != d.size()) return Status::UnqualifiedProfile;
  const unsigned fscod = d[4] >> 6U;
  if (fscod == 3) return Status::UnsupportedRate;
  if (fscod != 0 || au.sample_rate != 48000) return Status::UnsupportedRate;
  const unsigned blocks = BLOCKS[(d[4] >> 4U) & 3U];
  if (au.duration_samples != blocks * 256U) return Status::InvalidHeader;
  out = {Codec::Eac3, 48000, blocks, 0, type, substream}; return Status::Accepted;
}
Status buildBurst(Codec codec, unsigned bsmod, const std::vector<std::uint8_t>& input, std::vector<std::uint8_t>& out) {
  const std::size_t size = codec == Codec::Ac3 ? AC3_BURST : EAC3_BURST;
  if (input.empty() || (input.size() & 1U) || input.size() > size - HEADER_BYTES) return Status::Oversize;
  const std::size_t lengthCode = codec == Codec::Ac3 ? input.size() * 8U : input.size();
  if (lengthCode > std::numeric_limits<std::uint16_t>::max()) return Status::Oversize;
  out.assign(size, 0);
  word(out, 0, 0xf872); word(out, 2, 0x4e1f);
  word(out, 4, codec == Codec::Ac3 ? (0x01U | (bsmod << 8U)) : 0x15U);
  word(out, 6, unsigned(lengthCode));
  for (std::size_t i = 0; i < input.size(); i += 2) { out[8+i] = input[i+1]; out[8+i+1] = input[i]; }
  return Status::Accepted;
}
Status Accumulator::offer(const AdmittedCodedAu& au, unsigned blocks) {
  if (failed_) return Status::Closed;
  if (au.codec != Codec::Eac3 || au.sample_rate != 48000 || !validPts(au.pts) || au.bytes.empty() ||
      au.bytes.size() % 2 || blocks == 0 || blocks > 6 || au.duration_samples != blocks * 256U) {
    failed_ = true; return Status::InvalidHeader;
  }
  if (au.bytes.size() > EAC3_BURST - HEADER_BYTES || data_.size() > EAC3_BURST - HEADER_BYTES - au.bytes.size()) {
    failed_ = true; return Status::Oversize;
  }
  if (blocks_ != 0 && (au.generation != generation_ || au.format_revision != revision_ || au.occurrence != occurrence_ ||
      au.track != track_ || au.sample_rate != rate_ || !follows(start_, rate_, blocks_ * 256U, au.pts))) {
    failed_ = true; return Status::Discontinuity;
  }
  if (blocks_ + blocks > 6) { failed_ = true; return Status::Oversize; }
  if (blocks_ == 0) { generation_ = au.generation; revision_ = au.format_revision; occurrence_ = au.occurrence; track_ = au.track; rate_ = au.sample_rate; start_ = au.pts; }
  data_.insert(data_.end(), au.bytes.begin(), au.bytes.end()); blocks_ += blocks; return Status::Accepted;
}
void Accumulator::reset() { discarded_bytes_ += data_.size(); blocks_ = 0; failed_ = false; generation_ = revision_ = 0; occurrence_.clear(); track_.clear(); rate_ = 0; start_ = {0,1}; data_.clear(); }
Status Accumulator::finish() {
  if (failed_) return Status::Closed;
  if (blocks_ == 0) return Status::Drained;
  if (blocks_ < 6) { reset(); return Status::IncompleteEos; }
  return Status::Pending;
}
}
