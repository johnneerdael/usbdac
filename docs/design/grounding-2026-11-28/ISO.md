# ISO area findings: playback isochronous data path and synchronisation

Reviewer scope: packet sizing per (micro)frame, fractional accumulators, wMaxPacketSize / high-bandwidth limits, explicit feedback (format detection, bRefresh, bSynchAddress), sync types, implicit feedback, URB geometry, start-up, underrun, stop/flush and error tolerance.

Baseline: branch `grounding-references` at `e347026`; ALSA reference `references/linux/sound/usb` (mainline 7cd8495c0f16).

Already-documented deviations were not re-reported. They are the 1 s explicit-feedback terminal deadline for a real outage, the implicit IN-gap budget (`TimingBudgetExhausted`), FIFO overrun as fatal, `IFB_SILENCE_ON_EMPTY` being narrower than Linux, deferred Tenor / Playback Designs feedback rules, the 16 ms bus queue and the sparse-loss budget, the unverified-clock 0.97–1.03 window, and "only shift +2 adopted". ISO-2 and ISO-4 explain where the documented reasoning does not cover the case.

---

### ISO-1: Explicit feedback IN packets are requested at 4 bytes even when the endpoint's wMaxPacketSize is 3, so UAC1 full-speed async DACs fail to start
- Severity: Critical · Type: bug · Confidence: high (code path and kernel rule); medium on how many devices are affected (every spec-conformant UAC1 async sink whose synch endpoint declares wMaxPacketSize = 3)
- Our code: `crates/usbdac-core/src/transport/iso.rs:918` (`FeedbackTransferSlot::new`)
  ```rust
  let packet_bytes = endpoint.max_packet_bytes.max(4);
  ```
  and `iso.rs:1010` (`FeedbackTransferSlot::submit`): `packet.length = self.packet_bytes as u32;`. The endpoint is admitted with only `(max_packet_size & 0x07ff) >= 3` (`crates/usbdac-core/src/endpoint.rs:31`). A failed first submit is terminal: `iso.rs:845` `self.submit(index, handle, counters, index == 0)?` leads to `feedback_submit_failure(.., first)`. The SDK docs confirm this: "If the first feedback transfer cannot be submitted the stream fails at once".
- ALSA reference: `references/linux/sound/usb/endpoint.c:400` (`prepare_inbound_urb`, SYNC case)
  ```c
  urb->iso_frame_desc[0].length = min(4u, ep->syncmaxsize);
  ```
  ALSA also accepts a 3-byte report and masks it (`endpoint.c:1869-1875`: `actual_length < 3` is rejected; a 3-byte report is masked with `f &= 0x00ffffff`).
- Spec: `references/usb-if/text/uac1_audio10.txt:1440` §3.7.2.2: "The information carried over the synch path consists of a 3-byte data packet." The synch endpoint's wMaxPacketSize is the "Maximum packet size this endpoint is capable of sending" (`uac1_audio10.txt:3248-3250`, Table 4-22). USB 2.0 §5.12.4.2 (not in references; from knowledge) defines the full-speed Ff as 3 bytes, 10.10 left-justified (10.14).
- Kernel rule (not in references; from knowledge of `drivers/usb/core/urb.c` `usb_submit_urb`): for isochronous URBs, `if (len < 0 || len > max) return -EMSGSIZE;`, where `max` is `usb_endpoint_maxp() * mult`. usbfs passes this back, and libusb reports it as `LIBUSB_ERROR_IO`.
- What goes wrong for the user: on a full-speed UAC1 asynchronous DAC whose standard synch endpoint has wMaxPacketSize = 3, every feedback ISO packet is 4 bytes. usb_submit_urb refuses the first feedback URB, so `openStream`/playback fails immediately and there is no sound. These are common "Class 1" mode DACs and cheap FS async DACs. The same applies to any HS device that declares a 3-byte feedback endpoint. The 3-byte decode path exists (`decode_feedback_report_with_scale`, `iso.rs:1930-1938`) but cannot be reached on such hardware, and no test uses a 3-byte feedback pipe (the `feedback_pipe()` helper at `iso.rs:2431-2440` and `transport/tests.rs:763` both use 4).
- Suggested fix: request `endpoint.max_packet_bytes.min(4)` per ISO packet, as ALSA does, and 8 for the Enhanced SuperSpeed Q32.32 pipe, never more than the endpoint maximum. Keep the existing "3 or 4 bytes" decode. Add a 3-byte FS UAC1 test.

