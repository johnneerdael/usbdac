// SPDX-License-Identifier: GPL-3.0-only
// Copyright (C) 2026 android-usbdac contributors.
#pragma once
#include "iec_packer.hpp"
#include <array>
#include <cstddef>
#include <cstdint>
#include <deque>
#include <string>
#include <vector>

namespace usbdac::iec {
enum class MatCodec { TrueHd, Mlp };
enum class MatStatus { Accepted, Backpressure, StaleGeneration, Closed, NeedsMajorSync, StartupLimit,
  NotAdmitted, IncompleteAu, InvalidHeader, UnqualifiedProfile, UnsupportedTiming, Discontinuity, Oversize,
  NotFound, Pending, IncompleteMatResidual, Drained, OutputFailed };
enum class MatEofEvidence { CompleteAuEof, TruncatedOrUnknown };
enum class MatSpanKind { Source, Marker, TimingPadding };
struct MatAu {
  MatCodec codec; std::string occurrence, track; std::uint64_t format_revision, generation, id;
  Rational pts; std::uint32_t sample_rate; bool admitted_clear, complete_au, non_atmos_confirmed;
  std::string profile_receipt; std::vector<std::uint8_t> bytes;
};
struct MatSpan {
  MatSpanKind kind; std::uint64_t generation, au_id; std::uint32_t input_offset, length, payload_offset;
};
struct MatBurst {
  std::uint64_t id, generation, carrier_interval_index;
  Rational carrier_anchor; // interval index * 1/50 seconds after this anchor
  bool output_timing_observed = false; // only structural evidence
  bool candidate_finalized = false;
  Rational last_source_au_pts{0,1};
  std::uint32_t last_source_au_samples = 0; // exact media end is this PTS plus samples/source rate
  const char* checksum_status = "unchecked";
  std::array<std::uint8_t, 61440> bytes{};
  std::vector<MatSpan> spans;
};
struct MatCounters {
  std::uint64_t accepted_aus=0, accepted_source_bytes=0, emitted_bursts=0, acknowledged_bursts=0;
  std::uint64_t acknowledged_source_bytes=0, discarded_source_bytes=0, discarded_bursts=0, output_failures=0;
};
// Nominal duration of touched AUs; it is not the exact number of missing decoded samples.
struct MatResidual { std::uint64_t source_bytes, source_aus; std::uint32_t nominal_samples_touched; };
// Single owner/thread. poll() view remains valid until matching ack or reset.
class TrueHdMatPacker {
public:
  explicit TrueHdMatPacker(std::uint64_t generation);
  TrueHdMatPacker(const TrueHdMatPacker&) = delete;
  TrueHdMatPacker& operator=(const TrueHdMatPacker&) = delete;
  TrueHdMatPacker(TrueHdMatPacker&&) = delete;
  TrueHdMatPacker& operator=(TrueHdMatPacker&&) = delete;
  MatStatus offer(const MatAu& au, std::uint64_t monotonic_ms);
  const MatBurst* poll();
  MatStatus returnView(std::uint64_t generation, std::uint64_t id);
  MatStatus ack(std::uint64_t generation, std::uint64_t id);
  MatStatus finish();
  // Explicit candidate only. Caller attests that no incomplete AU/fragment remains at EOF.
  MatStatus finishCandidate(std::uint64_t generation, MatEofEvidence eof);
  MatStatus failOutput(std::uint64_t generation, std::uint64_t id);
  MatResidual residual() const;
  MatStatus reset(std::uint64_t generation, DiscardReason reason);
  const MatCounters& counters() const { return counters_; }
private:
  struct Receipt { std::uint64_t id; std::uint32_t outstanding; Rational pts; };
  std::uint64_t generation_, next_id_=1, carrier_index_=0, first_ms_=0, last_ms_=0, last_au_id_=0, leased_id_=0;
  unsigned startup_attempts_=0; std::uint64_t startup_bytes_=0; unsigned major_substreams_=0;
  bool started_=false, has_major_=false, closed_=false, failed_=false, bound_=false;
  bool candidate_started_=false, candidate_finalized_=false;
  MatCodec codec_=MatCodec::TrueHd; std::string occurrence_, track_, profile_receipt_;
  std::uint64_t revision_=0; Rational anchor_{0,1}, previous_pts_{0,1};
  std::uint16_t previous_input_timing_=0, previous_output_timing_=0;
  bool output_timing_valid_=false; std::uint32_t previous_size_=0;
  std::uint32_t active_size_=0; std::array<std::uint8_t, 61424> active_{};
  std::vector<MatSpan> active_spans_; std::deque<MatBurst> ready_; std::deque<Receipt> receipts_;
  MatCounters counters_;
};
}
