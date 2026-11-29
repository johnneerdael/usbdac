#include "sid_internal.h"
#include <sidplayfp/SidConfig.h>
#include <algorithm>
#include <chrono>
#include <new>

namespace {
std::atomic<bool> live{false};
}

sid_status sid_reset(sid_session *s, uint32_t song) {
  // The selected builder and tune outlive the player that references them.
  s->valid = false;
  s->offered = 0;
  s->offer_epoch = 0;
  s->player.reset();
  s->tune.reset();
  s->builder.reset();
  if (s->cancelled.load()) return SID_CANCELLED;

  s->builder.reset(new ReSIDfpBuilder("usbdac-reSIDfp"));
  s->builder->filter6581Curve(0.5);
  s->builder->filter6581Range(0.5);
  s->builder->filter8580Curve(0.5);
  s->tune.reset(new SidTune(s->bytes.data(), uint_least32_t(s->bytes.size())));
  if (!s->tune->getStatus() || s->tune->selectSong(song) != song) return SID_CORRUPT;

  s->player.reset(new sidplayfp());
  if (!s->kernal.empty()) s->player->setRoms(s->kernal.data(),s->basic.data(),s->character.data());
  SidConfig cfg = s->player->config();
  cfg.sidEmulation = s->builder.get();
  cfg.frequency = 48000;
  cfg.defaultC64Model = SidConfig::PAL;
  cfg.forceC64Model = false;
  cfg.defaultSidModel = SidConfig::MOS8580;
  cfg.forceSidModel = false;
  cfg.ciaModel = SidConfig::MOS6526;
  cfg.digiBoost = false;
  cfg.secondSidAddress = cfg.thirdSidAddress = 0;
  cfg.powerOnDelay = 0;
  cfg.samplingMethod = SidConfig::RESAMPLE_INTERPOLATE;
  if (!s->player->config(cfg) || !s->player->load(s->tune.get())) return SID_RENDER_FAILURE;
  s->player->initMixer(true);
  s->player->filter(0, true);
  uint8_t regs[32];
  s->installed = 0;
  for (unsigned chip = 0; chip < 3; ++chip)
    if (s->player->getSidStatus(chip, regs)) ++s->installed;
  if (s->installed != 1) return SID_RENDER_FAILURE;

  s->song = song;
  s->frame = s->generated = s->discarded = s->cycles = 0;
  s->pending_start = s->pending_end = 0;
  if (s->cancelled.load()) return SID_CANCELLED;
  s->valid = true;
  return SID_OK;
}

static sid_status sid_open_impl(const sid_source *source, const sid_roms *roms, uint64_t interval, sid_session **out) {
  if (!out || !interval) return SID_BAD_ARGUMENT;
  *out = nullptr;
  bool expected = false;
  if (!live.compare_exchange_strong(expected, true)) return SID_RESOURCE_BUSY;
  try {
    std::unique_ptr<sid_session> s(new sid_session());
    if (roms) {
      if (!roms->kernal || !roms->basic || !roms->character || roms->kernal_size != 8192 || roms->basic_size != 8192 || roms->character_size != 4096) { live.store(false); return SID_NEEDS_ASSET; }
      s->kernal.assign(roms->kernal,roms->kernal+roms->kernal_size);
      s->basic.assign(roms->basic,roms->basic+roms->basic_size);
      s->character.assign(roms->character,roms->character+roms->character_size);
    }
    s->interval = interval;
    sid_status status = sid_read_input(source, s.get());
    if (status == SID_OK) {
      auto deadline = std::chrono::steady_clock::now() + std::chrono::seconds(30);
      status = sid_reset(s.get(), s->song);
      if (status == SID_OK && std::chrono::steady_clock::now() > deadline) status = SID_LIMIT;
    }
    if (status == SID_OK && source->cancelled && source->cancelled(source->context)) status = SID_CANCELLED;
    if (status == SID_OK) {
      *out = s.release();
      return SID_OK;
    }
    s.reset();
    live.store(false);
    return status;
  } catch (const std::bad_alloc &) {
    live.store(false);
    return SID_LIMIT;
  } catch (...) {
    live.store(false);
    return SID_RENDER_FAILURE;
  }
}
extern "C" sid_status sid_open(const sid_source *source, uint64_t interval, sid_session **out) { return sid_open_impl(source,nullptr,interval,out); }
extern "C" sid_status sid_open_with_roms(const sid_source *source, const sid_roms *roms, uint64_t interval, sid_session **out) { return sid_open_impl(source,roms,interval,out); }

extern "C" sid_status sid_inspect(sid_session *s, sid_info *out) {
  if (!s || !out) return SID_BAD_ARGUMENT;
  try {
    std::lock_guard<std::mutex> guard(s->lock);
    if (s->cancelled.load() || s->requested_epoch.load() != s->epoch) return SID_CANCELLED;
    if (!s->valid) return SID_RENDER_FAILURE;
    *out = {};
    out->songs = s->songs;
    out->selected_song = s->song;
    out->installed_sids = s->installed;
    out->frame = s->frame;
    out->generated = s->generated;
    out->discarded = s->discarded;
    out->cycles = s->cycles;
    out->interval = s->interval;
    out->epoch = s->epoch;
    std::copy(s->hash, s->hash + 32, out->source_sha256);
    return SID_OK;
  } catch (...) { return SID_RENDER_FAILURE; }
}

