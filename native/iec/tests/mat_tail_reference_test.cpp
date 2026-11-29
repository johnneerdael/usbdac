// SPDX-License-Identifier: GPL-3.0-only
#ifdef NDEBUG
#error "MAT tail reference tests require active assertions"
#endif
#include "truehd_mat.hpp"
#include "mat_sha256.hpp"
#include <array>
#include <cassert>
#include <cstdint>
#include <fstream>
#include <iostream>
#include <iterator>
#include <map>
#include <sstream>
#include <string>
#include <vector>
using namespace usbdac::iec;
static std::vector<std::uint8_t> load(const char* path) { std::ifstream f(path,std::ios::binary); assert(f.good()); return {std::istreambuf_iterator<char>(f),{}}; }
static void run(const char* streamPath,const char* packetsPath,const char* oraclePath,const char* spansPath,MatCodec codec) {
  const auto input=load(streamPath); std::ifstream packets(packetsPath),oracle(oraclePath,std::ios::binary),spans(spansPath);
  assert(packets.good() && oracle.good() && spans.good());
  const std::string name(oraclePath); const bool hashMode=name.size()>=7 && name.substr(name.size()-7)==".sha256";
  TrueHdMatPacker packer(1); std::map<std::uint64_t,std::vector<std::uint8_t>> original;
  std::map<std::uint64_t,std::size_t> nextOffset; std::uint64_t index=0,matched=0,sourceBytes=0; bool finalSeen=false,rolled=false;
  unsigned prior=0; std::size_t nextPacket=0;
  auto consume=[&]() {
    while(const auto* b=packer.poll()) {
      const auto id=b->id; const auto burstIndex=matched;
      if(hashMode) { std::string expected; assert(bool(std::getline(oracle,expected))); assert(expected.size()==64 && matSha256(b->bytes.data(),b->bytes.size())==expected); }
      else { std::array<std::uint8_t,61440> expected{}; oracle.read(reinterpret_cast<char*>(expected.data()),expected.size()); assert(oracle.gcount()==61440 && b->bytes==expected); }
      if(b->candidate_finalized) { assert(!finalSeen && matched==99 && b->last_source_au_samples==40); finalSeen=true; }
      for(const auto& span:b->spans) if(span.kind==MatSpanKind::Source) {
        std::uint64_t eb=0,ea=0,eo=0,el=0,ep=0; assert(bool(spans>>eb>>ea>>eo>>el>>ep));
        assert(eb==burstIndex && ea==span.au_id && eo==span.input_offset && el==span.length && ep==span.payload_offset);
        assert(span.input_offset==nextOffset[span.au_id]); nextOffset[span.au_id]+=span.length;
        const auto& au=original.at(span.au_id); assert(span.input_offset<=au.size() && span.length<=au.size()-span.input_offset);
        for(unsigned i=0;i<span.length;++i) assert(b->bytes[8+((span.payload_offset+i)^1U)]==au[span.input_offset+i]);
        sourceBytes+=span.length;
      }
      assert(packer.ack(1,id)==MatStatus::Accepted); ++matched;
    }
  };
  std::string line;
  while(std::getline(packets,line)) {
    std::size_t off=0,size=0; unsigned timing=0; std::string extra; std::istringstream row(line);
    assert(bool(row>>off>>size>>timing) && !(row>>extra)); assert(off==nextPacket && size>=10 && off<=input.size() && size<=input.size()-off);
    nextPacket=off+size; ++index; std::vector<std::uint8_t> bytes(input.begin()+off,input.begin()+off+size); original[index]=bytes;
    assert(timing==((unsigned(bytes[2])<<8U)|bytes[3])); if(index>1) { assert(static_cast<std::uint16_t>(timing-prior)==40); if(timing<prior) rolled=true; } prior=timing;
    MatAu au{codec,"reference-occurrence","reference-track",1,1,index,{static_cast<std::int64_t>((index-1)*40),48000},48000,true,true,true,"signed-ffmpeg-9.1-channel-encoder",std::move(bytes)};
    assert(packer.offer(au,index)==MatStatus::Accepted); consume();
  }
  assert(index==2400 && nextPacket==input.size() && rolled && matched==99);
  assert(packer.residual().source_bytes==2576);
  assert(packer.finishCandidate(1,MatEofEvidence::CompleteAuEof)==MatStatus::Pending);
  assert(packer.finishCandidate(1,MatEofEvidence::CompleteAuEof)==MatStatus::Pending);
  consume(); assert(finalSeen && matched==100);
  assert(packer.finishCandidate(1,MatEofEvidence::CompleteAuEof)==MatStatus::Drained);
  assert(packer.finishCandidate(1,MatEofEvidence::CompleteAuEof)==MatStatus::Drained && !packer.poll());
  assert(packer.counters().accepted_source_bytes==input.size() && sourceBytes==input.size());
  assert(packer.counters().acknowledged_source_bytes==input.size() && packer.residual().source_bytes==0);
  char extra; std::uint64_t left; assert(!oracle.get(extra) && !(spans>>left));
  std::cout<<(codec==MatCodec::TrueHd?"truehd":"mlp")<<" prefix_bursts=99 final_bursts=1 coded_source_bytes="<<sourceBytes<<"\n";
}
int main(int argc,char** argv) { assert(argc==9); run(argv[1],argv[2],argv[3],argv[4],MatCodec::TrueHd); run(argv[5],argv[6],argv[7],argv[8],MatCodec::Mlp); }
