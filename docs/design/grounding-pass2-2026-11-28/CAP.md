# CAP: second grounding pass (capture, duplex, UAC3/BADD, routing, vendor)

Code: `review-wt` at `03ca642`. All paths are relative to the checkout. ALSA is `references/linux` (7cd8495c0f16).

Scope read end to end: `transport/capture_stream.rs` (`capture_format`, `capture_candidates`, `standard_capture_feedforward`, `capture_claim_preflight`, `class_capture_candidates`, `retain_capture_alternate_rates`, `status_target`, `configure_capture_endpoint_guarded`, `swap_rates_capture_preflight`, `activate_swap_capture`, `swap_capture_gate`, `uac1_capture_rate_admission`, `open_capture`, `run_capture`, `CaptureHandle::read`), `transport/capture_rate.rs` (whole file), `transport/duplex.rs` (`uac1_*` helpers, `prepare`, `prepare_endpoint`, `configure_with_retry`, `configure_uac1`, `restore_uac1_rate`, `configure`, `restore_rate`, `ingest`, `InputPool`, `configure_swap_capture_source_with`, `program_swap_duplex_source`), `transport/clock.rs` (`program_swap_source`, `restore_swap_source`, `CaptureClockIo`, `restore_capture_frequency`, `select_capture_clock_route`, `stop_complete_capture_clock_function`, `restore_capture_clock_route`, `owning_clock_graph`, `uac1_playback_rate_verified`), `transport/stream_open.rs` (`rate_gate`, the duplex call sites at 950-960, 1076-1080 and 1225-1320), `settings.rs` (`allow_unusable_clock_readback`), `transport/adc3.rs` (power lease, `acquire_domain`, `restore_domains*`, `domains`, `prepare_adc3_alternate_power`), `capture.rs` (`record_completion`, `DacCaptureStream`), `crates/usbdac-jni/src/capture_json.rs`, and the Kotlin `DacCaptureSession`, `DacCaptureStream`, `DacSession.openDuplex`, `UsbDac.openCaptureDevice` and `internal/UsbInterfaces.kt` (`planCaptureClaims`, `planClaims`).

---

### CAP2-1: An Android capture session never owns the whole audio function, so standalone UAC2 capture cannot reprogram the clock. Any rate change is refused, and SWAP_RATES capture (R1) is refused at every rate
- Severity: Medium · Type: bug (R1 incomplete) and missing-functionality · Confidence: high on the mechanism. For the NAI-24, medium: it holds when its capture and playback share one IAD, which is the normal layout for an in/out interface. No descriptor dump is in the repository.
- Our code:
  - `crates/usbdac-core/src/transport/clock.rs:3033` and `:3060` (`select_capture_clock_route`). On a SWAP_RATES device, every plan mutates:
    ```rust
    let swap = swap_base_rates();
    ...
    let mutation = swap || capture_clock_mutates(&plan, original, source_rate);
    ```
  - `clock.rs:3072-3074`. A mutating plan needs the complete idle function. If that check fails, the plan is skipped without recording a reason, so the open fails with the initial `last` at `:3027`, "no capture source serves the exact requested rate":
    ```rust
    if !stop_complete_capture_clock_function(claimed, streaming)? {
        continue;
    }
    ```
  - `clock.rs:3163-3173` (`stop_complete_capture_clock_function`). It returns `Ok(false)` unless every interface of the IAD is in `claimed.claimed_interfaces`:
    ```rust
    if owners.next().is_some()
        || ids.iter().any(|id| !claimed.claimed_interfaces.contains(id))
    { return Ok(false); }
    ```
  - What the capture session claims. `capture_stream.rs:1561-1589` (`capture_claim_preflight`) returns only IN AudioStreaming interfaces and their AudioControl. `android/usbdac/src/main/kotlin/dev/usbdac/UsbDac.kt:274-276` claims exactly that plan (`planCaptureClaims(...)`, `ClaimPlan(plan.controlIds + ..., plan.streamingIds)`). `DacCaptureSession.kt:22` documents it: "An explicitly opened USB capture connection with only IN and owning AudioControl claims." `ensure_interface_claimed` (`usbfs.rs:644-651`) cannot add the playback AS interface later.
  - So on any device whose IN and OUT AS interfaces share one audio function:
    - (a) Standalone UAC2 capture at a rate other than the clock's current rate never opens on Android.
    - (b) On the NAI-24 (`3703:2000`, SourceBacked), standalone capture never opens at any rate, because `swap` forces `mutation`.

    The macOS validator does a whole-device claim, which hides this. The R1 tests drive only the seams (`program_swap_route_source`, `activate_swap_capture`), not `select_capture_clock_route` with a partial claim set.
