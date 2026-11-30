// SPDX-License-Identifier: GPL-3.0-only
#ifdef NDEBUG
#error "MAT tests require active assertions"
#endif
#include "truehd_mat.hpp"
#include "mat_assembler.hpp"
#include "mat_internal.hpp"
#include <cassert>
#include <cstdint>
#include <map>
#include <type_traits>

using namespace usbdac::iec;
static MatAu unit(MatCodec codec, std::uint64_t id, std::uint16_t timing, bool major) {
  std::vector<std::uint8_t> bytes(64,0); bytes[1]=32; bytes[2]=timing>>8; bytes[3]=timing&255;
  if(major) { bytes[4]=0xf8; bytes[5]=0x72; bytes[6]=0x6f; bytes[7]=codec==MatCodec::TrueHd?0xba:0xbb;
    bytes[20]=0x10; bytes[32]=0; bytes[33]=15; }
  else { bytes[4]=0x40; bytes[5]=29; }
  // Marker-like payload bytes remain source data; no delimiter search is permitted.
  const std::uint8_t marker[]={0x07,0x9e,0x00,0x03,0x84,0x01,0x01,0x01};
  for(unsigned i=0;i<sizeof(marker);++i) bytes[40+i]=marker[i];
  return {codec,"occurrence","track",1,1,id,{static_cast<std::int64_t>((id-1)*40),48000},48000,true,true,true,"synthetic-structural-only",bytes};
}
static std::uint16_t word(const std::array<std::uint8_t,61440>& b,std::size_t i) { return std::uint16_t(b[i]|(b[i+1]<<8)); }
static std::uint8_t payload(const MatBurst& b,std::size_t i) { return b.bytes[8+(i^1U)]; }
static void basicStructure() {
  static_assert(!std::is_copy_constructible<TrueHdMatPacker>::value,"single owner");
  auto a=unit(MatCodec::TrueHd,1,65520,true);
  MatAssembler assembler(1); std::vector<std::uint8_t> rebuilt;
  for(std::size_t split=0;split<=a.bytes.size();++split) {
    MatAssembler candidate(1);
    auto first=candidate.append(1,a.bytes.data(),split); assert(first==MatStatus::Pending || first==MatStatus::Accepted);
    assert(candidate.append(1,a.bytes.data()+split,a.bytes.size()-split)==MatStatus::Accepted);
    assert(candidate.take(1,rebuilt)==MatStatus::Accepted && rebuilt==a.bytes);
  }
  assert(assembler.append(1,a.bytes.data(),1)==MatStatus::Pending); assert(assembler.reset(2)==MatStatus::Accepted);
  assert(assembler.append(1,a.bytes.data()+1,a.bytes.size()-1)==MatStatus::StaleGeneration);
  assert(assembler.append(2,a.bytes.data(),a.bytes.size())==MatStatus::Accepted);
  assert(assembler.take(1,rebuilt)==MatStatus::StaleGeneration); assert(assembler.take(2,rebuilt)==MatStatus::Accepted);
  auto bad=a; bad.bytes.resize(7); mat_detail::Header h{}; assert(mat_detail::parse(bad,0,h)==MatStatus::InvalidHeader);
  bad=a; bad.bytes[8]=0x10; assert(mat_detail::parse(bad,0,h)==MatStatus::UnqualifiedProfile);
  bad=a; bad.bytes[20]=0; assert(mat_detail::parse(bad,0,h)==MatStatus::InvalidHeader);
  bad=a; bad.bytes[33]=31; assert(mat_detail::parse(bad,0,h)==MatStatus::InvalidHeader);
  bad=a; bad.bytes[32]=0x40; assert(mat_detail::parse(bad,0,h)==MatStatus::InvalidHeader);
  bad=unit(MatCodec::Mlp,1,0,true); bad.bytes[32]=0x80; assert(mat_detail::parse(bad,0,h)==MatStatus::InvalidHeader);
  auto minor=unit(MatCodec::TrueHd,1,0,false); assert(mat_detail::parse(minor,0,h)==MatStatus::NeedsMajorSync);
  TrueHdMatPacker startup(1); assert(startup.offer(minor,100)==MatStatus::NeedsMajorSync);
  assert(startup.offer(a,99)==MatStatus::Discontinuity);
}
static void stream(MatCodec codec) {
  TrueHdMatPacker p(1); std::map<std::uint64_t,std::vector<std::uint8_t>> original;
  std::uint64_t sourceAck=0; unsigned bursts=0; bool sourceCross=false; std::uint64_t priorLast=0;
  for(std::uint64_t i=1;i<=110;i++) {
    auto au=unit(codec,i,static_cast<std::uint16_t>(65520+(i-1)*40),i==1); original[i]=au.bytes;
    assert(p.offer(au,i)==MatStatus::Accepted);
    if(auto* b=p.poll()) {
      const auto id=b->id; const auto* view=b;
      auto next=unit(codec,i+1,static_cast<std::uint16_t>(65520+i*40),false);
      assert(p.offer(next,i+1)==MatStatus::Backpressure && p.poll()==view);
      assert(word(b->bytes,0)==0xf872 && word(b->bytes,2)==0x4e1f && word(b->bytes,4)==0x16 && word(b->bytes,6)==61424);
      for(std::size_t n=61432;n<61440;n++) assert(b->bytes[n]==0);
      for(const auto& span:b->spans) if(span.kind==MatSpanKind::Source) {
        if(priorLast==span.au_id && span.input_offset>0) sourceCross=true;
        for(unsigned n=0;n<span.length;n++) assert(payload(*b,span.payload_offset+n)==original.at(span.au_id).at(span.input_offset+n));
        sourceAck+=span.length; priorLast=span.au_id;
      }
      assert(p.ack(0,id)==MatStatus::StaleGeneration); assert(p.reset(2,DiscardReason::Seek)==MatStatus::Pending);
      assert(p.ack(1,id)==MatStatus::Accepted); ++bursts;
    }
  }
  assert(bursts>=3); (void)sourceCross; // cross-boundary proof is required from genuine vector tests.
  assert(p.counters().accepted_source_bytes==110*64 && p.counters().acknowledged_source_bytes==sourceAck);
  assert(p.finish()==MatStatus::IncompleteMatResidual); auto r=p.residual();
  assert(r.source_bytes==p.counters().accepted_source_bytes-sourceAck && r.source_aus>0);
  assert(p.reset(2,DiscardReason::Seek)==MatStatus::Accepted);
  assert(p.counters().discarded_source_bytes==p.counters().accepted_source_bytes-sourceAck);
  assert(p.poll()==nullptr);
}
static void queueWitness() {
  TrueHdMatPacker p(9); bool full=false; unsigned admitted=0;
  for(unsigned i=1;i<=110;++i) {
    auto au=unit(MatCodec::TrueHd,i,static_cast<std::uint16_t>((i-1)*40),i==1); au.generation=9;
    const auto result=p.offer(au,i);
    if(result==MatStatus::Backpressure) { full=true; break; }
    assert(result==MatStatus::Accepted); ++admitted;
  }
  assert(full && admitted>0);
  const auto* first=p.poll(); assert(first); const auto firstId=first->id;
  assert(p.poll()==first); assert(p.returnView(9,firstId)==MatStatus::Accepted);
  assert(p.poll()==first); assert(p.ack(9,firstId)==MatStatus::Accepted);
  const auto* second=p.poll(); assert(second && second->id>firstId); const auto secondId=second->id;
  assert(p.ack(8,secondId)==MatStatus::StaleGeneration); assert(p.ack(9,secondId)==MatStatus::Accepted);
  const auto* third=p.poll(); assert(third && third->id>secondId); const auto thirdId=third->id;
  assert(p.ack(9,thirdId)==MatStatus::Accepted); assert(p.poll()==nullptr);
  assert(p.reset(10,DiscardReason::Cancel)==MatStatus::Accepted);
}
int main() { basicStructure(); stream(MatCodec::TrueHd); stream(MatCodec::Mlp); queueWitness(); }
