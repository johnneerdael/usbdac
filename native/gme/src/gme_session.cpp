#include "gme_internal.h"
#include <algorithm>
#include <climits>
#include <cstring>
#include <gme/gme.h>
#include <memory>
#include <new>
#include <utility>

static_assert(sizeof(short) == 2 && sizeof(int16_t) == 2,
              "GME requires signed 16-bit short samples");

namespace {
ug_status copy_text(char *dst, size_t capacity, const char *src) {
  if (!src) {
    dst[0] = 0;
    return UG_OK;
  }
  size_t n = 0;
  while (n < capacity && src[n])
    ++n;
  if (n == capacity)
    return UG_LIMIT;
  std::memcpy(dst, src, n);
  dst[n] = 0;
  return UG_OK;
}
ug_status warning(ug_session *s) {
  const char *w = gme_warning(s->emu);
  if (!w)
    return UG_OK;
  ug_error_set(w);
  ug_status status = copy_text(s->info.warning, sizeof(s->info.warning), w);
  return status == UG_OK ? UG_CORRUPT : status;
}
ug_status create(ug_session *s, uint32_t track, Music_Emu **out,
                 ug_info *candidate) {
  Music_Emu *e = nullptr;
  const char *error = gme_open_data(
      s->image.data(), static_cast<long>(s->image.size()), &e, 48000);
  if (error || !e) {
    ug_error_set(error);
    if (e)
      gme_delete(e);
    return UG_CORRUPT;
  }
  if (const char *w = gme_warning(e)) {
    ug_error_set(w);
    ug_status status =
        copy_text(candidate->warning, sizeof(candidate->warning), w);
    gme_delete(e);
    return status == UG_OK ? UG_CORRUPT : status;
  }
  gme_type_t expected = ug_expected_type(s->table.profile);
  if (!expected || gme_type(e) != expected ||
      gme_track_count(e) != static_cast<int>(s->table.logical_count)) {
    gme_delete(e);
    return UG_CORRUPT;
  }
  gme_set_autoload_playback_limit(e, 0);
  gme_ignore_silence(e, 1);
  gme_set_tempo(e, 1.0);
  gme_enable_accuracy(e, 1);
  gme_disable_echo(e, 0);
  gme_set_stereo_depth(e, 0.0);
  gme_equalizer_t eq{};
  eq.treble = 0.0;
  eq.bass = 90.0;
  gme_set_equalizer(e, &eq);
  gme_equalizer(e, &eq);
  if (eq.treble != 0.0 || eq.bass != 90.0) {
    gme_delete(e);
    return UG_UNSUPPORTED;
  }
  candidate->equalizer_treble = eq.treble;
  candidate->equalizer_bass = eq.bass;
  candidate->autoload_limit = gme_autoload_playback_limit(e);
  if (gme_autoload_playback_limit(e) != 0) {
    gme_delete(e);
    return UG_RENDER_FAILED;
  }
  error = gme_start_track(e, static_cast<int>(track));
  if (error) {
    ug_error_set(error);
    gme_delete(e);
    return UG_RENDER_FAILED;
  }
  *out = e;
  return UG_OK;
}
} // namespace
ug_status ug_open_track(ug_session *s, uint32_t track) {
  if (track >= s->info.programs)
    return UG_INVALID_PROGRAM;
  Music_Emu *next = nullptr;
  ug_info metadata = s->info;
  ug_status status = create(s, track, &next, &metadata);
  if (status != UG_OK)
    return status;
  status = ug_read_program_metadata(s, next, track, &metadata);
  if (status != UG_OK) {
    gme_delete(next);
    return status;
  }
  if (const char *w = gme_warning(next)) {
    ug_error_set(w);
    gme_delete(next);
    return UG_CORRUPT;
  }
  if (s->cancelled.load()) {
    gme_delete(next);
    return UG_CANCELLED;
  }
  if (s->emu)
    gme_delete(s->emu);
  s->emu = next;
  s->info = metadata;
  s->info.interval_frames = s->prepared_interval;
  s->info.selected_program = track;
  s->info.frame_cursor = 0;
  s->info.generated_frames = 0;
  s->info.engine_ended_early = 0;
  s->policy = UG_FIXED_INTERVAL;
  s->end_reason = UG_END_NONE;
  s->observed_end = false;
  s->observation_start = s->observation_end = 0;
  s->configuration_open = true;
  s->cached_endpoint = s->cached_endpoint_ack = false;
  s->cache_reason = UG_END_NONE;
  s->info.warning[0] = 0;
  s->pending.clear();
  s->pending_offset = 0;
  s->offered = 0;
  s->ready = true;
  status = warning(s);
  if (status != UG_OK)
    s->ready = false;
  return status;
}
ug_status ug_prepare(const ug_source *source, uint64_t interval,
                     ug_session **out) {
  ug_error_set(nullptr);
  if (!out)
    return UG_BAD_ARGUMENT;
  *out = nullptr;
  if (interval == 0 || interval > uint64_t(INT_MAX) / 2)
    return UG_LIMIT;
  try {
    std::unique_ptr<ug_session> s(new ug_session);
    ug_status status = ug_load_input(source, s.get());
    if (status != UG_OK)
      return status;
    auto metadata_deadline = ug_clock::now() + std::chrono::seconds(30);
    Music_Emu *info = nullptr;
    const char *error =
        gme_open_data(s->image.data(), static_cast<long>(s->image.size()),
                      &info, gme_info_only);
    if (error || !info) {
      ug_error_set(error);
      if (info)
        gme_delete(info);
      return UG_CORRUPT;
    }
    if ((source->cancelled && source->cancelled(source->context)) ||
        s->cancelled.load()) {
      gme_delete(info);
      return UG_CANCELLED;
    }
    if (ug_deadline(metadata_deadline)) {
      gme_delete(info);
      return UG_LIMIT;
    }
    status = ug_crosscheck_programs(s.get(), info, source, metadata_deadline);
    if (status != UG_OK) {
      gme_delete(info);
      return status;
    }
    s->info.programs = s->table.logical_count;
    s->info.sample_rate = 48000;
    s->info.interval_frames = interval;
    s->prepared_interval = interval;
    ug_info metadata = s->info;
    status = ug_read_program_metadata(s.get(), info, 0, &metadata);
    if (status == UG_OK)
      s->info = metadata;
    const char *w = gme_warning(info);
    if (w && status == UG_OK) {
      ug_error_set(w);
      status = UG_CORRUPT;
    }
    gme_delete(info);
    if (status != UG_OK)
      return status;
    if ((source->cancelled && source->cancelled(source->context)) ||
        s->cancelled.load())
      return UG_CANCELLED;
    if (ug_deadline(metadata_deadline))
      return UG_LIMIT;
    int identity = source->validate(source->context);
    if (identity != 0)
      return identity == 3   ? UG_CANCELLED
             : identity == 4 ? UG_SOURCE_CHANGED
                             : UG_SOURCE_IO;
    if (ug_deadline(metadata_deadline))
      return UG_LIMIT;
    *out = s.release();
    return UG_OK;
  } catch (const std::bad_alloc &) {
    return UG_LIMIT;
  } catch (...) {
    return UG_RENDER_FAILED;
  }
}
ug_status ug_inspect(const ug_session *s, ug_info *out) {
  if (!s || !out)
    return UG_BAD_ARGUMENT;
  if (s->cancelled.load())
    return UG_CANCELLED;
  *out = s->info;
  out->active = s->ready;
  return UG_OK;
}
ug_status ug_select(ug_session *s, uint32_t program, uint64_t epoch) {
  ug_error_set(nullptr);
  if (!s || epoch <= s->info.epoch)
    return UG_BAD_ARGUMENT;
  if (s->cancelled.load())
    return UG_CANCELLED;
  if (program >= s->info.programs)
    return UG_INVALID_PROGRAM;
  s->ready = false;
  s->info.epoch = epoch;
  s->pending.clear();
  s->pending_offset = 0;
  s->offered = 0;
  return ug_open_track(s, program);
}
ug_status ug_configure_termination(ug_session *s, ug_end_policy policy,
                                   uint64_t ceiling) {
  if (!s || !s->ready || !s->emu || s->cancelled.load() ||
      (policy != UG_FIXED_INTERVAL && policy != UG_AUTOMATIC_END) ||
      ceiling == 0 || ceiling > uint64_t(INT_MAX) / 2 ||
      s->info.generated_frames != 0 || s->info.frame_cursor != 0 ||
      !s->pending.empty() || s->offered != 0 || !s->configuration_open)
    return UG_BAD_ARGUMENT;
  s->policy = policy;
  s->info.interval_frames = ceiling;
  s->end_reason = UG_END_NONE;
  s->observed_end = false;
  s->observation_start = s->observation_end = 0;
  s->configuration_open = false;
  s->cached_endpoint = s->cached_endpoint_ack = false;
  return UG_OK;
}
ug_status ug_termination_snapshot(const ug_session *s, ug_termination *out) {
  if (!s || !out || !s->ready || s->cancelled.load())
    return UG_BAD_ARGUMENT;
  *out = {};
  out->version = 1;
  out->policy = s->policy;
  out->quantum = 1024;
  out->reason = s->end_reason;
  out->ceiling = s->info.interval_frames;
  out->generated = s->info.generated_frames;
  out->consumed = s->info.frame_cursor;
  out->has_observation = s->observed_end;
  out->observation_start = s->observation_start;
  out->observation_end = s->observation_end;
  out->has_endpoint = s->end_reason != UG_END_NONE;
  out->cached_endpoint_ack = s->cached_endpoint_ack;
  out->endpoint = s->end_reason == UG_ENGINE_END_OBSERVED_BLOCK
                      ? s->observation_end : s->info.interval_frames;
  return UG_OK;
}
ug_status ug_render(ug_session *s, size_t requested, const int16_t **samples,
                    size_t *frames) {
  ug_error_set(nullptr);
  if (!s || !samples || !frames || requested == 0 || requested > 4096)
    return UG_BAD_ARGUMENT;
  *samples = nullptr;
  *frames = 0;
  if (s->cancelled.load())
    return UG_CANCELLED;
  if (!s->emu || !s->ready)
    return UG_BAD_ARGUMENT;
  s->configuration_open = false;
  if (s->pending_offset == s->pending.size() / 2) {
    s->pending.clear();
    s->pending_offset = 0;
    if (s->end_reason != UG_END_NONE || s->info.frame_cursor >= s->info.interval_frames)
      return UG_INTERVAL_END;
    s->cached_endpoint_ack = false;
    size_t n = static_cast<size_t>(std::min<uint64_t>(
        1024, s->info.interval_frames - s->info.generated_frames));
    try {
      s->pending.resize(n * 2);
    } catch (...) {
      return UG_LIMIT;
    }
    const char *error =
        gme_play(s->emu, static_cast<int>(n * 2), s->pending.data());
    if (error) {
      ug_error_set(error);
      s->pending.clear();
      s->ready = false;
      return UG_RENDER_FAILED;
    }
    if (s->cancelled.load()) {
      s->pending.clear();
      s->ready = false;
      return UG_CANCELLED;
    }
    ug_status status = warning(s);
    if (status != UG_OK) {
      s->pending.clear();
      s->ready = false;
      return status;
    }
    if (gme_track_ended(s->emu) && !s->observed_end) {
      s->observed_end = true;
      s->observation_start = s->info.generated_frames;
      s->observation_end = s->info.generated_frames + n;
      s->info.engine_ended_early = s->observation_end < s->info.interval_frames;
      if (s->policy == UG_AUTOMATIC_END)
        s->end_reason = UG_ENGINE_END_OBSERVED_BLOCK;
    }
    s->info.generated_frames += n;
    if (s->info.generated_frames == s->info.interval_frames && s->end_reason == UG_END_NONE)
      s->end_reason = UG_POLICY_INTERVAL_END;
    if (s->end_reason != UG_END_NONE) {
      s->cached_endpoint = true;
      s->cache_reason = s->end_reason;
      s->cache_endpoint = s->end_reason == UG_ENGINE_END_OBSERVED_BLOCK
                              ? s->observation_end : s->info.interval_frames;
      s->cache_observation_start = s->observation_start;
      s->cache_observation_end = s->observation_end;
    }
  }
  if (s->cancelled.load()) {
    s->offered = 0;
    return UG_CANCELLED;
  }
  s->offered = std::min(requested, s->pending.size() / 2 - s->pending_offset);
  *samples = s->pending.data() + s->pending_offset * 2;
  *frames = s->offered;
  return UG_OK;
}
ug_status ug_consume(ug_session *s, size_t frames) {
  if (!s || !s->ready || frames > s->offered)
    return UG_BAD_ARGUMENT;
  if (s->cancelled.load())
    return UG_CANCELLED;
  s->pending_offset += frames;
  s->info.frame_cursor += frames;
  s->offered = 0;
  return UG_OK;
}
ug_status ug_seek(ug_session *s, uint64_t target, uint64_t epoch) {
  ug_error_set(nullptr);
  if (!s || !s->emu || epoch <= s->info.epoch)
    return UG_BAD_ARGUMENT;
  if (s->cancelled.load())
    return UG_CANCELLED;
  s->configuration_open = false;
  if (target > s->info.interval_frames)
    target = s->info.interval_frames;
  if (s->cached_endpoint && target >= s->cache_endpoint) {
    s->info.frame_cursor = s->cache_endpoint;
    s->info.epoch = epoch;
    s->pending.clear();
    s->pending_offset = s->offered = 0;
    s->end_reason = s->cache_reason;
    s->observed_end = s->cache_observation_end != 0;
    s->observation_start = s->cache_observation_start;
    s->observation_end = s->cache_observation_end;
    s->info.engine_ended_early = s->observed_end && s->observation_end < s->info.interval_frames;
    s->cached_endpoint_ack = true;
    return UG_OK;
  }
  if (target == s->info.interval_frames && s->policy == UG_FIXED_INTERVAL) {
    s->info.frame_cursor = target;
    s->info.epoch = epoch;
    s->pending.clear();
    s->pending_offset = s->offered = 0;
    s->end_reason = UG_POLICY_INTERVAL_END;
    s->cached_endpoint_ack = true;
    return UG_OK;
  }
  auto deadline = ug_clock::now() + std::chrono::seconds(10);
  Music_Emu *next = nullptr;
  ug_info metadata = s->info;
  ug_status status = create(s, s->info.selected_program, &next, &metadata);
  if (status != UG_OK)
    return status;
  status =
      ug_read_program_metadata(s, next, s->info.selected_program, &metadata);
  if (status != UG_OK) {
    gme_delete(next);
    return status;
  }
  std::vector<int16_t> block;
  uint64_t cursor = 0;
  uint64_t actual = target;
  uint64_t observed_start = 0, observed_end = 0;
  bool observed = false;
  ug_end_reason reason = UG_END_NONE;
  size_t pending_offset = 0;
  while (cursor < target) {
    if (s->cancelled.load()) {
      gme_delete(next);
      return UG_CANCELLED;
    }
    if (ug_deadline(deadline)) {
      gme_delete(next);
      return UG_SEEK_UNAVAILABLE;
    }
    size_t n = static_cast<size_t>(std::min<uint64_t>(1024, s->info.interval_frames - cursor));
    try { block.resize(n * 2); } catch (...) { gme_delete(next); return UG_LIMIT; }
    const char *error = gme_play(next, static_cast<int>(n * 2), block.data());
    if (!error)
      error = gme_warning(next);
    if (error) {
      ug_error_set(error);
      gme_delete(next);
      return UG_CORRUPT;
    }
    if (gme_track_ended(next) && !observed) {
      observed = true;
      observed_start = cursor;
      observed_end = cursor + n;
      if (s->policy == UG_AUTOMATIC_END)
        reason = UG_ENGINE_END_OBSERVED_BLOCK;
    }
    cursor += n;
    if (cursor == s->info.interval_frames && reason == UG_END_NONE)
      reason = UG_POLICY_INTERVAL_END;
    if (reason == UG_ENGINE_END_OBSERVED_BLOCK && target >= cursor) {
      actual = cursor;
      block.clear();
      break;
    }
    if (target < cursor) {
      pending_offset = static_cast<size_t>(target - (cursor - n));
      break;
    }
    block.clear();
  }
  if (s->cancelled.load()) {
    gme_delete(next);
    return UG_CANCELLED;
  }
  if (ug_deadline(deadline)) {
    gme_delete(next);
    return UG_SEEK_UNAVAILABLE;
  }
  gme_delete(s->emu);
  s->emu = next;
  s->info = metadata;
  s->info.frame_cursor = actual;
  s->info.generated_frames = cursor;
  s->info.epoch = epoch;
  s->info.engine_ended_early = observed && observed_end < s->info.interval_frames;
  s->pending = std::move(block);
  s->pending_offset = pending_offset;
  s->offered = 0;
  s->observed_end = observed;
  s->observation_start = observed_start;
  s->observation_end = observed_end;
  s->end_reason = reason;
  s->cached_endpoint_ack = false;
  if (reason != UG_END_NONE) {
    s->cached_endpoint = true;
    s->cache_reason = reason;
    s->cache_endpoint = reason == UG_ENGINE_END_OBSERVED_BLOCK ? observed_end : s->info.interval_frames;
    s->cache_observation_start = observed_start;
    s->cache_observation_end = observed_end;
  }
  s->ready = true;
  return UG_OK;
}
void ug_cancel(ug_session *s) {
  if (s)
    s->cancelled.store(true);
}
int ug_is_cancelled(const ug_session *s) { return !s || s->cancelled.load(); }
void ug_close(ug_session *s) {
  if (!s)
    return;
  if (s->emu)
    gme_delete(s->emu);
  delete s;
}