- ALSA reference:
  - `references/linux/sound/usb/endpoint.c:1438-1460` (`init_sample_rate`). A capture-only stream programs the clock whenever no other open endpoint holds it at another rate:
    ```c
    rate = update_clock_ref_rate(chip, ep);
    if (clock && !clock->need_setup) return 0;
    if (!ep->fixed_rate) { err = snd_usb_init_sample_rate(chip, ep->cur_audiofmt, rate); ... }
    ```
  - `endpoint.c:1335-1355` (`update_clock_ref_rate`) refuses only when another *open* endpoint owns the clock at a different rate.
  - `clock.c:612-613` sends the swapped SET on that path for `QUIRK_FLAG_SWAP_RATES`.
- Spec: none. This is about ownership, not conformance.
- Introduced by: the general gap predates this branch, and the first pass missed it. R1 (`cfe5c74`, ruling 33) adds the always-mutating swap plan, so the standalone NAI-24 capture that R1 set out to enable cannot be reached from `DacCaptureSession`. Duplex through `DacSession` is not affected, because playback claims the function.
- What goes wrong for the user:
  - On a typical USB audio interface whose clock was left at 44.1 kHz by earlier playback, `openCapture(48 kHz)` fails with a misleading "no capture source serves the exact requested rate". It only works at whatever rate the device happens to be running.
  - On the NAI-24, standalone recording never works on Android.
  - The safety rationale (an unowned sibling may be streaming) does not hold on Android. Claiming the AudioControl interface already tears down the kernel card (`internal/UsbInterfaces.kt:112`), so the unclaimed OUT interface is idle and unbound.
- Suggested fix:
  - Have `capture_claim_preflight` also return the other AudioStreaming interfaces of each owning function as optional claims, and have `UsbDac.openCaptureDevice` claim them with `claimOptional`.
  - Alternatively, accept an unclaimed sibling that the kernel no longer drives (`usbfs_interface_driver` reports none).
  - When `stop_complete_capture_clock_function` returns false, record `last = "capture clock change needs the whole audio function claimed"`, so the refusal says why.

### CAP2-2: UAC2 and UAC3 capture and duplex input ignore the host's read-back opt-outs that playback and UAC1 capture honour
- Severity: Low · Type: missing-functionality (parity with the playback gate and the documented options) · Confidence: high
- Our code:
  - Standalone UAC2: `clock.rs:3052-3057` (`select_capture_clock_route`). An unreadable or zero source GET_CUR skips the plan: `let Ok(original) = get_sampling_frequency(..) else { continue; }; if original == 0 { continue; }`. `clock.rs:2849-2851` (`CaptureClockIo::validate_source`) then needs an exact read-back: `if self.read_frequency(source)? != self.usb.rate { return Err("capture clock frequency readback did not match".into()); }`.
  - Activation: `capture_stream.rs:2053-2058` (`configure_capture_endpoint_guarded`): `let reported = get_wire_frequency(..).ok(); if reported != Some(rate) { return Err(Error::ClockUnverified { .. }); }`. Clock Validity FALSE refuses at `:2060-2066` and `:2099-2105` even under `Quirk::SkipClockValidation`, which playback honours (`stream_open.rs:164-173`).
  - Duplex input: `duplex.rs:1186-1191` (`Attachment::configure`), `get_sampling_frequency(..).map_err(Error::Control)?`.
  - Playback, by contrast, admits an acknowledged SET with no usable read-back under `require_verified_rate = false` or `ClockReadbackPolicy::AllowUnusableAfterSuccessfulSet` (`settings.rs:138-150`, used by `stream_open.rs:174-195`). UAC1 capture now goes through the same gate (`capture_stream.rs:2331-2345`).
  - `docs/sdk/controls.md:53` says of `requireVerifiedRate`: "Off, that read-back is admitted on every device, UAC1, UAC2 and UAC3 alike". That is not true for UAC2 or UAC3 capture.