### ISO-2: Feedback reports that keep arriving but exceed packet capacity (or the window) end the stream after 1 s; ALSA keeps playing at nominal
- Severity: High · Type: bug (divergence) · Confidence: medium
- Our code: `crates/usbdac-core/src/transport/iso.rs:1569-1574` (`inspect_feedback_packets_with_compatibility`)
  ```rust
  Some((frames, _)) if frames.ceil() > max_frames as f64 => {
      ...
      Outcome::PacketCapacityExceeded
  }
  ```
  `max_frames` is `candidate.max_packet_bytes / bytes_per_frame` (`transport/output.rs:1709`). Rejected reports never set `last_report_at` (`iso.rs:1776-1800`), so `ExplicitFeedbackHealth::state` sees no report since stream start. Then `transport/output.rs:1766-1771`:
  ```rust
  if terminal { ... fatal_error = Some("explicit feedback deadline expired without a valid rate report".into()); break; }
  ```
  Admission only requires ceil(nominal) frames to fit (`transport/scan.rs:2833-2840`, `required_max_packet_bytes`).
- ALSA reference: `references/linux/sound/usb/endpoint.c:1930-1943` (`snd_usb_handle_sync_urb`)
  ```c
  if (likely(f >= ep->freqn - ep->freqn / 8 && f <= ep->freqmax)) { ... ep->freqm = f; }
  else { ep->freqshift = INT_MIN; }
  ```
  `freqmax` is capped to wMaxPacketSize at `endpoint.c:1172-1180`, and `freqm` starts at `freqn` (`endpoint.c:1402`). A rejected report leaves the previous or nominal rate in force, and the stream never stops for it. Admission is `packsize[1] > maxpacksize` → -EINVAL (`endpoint.c:1395`), the same ceil rule as ours.
