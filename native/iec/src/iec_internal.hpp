// SPDX-License-Identifier: GPL-3.0-only
// Copyright (C) 2026 android-usbdac contributors.
#pragma once
#include "iec_packer.hpp"
#include <vector>

namespace usbdac::iec::detail {
constexpr std::size_t AC3_BURST = 6144, EAC3_BURST = 24576, HEADER_BYTES = 8;
struct Parsed { Codec codec; std::uint32_t rate; unsigned blocks; unsigned bsmod; unsigned stream_type; unsigned substream; };
bool follows(Rational start, std::uint32_t rate, unsigned samples, Rational next);
Status parse(const AdmittedCodedAu& au, Parsed& out);
Status buildBurst(Codec codec, unsigned bsmod, const std::vector<std::uint8_t>& input, std::vector<std::uint8_t>& out);
// Structural-only helper, not an admission or profile-qualification API.
class Accumulator {
public:
  Accumulator() { data_.reserve(EAC3_BURST - HEADER_BYTES); }
  Status offer(const AdmittedCodedAu& au, unsigned blocks);
  void reset();
  Status finish();
  std::uint64_t discardedBytes() const { return discarded_bytes_; }
  unsigned blocks() const { return blocks_; }
  std::size_t bytes() const { return data_.size(); }
private:
  unsigned blocks_ = 0;
  bool failed_ = false;
  std::uint64_t discarded_bytes_ = 0;
  std::uint64_t generation_ = 0, revision_ = 0;
  std::string occurrence_, track_;
  std::uint32_t rate_ = 0;
  Rational start_{0, 1};
  std::vector<std::uint8_t> data_;
};
}
