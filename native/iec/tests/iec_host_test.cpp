// SPDX-License-Identifier: GPL-3.0-only
#ifdef NDEBUG
#error "iec_host_test requires active assertions"
#endif
#include "iec_packer.hpp"
#include "iec_internal.hpp"
#include <cassert>
#include <cstdint>
#include <fstream>
#include <iterator>
#include <limits>
#include <vector>

using namespace usbdac::iec;
static AdmittedCodedAu sample(Codec codec, std::uint64_t id = 1, std::int64_t pts = 0) {
  std::vector<std::uint8_t> data(128, 0);
  data[0]=0x0b; data[1]=0x77;
  if (codec == Codec::Ac3) { data[4]=0; data[5]=0x40; }
  else { data[3]=63; data[4]=0x30; data[5]=0x80; }
  return {codec, "occurrence", "track", 1, 1, id, {pts,48000}, 48000, 1536, true, true, true,
    Signaling::BaseConfirmed, "structural-test-not-a-codec-oracle", data};
}
static std::vector<std::uint8_t> read(const char* path) {
  std::ifstream f(path, std::ios::binary); assert(f.good());
  return {std::istreambuf_iterator<char>(f), std::istreambuf_iterator<char>()};
}
static std::uint16_t word(const std::vector<std::uint8_t>& b, std::size_t i) { return std::uint16_t(b[i] | (b[i+1] << 8)); }
static void checkBurst(const Burst& burst, const std::vector<std::uint8_t>& input) {
  assert(word(burst.bytes,0)==0xf872 && word(burst.bytes,2)==0x4e1f);
  assert(word(burst.bytes,4)==(burst.codec == Codec::Ac3 ? (1U | ((input[5] & 7U) << 8U)) : 0x15U));
  assert(word(burst.bytes,6)==(burst.codec == Codec::Ac3 ? input.size()*8 : input.size()));
  assert(burst.bytes.size()==(burst.codec == Codec::Ac3 ? 6144U : 24576U));
  assert(burst.duration_samples==1536 && burst.carrier_rate==(burst.codec == Codec::Ac3 ? 48000U : 192000U));
  assert(burst.source_rate==48000 && burst.source.size()==1 && burst.source[0].bytes==input.size());
  for (std::size_t i=0;i<input.size();i+=2) { assert(burst.bytes[8+i]==input[i+1]); assert(burst.bytes[8+i+1]==input[i]); }
  for (std::size_t i=8+input.size();i<burst.bytes.size();++i) assert(burst.bytes[i]==0);
}
static void structural() {
  Packer p(1); auto a=sample(Codec::Ac3); auto missing=a;
  auto reject = [&](const AdmittedCodedAu& input, Status expected) { Packer fresh(1); assert(fresh.offer(input)==expected); assert(fresh.offer(a)==Status::Closed); };
  missing.admitted_clear=false; reject(missing,Status::NotAdmitted);
  missing=a; missing.complete_au=false; reject(missing,Status::IncompleteAu);
  missing=a; missing.dependent_set_complete=false; reject(missing,Status::IncompleteAu);
  missing=a; missing.bytes.clear(); reject(missing,Status::InvalidHeader);
  missing=a; missing.bytes.resize(7); reject(missing,Status::InvalidHeader);
  missing=a; missing.bytes.push_back(0); reject(missing,Status::InvalidHeader);
  missing=a; missing.bytes[5]=0x48; reject(missing,Status::UnqualifiedProfile);
  missing=a; missing.bytes[5]=0x50; reject(missing,Status::UnqualifiedProfile);
  missing=a; missing.sample_rate=44100; reject(missing,Status::UnsupportedRate);
  missing=a; missing.generation=0; assert(p.offer(missing)==Status::StaleGeneration);
  missing=a; missing.codec=Codec::Eac3; reject(missing,Status::WrongCodec);
  assert(p.offer(a)==Status::Accepted); const auto* first=p.poll(); assert(first); const auto firstId=first->id; checkBurst(*first,a.bytes);
  auto b=sample(Codec::Ac3,2,1536); assert(p.offer(b)==Status::Accepted); assert(p.poll()==first && p.poll()->id==firstId);
  auto c=sample(Codec::Ac3,3,3072); assert(p.offer(c)==Status::Backpressure);
  assert(p.ack(0,firstId)==Status::StaleGeneration); assert(p.ack(1,firstId+1)==Status::NotFound);
  assert(p.ack(1,firstId)==Status::Accepted); assert(p.offer(c)==Status::Accepted);
  auto bad=sample(Codec::Ac3,4,5000); assert(p.offer(bad)==Status::Discontinuity);
  bad=sample(Codec::Ac3,4,4608); assert(p.offer(bad)==Status::Closed);
  Packer other(1); assert(other.offer(a)==Status::Accepted); bad=sample(Codec::Ac3,2,1536); bad.track="other";
  assert(other.offer(bad)==Status::Discontinuity);
  assert(p.reset(1,DiscardReason::Seek)==Status::StaleGeneration);
  assert(p.reset(2,DiscardReason::Seek)==Status::Accepted); assert(p.poll()==nullptr);
  assert(p.ack(1,firstId)==Status::StaleGeneration); assert(p.counters().discarded_bursts==2);
  assert(p.counters().accepted_source_bytes==384 && p.counters().acknowledged_source_bytes==128 && p.counters().discarded_source_bytes==256);
  assert(p.lastDiscardReason()==DiscardReason::Seek);
  auto e=sample(Codec::Eac3); e.generation=2;
  auto rejectE = [&](const AdmittedCodedAu& input) { Packer fresh(2); assert(fresh.offer(input)==Status::UnqualifiedProfile); assert(fresh.offer(e)==Status::Closed); };
  e.signaling=Signaling::Unknown; rejectE(e);
  e.signaling=Signaling::TypeAOrJoc; rejectE(e);
  e.signaling=Signaling::BaseConfirmed; e.signaling_receipt.clear(); rejectE(e);
  e.signaling_receipt="structural-only"; e.bytes[4]=0x00; e.duration_samples=256; rejectE(e);
  e.bytes[4]=0x30; e.duration_samples=1536; e.bytes[2]=0x40; rejectE(e);
  e.bytes[2]=0; assert(p.offer(e)==Status::Accepted); assert(p.finishComplete()==Status::Pending);
  auto id=p.poll()->id; assert(p.ack(2,id)==Status::Accepted); assert(p.finishComplete()==Status::Drained);
  assert(p.offer(e)==Status::Closed);
  assert(detail::follows({std::numeric_limits<std::int64_t>::max(),1},1,1536,{std::numeric_limits<std::int64_t>::max(),1})==false);
  assert(detail::follows({-1,48000},48000,1536,{1535,48000}));
}
static void accumulatorStructuralOnly() {
  detail::Accumulator a; auto e=sample(Codec::Eac3); e.duration_samples=256;
  assert(a.offer(e,1)==Status::Accepted && a.blocks()==1 && a.bytes()==128);
  assert(a.finish()==Status::IncompleteEos && a.blocks()==0 && a.discardedBytes()==128);
  e.pts={0,48000}; assert(a.offer(e,1)==Status::Accepted);
  auto bad=e; bad.pts={257,48000}; assert(a.offer(bad,1)==Status::Discontinuity);
  bad.pts={256,48000}; assert(a.offer(bad,1)==Status::Closed);
  a.reset(); e.bytes.resize(24568,0); assert(a.offer(e,1)==Status::Accepted);
  bad=e; bad.pts={256,48000}; bad.bytes.resize(2); assert(a.offer(bad,1)==Status::Oversize);
  assert(a.offer(bad,1)==Status::Closed); a.reset(); assert(a.blocks()==0);
  e=sample(Codec::Eac3); e.duration_samples=256;
  for (int i=0;i<6;i++) { e.pts={i*256,48000}; assert(a.offer(e,1)==Status::Accepted); }
  assert(a.blocks()==6 && a.finish()==Status::Pending); a.reset(); assert(a.finish()==Status::Drained);
}
static void oracle(const char* auPath, const char* burstPath, Codec codec) {
  auto input=read(auPath), reference=read(burstPath); auto a=sample(codec); a.bytes=input;
  a.signaling_receipt="ffmpeg-9.1-eac3enc-addbsie-zero";
  Packer p(1); assert(p.offer(a)==Status::Accepted); auto* burst=p.poll(); assert(burst); checkBurst(*burst,input);
  assert(burst->bytes==reference); assert(p.ack(1,burst->id)==Status::Accepted); assert(p.finishComplete()==Status::Drained);
}
int main(int argc,char** argv) {
  structural(); accumulatorStructuralOnly();
  if (argc==5) { oracle(argv[1],argv[2],Codec::Ac3); oracle(argv[3],argv[4],Codec::Eac3); }
  else assert(argc==1);
}
