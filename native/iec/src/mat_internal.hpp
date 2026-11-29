// SPDX-License-Identifier: GPL-3.0-only
// Copyright (C) 2026 android-usbdac contributors.
#pragma once
#include "truehd_mat.hpp"
#include <cstdint>

namespace usbdac::iec::mat_detail {
inline constexpr std::array<std::uint8_t,20> START{0x07,0x9e,0,3,0x84,1,1,1,0x80,0,0x56,0xa5,0x3b,0xf4,0x81,0x83,0x49,0x80,0x77,0xe0};
inline constexpr std::array<std::uint8_t,12> MIDDLE{0xc3,0xc1,0x42,0x49,0x3b,0xfa,0x82,0x83,0x49,0x80,0x77,0xe0};
inline constexpr std::array<std::uint8_t,16> END{0xc3,0xc2,0xc0,0xc4,0,0,0,0,0,0,0,0,0,0,0x97,0x11};
inline constexpr std::array<unsigned,3> POS{0,30708,61408};
struct Header {
  bool major=false, has_output_timing=false;
  std::uint16_t input_timing=0, output_timing=0;
  unsigned substreams=0;
};
MatStatus parse(const MatAu& au, unsigned previousSubstreams, Header& result);
// Works on caller-owned scratch; a marker/padding-only payload reports Drained without mutation.
MatStatus finalizePayload(std::array<std::uint8_t,61424>& active, std::uint32_t& size,
    std::vector<MatSpan>& spans, std::uint64_t generation);
}