- ALSA reference:
  - `references/linux/sound/usb/clock.c:542-546` (`get_sample_rate_v2v3`): a failed GET_CUR only warns, `dev_warn(..."cannot get freq (v2/v3)"...); return 0;`.
  - `clock.c:669-677`: `if (!cur_rate) cur_rate = prev_rate; if (cur_rate != rate) { usb_audio_dbg(... "freq mismatch" ...); /* continue processing */ }`. A UAC2 or UAC3 capture never stops on the read-back.
- Introduced by: not a regression. CAP-1 (`e1bcb00`) aligned only UAC1 capture with the playback gate.
- What goes wrong for the user: a UAC2 microphone or interface whose clock GET_CUR stalls or reads 0 cannot record even after the app turns `requireVerifiedRate` off, although playback on the same device then opens and Linux records from it. The documentation promises otherwise.
- Suggested fix: route the UAC2 capture and duplex-input evidence (SET acknowledged, read-back unusable) through `stream_open::rate_gate` with `clock_present: true`, as `swap_capture_gate` already does. Report `rate_verified = false` and skip the status CUR expectation. Keep refusing a positive mismatch, as playback does. Either fix the `controls.md` row or extend the behaviour to match it.

### CAP2-3: Behringer FCA1616 capture-side implicit feedback (capture synced to OUT 0x01) is not modelled, so standalone capture runs without the OUT stream ALSA starts
- Severity: Low · Type: missing-functionality · Confidence: high on the divergence, low on the user impact (no hardware evidence of what the device sends without the OUT)
- Our code:
  - Standalone capture starts only the IN pool, plus a feedforward pool for adaptive pipes, plus a companion OUT only for fenced vendor PCM (`capture_stream.rs:3739-3760`, `run_capture`).
  - `NominalCapturePool::for_endpoint` (`capture_stream.rs:3404-3411`) is built only for `vendor_pcm` profiles with `requires_output_for_capture`.
  - Neither `quirk/source.rs` nor `transport/*.rs` contains `1397:0004` (the 0x1397 rows are 0x0507-0x0510).
- ALSA reference:
  - `references/linux/sound/usb/implicit.c:78-81`: `IMPLICIT_FB_FIXED_DEV(0x1397, 0x0004, 0x01, 1), /* Behringer FCA1616 */`.
  - `implicit.c:362-371` (`audioformat_capture_quirk`) makes OUT 0x01 on interface 1 the capture's sync endpoint (`add_implicit_fb_sync_ep`).
  - `pcm.c:298-305` (`start_endpoints`) then starts that sync endpoint alongside the capture data endpoint, with silence if no playback is open.
- What goes wrong for the user: on an FCA1616, Android capture without playback may deliver no frames or drift, while Linux runs the OUT and records. Duplex is unaffected, because the OUT is then running.
- Suggested fix: add the row to the compatibility ledger. For a SourceBacked tier, run a nominal-silence OUT on interface 1 alt 1 for standalone capture, which generalises `NominalCapturePool` beyond vendor PCM.

---

## Info
- `capture_stream.rs:1773-1776` and `duplex.rs:1115-1116` report `rate_verified = false` for every vendor PCM capture, including a fixed-rate one with no rate request (`fixed_rate: !profile.rate_control`, `:1298`). The Kotlin KDoc (`DacCaptureStream.kt:86-92`) says a fixed-rate alternate is verified. This is latent, because `VENDOR_PCM_RELEASED` is false (`vendor_pcm.rs:6`).

