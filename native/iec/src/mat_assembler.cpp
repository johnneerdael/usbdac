// SPDX-License-Identifier: GPL-3.0-only
// Copyright (C) 2026 android-usbdac contributors.
#include "mat_assembler.hpp"
#include <utility>
namespace usbdac::iec {
MatAssembler::MatAssembler(std::uint64_t generation) : generation_(generation) { data_.reserve(8190); }
MatStatus MatAssembler::append(std::uint64_t generation, const std::uint8_t* bytes, std::size_t size) {
  if (generation != generation_) return MatStatus::StaleGeneration;
  if (failed_) return MatStatus::Closed;
  if (!size) return declared_ && data_.size()==declared_ ? MatStatus::Accepted : MatStatus::Pending;
  if ((!bytes && size) || size > 8190 || data_.size() > 8190-size) { failed_=true; return MatStatus::Oversize; }
  if (declared_ && size > declared_-data_.size()) { failed_=true; return MatStatus::Oversize; }
  data_.insert(data_.end(),bytes,bytes+size);
  if (!declared_ && data_.size()>=2) {
    declared_=std::size_t(((data_[0]&15U)<<8U)|data_[1])*2U;
    if (declared_<10 || declared_>8190 || data_.size()>declared_) { failed_=true; return MatStatus::InvalidHeader; }
  }
  return declared_ && data_.size()==declared_ ? MatStatus::Accepted : MatStatus::Pending;
}
MatStatus MatAssembler::take(std::uint64_t generation, std::vector<std::uint8_t>& output) {
  if (generation != generation_) return MatStatus::StaleGeneration;
  if (failed_) return MatStatus::Closed;
  if (!declared_ || data_.size()!=declared_) return MatStatus::IncompleteAu;
  std::vector<std::uint8_t> replacement; replacement.reserve(8190);
  output=std::move(data_); data_=std::move(replacement); declared_=0; return MatStatus::Accepted;
}
MatStatus MatAssembler::reset(std::uint64_t generation) {
  if (generation <= generation_) return MatStatus::StaleGeneration;
  generation_=generation; data_.clear(); declared_=0; failed_=false; return MatStatus::Accepted;
}
}
