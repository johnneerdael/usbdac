#pragma once
#include "sid_session.h"
#include <atomic>
#include <cstdint>
#include <memory>
#include <mutex>
#include <vector>
#include <sidplayfp/SidTune.h>
#include <sidplayfp/sidplayfp.h>
#include <sidplayfp/builders/residfp.h>
struct sid_session {
 std::mutex lock; std::atomic<bool> cancelled{false}; std::atomic<uint64_t> requested_epoch{1}; bool valid=false;
 std::vector<uint8_t> bytes; uint8_t hash[32]{};
 std::vector<uint8_t> kernal, basic, character;
 // Destruction occurs in reverse declaration order: player, tune, builder.
 std::unique_ptr<ReSIDfpBuilder> builder; std::unique_ptr<SidTune> tune; std::unique_ptr<sidplayfp> player;
 int16_t mixed[2048]{}; size_t pending_start=0, pending_end=0, offered=0; uint64_t offer_epoch=0;
 uint64_t interval=0, frame=0, generated=0, discarded=0, cycles=0, epoch=1;
 uint32_t songs=0, song=1, installed=0;
};
sid_status sid_read_input(const sid_source *,sid_session *);
sid_status sid_validate_input(const std::vector<uint8_t>&,uint32_t *,uint32_t *,bool roms_available=false);
void sid_hash(const uint8_t *,size_t,uint8_t[32]);
sid_status sid_reset(sid_session *,uint32_t);
sid_status sid_generate(sid_session *);
