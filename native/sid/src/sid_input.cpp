#include "sid_internal.h"
#include <algorithm>
#include <chrono>
#include <cstring>
namespace { unsigned be16(const uint8_t *p) { return (unsigned(p[0])<<8)|p[1]; } }
sid_status sid_validate_input(const std::vector<uint8_t>& b,uint32_t *songs,uint32_t *start,bool roms_available) {
 if(b.size()<4) return SID_CORRUPT;
 bool rsid=!std::memcmp(b.data(),"RSID",4);
 if(rsid&&!roms_available) return SID_NEEDS_ASSET;
 if(!rsid&&std::memcmp(b.data(),"PSID",4)) return SID_UNSUPPORTED_PROFILE;
 if(b.size()<124) return SID_CORRUPT;
 unsigned version=be16(&b[4]);
 if((!roms_available&&version!=2)||(roms_available&&(version<2||version>4))) return SID_UNSUPPORTED_PROFILE;
 unsigned offset=be16(&b[6]), load=be16(&b[8]), init=be16(&b[10]), play=be16(&b[12]);
 unsigned count=be16(&b[14]), first=be16(&b[16]), flags=be16(&b[118]);
 if(offset<124 || offset>=b.size() || !count || count>256 || !first || first>count) return SID_CORRUPT;
 if(roms_available) {
  if((flags&1) || b[122] || b[123]) return SID_UNSUPPORTED_PROFILE; // no MUS or extra SID chips
  if(rsid && (load || play || b[18] || b[19] || b[20] || b[21])) return SID_CORRUPT;
  if(!load) { if(b.size()-offset<3) return SID_CORRUPT; load=unsigned(b[offset])|(unsigned(b[offset+1])<<8); offset+=2; }
  if(!load || b.size()-offset>65536u-load) return SID_CORRUPT;
  // libsidplayfp validates RSID/BASIC entry semantics against the supplied ROM set.
  if(!rsid && ((!init || init<load || init>=load+b.size()-offset) || (!play || play<load || play>=load+b.size()-offset))) return SID_CORRUPT;
  *songs=count;*start=first;return SID_OK;
 }
 if(!load || !init || !play) return SID_CORRUPT;
 if((b.size()-offset)>65536u-load || init<load || init>=load+b.size()-offset || play<load || play>=load+b.size()-offset) return SID_CORRUPT;
 // This experimental structural profile does not establish ROM independence.
 if(flags!=0x24 || b[18] || b[19] || b[20] || b[21] || b[120] || b[121] || b[122] || b[123]) return SID_UNSUPPORTED_PROFILE;
 *songs=count; *start=first; return SID_OK;
}
sid_status sid_read_input(const sid_source *source,sid_session *s) {
 if(!source || !source->read_at || !source->size) return SID_BAD_ARGUMENT;
 if(source->size>8u*1024u*1024u) return SID_LIMIT;
 auto deadline=std::chrono::steady_clock::now()+std::chrono::seconds(30);
 if(source->validate) { int result=source->validate(source->context); if(result) return result==3?SID_CANCELLED:result==4?SID_SOURCE_CHANGED:SID_SOURCE_IO; }
 s->bytes.resize(static_cast<size_t>(source->size)); size_t off=0;
 while(off<s->bytes.size()) {
  if(s->cancelled.load() || (source->cancelled && source->cancelled(source->context))) return SID_CANCELLED;
  if(std::chrono::steady_clock::now()>deadline) return SID_LIMIT;
  size_t want=std::min<size_t>(65536,s->bytes.size()-off);
  int64_t n=source->read_at(source->context,off,s->bytes.data()+off,want);
  if(n<=0 || uint64_t(n)>want) return SID_SOURCE_IO;
  off+=size_t(n);
 }
 if(source->validate) { int result=source->validate(source->context); if(result) return result==3?SID_CANCELLED:result==4?SID_SOURCE_CHANGED:SID_SOURCE_IO; }
 bool roms=s->kernal.size()==8192 && s->basic.size()==8192 && s->character.size()==4096;
 sid_status status=sid_validate_input(s->bytes,&s->songs,&s->song,roms); if(status!=SID_OK) return status;
 if(!source->rom_independent_attested && !roms) return SID_NEEDS_ASSET;
 sid_hash(s->bytes.data(),s->bytes.size(),s->hash);
 return std::chrono::steady_clock::now()>deadline?SID_LIMIT:SID_OK;
}
