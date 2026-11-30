#include "sid_session.h"
#include "sid_control.h"
#include <cstdio>
#include <cstdlib>
#include <cstring>
#define CHECK(x) do { if(!(x)){std::fprintf(stderr,"%s:%d: %s\n",__FILE__,__LINE__,#x);std::abort();} } while(0)
int main(){
 MemoryInput i{sid_control()};auto src=sid_source_for(i);sid_session *s=nullptr;
 i.b.resize(12);src.size=i.b.size();CHECK(sid_open(&src,96000,&s)==SID_CORRUPT);
 i.b=sid_control();i.b[5]=5;src.size=i.b.size();CHECK(sid_open(&src,96000,&s)==SID_UNSUPPORTED_PROFILE);
 i.b=sid_control();i.b[119]|=1;CHECK(sid_open(&src,96000,&s)==SID_UNSUPPORTED_PROFILE);
 i.b=sid_control();std::memcpy(i.b.data(),"RSID",4);CHECK(sid_open(&src,96000,&s)==SID_NEEDS_ASSET);
 i.b=sid_control();i.b[8]=0xff;i.b[9]=0xf0;CHECK(sid_open(&src,96000,&s)==SID_CORRUPT);
 i.b=sid_control();src.rom_independent_attested=0;CHECK(sid_open(&src,96000,&s)==SID_NEEDS_ASSET);src.rom_independent_attested=1;CHECK(sid_open(&src,96000,&s)==SID_OK);CHECK(sid_select(s,3,2)==SID_INVALID_SONG);
 const int16_t *pcm=nullptr;size_t offered=0;CHECK(sid_render(s,1,&pcm,&offered)==SID_OK && offered==1);sid_request_epoch(s,3);CHECK(sid_consume(s,1)==SID_CANCELLED);sid_request_epoch(s,2);CHECK(sid_seek(s,0,2)==SID_CANCELLED);CHECK(sid_seek(s,0,3)==SID_OK);CHECK(sid_consume(s,1)==SID_BAD_ARGUMENT);sid_cancel(s);sid_close(s);
 i.b[22]^=1;CHECK(sid_open(&src,96000,&s)==SID_OK);sid_info changed{};CHECK(sid_inspect(s,&changed)==SID_OK);CHECK(changed.source_sha256[0]!=0x10 || changed.source_sha256[1]!=0x1b);sid_close(s);
}
