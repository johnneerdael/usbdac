# ISO area, second pass: playback isochronous data path after the first-pass fixes

Checkout: `fix/grounding-findings` at `03ca642` (read-only worktree). ALSA reference: `references/linux/sound/usb` (7cd8495c0f16). Spec text: `references/usb-if/text/` (cited as `references/usb-if/text/...`).

Scope read end to end: `transport/iso.rs` (feedback transfers, intake, lease, decode), `transport/output.rs` (start-up, flush / FORCE_IFACE_RESET path, retirement loop, implicit refill and queue check), `transport/dop_phase.rs`, `transport/iface_reset.rs`, `transport/implicit.rs` (ISO-3 clamp), `transport/ring.rs` (DoP span), `endpoint.rs` and the feedback discovery in `transport/scan.rs`, `iso_packet_scheduler.rs`, `flush_cancel.rs`. Already-resolved findings, documented rulings (1-36) and listed residuals are not re-reported except where noted with evidence.

---

### ISO2-1: A seek on an implicit-feedback PCM stream can end it with "implicit_xrun: empty OUT bus queue"; the FMT-1 deferral covers DoP only
- High · bug (missed by the first pass; the `620319f` fix is incomplete) · Confidence: high on the code path, medium on how often it fires (it needs every cancelled OUT transfer back in one event batch, which is the normal xHCI behaviour for one stop-endpoint command)
- Our code:
  - The flush is `CancelStale` for an implicit stream (`crates/usbdac-core/src/transport/output.rs:1170-1174`). It cancels every in-flight transfer of the old epoch asynchronously (`output.rs:1833-1843`):
    ```rust
    } else if implicit.is_some()
        || feedback_transfers.is_some()
        || capture_uses_implicit_feedforward
    {
        for &index in &targets { slots[index].cancel_for_flush(); }
    ```
    In steady state every in-flight transfer was filled before the flush, so `flush_cancel_targets` (`flush_cancel.rs:34-49`) returns all of them.
  - A returned `CancelledByFlush` slot decrements `active_slots`, and an implicit stream is not refilled there (`output.rs:2141-2147`):
    ```rust
    active_slots = active_slots.saturating_sub(1);
    if fatal_error.is_none() && !usb_stop_requested(&stop) && implicit.is_none() && !dop_rewind.holds_refills()
    ```
  - The queue check then runs before the implicit refill (`output.rs:2641-2653`, refill at `2663`), and it is deferred only for a DoP rewind: `implicit_out_queue_failure_this_batch(rewind_batch.defers_queue_check(&dop_rewind), ...)`. `dop_rewind.begin` runs only when `dop_stream` (`output.rs:1753`), so for PCM the deferral is always false. `implicit_out_queue_failure` fails at once (`output.rs:106-108`):
    ```rust
    if active_slots == 0 {
        return Some("implicit_xrun: empty OUT bus queue");
    }
    ```
  - `620319f` describes exactly this mechanism ("the batch that returned the last one saw an empty queue and failed before the implicit refill ran"), but it scopes the deferral to `DopFlushRewind` (`transport/dop_phase.rs:163-172`). For PCM the queue empties for the same reason whenever all the cancelled transfers come back in the same `handle_events` call. No test covers an implicit PCM seek: the only test is the DoP one (`transport/tests.rs:6961`).
- ALSA reference: ALSA never cancels the URBs of a running stream on a seek. Even when its OUT queue drains, an implicit-feedback sink is explicitly exempt from the xrun. `references/linux/sound/usb/endpoint.c:575-584`:
  ```c
  if (ep->lowlatency_playback || snd_usb_endpoint_implicit_feedback_sink(ep)) {
      push_back_to_ready_list(ep, ctx);
      ...
      if (atomic_dec_and_test(&ep->submitted_urbs) &&
          !snd_usb_endpoint_implicit_feedback_sink(ep))
          notify_xrun(ep);
  ```
