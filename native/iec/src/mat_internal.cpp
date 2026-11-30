// SPDX-License-Identifier: GPL-3.0-only
// Copyright (C) 2026 android-usbdac contributors.
// Bounded adaptation of the pinned FFmpeg/Nuvio major-sync framing in mat-source-receipts.json.
#include "mat_internal.hpp"

namespace usbdac::iec::mat_detail {
namespace {
class Bits {
  const std::uint8_t* data_; std::size_t size_, bit_=0;
public:
  Bits(const std::uint8_t* data, std::size_t size) : data_(data), size_(size) {}
  bool read(unsigned count, unsigned& out) {
    if (count > 16 || bit_ > size_ * 8 || count > size_ * 8 - bit_) return false;
    out=0; for (unsigned i=0; i<count; ++i) { out=(out<<1U)|((data_[bit_/8]>>(7U-bit_%8))&1U); ++bit_; } return true;
  }
};
}
MatStatus parse(const MatAu& au, unsigned previousSubstreams, Header& out) {
  const auto& b=au.bytes;
  if (b.size()<10 || b.size()>8190 || (b.size()&1U)) return MatStatus::InvalidHeader;
  const auto declared=(std::size_t(((b[0]&0x0fU)<<8U)|b[1]))*2U;
  if (declared != b.size()) return MatStatus::IncompleteAu;
  out.input_timing=static_cast<std::uint16_t>((unsigned(b[2])<<8U)|b[3]);
  out.major=b[4]==0xf8 && b[5]==0x72 && b[6]==0x6f;
  std::size_t cursor=4;
  if (out.major) {
    if ((au.codec==MatCodec::TrueHd && b[7]!=0xba) || (au.codec==MatCodec::Mlp && b[7]!=0xbb)) return MatStatus::InvalidHeader;
    const unsigned ratebits=(au.codec==MatCodec::TrueHd ? b[8] : b[9])>>4U;
    if (ratebits!=0 || au.sample_rate!=48000) return MatStatus::UnqualifiedProfile;
    if (b.size()<32) return MatStatus::IncompleteAu;
    std::size_t majorSize=28;
    if (b[7]==0xba && (b[29]&1U)) {
      if (b.size()<31) return MatStatus::IncompleteAu;
      majorSize+=2U+2U*(b[30]>>4U);
      if (majorSize>b.size()-4U) return MatStatus::IncompleteAu;
      return MatStatus::UnqualifiedProfile;
    }
    if (majorSize>b.size()-4U) return MatStatus::IncompleteAu;
    out.substreams=b[20]>>4U; cursor+=majorSize;
  } else {
    if (!previousSubstreams) return MatStatus::NeedsMajorSync;
    out.substreams=previousSubstreams;
  }
  if (out.substreams==0 || out.substreams>15) return MatStatus::InvalidHeader;
  std::size_t previousEnd=0, firstEnd=0;
  for (unsigned i=0;i<out.substreams;++i) {
    if (cursor>b.size() || b.size()-cursor<2) return MatStatus::IncompleteAu;
    const bool extra=(b[cursor]&0x80U)!=0, nonrestart=(b[cursor]&0x40U)!=0;
    const std::size_t end=std::size_t(((b[cursor]&0x0fU)<<8U)|b[cursor+1])*2U;
    if (nonrestart==out.major || end<previousEnd) return MatStatus::InvalidHeader;
    if (i==0) firstEnd=end;
    previousEnd=end; cursor+=2;
    if (extra) {
      if (au.codec==MatCodec::Mlp) return MatStatus::InvalidHeader;
      if (cursor>b.size() || b.size()-cursor<2) return MatStatus::IncompleteAu;
      cursor+=2;
    }
  }
  if (previousEnd>b.size()-cursor || firstEnd==0) return MatStatus::InvalidHeader;
  if (!out.major) return MatStatus::Accepted;
  // Restart bits are confined to the first substream's declared data extent.
  Bits bits(b.data()+cursor,firstEnd);
  unsigned flag=0, ignored=0;
  if (!bits.read(1,flag)) return MatStatus::IncompleteAu;
  if (!flag) return MatStatus::Accepted;
  if (!bits.read(1,flag)) return MatStatus::IncompleteAu;
  if (!flag) return MatStatus::Accepted;
  unsigned sync=0,timing=0;
  if (!bits.read(13,sync) || !bits.read(1,ignored) || !bits.read(16,timing)) return MatStatus::IncompleteAu;
  if (sync != (0x31eaU>>1U)) return MatStatus::InvalidHeader;
  out.has_output_timing=true; out.output_timing=static_cast<std::uint16_t>(timing);
  return MatStatus::Accepted;
}
}
