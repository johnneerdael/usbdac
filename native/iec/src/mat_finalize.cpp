// SPDX-License-Identifier: GPL-3.0-only
// Copyright (C) 2026 android-usbdac contributors.
// Candidate marker/stuffing flow derives from the reviewed FFmpeg PR24424 patch 4;
// original LGPL-2.1-or-later author notices and exact source receipts are retained in upstream/mat.
#include "mat_internal.hpp"
#include <algorithm>

namespace usbdac::iec::mat_detail {
MatStatus finalizePayload(std::array<std::uint8_t,61424>& active, std::uint32_t& size,
    std::vector<MatSpan>& spans, std::uint64_t generation) {
  if (size>=active.size()) return MatStatus::InvalidHeader;
  std::uint32_t cursor=0; bool coded=false; unsigned seen=0;
  for (const auto& span:spans) {
    if (span.generation!=generation || span.payload_offset!=cursor || span.length==0 || cursor>size || span.length>size-cursor)
      return MatStatus::InvalidHeader;
    if (span.kind==MatSpanKind::Marker) {
      if (seen>=3 || cursor!=POS[seen]) return MatStatus::InvalidHeader;
      const auto* data=seen==0?START.data():seen==1?MIDDLE.data():END.data();
      const unsigned len=seen==0?START.size():seen==1?MIDDLE.size():END.size();
      if (span.length!=len || !std::equal(data,data+len,active.data()+cursor)) return MatStatus::InvalidHeader;
      ++seen;
    } else {
      if (seen==0 || (seen<3 && cursor+span.length>POS[seen])) return MatStatus::InvalidHeader;
      if (span.kind==MatSpanKind::Source) coded=true;
      else if (span.kind==MatSpanKind::TimingPadding) {
        if (!std::all_of(active.begin()+cursor,active.begin()+cursor+span.length,[](std::uint8_t b){return b==0;})) return MatStatus::InvalidHeader;
      } else return MatStatus::InvalidHeader;
    }
    cursor+=span.length;
  }
  if (cursor!=size) return MatStatus::InvalidHeader;
  if (!coded) return MatStatus::Drained;
  for (unsigned i=seen;i<3;++i) {
    if (size>POS[i]) return MatStatus::InvalidHeader;
    const auto gap=POS[i]-size;
    if (gap) { std::fill(active.begin()+size,active.begin()+POS[i],0); spans.push_back({MatSpanKind::TimingPadding,generation,0,0,gap,size}); size+=gap; }
    const auto* data=i==0?START.data():i==1?MIDDLE.data():END.data();
    const unsigned len=i==0?START.size():i==1?MIDDLE.size():END.size();
    std::copy_n(data,len,active.data()+size); spans.push_back({MatSpanKind::Marker,generation,0,0,len,size}); size+=len;
  }
  return size==active.size()?MatStatus::Accepted:MatStatus::InvalidHeader;
}
}
