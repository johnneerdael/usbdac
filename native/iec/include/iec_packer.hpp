// SPDX-License-Identifier: GPL-3.0-only
// Copyright (C) 2026 android-usbdac contributors.
#pragma once
#include <cstdint>
#include <deque>
#include <optional>
#include <string>
#include <vector>

namespace usbdac::iec {
enum class Codec { Ac3, Eac3 };
// Supplied by the trusted admitted-AU inspector; this packer does not inspect JOC addbsi.
enum class Signaling { BaseConfirmed, TypeAOrJoc, Unknown };
enum class Status { Accepted, Backpressure, StaleGeneration, NotAdmitted, IncompleteAu, InvalidHeader,
  WrongCodec, UnsupportedRate, UnqualifiedProfile, Discontinuity, Oversize, Closed, NotFound, IncompleteEos, Drained, Pending };
struct Rational { std::int64_t numerator; std::uint32_t denominator; };
struct AdmittedCodedAu {
  Codec codec; std::string occurrence; std::string track; std::uint64_t format_revision; std::uint64_t generation;
  std::uint64_t id; Rational pts; std::uint32_t sample_rate; std::uint32_t duration_samples;
  bool admitted_clear; bool complete_au; bool dependent_set_complete;
  Signaling signaling; std::string signaling_receipt;
  std::vector<std::uint8_t> bytes;
};
struct SourceInterval { std::uint64_t id; std::uint64_t bytes; Rational pts; std::uint32_t samples; };
struct Burst {
  std::uint64_t id; std::uint64_t generation; Codec codec; std::uint32_t source_rate; std::uint32_t carrier_rate;
  std::string occurrence, track; std::uint64_t format_revision; Signaling signaling; std::string signaling_receipt;
  Rational start_pts; std::uint32_t duration_samples; std::vector<SourceInterval> source; std::vector<std::uint8_t> bytes;
  const char* crc_status = "unchecked";
};
enum class DiscardReason { Seek, Cancel, FormatChange, Error };
struct Counters {
  std::uint64_t accepted_aus = 0, accepted_source_bytes = 0, emitted_bursts = 0, acknowledged_bursts = 0;
  std::uint64_t acknowledged_source_bytes = 0, discarded_source_bytes = 0, discarded_bursts = 0;
};
class Packer {
public:
  explicit Packer(std::uint64_t generation);
  Packer(const Packer&) = delete;
  Packer& operator=(const Packer&) = delete;
  Packer(Packer&&) = delete;
  Packer& operator=(Packer&&) = delete;
  Status offer(const AdmittedCodedAu& au);
  // Read-only view remains valid until its matching ack or reset; offers never overwrite it.
  const Burst* poll() const;
  Status ack(std::uint64_t generation, std::uint64_t burst_id);
  Status finishComplete();
  Status reset(std::uint64_t new_generation, DiscardReason reason);
  const Counters& counters() const { return counters_; }
  std::uint64_t generation() const { return generation_; }
  std::optional<DiscardReason> lastDiscardReason() const { return reason_; }
private:
  std::uint64_t generation_, next_burst_ = 1;
  bool finishing_ = false, faulted_ = false, has_last_id_ = false;
  Status reject(Status status) { faulted_ = true; return status; }
  std::uint64_t last_id_ = 0;
  std::deque<Burst> bursts_;
  Counters counters_;
  std::optional<DiscardReason> reason_;
  bool bound_ = false;
  Codec codec_ = Codec::Ac3;
  std::string occurrence_, track_, signaling_receipt_;
  Signaling signaling_ = Signaling::Unknown;
  std::uint64_t revision_ = 0;
  std::uint32_t rate_ = 0;
  Rational previous_pts_{0, 1};
  std::uint32_t previous_samples_ = 0;
};
} // namespace usbdac::iec