- Spec: `references/usb-if/text/uac2_frmts20.txt:436-438` §2.3.1.1: "In the case where nav = INT(nav), ni may vary between INT(nav) - 1 ..., INT(nav) ... and INT(nav) + 1". `uac2_frmts20.txt:449-450`: "the sink must be capable to accept a large VFP at all times". A sink with no +1 slack is non-conformant, but ALSA tolerates it.
- What goes wrong for the user: take an async DAC whose wMaxPacketSize exactly equals the nominal frame count at an integral rate. Examples are FS 48 kHz/16-bit/2 ch with 192 bytes, or HS 48/96/192 kHz with exactly 6/12/24 frames, often at the device's top rate. If its crystal runs even slightly fast, every report is a little above the integer (e.g. 48.0005), so `ceil` overflows the capacity and every report is rejected. After 500 ms the stream reports `FeedbackStale`, and at 1 s it fails with "explicit feedback deadline expired". ALSA plays at the capped/nominal rate. The documented terminal deadline is reasoned as protection against a persistent outage (decisions-clock §7, Mornye revert), but the device here is alive and reporting, and the host is already sending the maximum the endpoint allows. The same thing happens to any device whose reports all fall outside our accepted encodings (see ISO-4).
- Suggested fix: treat a well-formed report that fails only on capacity as live timing. Clamp the applied rate to `max_frames` (ALSA's `freqmax` cap) and renew the lease, while still withholding bit-perfect/lock if you want. Alternatively, start the terminal deadline only on missing or malformed reports, not on plausible-but-unrepresentable ones.

### ISO-3: An implicit-feedback IN packet larger than the OUT endpoint's capacity is a fatal geometry fault; ALSA clamps it
- Severity: Medium · Type: bug (divergence) · Confidence: medium
- Our code: `crates/usbdac-core/src/transport/implicit.rs:339-344` (`inspect_implicit_pattern`)
  ```rust
  let bytes = frames.checked_mul(out_stride).ok_or(ImplicitFault::Geometry)?;
  if bytes > max_out {
      return Err(ImplicitFault::Geometry);
  }
  ```
  `max_out` is the OUT `candidate.max_packet_bytes` (`transport/output.rs:1259-1264`). The fault propagates from `pump` (`Err(error) => return Err(error)`) and becomes `fatal_error` (`output.rs:1693-1698`). Admission (`transport/implicit_ranges.rs:15-23`, `scan.rs:1312-1319`) checks that each endpoint fits ceil(nominal) separately. It never requires the OUT capacity in frames to be at least the IN capacity in frames.
- ALSA reference: `references/linux/sound/usb/endpoint.c:1838-1843` (`snd_usb_handle_sync_urb`, implicit branch)
  ```c
  unsigned int frames = urb->iso_frame_desc[i].actual_length / sender->stride;
  out_packet->packet_size[i] = min(frames, ep->maxframesize);
  ```
- Spec: `references/usb-if/text/uac2_frmts20.txt:436-438` §2.3.1.1 allows INT(nav)+1 slots when nav is integral, so a conformant capture source can send nav+1 frames.
- What goes wrong for the user: on an implicit-feedback interface (Scarlett-, Roland- or UR-style async OUT paired with async IN), the IN endpoint may have +1 frame slack while the OUT endpoint is sized exactly, at an integral rate such as 48/96/192 kHz. The first time the device's capture side sends nav+1 frames, playback dies with "implicit_xrun: invalid transfer geometry". ALSA clamps that packet and keeps going.
- Suggested fix: clamp `frames` to `max_out / out_stride`, as ALSA does, and count the clamp in diagnostics (it can be logged and drop lock), instead of failing. Alternatively, make admission require OUT frames capacity ≥ IN frames capacity, so the condition cannot arise, and report the refusal.

### ISO-4: Feedback format autodetection does not cover HS per-frame reports at a 125 µs data interval, or 3-byte HS reports; ALSA's power-of-two search does
- Severity: Medium · Type: missing-functionality · Confidence: medium (code); low (prevalence)
- Our code: `crates/usbdac-core/src/transport/iso.rs:1414-1420`. Timebase inference only applies when `speed == Speed::High && service_us > 125` (and `infer_service_interval`, which is `post_alt_readback_hz == Some(rate)` at `transport/output.rs:958-959`). The shift search is restricted at `iso.rs:1450-1455` (`shift_eligible = bytes.len() == 4 && ...`) and `iso.rs:1541-1544`:
  ```rust
  .then(|| alsa_feedback_shift(frames, scheduler.nominal_frames_per_packet()))
  .flatten()
  .filter(|&shift| shift == PADDED_Q10_14_SHIFT)
  ```
- ALSA reference: `references/linux/sound/usb/endpoint.c:1894-1908`
  ```c
  while (f < ep->freqn - ep->freqn / 4) { f <<= 1; shift++; }
  while (f > ep->freqn + ep->freqn / 2) { f >>= 1; shift--; }
  ep->freqshift = shift;
  ```
  This applies to both 3- and 4-byte reports (`endpoint.c:1873-1877`).
- Spec: USB 2.0 §5.12.4.2 (not in references): FS reports 10.14 per frame, HS reports 16.16 per microframe. ALSA's comment at `endpoint.c:1854-1866` notes that "many high speed devices use a wrong interpretation".
- Why the documented reasoning is incomplete: `docs/sdk/decisions-clock.md:156` says the HS per-frame scale (shift −3) "keeps its confirmed timebase inference". That inference exists only for `service_us > 125` and only with an exact post-alternate clock readback. It cannot help three cases:
  - (a) an HS data endpoint with bInterval = 1 (125 µs) whose device reports 16.16 per 1 ms frame (8× high, shift −3);
  - (b) an HS device sending 3-byte 10.14 per frame (we decode raw/16384 per 125 µs, 8× high; ALSA reads it as 16.16, shift −1);
  - (c) a bInterval = 4 HS device without a usable clock readback (UAC1-at-HS, or UAC2 GET_CUR not supported).
- What goes wrong for the user: every report is `RateOutOfRange`, so the stream fails after 1 s through the ISO-2 path. ALSA locks on the first report. The workaround is the manual `ExplicitFeedbackPerServiceInterval` quirk, which only covers (c).
- Suggested fix: allow ALSA's −1/−3 shifts (and +2 for 3-byte reports) when the shifted value lands inside the 7/8–3/2 window and fits capacity. Lock the shift only after the same three-completion confirmation the OutService inference uses, so one corrupt report still cannot rescale the clock.

### ISO-5: Explicit sync endpoint discovery is stricter than ALSA's generic rule (bSynchAddress without D7, or a feedback EP with usage 00)
- Severity: Medium · Type: missing-functionality · Confidence: medium (code); low (prevalence)
- Our code: `crates/usbdac-core/src/endpoint.rs:36-58` (`select_explicit_feedback_endpoint`)
  ```rust
  if synch_address != 0 {
      return Ok(endpoints.iter().find(|endpoint| {
          endpoint.address == synch_address && endpoint.usage_type != UsageType::FeedbackData
      }).copied());
  }
  ...
  .filter(|endpoint| endpoint.usage_type == UsageType::Feedback)
  ```
  The match on the address is exact and the IN bit is not ORed in. With no bSynchAddress, only usage = 01 counts. If nothing is found, the async sink has no pacing and is refused by default (`Error::ImplicitFeedbackUnsupported`, `crates/usbdac-core/src/error.rs:123`). The only remaining trace is the "unused IN endpoint" audit log at `transport/scan.rs:2310`.
- ALSA reference: `references/linux/sound/usb/pcm.c:366-399` (`snd_usb_audioformat_set_sync_ep`). The second endpoint of the alternate is taken as the sync EP whatever its usage bits (it becomes implicit only when usage == IMPLICIT_FB). bSynchAddress is compared with the direction bit forced:
  ```c
  ((is_playback && ep != (unsigned int)(get_endpoint(alts, 0)->bSynchAddress | USB_DIR_IN)) || ...
  ```
- Spec: `references/usb-if/text/uac1_audio10.txt:1461-1463` §3.7.2.2 (bSynchAddress "contains the address of the synch endpoint"). `references/usb-if/text/uac2_audio20.txt:4760-4767` Table 4-35: feedback usage "01 = Feedback endpoint". Devices that deviate are non-conformant, but ALSA plays them.
- What goes wrong for the user: two kinds of device are affected. One is an async UAC1/9-byte-descriptor device whose data EP carries bSynchAddress = 0x01 for feedback EP 0x81. The other is a UAC2 device whose feedback EP is declared with bmAttributes 0x01/0x05 (usage 00) next to the async OUT EP. Both get "no explicit feedback endpoint and no compatible input stream", so there is no sound, or nominal-drift playback if `allow_unsynchronized_async` is set. ALSA plays them with feedback.
- Suggested fix: compare `synch_address | 0x80` for OUT sinks. When `synch_address == 0`, the sink is async and the alternate has exactly one other IN ISO endpoint with usage 00 and a 3/4-byte wMaxPacketSize, accept it as the explicit feedback EP (ALSA's generic rule). Keep the ambiguity refusal for more than one candidate.

### ISO-6: MaxPacketsOnly (bmAttributes D7) is ignored on playback endpoints
- Severity: Low · Type: spec-nonconformance · Confidence: high (code); low (impact)
- Our code: the bit is decoded at `crates/usbdac-core/src/descriptors/types.rs:232-234` (`EndpointSpecific::max_packets_only`), but nothing in the playback path reads it. Only capture consults it (`transport/capture_stream.rs:714`). Packet sizes always come from `IsoPacketScheduler::next_packet_bytes` (`crates/usbdac-core/src/iso_packet_scheduler.rs:260-274`).
- ALSA reference: `references/linux/sound/usb/endpoint.c:1382` `ep->fill_max = !!(fmt->attributes & UAC_EP_CS_ATTR_FILL_MAX);`. `endpoint.c:169-170` and `191-192` then return `ep->maxframesize` for every packet, and `stream.c:621` reads the bit for UAC2. ALSA also removes the bit for MOTU MicroBook IIc and Shanling UP4 (`quirks.c:2393-2407`), because filling broke those devices.
- Spec: `references/usb-if/text/uac1_audio10.txt:3188-3190` and `references/usb-if/text/uac2_audio20.txt:4700-4702`: "Bit D7 indicates a requirement for wMaxPacketSize packets."
- What goes wrong for the user: a PCM device that really requires full packets gets nominal-size packets. This matters only where nominal ≠ max, for example 44.1 kHz on an endpoint sized for 45 frames. Real playback devices that need it appear to be rare. Ours happens to match the ALSA-fixed behaviour for the UP4/MOTU devices.
- Suggested fix: record the decision explicitly. Either honour D7 for fixed-rate PCM endpoints whose wMaxPacketSize equals the nominal frame count, and keep ignoring it otherwise, or document why it is ignored.

### ISO-7: New upstream feedback quirk for the Mayflower ARC AMP (`0493:4170`, snap implausible feedback to nominal) is absent
- Severity: Medium · Type: missing-functionality · Confidence: medium
- Our code: `crates/usbdac-core/src/transport/iso.rs:757-767` (`FeedbackCompatibility::for_device` returns `Self::default()` for every device). There is no `0493:4170` row in `quirk/source.rs` or in the docs. The 7/8–3/2 window (`iso_packet_scheduler.rs:243-245`) accepts nominal+1 frame per ms (+2 % at 48 kHz).
- ALSA reference: `references/linux/sound/usb/quirks.c:2209-2217` and `references/linux/sound/usb/endpoint.c:1914-1928`
  ```c
  if (unlikely(sender->snap_fb_quirk) &&
      (f < ep->freqn - ep->freqn / 128 || f > ep->freqn + ep->freqn / 128)) { ... f = ep->freqn; }
  ```
- What goes wrong for the user: on the Mayflower ARC AMP DAC, feedback can stick at nominal+1 sample per frame. We accept and apply it, over-feed the DAC FIFO, and get pops every 1–2 s until restart, which is the symptom the upstream quirk describes. This row is newer than the 0.1.x ledger (the Tenor / Playback Designs rules are already documented as deferred). Related and lower impact: M-Audio C400/C600 `skip_packets = 16` on the data endpoint (`quirks.c:2192-2201`) only stabilises latency.
- Suggested fix: add a device-scoped rule in `FeedbackCompatibility` that snaps reports outside ±1/128 of nominal to nominal on `0493:4170`, and add the row to the ALSA flag ledger.

---

## Verified correct

- **Nominal (sync/adaptive) packet sizing.** `crates/usbdac-core/src/iso_packet_scheduler.rs:266-271` uses an exact integer accumulator (`rate * interval_us`, remainder mod 1e6). This is equivalent to ALSA `next_packet_size` with `packsize[0]/[1]` and `sample_accum` (`references/linux/sound/usb/endpoint.c:186-214`, `1392-1394`).
- **Feedback-paced sizing.** The fractional accumulator floors and keeps phase across report changes (`iso_packet_scheduler.rs:261-265`), equivalent to `synced_next_packet_size` (`endpoint.c:163-184`, `phase = (phase & 0xffff) + (freqm << datainterval)`).
- **Feedback acceptance window and capacity ceiling.** The window is 7/8..3/2 nominal with a verified clock (`iso_packet_scheduler.rs:237-249`), and ceil(frames) must fit the OUT packet (`iso.rs:1569`). This matches `f >= freqn - freqn/8 && f <= freqmax`, with freqmax = 1.5×freqn capped by wMaxPacketSize (`endpoint.c:1150`, `1166-1180`, `1930`). Rejected reports keep the previous rate, as in ALSA.
- **Feedback decode.** 3 bytes are read as 10.14 and 4 bytes as 16.16, per frame at FS and per microframe at HS, then scaled to the data service interval (`iso.rs:1915-1965`). This matches `freqm << datainterval` (`endpoint.c:173`). The padded-Q10.14 (+2) shift is detected on the first report and reset after an out-of-range report (`iso.rs:1236-1250`, `1533-1565`), mirroring `endpoint.c:1889-1908`, `1942`.
- **Service interval.** 2^(bInterval−1) × 125 µs (HS/SS) or × 1 ms (FS) (`transport/scan.rs:2739-2746`). This matches what usbfs actually schedules. ALSA's `snd_usb_parse_datainterval` (`references/linux/sound/usb/helper.c:107-121`) ignores FS bInterval, but xHCI enforces the descriptor interval anyway.
- **High-bandwidth wMaxPacketSize.** HS uses base × (1 + bits 12:11); FS ignores the bits (`transport/scan.rs:2728-2737`). SuperSpeed uses the companion wBytesPerInterval and validates Mult/burst (`transport/endpoint_geometry.rs:7-77`).
- **Implicit feedback frame conversion.** Frames are counted with the sender (IN) stride and rescaled with the OUT stride (`transport/implicit.rs:338-345`), matching `endpoint.c:1834-1843`. The IN source is started before OUT (as with `snd_usb_endpoint_start` without PLAYBACK_FIRST, `endpoint.c:1615-1620`).
- **TX_LENGTH prefix.** A little-endian 4-byte audio length precedes each packet and is excluded from the frame count (`transport/iso.rs:119-148`), matching `prepare_silent_urb` / `prepare_outbound_urb` (`endpoint.c:279-315`).
- **Silence values.** U8 is 0x80 (`transport/encode.rs:132-139`), native DSD is 0x69, and DoP is 0x69 with alternating 0x05/0xFA markers (`transport/ring.rs:532-556`). These match `silence_value` (`endpoint.c:1135-1148`) and the DoP marker continuity rule.
- **Feedback endpoint with a non-async data EP.** It is ignored (`transport/output.rs:899-935`), in line with ALSA skipping sync EP setup for SYNC/ADAPTIVE playback (`references/linux/sound/usb/pcm.c:357-362`). Feedback EP selection is limited to the selected alternate (`endpoint.rs:21-33`).
- **OUT completion errors.** Unlink and device removal are terminal. Per-packet ERROR/TIMED_OUT/OVERFLOW/STALL on non-empty packets is charged as loss and bounded by the documented budget (`crates/usbdac-core/src/iso_packet_validation.rs:133-160`, `crates/usbdac-core/src/transport/output.rs:1961-1980`). This is more conservative than ALSA's total per-packet tolerance (`endpoint.c:548-563`) but recoverable, and it is documented.
- **Underrun.** The OUT URB is padded with wire silence and the stream keeps running (`transport/output.rs:236-252`). This is less disruptive than ALSA's XRUN stop.
- **Flush.** Stale-epoch in-flight transfers are cancelled with a bounded acknowledgement wait, and their buffers are kept until returned (`crates/usbdac-core/src/flush_cancel.rs:33-48`, `82-103`; `transport/output.rs:477-511`).
- **Nominal capacity admission.** ceil(rate × interval) frames must fit (`transport/scan.rs:2833-2840`), the same as ALSA's `packsize[1] > maxpacksize` refusal (`endpoint.c:1395-1399`).
