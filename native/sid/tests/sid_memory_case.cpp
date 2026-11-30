#include "sid_session.h"
#include "sid_control.h"
#include <algorithm>
#include <cmath>
#include <cstdio>
#include <cstdlib>
#include <cstring>
#include <vector>
#define CHECK(x) do { if(!(x)){std::fprintf(stderr,"%s:%d: %s\n",__FILE__,__LINE__,#x);std::abort();} } while(0)
namespace {
struct Render { std::vector<int16_t> pcm; std::vector<uint8_t> gates; };
Render run(sid_session *s, size_t chunk) {
 Render r; const uint64_t checkpoints[]={9600,33600,57600,81600};size_t checkpoint=0;
 while(true) {
  const int16_t *p=nullptr;size_t n=0;sid_status status=sid_render(s,chunk,&p,&n);
  if(status==SID_INTERVAL_END)break;CHECK(status==SID_OK && n>0);
  if(checkpoint<4) n=std::min<uint64_t>(n,checkpoints[checkpoint]-r.pcm.size()/2);
  for(size_t i=0;i<n;i++)CHECK(p[2*i]==p[2*i+1]);
  r.pcm.insert(r.pcm.end(),p,p+2*n);CHECK(sid_consume(s,n)==SID_OK);
  if(checkpoint<4 && r.pcm.size()/2==checkpoints[checkpoint]) {uint8_t regs[32];CHECK(sid_registers(s,regs)==SID_OK);r.gates.push_back(regs[4]&1);++checkpoint;}
 }
 CHECK(r.pcm.size()==192000 && r.gates==std::vector<uint8_t>({1,0,1,0}));return r;
}
double rising_hz(const std::vector<int16_t>& pcm) {
 // Interior of the first on-window: 0.20–0.35 s. PAL VBI is 19656 cycles,
 // clock 985248.611 Hz; avoid startup/gate edges. Tolerance is +/-35 Hz.
 const size_t begin=9600,end=16800;unsigned crossings=0;int16_t lo=32767,hi=-32768;
 for(size_t frame=begin;frame<end;frame++){int16_t v=pcm[2*frame];lo=std::min(lo,v);hi=std::max(hi,v);if(pcm[2*(frame-1)]<=0 && v>0)++crossings;}
 CHECK(int(hi)-int(lo)>100);return double(crossings)*48000.0/double(end-begin);
}
}
int main() {
 MemoryInput input{sid_control()};auto source=sid_source_for(input);sid_session *s=nullptr;CHECK(sid_open(&source,96000,&s)==SID_OK);
 const uint8_t digest[]={0x10,0x1b,0x6f,0x1a,0xed,0x82,0xc1,0xbf,0xb5,0x16,0xa3,0x89,0x1c,0x89,0xf7,0x51,0x1e,0xac,0x43,0x15,0xc3,0x80,0x74,0x5a,0x9f,0xc0,0xbd,0x5b,0xfd,0x9e,0x95,0xf0};sid_info info{};CHECK(sid_inspect(s,&info)==SID_OK);CHECK(std::memcmp(info.source_sha256,digest,32)==0);CHECK(info.songs==2 && info.selected_song==1 && info.installed_sids==1);
 sid_session *other=nullptr;CHECK(sid_open(&source,96000,&other)==SID_RESOURCE_BUSY);
 const int16_t *p=nullptr,*same=nullptr;size_t n=0,m=0;CHECK(sid_consume(s,1)==SID_BAD_ARGUMENT);CHECK(sid_render(s,1,&p,&n)==SID_OK && n==1);CHECK(sid_consume(s,2)==SID_BAD_ARGUMENT);CHECK(sid_render(s,63,&p,&n)==SID_OK);std::vector<int16_t> first(p,p+2*n);CHECK(sid_consume(s,0)==SID_OK);CHECK(sid_consume(s,1)==SID_BAD_ARGUMENT);CHECK(sid_render(s,63,&same,&m)==SID_OK && m==n && std::equal(first.begin(),first.end(),same));CHECK(sid_consume(s,1)==SID_OK);CHECK(sid_consume(s,1)==SID_BAD_ARGUMENT);CHECK(sid_render(s,62,&same,&m)==SID_OK && m==n-1 && std::equal(first.begin()+2,first.end(),same));
 sid_request_epoch(s,2);CHECK(sid_seek(s,0,2)==SID_OK);Render one=run(s,257);CHECK(std::abs(rising_hz(one.pcm)-440)<35);
 sid_request_epoch(s,3);CHECK(sid_seek(s,12000,3)==SID_OK);CHECK(sid_render(s,63,&p,&n)==SID_OK);CHECK(std::equal(p,p+2*n,one.pcm.begin()+24000));
 sid_request_epoch(s,4);CHECK(sid_seek(s,96000,4)==SID_OK);CHECK(sid_render(s,1,&p,&n)==SID_INTERVAL_END);
 sid_request_epoch(s,5);CHECK(sid_select(s,2,5)==SID_OK);Render two=run(s,4096);CHECK(std::abs(rising_hz(two.pcm)-880)<35);CHECK(std::abs(rising_hz(two.pcm)/rising_hz(one.pcm)-2)<0.15);
 sid_request_epoch(s,6);CHECK(sid_select(s,1,6)==SID_OK);Render again=run(s,63);CHECK(one.pcm==again.pcm);sid_close(s);
 CHECK(sid_open(&source,96000,&s)==SID_OK);Render fresh=run(s,257);CHECK(one.pcm==fresh.pcm);sid_cancel(s);CHECK(sid_render(s,1,&p,&n)==SID_CANCELLED);sid_close(s);
}
