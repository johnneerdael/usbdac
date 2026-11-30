// SPDX-License-Identifier: GPL-3.0-only
#ifdef NDEBUG
#error "MAT tail tests require active assertions"
#endif
#include "truehd_mat.hpp"
#include "mat_internal.hpp"
#include <algorithm>
#include <array>
#include <cassert>
#include <cstdint>
#include <vector>
using namespace usbdac::iec;
namespace md=usbdac::iec::mat_detail;
static MatAu unit(std::uint64_t id, bool major) {
  std::vector<std::uint8_t> bytes(64,0); bytes[1]=32; auto timing=static_cast<std::uint16_t>((id-1)*40);
  bytes[2]=timing>>8; bytes[3]=timing&255;
  if(major) { bytes[4]=0xf8; bytes[5]=0x72; bytes[6]=0x6f; bytes[7]=0xba; bytes[20]=0x10; bytes[32]=0; bytes[33]=15; }
  else { bytes[4]=0x40; bytes[5]=29; }
  return {MatCodec::TrueHd,"occ","track",1,1,id,{static_cast<std::int64_t>((id-1)*40),48000},48000,true,true,true,"structural-only",bytes};
}
static void markerBoundaries() {
  // Synthetic structural helper state; it does not qualify a real crossing AU.
  for(unsigned target : {21U,30707U,30708U,30721U,61407U,61408U}) {
    std::array<std::uint8_t,61424> active{}; std::vector<MatSpan> spans; std::uint32_t size=0;
    auto marker=[&](const auto& data) { std::copy(data.begin(),data.end(),active.begin()+size); spans.push_back({MatSpanKind::Marker,7,0,0,static_cast<std::uint32_t>(data.size()),size}); size+=data.size(); };
    auto fill=[&](unsigned until) { if(until>size) { spans.push_back({MatSpanKind::TimingPadding,7,0,0,until-size,size}); size=until; } };
    marker(md::START); active[size]=0x5a; spans.push_back({MatSpanKind::Source,7,123,0,1,size}); ++size;
    if(target>=30720) { fill(30708); marker(md::MIDDLE); }
    if(target>=61424) { fill(61408); marker(md::END); }
    fill(target); const auto before=active; const auto oldSpans=spans;
    assert(md::finalizePayload(active,size,spans,7)==MatStatus::Accepted && size==61424);
    assert(std::equal(md::START.begin(),md::START.end(),active.begin()));
    assert(std::equal(md::MIDDLE.begin(),md::MIDDLE.end(),active.begin()+30708));
    assert(std::equal(md::END.begin(),md::END.end(),active.begin()+61408));
    for(unsigned n=0;n<target;++n) assert(active[n]==before[n]);
    assert(spans[1].kind==MatSpanKind::Source && spans[1].au_id==123 && spans[1].length==1 && spans[1].payload_offset==20);
    assert(spans.size()>=oldSpans.size());
  }
  std::array<std::uint8_t,61424> empty{}; std::vector<MatSpan> spans; std::uint32_t size=0;
  assert(md::finalizePayload(empty,size,spans,1)==MatStatus::Drained && size==0 && spans.empty());
  std::copy(md::START.begin(),md::START.end(),empty.begin()); size=20; spans.push_back({MatSpanKind::Marker,1,0,0,20,0});
  assert(md::finalizePayload(empty,size,spans,1)==MatStatus::Drained && size==20 && spans.size()==1);
  spans.push_back({MatSpanKind::TimingPadding,1,0,0,7,20}); size=27;
  assert(md::finalizePayload(empty,size,spans,1)==MatStatus::Drained && size==27);
}
static void policyAndOwnership() {
  TrueHdMatPacker empty(1); assert(empty.finishCandidate(1,MatEofEvidence::CompleteAuEof)==MatStatus::Drained);
  assert(empty.finishCandidate(1,MatEofEvidence::CompleteAuEof)==MatStatus::Drained && !empty.poll());
  TrueHdMatPacker defaultPath(1); auto a=unit(1,true); assert(defaultPath.offer(a,0)==MatStatus::Accepted);
  assert(defaultPath.finish()==MatStatus::IncompleteMatResidual);
  assert(defaultPath.finishCandidate(1,MatEofEvidence::CompleteAuEof)==MatStatus::Closed);
  TrueHdMatPacker truncated(1); assert(truncated.offer(a,0)==MatStatus::Accepted);
  assert(truncated.finishCandidate(1,MatEofEvidence::TruncatedOrUnknown)==MatStatus::IncompleteAu);
  assert(truncated.finishCandidate(1,MatEofEvidence::CompleteAuEof)==MatStatus::Closed && !truncated.poll());
  TrueHdMatPacker p(1); for(unsigned i=1;i<=26;i++) { auto au=unit(i,i==1); assert(p.offer(au,i)==MatStatus::Accepted); }
  auto before=p.counters().emitted_bursts; assert(before>=1); assert(p.finishCandidate(1,MatEofEvidence::CompleteAuEof)==MatStatus::Pending);
  while(const auto* b=p.poll()) { assert(!b->candidate_finalized); auto id=b->id; assert(p.ack(1,id)==MatStatus::Accepted); }
  assert(p.finishCandidate(1,MatEofEvidence::CompleteAuEof)==MatStatus::Pending);
  auto* final=p.poll(); assert(final && final->candidate_finalized && final->last_source_au_samples==40);
  auto id=final->id; assert(p.finishCandidate(1,MatEofEvidence::CompleteAuEof)==MatStatus::Pending);
  assert(p.reset(2,DiscardReason::Cancel)==MatStatus::Pending);
  assert(p.failOutput(1,id)==MatStatus::OutputFailed && p.counters().output_failures==1);
  assert(p.ack(1,id)==MatStatus::Closed && p.finishCandidate(1,MatEofEvidence::CompleteAuEof)==MatStatus::Closed);
  assert(p.returnView(1,id)==MatStatus::Accepted); assert(p.reset(2,DiscardReason::Cancel)==MatStatus::Accepted);
  assert(p.finishCandidate(1,MatEofEvidence::CompleteAuEof)==MatStatus::StaleGeneration);
}
static void fullQueueAndIdempotence() {
  TrueHdMatPacker p(1); bool full=false; unsigned accepted=0;
  for(unsigned i=1;i<=110;i++) {
    auto au=unit(i,i==1); auto status=p.offer(au,i);
    if(status==MatStatus::Backpressure) { full=true; break; }
    assert(status==MatStatus::Accepted); ++accepted;
  }
  assert(full && accepted>0); auto before=p.counters().emitted_bursts;
  assert(before==3 && p.finishCandidate(1,MatEofEvidence::CompleteAuEof)==MatStatus::Pending);
  assert(p.counters().emitted_bursts==before);
  unsigned drained=0; while(const auto* b=p.poll()) { const auto id=b->id; assert(p.ack(1,id)==MatStatus::Accepted); ++drained; }
  assert(drained==3);
  const auto residual=p.residual().source_bytes;
  const auto finish=p.finishCandidate(1,MatEofEvidence::CompleteAuEof);
  if(residual) {
    assert(finish==MatStatus::Pending); const auto* b=p.poll(); assert(b && b->candidate_finalized);
    const auto id=b->id; assert(p.ack(1,id)==MatStatus::Accepted);
  } else assert(finish==MatStatus::Drained);
  assert(p.finishCandidate(1,MatEofEvidence::CompleteAuEof)==MatStatus::Drained);
  assert(p.counters().emitted_bursts==before+(residual?1U:0U));
}
int main() { markerBoundaries(); policyAndOwnership(); fullQueueAndIdempotence(); }
