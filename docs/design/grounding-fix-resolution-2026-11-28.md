# Grounding fixes: resolution handover

**Date:** 2026-11-28 · **Branch:** `fix/grounding-findings` (local, not pushed) · **Range:** `3025f25..4258a7b` (76 commits, plus this record)
**Report this resolves:** [`grounding-validation-2026-11-28.md`](grounding-validation-2026-11-28.md) · **Plan:** [`grounding-fix-plan-2026-11-28.md`](grounding-fix-plan-2026-11-28.md)

All 30 Critical, High and Medium findings are fixed: 1 Critical, 8 High and 21 Medium rows. Each fix follows the pinned ALSA source (`references/linux/`, mainline `7cd8495c0f16`) or the USB-IF spec text (`references/usb-if/`). Each was test-first, then reviewed for spec compliance and code quality, and taken through fix rounds until approved. A final whole-branch review and one fix wave followed, then the two follow-ups F1 and F2 that the last re-review found, then four of the residual items (R1-R4 below), one follow-up to R1 (`1fb799a`) and four minor follow-ups (M1-M4 below). The branch was then validated on one physical DAC (iBasso DC04 Ultra on macOS) and in the Linux USB/IP lifecycle harness; see [On-device and kernel-level validation](#on-device-and-kernel-level-validation). The other device classes listed under follow-ups are still untested on hardware.

## Verification at head `4258a7b`

| Check | Result |
|---|---|
| `cargo fmt --all -- --check` | clean |
| `cargo +1.91.1 clippy --workspace --all-targets --locked -- -D warnings` (the toolchain CI pins) | clean |
| `cargo test --workspace --locked` | 1400 passed, 0 failed (baseline 1161; 1383 at `0b82938`; 1397 at `cfe5c74`; 1398 at `1fb799a`) |
| `./gradlew --offline :usbdac:testDebugUnitTest` | 382 passed, 0 failed, 2 skipped (run at `7501e66`; the fix wave, the F1/F2 follow-ups, R1-R4, the R1 follow-up and M1-M4 changed no Kotlin or JNI code) |
| Trial merge with `origin/main` (PR #25, Topping D10) | textually clean; usbdac-core tests pass on the merge (final review, `7501e66`; not repeated for R1-R4 or M1-M4) |

The fmt, clippy and test rows were run in a clean worktree of `4258a7b`, because the main working tree held another session's uncommitted edits.

## On-device and kernel-level validation

**iBasso DC04 Ultra (`0661:0883`, bcdDevice `0x0001`, high speed), macOS 27.2.1 arm64, 28 Nov 2026.**
- **Build:** the macOS validator built from `c0da617`. The commits after it change only the NAI-24 duplex source path, tests and docs.
- **Run conditions:** administrator-approved whole-device capture (macOS denied the ordinary claim, as in the baseline), `SourceBacked` policy.
- **Archive:** `report.json` SHA-256 `1dd33d3bc5ffe1a55a29717ebb6cfd0fd24d8009ef37e71569dbfb57daab55c4`, kept outside the repository because it holds debug logs.

| Evidence | This run | 27 Nov baseline (v0.1.11, same host class) |
|---|---|---|
| Exact playback cases | 50/50 `passed_usb` (30 PCM, 8 native DSD, 12 DoP) | 50/50 |
| Per-leg flags | `bit_perfect`, `clock_verified`, `feedback_locked`, `payload_verified` true on all 50 | — |
| Lost frames, short packets, underruns, URB timeouts | 0 on every leg | — |
| Exact admission probes | 188/188 `expected_rejected` | 188/188 |
| Converted fallbacks | 200/200 `passed_usb` | 41 `passed_usb`, 159 `no_fallback` |
| Session close | `closed` on all 50 legs; run `completed`, not cancelled | `Ok(())` |
| Warnings in `debug.jsonl` | 1: the expected ordinary-claim `AccessDenied` before whole-device capture | — |

What the run exercises from this branch:
- **ISO-1:** the feedback request size was `min(wMaxPacketSize 4, 4)` = 4 bytes.
- **Feedback:** lock was reached on every leg.
- **CLK-2 (post-switch validity check):** it ran on 250 opens and always read `Valid`, so no stream was downgraded.
- **VOL-2:** route discovery found one Feature Unit per open (UAC2, two channels, mute), recorded the original level, and applied the validator's `Keep` start-up setting.
- **LIFE-6 table:** the refreshed table selected the `DSD_RAW` row for this device under `SourceBacked`.

The fallback difference is not caused by this branch. Between 0.1.11 and 0.1.20, main changed the converted-fallback plan itself: the DoP and DSD sources now target native DSD and channel expansion instead of PCM. Only 24 of the 200 fallback request pairs are the same in both runs, and all 24 pass in both.

This device does not exercise ISO-1's 3-byte full-speed case, CLK-1, VOL-1, the multi-unit volume routes, LIFE-1, CAP-1, FMT-1 (a seek during DoP) or LIFE-2. Those stay under "Hardware validation still needed".

**Linux USB/IP lifecycle harness** (`.github/usb-lifecycle/run.sh build` then `run`), 28 Nov 2026.
- **Build and guest:** source `3461e05` (clean tree; manifest `source_diff_sha256` is the empty digest), Rust 1.91.1, Alpine 3.22.1 / Linux 6.12.119 guest under QEMU with no network.
- **Result:** all 20 modes print `USBIP_MODE_PASS`, with `USBIP_AGGREGATE failures=0` and guest poweroff. `serial.log` SHA-256 `5dd6e3d79e0751256fb9b410b7146bc1ad1b7c1450ac46bb0492ec787aaedcb7`.
- **Path:** the production driver goes through real Linux usbfs and kernel isochronous submission, completion and cancellation against a synthetic UAC2/UAC3 device.
- **Modes:** `normal`, `bad-cur`, `stale-cur`, `badd`, `full-uac3`, `full-uac3-clock`, `full-uac3-clock-bad`, `full-uac3-clock-stale`, `full-uac3-nearest`, `full-uac3-volatile`, `selector`, `zero-res`, `refuse-set`, `reconfigure`, `duplex`, `retire` and `jni-retire`, plus the three DoP carrier modes.
- **Fault cases:** the bad or stale clock read-backs refuse with `ClockUnverified`, as required.

This covers the capture, duplex and retirement call sites end to end at the kernel boundary. Unit tests could not reach them (see the test-depth note under "Later"). It is synthetic: it does not establish physical-device or Android behaviour.

Two failures exist outside this change and were already present: clippy on the local stable toolchain (1.100) at `playback.rs:300`, and Android-target-only clippy at `crates/usbdac-jni/src/aaudio/ffi.rs:143`. CI runs neither.

## Per-finding resolution

| ID | Sev | Resolution | Commits | Deviation or residual |
|---|---|---|---|---|
| ISO-1 | Critical | A feedback request is `min(wMaxPacketSize, 4)` (8 only for SuperSpeed Q32.32). 3-byte 10.14 full-speed feedback now works. | `b0787e9` | Interrupt feedback keeps `max(4)`. |
| CLK-1 | High | A read-only clock is never written to. Its current rate is read back: a match is verified, a mismatch is refused with the rate reported. | `a35a93c` | Bit pair `0b10` counts as not writable (UAC2 §4.7.2.1). Linux tests only bit 1. |
| VOL-1 | High | PCM2702 `08bb:2702` uses per-channel volume. TP6911 `1130:f211` has no usable channels. Both apply under the default policy. | `07a54c1` | |
| VOL-2 | High | One Feature Unit per USB IT→OT path: the first usable unit from the IT. Start-up attenuation, originals and hand-back cover every unit chosen. The reported level is the loudest unit's. Rollback only for raises. Nothing is ever raised without a request. | `7b4228c` `088a58c` `ca39f7e` `093c3e2` `ac3cc83` `e0a7ab1` `7c16328` `6b6ee9a` `4772bdc` `0b82938` `b2ce69f` | A route is refused when a unit-free path reaches a listener OT: speaker or headphones (0x03xx), headset, handset or speakerphone (0x04xx), or telephone (0x0500, 0x0502, 0x0503) (F2). A failed single-unit unmute forgets the cached mute (F1). Originals are kept per (interface, unit, channel) (R3). |
| VOL-4 | High | ALSA `mixer_maps.c` "do not touch" units: SCMS FU 10 on KEF X300A and Arcam rPAC, the Dell ALC4020 units, and Audient FU 12 (not a master). These units get no transfer at all. Applies under the default policy. | `07a54c1` | Audient iD14/iD24 may end up with no hardware volume. |
| FMT-2 | High | Big-endian PCM for `0763:2003` (all alternates), `0763:2012` (alternates 2/3/5/6) and capture on `0763:2001`. Applies under the default policy. DSD is refused on those alternates. | `430e966` | `device_setup` is treated as 0. The Quattro may be vendor class. |
| ISO-2 | High | A report that decodes but cannot be used (over capacity, or a pending format/timebase) keeps the feedback lease alive. A report the unverified window rejects does not. | `851ffe4` `893d971` | The documented 1 s deadline is narrower now. A stale stream plays unlocked at the nominal rate (Linux behaviour). |
| LIFE-1 | High | Exact rows with pure delay flags (`CTL_MSG_DELAY*`, `IFACE_DELAY`) and with `GET_SAMPLE_RATE` now apply under the default policy: 88 rows. `GET_SAMPLE_RATE` opens rate-unverified, never reported verified. | `d4ae191` `325dc07` | Vendor-wide rows stay off. There is no opt-out from the default delays. |
| CAP-1 | High | UAC1 capture and duplex use the shared `rate_gate`, so an endpoint that cannot be read back captures unverified. New additive `rate_verified` on capture (Rust, JSON, Kotlin). | `e1bcb00` | Duplex cannot hand back an original rate it could not read (Linux parity). |
| CLK-2 + CLK-11 | Medium | A clock that reports invalid after programming is refused, with ALSA's single-rate exception. A FALSE after the alternate switch makes the stream rate-unverified, and it is refused when a verified rate is required, for DSD or multiplied clocks, and under `RequireVerifiedRate`. `SkipClockValidation` ignores it. | `85503e8` `637565c` `5a9929f` `f4b260f` | The post-switch check has no Linux counterpart. The MOTU settling loop is still test-only (CLK-6, Low). |
| CLK-3 | Medium | Each UAC1 alternate has its own rate table. | `6cc12d6` | |
| CLK-4 / DESC-5 | Medium | Focusrite and PreSonus per-alternate rate filters, SourceBacked, on playback and (R2) on UAC2 capture and duplex input alternates. | `e11ff78` `e985c23` | UAC3 (ADC3) capture alternates are not filtered. |
| CLK-5 (in LIFE-6) | Medium | `SWAP_RATES` and NUX NAI-24 `3703:2000`, SourceBacked. Playback is never reported verified. UAC2 capture and duplex open rate-unverified (R1): one swapped SET, no read-back proof, originals restored raw. | `e76a650` `e8aafdf` `5a9929f` `9f1caa8` `cfe5c74` | UAC3 capture on that device is still refused (the ADC3 writer does not swap). Playback route transactions still do not program the frequency there. |
| ISO-7 (in LIFE-6) | Medium | Mayflower ARC AMP `0493:4170` snaps implausible feedback to nominal, SourceBacked. | `6e824c0` `893d971` | Logged only, not in diagnostics. |
| FMT-4 / LIFE-6 | Medium | `quirk/source.rs` and the published flag JSON are regenerated from the pinned `quirk_flags_table`: 222 rows, 21 of them new. The provenance is explicit, and a test compares the table with `quirks.c`. | `b04cda0` | The JSON was renamed to `alsa-quirk-flags-7cd8495c.json` (site build and migration notes updated). |
| FMT-1 | Medium | The DoP marker phase after a cancelling flush continues from the last frame that reached the bus (`transport/dop_phase.rs`). Implicit DoP no longer fails with an xrun on a seek. | `01a20a1` `620319f` | A partly sent cancelled transfer can still repeat one marker. |
| DESC-1 / FMT-3 | Medium | UAC2 `bmFormats == 0` and UAC1 `wFormatTag` 0 or ≥ 64 play as PCM. RAW_DATA stays non-PCM. | `c3d1e59` `c997a60` | |
| DESC-2 | Medium | The container is sized from `bSubslotSize`. Non-standard resolutions are packed left-justified. Resolution > slot is clamped. | `a0a561a` | A 20-bit alternate is never claimed bit-perfect. |
| LIFE-3 / DESC-4 | Medium | The Valid/Active Alternate Setting controls are advisory. The diagnostic Active read-back after SET_INTERFACE was removed. The status monitor's Active read after an interrupt or during revalidation is advisory too (R4). | `e3a7808` `94a86da` | Only a well-formed reply naming another alternate stops the stream. |
| LIFE-4 | Medium | SET_INTERFACE is retried on EPROTO up to 5 times, 5/10/20/40/80 ms. | `d9e2fd8` | The Kotlin `setInterface` hand-back is not retried. |
| LIFE-5 | Medium | `FORCE_IFACE_RESET` flush sets alt 0 and then alt N, then replays the UAC1 rate. The feedback lease restarts, and the DoP phase continues. New-position music the reset discards is counted. | `d4685f1` `eec7e0d` | Not applied to implicit, duplex, playback-first or vendor-PCM streams on flagged rows. |
| ISO-3 | Medium | An oversize implicit IN packet is clamped to the OUT maximum. | `ba27c68` | |
| ISO-4 | Medium | The high-speed per-frame shift (-3) is adopted after three confirmations. | `f1a05dc` | The -1/-2 shifts still need read-back proof. |
| ISO-5 | Medium | `bSynchAddress` is matched with the IN bit forced, as in `pcm.c`. A named endpoint with usage 00 was already accepted (regression test only). | `187b212` | The implicit-source lookup still uses the raw address. |
| VOL-3 | Medium | A stale route is kept only when the failure names the same unit set. A refusal the descriptors cause never keeps one. | `f8c8e5e` `039b25f` `a027425` | |
| VOL-5 | Medium | A read-back up to one DAC step quieter is accepted; a louder one never is. | `0c3bd1a` | |
| VOL-6 | Medium | ALSA's per-device range and dB corrections. The default tier holds only rows that make reporting more accurate and are never louder than before. The rest are SourceBacked. | `be3280d` | |
| VOL-7 | Medium | GET_RES falls back to 1. A failed unit is passed over. A path left without a unit refuses the route. | `a4c7805` | |
| VOL-8 / CAP-U1 | Medium | The walk passes through Mixer, Selector, Processing, Extension and Effect units (UAC1/2/3). A unit-free bypass into a controlled output refuses the route. | `9349690` `c533e13` `46ad0d0` | A Selector passes all its inputs; its state is not read. |
| LIFE-2 | Medium | On close, interfaces still bound to `snd-usb-audio` are force-claimed and released, so Android re-binds the microphone and MIDI. This is gated on `USBDEVFS_GETDRIVER`; any other answer, including no answer, skips the interface. | `eebbda7` `7501e66` | The [Flick note on libusb's kernel-driver check](../sdk/decisions-library.md) hints the query may not report `snd-usb-audio` on the OnePlus 15. The interface is then skipped safely and needs a replug. Hardware check required. |
| CAP-2 | Medium | An adaptive capture endpoint that is its alternate's only endpoint is offered. A multi-rate adaptive endpoint with no rate control must pass the live rate proof. | `b7c4cc3` | |
| CAP-3 | Medium | Host-paced UAC1 capture drops only a bad packet's frames, which are counted as lost. Rate tracking ignores that packet. | `2342681` | |

## Behaviour that changes under the default configuration

Release notes should call these out:

1. **88 exact ALSA rows now apply by default:** 58 add control-message or interface delays (TEAC/Esoteric, Denon/Marantz, Luxman and others), and 32 skip the rate read-back (`GET_SAMPLE_RATE`). Those devices now open, capture and duplex rate-unverified instead of being refused.
2. **Volume:** every playback path gets its own unit. Routes are refused when a unit-free bypass merges into a controlled output, or when a unit-free path reaches a listener output (speaker, headphones, headset, handset, speakerphone or telephone). Dead or harmful units (PCM2702 master, KEF/Arcam FU 10, Dell, Audient FU 12) are never touched. Some devices that had a volume route now report `VOLUME_UNAVAILABLE` by default. That is the safe direction.
3. **Clock:** fixed-rate UAC2 DACs now open. A clock that reports invalid after programming is refused.
4. **Feedback:** full-speed UAC1 asynchronous DACs now start. Streams no longer die after 1 s on feedback that is slightly over capacity.
5. **Formats:** M-Audio big-endian alternates play correctly. Format-0 alternates play as PCM.
6. **Android:** closing a session hands capture and MIDI back to Android where the kernel reports `snd-usb-audio`.
7. **Status monitor:** after an Active Alternate Setting interrupt, a stalled or short re-read no longer stops the stream (R4).
8. **Hand-back:** a unit adopted again with more channels hands every channel back to the level it had before the library first wrote to it (R3).

## Public API changes

- **Not additive:** `AlsaQuirkFlag` is now `#[non_exhaustive]`. **The next release that carries this branch must be 0.2.0**, because Cargo treats `0.1.x → 0.1.y` as compatible. This branch bumps no version (`docs/sdk/migration.md`).
- **Additive:**
  - Rust: `DacCaptureStream::rate_verified()`, `AlsaQuirkFlag::applies_under`, `AlsaQuirkFlag::SWAP_RATES`, `Quirk::SwapBaseRate`, `Quirk::ForceInterfaceReset` and `usbfs_interface_driver`.
  - JSON: `captureFormat.rate_verified`.
  - Kotlin: `DacCaptureStream.rateVerified`.
- **Data:**
  - The contents of `SOURCE_QUIRKS` now come from the pinned snapshot, and the published JSON was renamed.
  - `VerifiedOnly` now applies the delay and `GET_SAMPLE_RATE` tiers.

## Follow-ups (not on this branch)

Follow-ups resolved on this branch (found by the last re-review after the single fix wave; both hearing safety):

| ID | Resolution | Commit | Residual |
|---|---|---|---|
| F1 | A single-unit unmute whose SET fails (a STALL, or a timeout the DAC may have acted on) forgets the cached state, so it never keeps saying `muted = Some(true)`. A failed mute keeps the cache, which says muted only when an earlier read-back confirmed it. Tests cover both directions with a STALL and with a write that applies and then times out. | `4772bdc` | A failed mute leaves `muted = Some(false)` cached although the DAC may be muted: the quiet direction. |
| F2 | `is_listener_output` also counts bi-directional terminals 0x0400-0x04FF (handset, headset, speakerphones; `uac2_termt20.txt` 360-394, Table 2-4) and the telephone sets 0x0502 and 0x0503 (411-418, Table 2-5), with the undefined 0x0400 and 0x0500. Phone line 0x0501 (407-409), external 0x06xx and embedded 0x07xx stay accepted. Docs say which types refuse. | `0b82938` | Undefined 0x0500 is counted as a listener on hearing-safety grounds; the spec does not say what it is. |

Residual items resolved on this branch afterwards (R1-R4):

| ID | Resolution | Commit | Residual |
|---|---|---|---|
| R1 (CLK-5) | `SWAP_RATES` UAC2 capture and duplex input open rate-unverified instead of being refused. The capture clock-selection transaction programs the source once through the swapping writer (`clock::program_swap_source`, `clock.c` 612-613), never skipping the SET on a raw GET_CUR that already reads the request (a deviation from `clock.c` 654-660, ruling 33) and never comparing a read-back (`clock.c` 672-677); Clock Validity is checked after programming (`clock.c` 692-694). A duplex attachment does the same for a source of its own and keeps the raw original before the SET; a root shared with playback keeps playback's SET. Both send the SET only to a host-programmable source (Clock Source bmControls SAM_FREQ D1..0 = `0b11`, UAC2 §4.7.2.1; Linux never writes a read-only source, `clock.c` 606-610) whose GET_RANGE serves the target rate (`clock::capture_ranges_serve`). A read-only, descriptor-less or unranged source is refused before any original is recorded and before any SET, so a read-only clock never reaches a SET on either path; the duplex attachment checks this since `1fb799a`, the transaction since `cfe5c74`. The activation writes no rate, refuses on Clock Validity FALSE before or after the switch, and admits through `rate_gate` with `rate_verified` false; the status monitor gets no clock CUR expectation. Originals go back raw once, with no drift comparison. `Quirk::RequireVerifiedRate` and a multiplied clock refuse before any write, in the check `open_capture`, `duplex::prepare_endpoint` and the activation share. | `cfe5c74` `1fb799a` | UAC3 capture stays refused (the ADC3 writer does not swap and proves by read-back). Playback route transactions keep their refusal to program (that SET exists only for a read-back proof). After a swapped SET there is no drift check, so a rate changed externally during the session is overwritten by the raw original on close. |
| R2 (CLK-4) | The Focusrite and PreSonus per-alternate rules choose the UAC2 capture and duplex input alternates (`capture_stream::retain_capture_alternate_rates`), SourceBacked. A continuous clock RANGE (RES = 1) takes no rule; the RANGE is read only for an alternate a rule would drop. | `e985c23` | UAC3 capture candidates are not filtered. An unreadable RANGE applies the rule. |
| R3 (VOL-2) | Hand-back originals are keyed per (interface, unit, channel): a re-adoption with another channel set, range or curve records only the channels with no original, each channel is in one record and is restored once. | `b2ce69f` | |
| R4 (LIFE-3) | The Active Alternate Setting read the status monitor sends after an interrupt or during revalidation is advisory: a stall, failed transfer or short reply is logged and streaming continues; only a well-formed CUR naming another alternate stops it. A strict read of the same address keeps the strict contract. | `94a86da` | |

Minor follow-ups resolved on this branch afterwards (M1-M4):

| ID | Resolution | Commit | Residual |
|---|---|---|---|
| M1 | One multiplier test: `scan::uac2_choice_has_multiplier` and the inline hop match in `clock::prove_uac2_clock_choice` are gone; both use `clock::has_multiplier` and its per-hop `is_multiplier_hop`. Pure refactor. | `aacc750` | |
| M2 | Exact errors in `swap_rates_duplex_capture_refuses_a_read_only_or_unranged_source`: a GET_RANGE that misses the rate or is empty is `Unsupported`; a failed GET_RANGE is `Control` with the transfer's message. | `9d621fd` | |
| M3 | The cited `clock.c` blocks are complete: 654-660 (the `ALWAYS_SET_RATE` skip closes at 660) and 606-610 (the writeable check returns at 610), in code comments and here. | `30b79e9` | |
| M4 | Call-site coverage for the duplex `SWAP_RATES` source: `Attachment::configure_swap_capture_source` runs `configure_swap_capture_source_with` over a small `SwapDuplexClock` trait (input clock, factor proof, raw GET_CUR, wire SET_CUR, GET_RANGE) that the device handle and a test fake implement; the steps and their order are unchanged. Tests pin the whole step sequence: one swapped SET after the factor proof, GET_RANGE and raw original, also when the raw GET_CUR reads the request; the original recorded raw before the SET; nothing after the clock lookup for a root playback owns; `RequireVerifiedRate`, a multiplied clock, a read-only or undescribed source, a missed, empty or failed GET_RANGE and a vanished clock refusing before any SET with their exact errors. | `4258a7b` | `open_capture` and `duplex::prepare_endpoint` are still not driven end to end (see Later). |

Later:

- UAC3 playback on a `SWAP_RATES` device does not swap (pre-existing); UAC3 capture on it is refused until it does.
- No `VolumeChanged` event is sent after a failed write; the getter is the truth (document).
- Test depth: a full fake-device open for the default `GET_SAMPLE_RATE` path; a `fake_dac` duplex test for an unreadable original. The `SWAP_RATES` capture tests drive the seams the call sites use (`swap_rates_capture_preflight`, `activate_swap_capture`, `program_swap_duplex_source`, `program_swap_route_source`, the swapped hand-back) and, since M4, the duplex source call site itself (`configure_swap_capture_source_with`). No test opens `open_capture` or `duplex::prepare_endpoint` end to end, since no test can construct a `ClaimedHandle`. A seam confined to those two functions cannot pin what matters there: the swapped SET and the absence of a raw-equality skip on capture happen inside `clock::select_capture_clock_route` (its `CaptureClockIo` frequency step) and `configure_capture_endpoint_guarded`, and the UAC1 `GET_SAMPLE_RATE` skip of GET_CUR happens inside `clock::get_uac1_sampling_frequency`. Pinning those at the call sites needs a control-transfer-level trait (SAM_FREQ GET/SET_CUR and GET_RANGE, Clock Validity, selector pins, multiplier controls, UAC1 endpoint SET/GET_CUR, SET_INTERFACE and alternate availability, the raw configuration bytes and claimed interfaces) threaded through `select_capture_clock_route`, `restore_capture_clock_route`, `prove_uac2_clock_choice`, `verify_uac2_clock_factors`, `get_wire_frequency`, `strict_implicit_clock`, `owning_clock_graph`, `stop_complete_capture_clock_function`, `verify_standard_capture`, `configure_capture_endpoint_guarded` and the UAC1 rate helpers, plus a split of `open_capture` into device setup (session, claim, discovery, worker) and the sequence after the endpoint is chosen, and a fake that models a UAC2 clock graph. That restructuring was not done. `prepare_endpoint` itself sends no clock write: its only `SWAP_RATES` decision is the preflight it runs first.
- **After rebasing onto main (PR #25):** run one test of the feedback-period cap on a usage-00 feedback endpoint (ISO-5 finds more feedback endpoints now). Re-run `pin_release_adapter.py` / `generate_evidence.py` for `release_adapters.json` and `docs/sdk/status.md`.

Hardware validation still needed:
- a full-speed UAC1 asynchronous DAC with 3-byte feedback (ISO-1);
- a fixed-rate UAC2 DAC (CLK-1);
- a PCM2702 DAC (VOL-1);
- a fan-out device such as KTMicro (VOL-2);
- one TEAC/Denon delay row and one `GET_SAMPLE_RATE` row (LIFE-1);
- a webcam with `GET_SAMPLE_RATE` (CAP-1);
- a DoP DAC seek, explicit and implicit (FMT-1);
- an Android microphone and MIDI hand-back on two phones, checking logcat for `left USB interface N alone` (LIFE-2);
- NUX NAI-24 capture and duplex under `SourceBacked`: the swapped SET, the recorded rate and the raw hand-back (R1);
- a Focusrite or PreSonus Studio capture at a rate one alternate excludes, under `SourceBacked` (R2);
- an Active Alternate interrupt from a device that stalls the re-read (R4).

## Rulings made during implementation

Decisions the implementation needed and the plan did not settle, in the order they were made, each with its cost if wrong:

1. **SWAP_RATES ownership.** Task 2 owns the flag and the NUX row; Task 7 does not duplicate them.
2. **ISO-4 shift.** Adopt only the -3 shift without a read-back. Cost: 250/500 µs per-service devices without a read-back stay refused.
3. **ISO-2 deadline.** It is narrower than the documented 1 s rule. Cost: a stale-feedback stream plays unlocked at the nominal rate, as on Linux.
4. **ISO-2 "alive" reports.** Only capacity rejections and timebase candidates count; a report the unverified window rejects does not. Cost: unverified-clock DACs drifting more than 3 % still stop at 1 s.
5. **ISO-7 tier.** SourceBacked only. Cost: Mayflower users must opt in to stop the pops.
6. **SWAP_RATES verification.** Never reported rate-verified, on any path. Cost: the NAI-24 never shows bit-perfect-verified.
7. **Clock invalid after the switch.** Becomes rate-unverified. It is refused when a verified rate is required, for DSD or multiplied clocks, and under `RequireVerifiedRate`; `SkipClockValidation` ignores it. Cost: such clocks are refused under the default configuration.
8. **`AlsaQuirkFlag`.** Made `#[non_exhaustive]`. Cost: downstream exhaustive matches need a wildcard arm, and a 0.2.0 release.
9. **SWAP_RATES admission.** Admitted despite `require_verified_rate`, because it is an opt-in row (the same precedent as `SkipSampleRateReadback`). Cost: an opted-in user who requires a verified rate gets an unverified stream.
10. **VOL-1 and VOL-4 tier.** These rules apply under the default policy because they are safety rules. Cost: a listed unit is skipped even where it would have worked.
11. **VOL-2 unit choice.** Exactly one unit per path: the first usable one from the IT; units in series further down are untouched. Cost: a path relies on its first unit alone, as before.
12. **Volume failures.** On a partial multi-unit failure the loudest unit is reported. Rollback happens only when raising; a cut or mute keeps whatever it already achieved. Cost: a partial mute stays partial and is reported as `muted = None`.
13. **No raise at the bottom.** A step or a write at or below the minimum never raises a unit sitting at 0x8000 silence, on one unit or several. Cost: the one-unit transfer sequence differs only at silence.
14. **VOL-6 tiers.** A correction is in the default tier only when it is reporting-only and never louder than before; everything else is SourceBacked. A SourceBacked correction may write a louder raw value, because the ceiling is in corrected dB. Cost: an opted-in device whose ALSA correction is itself wrong starts above -40 dB true.
15. **VOL-5 tolerance.** Only in the attenuating direction.
16. **VOL-8 selectors.** A Selector passes all its inputs. Merge topologies keep the unit behind the merge, and a route with no exactly-one-unit set is refused.
17. **Unit-free outputs.** Accepted, except listener outputs, which refuse the route: 0x03xx, and after F2 also 0x04xx, 0x0500, 0x0502 and 0x0503. That exception was narrowed after the final review. Cost: a DAC with an uncontrolled headphone or speaker branch gets `VOLUME_UNAVAILABLE`; a line or digital branch plays at its fixed level.
18. **FMT-2 tier.** Applies under the default policy (otherwise the result is noise); where it does not apply, those alternates are refused.
19. **DESC-1 and RAW_DATA.** RAW_DATA alternates never become PCM (consistent with main's D10 change).
20. **FMT-1 residuals.** Accepted: a repeated marker after a partly sent transfer and a short refill gap. The implicit DoP seek xrun was not accepted and was fixed.
21. **LIFE-3.** The alternate setting controls are advisory, and the diagnostic reads are gone.
22. **LIFE-4.** Retry only on `LIBUSB_ERROR_IO`, with backoff of 5/10/20/40/80 ms.
23. **LIFE-5.** Not applied to implicit, duplex, playback-first or vendor-PCM streams on flagged rows. Cost: a little old audio after a seek on those streams. The clock is not re-read after the reset (ALSA parity).
24. **Discarded music on a reset flush.** Counted as diagnostics, not as loss.
25. **LIFE-1 default tier.** Pure delays and `GET_SAMPLE_RATE` only. Cost: those devices play unverified by default, as on Linux, with a 20 ms delay on 58 rows.
26. **CAP-1.** Reuses `rate_gate`. The new `rate_verified` field is additive. Duplex does not hand back an unreadable original.
27. **CAP-2.** Only alternates with a single endpoint. Multi-rate alternates with no rate control need the live rate proof, which is stricter than Linux.
28. **CAP-3.** Drop only the bad packet's frames.
29. **LIFE-2.** Detach only when `USBDEVFS_GETDRIVER` reports `snd-usb-audio`; skip on any other answer or an error. Cost: on builds that refuse the query, the microphone and MIDI return only after a replug.
30. **SWAP_RATES capture.** UAC2 and UAC3 capture and duplex are refused, and originals are restored raw. Cost: NAI-24 capture is unavailable. *Superseded by ruling 33.*
31. **No version bump on this branch.** The next release must be 0.2.0.
32. **F1 and F2.** Found after the single fix wave and fixed afterwards (`4772bdc`, `0b82938`). F2 counts the undefined bi-directional and telephony types (0x0400, 0x0500) as listener outputs. Cost: a DAC with such an unlowered branch gets `VOLUME_UNAVAILABLE`.
33. **SWAP_RATES capture (R1).** UAC2 capture and duplex open rate-unverified with one swapped SET; UAC3 capture stays refused; playback route transactions keep not programming the frequency. A swapped source has no drift check on hand-back. The swapped SET is never skipped when the raw GET_CUR already equals the request, which deviates from Linux: `set_sample_rate_v2v3` skips the SET when the current rate equals the request unless `QUIRK_FLAG_ALWAYS_SET_RATE` is set (`clock.c` 654-660), and the NAI-24 row carries only `QUIRK_FLAG_SWAP_RATES` (`quirks.c` 2863-2864). On a swapped device raw equality is no proof of the requested rate: the device applies a SET value to the other base-rate family, so a raw read equal to the request, where it echoes the last value set, means the clock runs in the wrong family. Cost: an external rate change during such a session is overwritten by the raw original on close; NAI-24 UAC3 capture (if any) is unavailable; one SET more than Linux sends when the raw read equals the request.
34. **CLK-4 capture (R2).** The rule is applied in candidate discovery with Linux's RES = 1 exception, reading the clock RANGE only when the rule would drop the alternate; an unreadable RANGE applies the rule. Cost: one extra GET_RANGE per dropped alternate on rule devices.
35. **Originals per channel (R3).** Keyed on (interface, unit, channel), ignoring the channel set, ranges and curve. Cost: none known; a unit whose channel numbering changed meaning between adoptions would restore by channel number.
36. **Active Alternate re-read (R4).** Advisory: a short reply is no information; only a reply of exactly one byte with another value stops the stream. Cost: a device that drops to alt 0 and also stalls the read keeps a stream that may carry no data until the data path fails.
