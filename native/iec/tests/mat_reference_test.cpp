// SPDX-License-Identifier: GPL-3.0-only
#ifdef NDEBUG
#error "MAT reference tests require active assertions"
#endif
#include "truehd_mat.hpp"
#include "mat_assembler.hpp"
#include "mat_sha256.hpp"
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
static std::uint16_t word(const MatBurst& b,unsigned p) { return std::uint16_t(b.bytes[p]|(b.bytes[p+1]<<8)); }
static void run(const char* streamPath,const char* packetsPath,const char* oraclePath,const char* spansPath,MatCodec codec) {
  const auto input=load(streamPath); std::ifstream packets(packetsPath); assert(packets.good()); std::ifstream oracle(oraclePath,std::ios::binary); assert(oracle.good());
  std::ifstream expectedSpans(spansPath); assert(expectedSpans.good());
  bool expectedCrossBurst=false; std::map<std::uint64_t,std::uint64_t> expectedPriorBurst;
  std::uint64_t eb0=0,ea0=0,eo0=0,el0=0,ep0=0;
  while(expectedSpans>>eb0>>ea0>>eo0>>el0>>ep0) {
    const auto found=expectedPriorBurst.find(ea0);
    if(found!=expectedPriorBurst.end() && found->second!=eb0) expectedCrossBurst=true;
    expectedPriorBurst[ea0]=eb0;
  }
  assert(expectedSpans.eof()); expectedSpans.clear(); expectedSpans.seekg(0);
  const std::string oracleName(oraclePath);
  const bool hashMode=oracleName.size()>=7 && oracleName.substr(oracleName.size()-7)==".sha256";
  const std::uint8_t abc[]={'a','b','c'};
  assert(matSha256(abc,3)=="ba7816bf8f01cfea414140de5dae2223b00361a396177a9cb410ff61f20015ad");
  TrueHdMatPacker packer(1); std::map<std::uint64_t,std::vector<std::uint8_t>> original;
  std::map<std::uint64_t,std::size_t> nextOffset;
  std::map<std::uint64_t,std::uint64_t> priorBurst;
  bool crossBurst=false;
  std::uint64_t index=0, compared=0, extra=0, acked=0; std::size_t off=0,size=0; unsigned timing=0, previous=0; bool rolled=false;
  std::string line; std::size_t nextPacketOffset=0;
  while(std::getline(packets,line)) {
    std::istringstream row(line); std::string extraField;
    assert(bool(row>>off>>size>>timing) && !(row>>extraField));
    assert(size>=10 && off==nextPacketOffset && off<=input.size() && size<=input.size()-off);
    nextPacketOffset=off+size; ++index;
    std::vector<std::uint8_t> bytes(input.begin()+off,input.begin()+off+size); original[index]=bytes;
    assert(timing==((unsigned(bytes[2])<<8U)|bytes[3]));
    if(index>1) { assert(static_cast<std::uint16_t>(timing-previous)==40); if(timing<previous) rolled=true; }
    previous=timing;
    // Exercise actual AU reassembly with boundaries that move across each input.
    MatAssembler assembler(1); auto split=std::min<std::size_t>(index%size,size);
    auto part=assembler.append(1,bytes.data(),split); assert(part==MatStatus::Pending || part==MatStatus::Accepted);
    assert(assembler.append(1,bytes.data()+split,size-split)==MatStatus::Accepted);
    std::vector<std::uint8_t> assembled; assert(assembler.take(1,assembled)==MatStatus::Accepted && assembled==bytes);
    MatAu au{codec,"reference-occurrence","reference-track",1,1,index,{static_cast<std::int64_t>((index-1)*40),48000},48000,
      true,true,true,"signed-ffmpeg-9.1-channel-encoder",std::move(assembled)};
    assert(packer.offer(au,index)==MatStatus::Accepted);
    while(const auto* burst=packer.poll()) {
      const auto id=burst->id; assert(word(*burst,0)==0xf872 && word(*burst,2)==0x4e1f && word(*burst,4)==0x16 && word(*burst,6)==61424);
      for(unsigned p=61432;p<61440;++p) assert(burst->bytes[p]==0);
      const auto burstIndex=compared+extra; bool matchedPrefix=false;
      if(hashMode) {
        std::string expectedHash;
        if(std::getline(oracle,expectedHash)) { assert(expectedHash.size()==64 && matSha256(burst->bytes.data(),burst->bytes.size())==expectedHash); matchedPrefix=true; }
      } else {
        std::array<std::uint8_t,61440> expected{}; oracle.read(reinterpret_cast<char*>(expected.data()),expected.size());
        const auto got=oracle.gcount(); if(got) { assert(got==61440 && burst->bytes==expected); matchedPrefix=true; }
      }
      if(matchedPrefix) ++compared; else ++extra;
      for(const auto& span:burst->spans) if(span.kind==MatSpanKind::Source) {
        if(matchedPrefix) {
          std::uint64_t eb=0,ea=0,eo=0,el=0,ep=0;
          assert(bool(expectedSpans>>eb>>ea>>eo>>el>>ep));
          assert(eb==burstIndex && ea==span.au_id && eo==span.input_offset && el==span.length && ep==span.payload_offset);
        }
        assert(span.input_offset==nextOffset[span.au_id]);
        if(nextOffset[span.au_id]>0 && priorBurst[span.au_id]!=burstIndex) crossBurst=true;
        nextOffset[span.au_id]+=span.length; priorBurst[span.au_id]=burstIndex;
        const auto& source=original.at(span.au_id); assert(span.input_offset<=source.size() && span.length<=source.size()-span.input_offset);
        for(unsigned n=0;n<span.length;++n) assert(burst->bytes[8+((span.payload_offset+n)^1U)]==source[span.input_offset+n]);
        acked+=span.length;
      }
      assert(packer.ack(1,id)==MatStatus::Accepted);
    }
  }
  assert(nextPacketOffset==input.size() && rolled && crossBurst==expectedCrossBurst && compared>0); char extraByte; assert(!oracle.get(extraByte));
  std::uint64_t leftover; assert(!(expectedSpans>>leftover));
  const auto finish=packer.finish(); assert(finish==MatStatus::IncompleteMatResidual || finish==MatStatus::Drained);
  const auto remaining=packer.residual(); assert(packer.counters().accepted_source_bytes==acked+remaining.source_bytes);
  std::cout<<(codec==MatCodec::TrueHd?"truehd":"mlp")<<" packets="<<index<<" oracle_bursts="<<compared<<" additional_host_bursts_unqualified="<<extra
    <<" cross_burst_au_observed="<<(crossBurst?"true":"false")<<" residual_source_bytes="<<remaining.source_bytes<<" nominal_samples_touched="<<remaining.nominal_samples_touched<<"\n";
}
int main(int argc,char** argv) { assert(argc==9); run(argv[1],argv[2],argv[3],argv[4],MatCodec::TrueHd); run(argv[5],argv[6],argv[7],argv[8],MatCodec::Mlp); }