## Verified correct
- **CAP-1 capture gate.** `uac1_capture_rate_admission` maps an exact read-back to verified. An acknowledged SET with a failed, skipped or zero read-back is unverified only where `allow_unusable_clock_readback` admits it. A failed SET without proof, or a positive mismatch, refuses (`capture_stream.rs:1797-1830, 2331-2345`; `stream_open.rs:159-197`; `settings.rs:129-151`). That matches `clock.c:485-493` for the SET, and the documented stricter rule for the read.
- **CAP-1 duplex.** An unreadable original is accepted only where the gate would admit it (`duplex.rs:91-105`). It is always SET (`:766`), never read or handed back (`:933-936, 955-957, 1047-1050`), and both directions are gated after the writes (`:123-166, 883-908`). `rate_verified` is stored after configuration, before `reader()` builds the handle (`stream_open.rs:2066`).
- **`rate_verified` plumbing.** Rust `DacCaptureStream::rate_verified` (`capture.rs:421-423`), JNI `captureFormat.rate_verified` (`capture_json.rs:173-174`), Kotlin `parseCaptureRateVerified` with default false, standalone and duplex (`DacCaptureSession.kt:61-68`, `DacSession.kt:265`; the constructor is internal, so the API is additive). An unverified rate gets no status CUR expectation on UAC1 (`capture_stream.rs:1661`) or UAC2/3 (`:1671-1672`).
- **CAP-2.** A sole adaptive IN (one declared and one present endpoint) gets no feedforward (`capture_stream.rs:442-469`). It is claimable, and a multi-rate UAC1 one without a rate control needs the live proof (`:42-47, 581`; `capture_rate.rs:27-36`), in both standalone (`:3716`) and duplex (`duplex.rs:1674-1678`). A second endpoint keeps strict pairing (`:448-457`). A sole adaptive OUT is not admitted, because the IN-direction check follows (`:501-502`). Matches `pcm.c:356-364, 378-390`.
- **CAP-3.** Failed, ragged or oversize packets add neither frames nor service time. The proof is not reset, and the URB is published (`capture_rate.rs:184-226`). The buffer keeps the good packets and counts the bad one (`capture.rs:320-335`). Duplex follows the same path (`duplex.rs:1295-1316, 1934-1955`). A geometry change still resets (`capture_rate.rs:173-179`).
- **R1 standalone transaction.** One swapped SET through `program_swap_source`. A read-only source is never written (`clock.rs:2833, 2918-2920`), and Clock Validity is checked after programming (`:2835-2837`). A failure before the write clears `swapped` (`:3132-3137`). Hand-back writes the raw original once, with no drift compare (`:2880-2890, 3181-3207`). Activation sends no rate write, checks validity before and after the switch, and returns `rate_verified: false` (`capture_stream.rs:1941-1967, 2256-2287`).
- **R1 duplex.** A shared root takes no SET. A distinct root checks the gate, `bmControls == 0b11` and GET_RANGE, records the raw original before the SET, and sends exactly one swapped SET (`duplex.rs:2088-2168`). Restore writes it back raw (`:1455-1466, 1494-1501`). Shared-implicit swap capture is gated and unverified (`:1153-1161`). The UAC3 refusal sits in all three entry points (`capture_stream.rs:1735, 2770`; `duplex.rs:481`).
- **R2.** Rules apply only to UAC2 alternates under SourceBacked. RES = 1 exempts. RANGE is read only for an alternate the rule would drop (`capture_stream.rs:1189-1246`), against `format.c:421-480`.
- **ADC3 power domains.** wValue 0x0200, wIndex (pd<<8)|ac, 1 byte, read first, journalled before the SET, recovery ×50 µs, verified D0, restored in reverse order (`adc3.rs:3280-3296, 3566-3611`). BADD PD10/PD11 with entities {1,2,3}/{4,5,6} and 600/6000 recovery (`adc3.rs:1301-1313`). All match `power.c:52-101` and `audio-v3.h:425-452`.
- **Big-endian M-Audio capture.** The byte swap runs at `CaptureHandle::read` for both the standalone and duplex presentations (`capture_stream.rs:2596-2607`).
