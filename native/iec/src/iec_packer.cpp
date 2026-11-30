// SPDX-License-Identifier: GPL-3.0-only
// Copyright (C) 2026 android-usbdac contributors.
// Adaptation receipt: source-receipts.json; original notices and source are in upstream/.
#include "iec_packer.hpp"
#include "iec_internal.hpp"
#include <utility>
#include <limits>

namespace usbdac::iec {
Packer::Packer(std::uint64_t generation) : generation_(generation) {}
Status Packer::offer(const AdmittedCodedAu& au) {
  if (finishing_ || faulted_) return Status::Closed;
  if (au.generation != generation_) return Status::StaleGeneration;
  if (!au.admitted_clear) return reject(Status::NotAdmitted);
  if (!au.complete_au || !au.dependent_set_complete) return reject(Status::IncompleteAu);
  if (au.occurrence.empty() || au.occurrence.size() > 128 || au.track.empty() || au.track.size() > 128 ||
      au.signaling_receipt.size() > 128) return reject(Status::InvalidHeader);
  if (au.codec == Codec::Eac3 && (au.signaling != Signaling::BaseConfirmed || au.signaling_receipt.empty()))
    return reject(Status::UnqualifiedProfile);
  if (has_last_id_ && au.id <= last_id_) return reject(Status::InvalidHeader);
  if (au.bytes.size() > detail::EAC3_BURST - detail::HEADER_BYTES) return reject(Status::Oversize);
  detail::Parsed parsed{};
  const auto parsedStatus = detail::parse(au, parsed);
  if (parsedStatus != Status::Accepted) return reject(parsedStatus);
  // Short EAC3 and dependent/JOC AUs remain unqualified pending independent real inputs.
  if (parsed.codec == Codec::Eac3 && parsed.blocks != 6) return reject(Status::UnqualifiedProfile);
  if (bound_ && (codec_ != parsed.codec || occurrence_ != au.occurrence || track_ != au.track ||
      revision_ != au.format_revision || rate_ != au.sample_rate || signaling_ != au.signaling ||
      signaling_receipt_ != au.signaling_receipt ||
      !detail::follows(previous_pts_, rate_, previous_samples_, au.pts))) return reject(Status::Discontinuity);
  if (bursts_.size() >= 2) return Status::Backpressure;
  if (next_burst_ == std::numeric_limits<std::uint64_t>::max() || counters_.accepted_aus == std::numeric_limits<std::uint64_t>::max() ||
      counters_.accepted_source_bytes > std::numeric_limits<std::uint64_t>::max() - au.bytes.size() ||
      counters_.emitted_bursts == std::numeric_limits<std::uint64_t>::max()) return reject(Status::Oversize);
  // Allocate first-binding metadata before publishing any owned burst or counters.
  std::string newOccurrence, newTrack, newReceipt;
  if (!bound_) { newOccurrence = au.occurrence; newTrack = au.track; newReceipt = au.signaling_receipt; }
  Burst burst{next_burst_, generation_, parsed.codec, parsed.rate,
    parsed.codec == Codec::Eac3 ? parsed.rate * 4U : parsed.rate,
    au.occurrence, au.track, au.format_revision, au.signaling, au.signaling_receipt, au.pts, 1536, {{au.id, au.bytes.size(), au.pts, au.duration_samples}}, {}, "unchecked"};
  auto result = detail::buildBurst(parsed.codec, parsed.bsmod, au.bytes, burst.bytes);
  if (result != Status::Accepted) return reject(result);
  bursts_.push_back(std::move(burst)); ++next_burst_; last_id_ = au.id; has_last_id_ = true;
  if (!bound_) { codec_ = parsed.codec; occurrence_ = std::move(newOccurrence); track_ = std::move(newTrack); revision_ = au.format_revision; rate_ = au.sample_rate; signaling_ = au.signaling; signaling_receipt_ = std::move(newReceipt); bound_ = true; }
  previous_pts_ = au.pts; previous_samples_ = au.duration_samples;
  ++counters_.accepted_aus; counters_.accepted_source_bytes += au.bytes.size(); ++counters_.emitted_bursts;
  return Status::Accepted;
}
const Burst* Packer::poll() const { return bursts_.empty() ? nullptr : &bursts_.front(); }
Status Packer::ack(std::uint64_t generation, std::uint64_t burst_id) {
  if (generation != generation_) return Status::StaleGeneration;
  if (bursts_.empty() || bursts_.front().id != burst_id) return Status::NotFound;
  for (const auto& source : bursts_.front().source) counters_.acknowledged_source_bytes += source.bytes;
  bursts_.pop_front(); ++counters_.acknowledged_bursts; return Status::Accepted;
}
Status Packer::finishComplete() { if (faulted_) return Status::Closed; finishing_ = true; return bursts_.empty() ? Status::Drained : Status::Pending; }
Status Packer::reset(std::uint64_t new_generation, DiscardReason reason) {
  if (new_generation <= generation_) return Status::StaleGeneration;
  for (const auto& burst : bursts_) for (const auto& source : burst.source) counters_.discarded_source_bytes += source.bytes;
  counters_.discarded_bursts += bursts_.size(); bursts_.clear();
  generation_ = new_generation; finishing_ = false; faulted_ = false; has_last_id_ = false; bound_ = false;
  occurrence_.clear(); track_.clear(); signaling_receipt_.clear(); signaling_ = Signaling::Unknown; revision_ = 0; rate_ = 0; previous_pts_ = {0,1}; previous_samples_ = 0; reason_ = reason;
  return Status::Accepted;
}
}
