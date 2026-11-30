// SPDX-License-Identifier: GPL-3.0-only
// Copyright (C) 2026 android-usbdac contributors.
#pragma once
#include "truehd_mat.hpp"
#include <cstddef>
#include <cstdint>
#include <vector>

namespace usbdac::iec {
// One declared AU only; never scans for a replacement sync or owns the caller's source.
class MatAssembler {
public:
  explicit MatAssembler(std::uint64_t generation);
  MatAssembler(const MatAssembler&) = delete;
  MatAssembler& operator=(const MatAssembler&) = delete;
  MatStatus append(std::uint64_t generation, const std::uint8_t* bytes, std::size_t size);
  MatStatus take(std::uint64_t generation, std::vector<std::uint8_t>& output);
  MatStatus reset(std::uint64_t generation);
private:
  std::uint64_t generation_;
  std::vector<std::uint8_t> data_;
  std::size_t declared_=0;
  bool failed_=false;
};
}