- Spec: n/a.
- Introduced by: pre-existing (`a21e866` flush cancel, `d2402fe` asynchronous cancel for implicit streams). The FMT-1 follow-up `620319f` fixed only the DoP half.
- What goes wrong for the user: on an implicit-feedback interface (Focusrite Scarlett, Roland, MOTU, Steinberg UR-style async OUT paired with an IN stream), a seek or track change under the default `cancel_in_flight_on_flush = true` stops playback with an `implicit_xrun` Transfer error. The stream has to be reopened. Implicit feedback is still physically unverified (`docs/sdk/status.md:32`), so hardware has not caught this.
- Suggested fix: defer the empty-queue check whenever this batch retired a `CancelledByFlush` completion, or while any slot is still `cancelled_for_flush`, as `defers_queue_check` does for DoP. Let the implicit refill at `output.rs:2663` run first. `out_flush_deadline` already bounds a cancellation that never returns. Add a PCM twin of `an_implicit_dop_seek_that_cancels_every_out_transfer_is_not_an_xrun`.

### ISO2-2: ISO-5 is only half fixed: an async sink with no bSynchAddress (every UAC2 alternate) and a usage-00 feedback endpoint is still refused
- Medium · missing-functionality (incomplete fix of ISO-5) · Confidence: high on the code, low on prevalence
- Our code: `crates/usbdac-core/src/endpoint.rs:65-74` (`select_explicit_feedback_endpoint`). With `synch_address == 0`, only usage 01 qualifies:
  ```rust
  let candidates: Vec<_> = endpoints
      .into_iter()
      .filter(|endpoint| endpoint.usage_type == UsageType::Feedback)
      .collect();
  ```
  The branch now pins this with a test (`crates/usbdac-core/src/tests/endpoint_tests.rs:165-170`): "Without bSynchAddress an arbitrary usage-00 IN endpoint is not feedback". The resolution row ("A named endpoint with usage 00 was already accepted (regression test only)", `docs/design/grounding-fix-resolution-2026-11-28.md:86`) covers only the *named* case. The first-pass finding's second device class cannot be named, because a UAC2 endpoint descriptor has no bSynchAddress field. That class was "a UAC2 device whose feedback EP is declared with bmAttributes 0x01/0x05 (usage 00) next to the async OUT EP". No ruling or residual records the omission. Such an alternate has `discovered_feedback == None`. It is also not an implicit source, because implicit sources must be PCM alternates of another AS interface (`transport/scan.rs:332-339`). So it ends in `RefuseUnsynchronized` (`scan.rs:2221-2229`) → `Error::ImplicitFeedbackUnsupported`.
- ALSA reference: `references/linux/sound/usb/pcm.c:355-406` (`snd_usb_audioformat_set_sync_ep`). The second endpoint of an async playback alternate becomes the sync endpoint whatever its usage bits. Only usage IMPLICIT_FB makes it implicit, and bSynchAddress is checked only when it is non-zero:
  ```c
  if (fmt->ep_idx > 0 || altsd->bNumEndpoints < 2) return 0;
  ...
  ep = get_endpoint(alts, 1)->bEndpointAddress;
  ...
  if ((sync_attr & USB_ENDPOINT_USAGE_MASK) == USB_ENDPOINT_USAGE_IMPLICIT_FB)
      fmt->implicit_fb = 1;
  ```