extern "C" sid_status sid_render(sid_session *s, size_t frames, const int16_t **pcm, size_t *available) {
  if (!s || !pcm || !available || !frames) return SID_BAD_ARGUMENT;
  *pcm = nullptr;
  *available = 0;
  try {
    std::lock_guard<std::mutex> guard(s->lock);
    s->offered = 0;
    s->offer_epoch = 0;
    if (s->cancelled.load() || s->requested_epoch.load() != s->epoch) return SID_CANCELLED;
    if (!s->valid) return SID_RENDER_FAILURE;
    if (s->frame >= s->interval) return SID_INTERVAL_END;
    unsigned attempts = 0;
    while (s->pending_start == s->pending_end) {
      sid_status status = sid_generate(s);
      if (status != SID_OK) return status;
      if (++attempts > 8) return SID_RENDER_FAILURE;
    }
    if (s->cancelled.load() || s->requested_epoch.load() != s->epoch) return SID_CANCELLED;
    *available = std::min<uint64_t>(std::min(frames, s->pending_end - s->pending_start), s->interval - s->frame);
    *pcm = s->mixed + 2 * s->pending_start;
    s->offered = *available;
    s->offer_epoch = s->epoch;
    return SID_OK;
  } catch (...) { return SID_RENDER_FAILURE; }
}

extern "C" sid_status sid_consume(sid_session *s, size_t frames) {
  if (!s) return SID_BAD_ARGUMENT;
  try {
    std::lock_guard<std::mutex> guard(s->lock);
    if (s->cancelled.load() || s->requested_epoch.load() != s->epoch) {
      s->offered = 0;
      return SID_CANCELLED;
    }
    if (!s->valid) return SID_RENDER_FAILURE;
    const size_t offered = s->offered;
    const uint64_t offerEpoch = s->offer_epoch;
    // Every consume attempt retires the offer. A retry must render again.
    s->offered = 0;
    s->offer_epoch = 0;
    if (!offered || offerEpoch != s->epoch || frames > offered) return SID_BAD_ARGUMENT;
    s->pending_start += frames;
    s->frame += frames;
    if (s->frame == s->interval) {
      s->discarded += s->pending_end - s->pending_start;
      s->pending_start = s->pending_end;
    }
    return SID_OK;
  } catch (...) { return SID_RENDER_FAILURE; }
}

extern "C" sid_status sid_select(sid_session *s, uint32_t song, uint64_t epoch) {
  if (!s || !epoch) return SID_BAD_ARGUMENT;
  try {
    std::lock_guard<std::mutex> guard(s->lock);
    s->offered = 0;
    if (!song || song > s->songs) return SID_INVALID_SONG;
    if (s->requested_epoch.load() != epoch) return SID_CANCELLED;
    sid_status result = sid_reset(s, song);
    if (result == SID_OK && s->requested_epoch.load() != epoch) {
      s->valid = false;
      return SID_CANCELLED;
    }
    if (result == SID_OK) s->epoch = epoch;
    return result;
  } catch (...) { return SID_RENDER_FAILURE; }
}

extern "C" sid_status sid_registers(sid_session *s, uint8_t out[32]) {
  if (!s || !out) return SID_BAD_ARGUMENT;
  try {
    std::lock_guard<std::mutex> guard(s->lock);
    if (s->cancelled.load() || s->requested_epoch.load() != s->epoch) return SID_CANCELLED;
    return s->valid && s->player->getSidStatus(0, out) ? SID_OK : SID_RENDER_FAILURE;
  } catch (...) { return SID_RENDER_FAILURE; }
}

extern "C" void sid_request_epoch(sid_session *s, uint64_t epoch) {
  if (!s) return;
  uint64_t current = s->requested_epoch.load();
  while (epoch > current && !s->requested_epoch.compare_exchange_weak(current, epoch)) {}
}
extern "C" void sid_cancel(sid_session *s) { if (s) s->cancelled.store(true); }
extern "C" sid_status sid_close(sid_session *s) {
  if (!s) return SID_BAD_ARGUMENT;
  try {
    s->cancelled.store(true);
    {
      std::lock_guard<std::mutex> guard(s->lock);
      s->offered = 0;
      s->player.reset();
      s->tune.reset();
      s->builder.reset();
    }
    delete s;
    live.store(false);
    return SID_OK;
  } catch (...) { return SID_RETIREMENT_FAILED; }
}
extern "C" const char *sid_status_name(sid_status status) {
  static const char *names[] = {"OK", "POLICY_INTERVAL_END", "BadArgument", "SourceIO", "SourceChanged", "CorruptData", "UnsupportedProfile", "NeedsAsset", "InvalidSubsong", "ResourceBusy", "Limit", "Cancelled", "SeekUnavailable", "RenderFailure", "RetirementFailed"};
  return unsigned(status) < sizeof(names) / sizeof(names[0]) ? names[status] : "Unknown";
}
