// SPDX-License-Identifier: GPL-3.0-only
// Copyright (C) 2026 android-usbdac contributors.
// Checked adaptation of Nuvio and FFmpeg MAT code; exact sources/notices: mat-source-receipts.json.
#include "truehd_mat.hpp"
#include "mat_internal.hpp"
#include "iec_internal.hpp"
#include <algorithm>
#include <array>
#include <limits>
#include <utility>

namespace usbdac::iec {
namespace {
constexpr std::size_t MAT=61424, MAX_OWNED=256*1024, MAX_AUS=300;
using mat_detail::START;
using mat_detail::MIDDLE;
using mat_detail::END;
using mat_detail::POS;
void word(std::array<std::uint8_t,61440>& bytes, unsigned pos, unsigned value) { bytes[pos]=value&255U; bytes[pos+1]=(value>>8U)&255U; }

MatBurst makeBurst(const std::array<std::uint8_t,61424>& active, const std::vector<MatSpan>& spans,
    std::uint64_t id, std::uint64_t generation, std::uint64_t carrier, Rational anchor, bool outputKnown) {
  MatBurst burst{}; burst.id=id; burst.generation=generation; burst.carrier_interval_index=carrier;
  burst.carrier_anchor=anchor; burst.output_timing_observed=outputKnown; burst.spans=spans;
  word(burst.bytes,0,0xf872); word(burst.bytes,2,0x4e1f); word(burst.bytes,4,0x16); word(burst.bytes,6,61424);
  for(std::size_t i=0;i<MAT;i+=2) { burst.bytes[8+i]=active[i+1]; burst.bytes[8+i+1]=active[i]; }
  return burst;
}

}
TrueHdMatPacker::TrueHdMatPacker(std::uint64_t generation):generation_(generation) { active_spans_.reserve(512); }
MatStatus TrueHdMatPacker::offer(const MatAu& au, std::uint64_t monotonic_ms) {
  if (closed_ || failed_) return MatStatus::Closed;
  if (leased_id_) return MatStatus::Backpressure;
  if (au.generation != generation_) return MatStatus::StaleGeneration;
  auto reject=[this](MatStatus status) { failed_=true; return status; };
  if (!au.admitted_clear) return reject(MatStatus::NotAdmitted);
  if (!au.complete_au) return reject(MatStatus::IncompleteAu);
  if (!au.non_atmos_confirmed || au.profile_receipt.empty() || au.profile_receipt.size()>128) return reject(MatStatus::UnqualifiedProfile);
  if (au.occurrence.empty() || au.occurrence.size()>128 || au.track.empty() || au.track.size()>128 || au.pts.denominator==0 || au.pts.denominator>1000000000U)
    return reject(MatStatus::InvalidHeader);
  if (au.bytes.size()>8190) return reject(MatStatus::Oversize);
  if (!started_) { first_ms_=last_ms_=monotonic_ms; started_=true; }
  if (monotonic_ms<last_ms_) return reject(MatStatus::Discontinuity);
  if (!has_major_) {
    if (++startup_attempts_>128 || startup_bytes_>65536-au.bytes.size() || monotonic_ms-first_ms_>500) return reject(MatStatus::StartupLimit);
    startup_bytes_+=au.bytes.size();
  }
  mat_detail::Header header{};
  auto parsed=mat_detail::parse(au,major_substreams_,header);
  if(parsed==MatStatus::NeedsMajorSync) { last_ms_=monotonic_ms; return parsed; }
  if(parsed!=MatStatus::Accepted) return reject(parsed);
  if (!has_major_ && !header.major) return MatStatus::NeedsMajorSync;
  if (bound_ && (codec_!=au.codec || occurrence_!=au.occurrence || track_!=au.track || revision_!=au.format_revision ||
      profile_receipt_!=au.profile_receipt || au.id<=last_au_id_ || au.sample_rate!=48000 ||
      !detail::follows(previous_pts_,48000,40,au.pts))) return reject(MatStatus::Discontinuity);
  if (has_major_ && static_cast<std::uint16_t>(header.input_timing-previous_input_timing_)!=40) return reject(MatStatus::UnsupportedTiming);
  if (header.major && has_major_ && header.substreams!=major_substreams_) return reject(MatStatus::UnqualifiedProfile);
  std::uint16_t nextOutput=previous_output_timing_;
  if (output_timing_valid_) nextOutput=static_cast<std::uint16_t>(nextOutput+40U);
  if (header.has_output_timing && output_timing_valid_ && header.output_timing!=nextOutput) return reject(MatStatus::UnsupportedTiming);
  if (header.has_output_timing) nextOutput=header.output_timing;
  const auto owned=counters_.accepted_source_bytes-counters_.acknowledged_source_bytes-counters_.discarded_source_bytes;
  if (receipts_.size()>=MAX_AUS || owned>MAX_OWNED || au.bytes.size()>MAX_OWNED-owned) return MatStatus::Backpressure;
  if (counters_.accepted_source_bytes>std::numeric_limits<std::uint64_t>::max()-au.bytes.size() ||
      counters_.accepted_aus==std::numeric_limits<std::uint64_t>::max()) return reject(MatStatus::Oversize);
  int padding=0;
  if (has_major_) { if (previous_size_>2560) return reject(MatStatus::UnsupportedTiming); padding=2560-static_cast<int>(previous_size_); }
  std::string newOccurrence,newTrack,newReceipt;
  if (!bound_) { newOccurrence=au.occurrence; newTrack=au.track; newReceipt=au.profile_receipt; }
  // Simulate into a single active-payload scratch; existing queued burst slots are never copied or moved.
  auto active=active_; auto spans=active_spans_;
  std::vector<MatBurst> completed;
  auto size=active_size_; auto nextId=next_id_; auto carrier=carrier_index_;
  unsigned sourceOffset=0; int remaining=static_cast<int>(au.bytes.size());
  std::uint32_t totalFrame=static_cast<std::uint32_t>(au.bytes.size());
  const Rational anchor=bound_ ? anchor_ : au.pts;
  const bool outputKnown=output_timing_valid_ || header.has_output_timing;
  auto appendSpan=[&](MatSpanKind kind,unsigned off,unsigned count) {
    if (count) spans.push_back({kind,generation_,kind==MatSpanKind::Source?au.id:0,off,count,size});
  };
  while (padding>0 || remaining>0 || size==0 || size==POS[1] || size==POS[2]) {
    unsigned marker=0; while(marker<3 && POS[marker]<size) ++marker;
    if(marker==3) return reject(MatStatus::InvalidHeader);
    if(size==POS[marker]) {
      const std::uint8_t* data=marker==0?START.data():marker==1?MIDDLE.data():END.data();
      const unsigned len=marker==0?START.size():marker==1?MIDDLE.size():END.size();
      appendSpan(MatSpanKind::Marker,0,len); std::copy_n(data,len,active.data()+size); size+=len;
      unsigned accounting=len;
      if(marker==2) {
        if (size!=MAT || ready_.size()+completed.size()>=3 || nextId==std::numeric_limits<std::uint64_t>::max()) return MatStatus::Backpressure;
        if (!completed.empty()) return reject(MatStatus::UnsupportedTiming);
        auto burst=makeBurst(active,spans,nextId++,generation_,carrier++,anchor,outputKnown);
        completed.push_back(std::move(burst)); active.fill(0); spans.clear(); size=0; accounting+=16;
      }
      if(padding>0) { const auto used=std::min<unsigned>(padding,accounting); padding-=static_cast<int>(used); accounting-=used; }
      totalFrame+=accounting;
      continue;
    }
    const unsigned available=POS[marker]-size;
    if(padding>0) { const auto n=std::min<unsigned>(padding,available); appendSpan(MatSpanKind::TimingPadding,0,n); size+=n; padding-=static_cast<int>(n); continue; }
    if(remaining>0) { const auto n=std::min<unsigned>(remaining,available); appendSpan(MatSpanKind::Source,sourceOffset,n);
      std::copy_n(au.bytes.data()+sourceOffset,n,active.data()+size); size+=n; sourceOffset+=n; remaining-=static_cast<int>(n); }
  }
  // Every qualified 48 kHz AU occupies at most its 2560-byte nominal spacing.
  if (totalFrame>2560) return reject(MatStatus::UnsupportedTiming);
  std::size_t spanCount=spans.size(); for(const auto& burst:ready_) spanCount+=burst.spans.size();
  for(const auto& burst:completed) spanCount+=burst.spans.size();
  if ((spanCount+receipts_.size()+1)*sizeof(MatSpan)>MAX_OWNED) return MatStatus::Backpressure;
  const auto emitted=completed.size();
  if (counters_.emitted_bursts>std::numeric_limits<std::uint64_t>::max()-emitted) return reject(MatStatus::Oversize);
  receipts_.push_back({au.id,static_cast<std::uint32_t>(au.bytes.size()),au.pts});
  try { if (!completed.empty()) ready_.push_back(std::move(completed.front())); }
  catch (...) { receipts_.pop_back(); throw; }
  active_=active; active_spans_.swap(spans); active_size_=size; next_id_=nextId; carrier_index_=carrier;
  if(!bound_) { occurrence_=std::move(newOccurrence); track_=std::move(newTrack); profile_receipt_=std::move(newReceipt); codec_=au.codec; revision_=au.format_revision; anchor_=au.pts; bound_=true; }
  last_ms_=monotonic_ms; has_major_=true; if(header.major) major_substreams_=header.substreams;
  previous_input_timing_=header.input_timing; previous_pts_=au.pts; previous_size_=totalFrame; last_au_id_=au.id;
  previous_output_timing_=nextOutput; output_timing_valid_=outputKnown;
  ++counters_.accepted_aus; counters_.accepted_source_bytes+=au.bytes.size(); counters_.emitted_bursts+=emitted;
  return MatStatus::Accepted;
}
const MatBurst* TrueHdMatPacker::poll() { if(ready_.empty()) return nullptr; leased_id_=ready_.front().id; return &ready_.front(); }
MatStatus TrueHdMatPacker::returnView(std::uint64_t generation,std::uint64_t id) {
  if(generation!=generation_) return MatStatus::StaleGeneration;
  if(!leased_id_ || leased_id_!=id) return MatStatus::NotFound;
  leased_id_=0;
  return MatStatus::Accepted;
}
MatStatus TrueHdMatPacker::ack(std::uint64_t generation,std::uint64_t id) {
  if(generation!=generation_) return MatStatus::StaleGeneration;
  if(failed_) return MatStatus::Closed;
  if(ready_.empty() || ready_.front().id!=id || leased_id_!=id) return MatStatus::NotFound;
  auto receipts=receipts_; std::uint64_t accounted=0;
  for(const auto& span:ready_.front().spans) if(span.kind==MatSpanKind::Source) {
    auto item=std::find_if(receipts.begin(),receipts.end(),[&](const Receipt& r){return r.id==span.au_id;});
    if(item==receipts.end() || item->outstanding<span.length) return MatStatus::InvalidHeader;
    item->outstanding-=span.length; accounted+=span.length;
  }
  receipts.erase(std::remove_if(receipts.begin(),receipts.end(),[](const Receipt& r){return r.outstanding==0;}),receipts.end());
  receipts_.swap(receipts); counters_.acknowledged_source_bytes+=accounted; ++counters_.acknowledged_bursts;
  ready_.pop_front(); leased_id_=0; return MatStatus::Accepted;
}
MatResidual TrueHdMatPacker::residual() const {
  std::uint64_t bytes=0,aus=0,last=0; bool seen=false;
  for(const auto& span:active_spans_) if(span.kind==MatSpanKind::Source) { bytes+=span.length; if(!seen || span.au_id!=last) {++aus;last=span.au_id;seen=true;} }
  return {bytes,aus,static_cast<std::uint32_t>(aus*40)};
}
MatStatus TrueHdMatPacker::finish() { if(failed_ || candidate_started_) return MatStatus::Closed; closed_=true; if(!ready_.empty()) return MatStatus::Pending; return residual().source_bytes?MatStatus::IncompleteMatResidual:MatStatus::Drained; }
MatStatus TrueHdMatPacker::finishCandidate(std::uint64_t generation,MatEofEvidence eof) {
  if(generation!=generation_) return MatStatus::StaleGeneration;
  if(failed_) return MatStatus::Closed;
  if(eof!=MatEofEvidence::CompleteAuEof) { failed_=true; return MatStatus::IncompleteAu; }
  if(!candidate_started_) {
    if(closed_) return MatStatus::Closed;
    candidate_started_=true; closed_=true;
  }
  // Drain older ready bursts and release their views before constructing the candidate tail.
  if(!ready_.empty() || leased_id_) return MatStatus::Pending;
  if(candidate_finalized_) return MatStatus::Drained;
  auto active=active_; auto spans=active_spans_; auto size=active_size_;
  const auto status=mat_detail::finalizePayload(active,size,spans,generation_);
  if(status==MatStatus::Drained) { candidate_finalized_=true; return status; }
  if(status!=MatStatus::Accepted) { failed_=true; return status; }
  if(next_id_==std::numeric_limits<std::uint64_t>::max() || carrier_index_==std::numeric_limits<std::uint64_t>::max() ||
      counters_.emitted_bursts==std::numeric_limits<std::uint64_t>::max() ||
      (spans.size()+receipts_.size())*sizeof(MatSpan)>MAX_OWNED) { failed_=true; return MatStatus::Oversize; }
  auto burst=makeBurst(active,spans,next_id_,generation_,carrier_index_,anchor_,output_timing_valid_);
  burst.candidate_finalized=true; burst.last_source_au_pts=previous_pts_; burst.last_source_au_samples=40;
  ready_.push_back(std::move(burst)); ++next_id_; ++carrier_index_; ++counters_.emitted_bursts;
  active_.fill(0); active_spans_.clear(); active_size_=0; candidate_finalized_=true;
  return MatStatus::Pending;
}
MatStatus TrueHdMatPacker::failOutput(std::uint64_t generation,std::uint64_t id) {
  if(generation!=generation_) return MatStatus::StaleGeneration;
  if(failed_) return MatStatus::Closed;
  if(ready_.empty() || ready_.front().id!=id || leased_id_!=id) return MatStatus::NotFound;
  failed_=true; ++counters_.output_failures; return MatStatus::OutputFailed;
}
MatStatus TrueHdMatPacker::reset(std::uint64_t generation,DiscardReason) {
  if(generation<=generation_) return MatStatus::StaleGeneration;
  if(leased_id_) return MatStatus::Pending;
  for(const auto& receipt:receipts_) counters_.discarded_source_bytes+=receipt.outstanding;
  counters_.discarded_bursts+=ready_.size(); ready_.clear(); receipts_.clear(); active_.fill(0); active_spans_.clear(); active_size_=0;
  generation_=generation; first_ms_=last_ms_=0; started_=has_major_=closed_=failed_=bound_=false; candidate_started_=candidate_finalized_=false; startup_attempts_=0; startup_bytes_=0; major_substreams_=0;
  occurrence_.clear(); track_.clear(); profile_receipt_.clear(); revision_=previous_size_=0; previous_pts_={0,1}; anchor_={0,1};
  previous_input_timing_=previous_output_timing_=0; output_timing_valid_=false; carrier_index_=0; last_au_id_=0;
  return MatStatus::Accepted;
}
}