- Spec: `references/usb-if/text/uac2_audio20.txt:4602-4606` Table 4-33: the standard AS isochronous data endpoint descriptor is "Size of this descriptor, in bytes: 7", so it carries no bSynchAddress. `uac2_audio20.txt:4731-4766` Table 4-35 (bLength 7 at 4735; usage at 4766): the feedback endpoint is "D5..4: Usage Type 01 = Feedback endpoint". A usage-00 feedback endpoint is non-conformant. UAC1's own synch endpoint has no usage bits ("All other bits are reserved", `uac1_audio10.txt:3240-3246`), so a UAC1 device that omits bSynchAddress falls in the same hole.
- Introduced by: not a regression; ISO-5 was left incomplete.
- What goes wrong for the user: an asynchronous DAC whose only feedback endpoint is declared with usage 00 is refused with `implicit_feedback_unsupported`, so it plays no sound. With `allow_unsynchronized_async` it plays at the nominal rate and drifts. ALSA plays it with feedback.
- Suggested fix: when `synch_address == 0`, the sink is asynchronous, the alternate has exactly two endpoints (OUT data first), and the other one is an IN isochronous endpoint with usage 00 and a 3/4-byte wMaxPacketSize (4/8 at SuperSpeed), accept it as explicit feedback (ALSA's index-1 rule). Keep the refusal when more than one candidate exists. Then run the follow-up already listed at `grounding-fix-resolution-2026-11-28.md:152` (the feedback-period cap on a usage-00 endpoint).

### ISO2-3: A DoP flush that keeps a new-position music transfer on the bus still repeats a marker at the junction before it
- Low · bug (gap in FMT-1, not covered by ruling 20's "partly sent transfer" residual) · Confidence: high on the logic, low on frequency (it needs a refill with new-position music in the same loop pass as the flush)
- Our code: `crates/usbdac-core/src/transport/dop_phase.rs:46-58` (`phase_after_flush`) repairs only the phase *after* the last reached transfer:
  ```rust
  reached.iter().filter(|span| span.sequence > first_cancelled.sequence)
      .max_by_key(|span| span.sequence)
      .map_or(first_cancelled.first_is_fa, |last| last.next_is_fa()),
  ```
  `with_held_dop_transfers` deliberately leaves a new-epoch transfer that carries music on the bus (`dop_phase.rs:179-181`: "A transfer of the new epoch that already carries music is left alone"). That transfer was stamped (`ring.rs:544-552`, `output.rs:249-250`) as if the cancelled old-position frames would play. When they are cancelled and their frame count is odd, the bus goes from the last played old frame straight to the kept transfer's first frame with the same marker. The test `transport/tests.rs:7031-7035` pins the outcome: cancelled `span(2, true, 3)` means the frame before it was 0x05, and the kept `span(3, false, 3)` starts with 0x05. `a_transfer_the_flush_kept_on_the_bus_sets_the_phase` (`tests.rs:6933-6946`) checks only the junction after the kept transfer. A kept new-music transfer arises when the app's flush and refill write land between the loop's flush check (`output.rs:1723`) and that pass's refill (`output.rs:2445-2464`, `2593-2617`).
- ALSA reference: `references/linux/sound/usb/pcm.c:1445-1457` (`fill_playback_urb_dsd_dop`) stamps at fill time and never cancels queued URBs, so its alternation never breaks.
- Spec: n/a (DoP open standard, not in references).
- Introduced by: FMT-1 (`01a20a1`) design choice.
- What goes wrong for the user: occasionally, on a DoP seek, one repeated marker reaches the DAC. The DAC's DoP detector drops out of DSD for a moment, which can be a click or a short mute. This is the symptom FMT-1 set out to remove.
- Suggested fix: when the cancelled span count before a kept transfer is odd, cancel the kept new-position transfers too. The FORCE_IFACE_RESET path already does this, counting them as `flush_discarded_new_music_frames`. Alternatively, cancel everything filled after the first cancelled span. A few ms of the new position are lost, but the phase stays exact.

### ISO2-4: At a 125 µs data interval the high-speed shift −1 is unambiguous, but it is still refused; ruling 2's cost leaves this device class out
- Low · spec-nonconformance tolerance gap (ruling incomplete) · Confidence: medium on the code, low on prevalence
- Our code: `crates/usbdac-core/src/transport/iso.rs:1411-1416` (`ShiftContext::confirmed`) accepts only −3 at high speed:
  ```rust
  self.eligible && self.speed == Speed::High && matches!(self.report_len, 3 | 4)
      && shift == HIGH_SPEED_PER_FRAME_SHIFT
  ```
  OUT-service inference only exists for `service_us > 125` (`iso.rs:1629-1634`). Take a 4-byte report holding the full-speed 10.14 value per 1 ms frame, the UAC1 "wrong interpretation" ALSA's comment describes. At 48 kHz that is 48·2^14 = 0xC0000. It decodes to 12 frames per microframe, 2× nominal, so the search gives −1. Neither `immediate` nor `confirmed` accepts it, and `rejected_report_is_alive` returns false (`iso.rs:1438-1441`). Every report is `RateOutOfRange` and the stream ends at 1 s. Ruling 2 (`grounding-fix-resolution-2026-11-28.md:172`) prices only "250/500 µs per-service devices". At a 125 µs service interval (bInterval 1, the common UAC2 HS case), shift −1 cannot mean per-service units, because the service interval is the microframe. It can only mean 10.14 per frame in 4 bytes. The same holds at 500 and 1000 µs, where per-service units would be −2 and −3.
- ALSA reference: `references/linux/sound/usb/endpoint.c:1854-1866` ("many high speed devices use a wrong interpretation ... must detect it automatically") and `endpoint.c:1894-1908` (the power-of-two search adopts −1 at once).
- Spec: USB 2.0 §5.12.4.2 (not in references; from knowledge): full speed is 10.14 per frame in 3 bytes, high speed is 16.16 per microframe in 4 bytes.
- Introduced by: ISO-4 resolution (`f1a05dc`), ruling 2.
- What goes wrong for the user: a high-speed UAC1-style async DAC that sends 10.14-per-frame in a 4-byte packet fails 1 s after open with "explicit feedback deadline expired". ALSA locks on the first report.
- Suggested fix: in `confirmed`, also accept shift −1 for 4-byte high-speed reports when `service_us != 250`, with the same three-completion confirmation. At 250 µs, keep requiring the read-back proof.

### ISO2-5: Interrupt feedback still requests `max(wMaxPacketSize, 4)`; with a 3-byte endpoint the request spans two packets and overflows
- Low · bug (the ISO-1 residual's reasoning does not hold) · Confidence: medium (standard USB short-packet rule; not reproduced)
- Our code: `crates/usbdac-core/src/transport/iso.rs:878` (`feedback_request_bytes`): `_ => endpoint.max_packet_bytes.max(4)`, submitted as one interrupt transfer of that length (`iso.rs:1127-1137`). Interrupt endpoints with `(wMaxPacketSize & 0x7ff) >= 3` are admitted (`endpoint.rs:42-47`). The resolution says interrupt feedback "keeps `max(4)`" because "a request may span several packets there" (`iso.rs:867-868`). That spanning is the problem. A full 3-byte packet is not a short packet, so the transfer stays open. The next 3-byte report then overflows the one byte left, giving `LIBUSB_TRANSFER_OVERFLOW`. That is counted as `rejected` (`iso.rs:2104-2106`), so no report is ever adopted and the stream ends at the 1 s deadline.
- ALSA reference: ALSA does not drive interrupt sync endpoints at all. `references/linux/sound/usb/pcm.c:376-388` refuses a non-isochronous sync pipe ("invalid sync pipe"). This is robustness, not a parity loss.
- Spec: `references/usb-if/text/uac1_audio10.txt:3240-3246` (Table 4-22, synch endpoint "Transfer type 01 = Isochronous"). An interrupt feedback endpoint is itself non-conformant.
- Introduced by: residual of ISO-1 (`b0787e9`).
- What goes wrong for the user: a device with a 3-byte interrupt feedback endpoint opens and then fails after 1 s instead of being refused at open or played.
- Suggested fix: request exactly `wMaxPacketSize` when it is 3 or 4 (one packet, so it ends on the packet boundary). Alternatively, refuse interrupt feedback whose wMaxPacketSize is below 4 at discovery.

---

## Verified correct

- **ISO-1 request sizing.** Isochronous feedback requests `min(wMaxPacketSize, 4)`, or 8 only on SuperSpeed with an 8-byte endpoint (`transport/iso.rs:869-880`). Each ISO packet descriptor gets that length and a reset status (`iso.rs:1113-1125`). 3-byte reports decode as 10.14 per frame at full speed (`iso.rs:2302-2311`), matching `endpoint.c:400` and `1873-1877`.
- **ISO-2 lease.** Only capacity rejections, timebase candidates and accepted-shift reports inside the stream's window set `alive_report` (`iso.rs:1433-1442`, `1774-1783`, `1843-1852`). These renew only the terminal lease (`iso.rs:2140-2158`). Lock and stale follow adopted reports (`iso.rs:2224-2233`). A capacity rejection resets the shift as ALSA does on `f > freqmax` (`endpoint.c:1937-1942`). A late adopted report after an expired lease stays fatal (`iso.rs:2161-2165`).
- **ISO-4 confirmation.** A −3 candidate locks only after three consecutive completions. A conforming or conflicting report restarts the count (`iso.rs:1912-1943`). The shifted value must pass the window and the capacity check (`iso.rs:1762-1769`).
- **ISO-5 IN bit.** `playback_synch_address` forces D7 (`endpoint.rs:21-27`), and both the FS/HS selector (`endpoint.rs:55-63`) and the SuperSpeed association check (`transport/scan.rs:2473-2477`) use it. This matches `pcm.c:389-391`.
- **ISO-3 clamp.** The OUT packet is capped at `max_out / out_stride` frames, while the IN measurement and duplex capture keep the full count (`transport/implicit.rs:325`, `349-350`). This matches `endpoint.c:1838-1843`.
- **ISO-7 snap.** It is device-gated, under `SourceBacked` only (`iso.rs:774-793`). It snaps reports beyond ±1/128 to nominal in the in-window, out-of-window and over-capacity arms (`iso.rs:798-819`, `1794-1806`, `1819-1842`), matching `endpoint.c:1914-1928`. The snapped nominal fits, because admission requires ceil(nominal).
- **Packet capacity under smoothing.** The EWMA value is a convex combination of capacity-checked reports, and the floor accumulator never emits more than ceil(rate) frames (`iso_packet_scheduler.rs:220-235`, `260-265`). The `prepare_iso_transfer_payload_held` capacity guard (`transport/output.rs:217-225`) therefore cannot trip on explicit feedback.
- **FORCE_IFACE_RESET sequencing.** Every OUT transfer and every feedback transfer is cancelled, and both are awaited before SET_INTERFACE (`output.rs:543-576`; `iso.rs:930-955` drops returned reports and clears `pending` only at zero outstanding). The feedback lease and its epoch restart after the reset (`output.rs:1807-1826`, `iso.rs:1503-1507`). A failed initial resubmit is terminal. UAC1 rate replay and the unverified admission reuse `rate_gate` (`transport/iface_reset.rs:172-258`). Implicit, duplex, playback-first and vendor streams are excluded (`output.rs:1170-1174`), as documented.
- **DoP span capture.** The span is taken under the ring lock immediately before stamping, for held silence and music alike (`output.rs:247-251`, `ring.rs:544-552`). Refills are held while cancellations are outstanding (`output.rs:2142-2147`, `2439-2443`, `2588-2592`). A transfer that finished before its cancel counts as reached (`output.rs:2097-2103`).
- **Flush acknowledgement bounds.** The synchronous wait (`flush_cancel.rs:79-98`) and the asynchronous deadline both fail clearly after `FLUSH_CANCEL_TIMEOUT` (`output.rs:2087-2092`, `2629-2639`). `cancelled_for_flush` is cleared only on retirement (`iso.rs:559-571`).
