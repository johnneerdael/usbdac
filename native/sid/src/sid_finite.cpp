#include "sid_internal.h"
#include <algorithm>
#include <chrono>

sid_status sid_generate(sid_session *s) {
  if (s->cancelled.load()) return SID_CANCELLED;
  // play advances CPU cycles; mix consumes that cycle block's per-chip samples.
  int count = s->player->play(4096);
  if (count < 0 || count > 960 || size_t(count) * 2 > sizeof(s->mixed) / sizeof(s->mixed[0]))
    return SID_RENDER_FAILURE;
  if (s->player->mix(s->mixed, unsigned(count)) != unsigned(count) * 2)
    return SID_RENDER_FAILURE;
  if (s->cycles > UINT64_MAX - 4096 || s->generated > UINT64_MAX - unsigned(count))
    return SID_LIMIT;
  s->cycles += 4096;
  s->generated += unsigned(count);
  s->pending_start = 0;
  s->pending_end = unsigned(count);
  return SID_OK;
}

extern "C" sid_status sid_seek(sid_session *s, uint64_t target, uint64_t epoch) {
  if (!s || !epoch) return SID_BAD_ARGUMENT;
  try {
    std::lock_guard<std::mutex> guard(s->lock);
    s->offered = 0;
    s->offer_epoch = 0;
    if (s->cancelled.load() || s->requested_epoch.load() != epoch) return SID_CANCELLED;
    target = std::min(target, s->interval);
    sid_status status = sid_reset(s, s->song);
    if (status != SID_OK) return status;
    s->epoch = epoch;
    auto deadline = std::chrono::steady_clock::now() + std::chrono::seconds(10);
    while (s->frame < target) {
      if (s->requested_epoch.load() != epoch) {
        s->valid = false;
        return SID_CANCELLED;
      }
      if (std::chrono::steady_clock::now() > deadline) {
        s->valid = false;
        return SID_SEEK_UNAVAILABLE;
      }
      if (s->pending_start == s->pending_end) {
        status = sid_generate(s);
        if (status != SID_OK) {
          s->valid = false;
          return status;
        }
      }
      const size_t count = std::min<uint64_t>(s->pending_end - s->pending_start, target - s->frame);
      s->pending_start += count;
      s->frame += count;
      s->discarded += count;
    }
    if (target == s->interval) {
      s->discarded += s->pending_end - s->pending_start;
      s->pending_start = s->pending_end;
    }
    if (s->requested_epoch.load() != epoch) {
      s->valid = false;
      return SID_CANCELLED;
    }
    return SID_OK;
  } catch (...) { return SID_RENDER_FAILURE; }
}
