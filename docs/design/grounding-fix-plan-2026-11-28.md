# Plan: fix the Critical, High and Medium grounding findings

**Spec:** [`docs/design/grounding-validation-2026-11-28.md`](grounding-validation-2026-11-28.md) (the report) and its appendices in [`docs/design/grounding-2026-11-28/`](grounding-2026-11-28/). Each finding there gives our code, the ALSA reference, the spec clause, the failure scenario and a suggested fix. The report is the authority; this plan groups its findings into tasks.

**Branch:** `fix/grounding-findings` (from `grounding-references`).

**Grounding:** ALSA at `references/linux/sound/usb/` (mainline `7cd8495c0f16`); USB-IF text at `references/usb-if/text/` (run `references/usb-if/fetch.sh` first if missing).

## Global Constraints

1. `cargo fmt --all -- --check`, `cargo clippy --workspace --all-targets --locked -- -D warnings` and `cargo test --workspace --locked` must pass before each task's commit. Baseline: 1161 tests passing.
2. **Every behaviour change cites its grounding in a code comment**, in the form the codebase already uses: the ALSA file and function (and line at the pinned snapshot, e.g. `references/linux/sound/usb/endpoint.c:400 (prepare_inbound_urb)`), and the spec clause where one applies (e.g. `UAC2 §5.2.5.1.1`).
3. **Every fixed finding gets at least one test that fails before the fix and passes after** (TDD). Use the existing fixture and fake-device patterns (`transport/fake_dac.rs`, `transport/tests.rs`, descriptor builders in `descriptors/builders.rs`).
4. **Device-specific behaviour is keyed on exact VID:PID** (and alternate or unit number where ALSA keys on it), copied from the pinned ALSA source with the source line cited. No heuristics that widen a quirk beyond the device ALSA names.
5. **Hearing safety is never weakened.** The start-up attenuation and `require_hardware_volume` guarantees in `docs/sdk/decisions-volume.md` stay; fixes may make them succeed on more devices or refuse more honestly, never report an attenuation that did not happen.
6. **Reporting stays honest.** A stream whose rate was not read back must not be reported as rate-verified or bit-perfect-verified. Reuse the existing "rate unverified" tier (`transport/stream_open.rs`, `settings.rs`) rather than inventing a new one.
7. **Docs follow code.** When a fix changes a behaviour that `docs/sdk/*.md`, `docs/design/alsa-parity.md` or `docs/sdk/source-backed-quirks.md` describes, update that text in the same task.
8. Public API: additive changes only (new enum variants on `#[non_exhaustive]` enums, new optional config fields with defaults). No removals or renames.
9. Do not push, do not touch `main`, do not release. Commit on the current branch with messages ending in `Co-Authored-By: Claude Opus 5.5 <noreply@anthropic.com>`.
10. Each task report must include a **"Re-evaluation"** section: what else the change could affect (other callers, other device classes, the safety and reporting invariants), what you checked, and any new risk you could not rule out.

---

### Task 1: Isochronous feedback and implicit-feedback fixes (ISO-1, ISO-2, ISO-3, ISO-4, ISO-5, ISO-7)

Appendix: `docs/design/grounding-2026-11-28/ISO.md` (sections ISO-1 to ISO-5 and ISO-7).

- **ISO-1 (Critical):** `transport/iso.rs:918` requests `max_packet_bytes.max(4)` per feedback packet. Request `min(max_packet_bytes, 4)` for USB 2.0 feedback (keep the Q32.32 8-byte case where the code supports SuperSpeed feedback), never more than the endpoint maximum. Grounding: `endpoint.c:400`; UAC1 §3.7.2.2 (`uac1_audio10.txt:1440`). Tests: a full-speed UAC1 asynchronous fixture with a 3-byte feedback endpoint requests 3-byte packets and decodes a 10.14 report; the 4-byte case is unchanged.
- **ISO-2 (High):** a well-formed feedback report that exceeds packet capacity or the rate window must count as proof the feedback pipe is alive (so the 1 s outage deadline does not fire), while the value itself is not adopted (ALSA keeps the last valid / nominal rate and re-detects the shift: `endpoint.c:1930-1943`). The 1 s terminal deadline stays for feedback that has genuinely stopped. Surface the condition through the existing diagnostics/events rather than silently. Tests: continuous over-capacity reports keep the stream alive past the deadline at nominal pacing; no reports at all still fails at the deadline.
- **ISO-3 (Medium):** an implicit-feedback IN packet larger than the OUT capacity is clamped to the OUT endpoint's maximum frames (`endpoint.c:1838-1843`) instead of being a fatal geometry fault. Test: an oversize IN packet produces a capped OUT packet and the stream continues.
- **ISO-4 (Medium):** widen feedback format detection to ALSA's power-of-two shift search (`endpoint.c:1894-1908`) for the cases in the appendix (HS per-frame reports at 125 µs, 3-byte HS reports, 1 ms HS endpoints without a clock readback), keeping the existing safety window. Tests per case.
- **ISO-5 (Medium):** sync endpoint discovery accepts what ALSA's generic rule accepts (`pcm.c:366-399`): a bSynchAddress missing the IN bit (D7) matches the IN endpoint with that number, and a feedback endpoint with usage bits 00 is accepted when it is the interface's IN iso endpoint referenced by bSynchAddress. Tests for both.
- **ISO-7 (Medium):** add the Mayflower ARC AMP (`0493:4170`) feedback compatibility rule from `quirks.c:2209-2217` / `endpoint.c:1914-1928` (snap implausible feedback to nominal) to `FeedbackCompatibility::for_device` (`iso.rs:757-767`), exact ID. Test.

### Task 2: Clock and sample-rate fixes (CLK-1, CLK-2 with CLK-11, CLK-3, CLK-4/DESC-5, CLK-5)

Appendices: `CLK.md` (CLK-1 to CLK-5, CLK-11), `DESC.md` (DESC-5).

- **CLK-1 (High):** in `apply_sampling_frequency` (`transport/clock.rs`), when the Clock Source's CS_SAM_FREQ bit pair is not `0b11` (read-only), do not send SET_CUR; read the current rate and succeed when it equals the request (verified), else report the mismatch. Grounding: `clock.c:607-610`; UAC2 §5.2.5.1.1 (`uac2_audio20.txt:5319-5320`). Tests: read-only clock at its native rate opens verified with zero SET requests; a different rate is refused with the reported rate.
- **CLK-2 (Medium) + CLK-11 (Info, required together):** when Clock Validity reads FALSE after programming, the open must fail (ALSA `clock.c:692-694`, `-ENXIO`) instead of falling back to FixedClock marked verified; the post-alternate validity check must be enforced, not only logged. In the same change, port ALSA's exception (`clock.c:197-207`): a UAC2 clock with a single rate, linked directly from the terminal and not external, is treated as valid. Tests: invalid clock refuses; the single-rate direct exception opens.
- **CLK-3 (Medium):** the rate cache in `transport/scan.rs` must be keyed per alternate (interface, alternate, terminal) so each UAC1 alternate reports its own rate table. Test with two UAC1 alternates with different rate tables.
- **CLK-4 / DESC-5 (Medium):** port the per-alternate rate filters: Focusrite (`format.c:311-406, 464-466`, `focusrite_valid_sample_rate`) and PreSonus 1810c/1824c (see the CLK-4 appendix entry for the exact ALSA functions), exact IDs. Tests per vendor rule.
- **CLK-5 (Medium):** add `QUIRK_FLAG_SWAP_RATES` and the NUX NAI-24 (`3703:2000`) row from the pinned `quirks.c`, and apply `swap_base_rate` (`clock.c:551-571, 612-613`) on SET and the inverse mapping on read-back. This task owns the SWAP_RATES flag and row; Task 7 must not add them again. Test.

### Task 3: Volume safety (VOL-1, VOL-2, VOL-3, VOL-4)

Appendix: `VOL.md` (VOL-1 to VOL-4).

- **VOL-1 (High):** port `mixer.c:2267-2279`: for `08bb:2702` clear the master volume control bit (use per-channel volume); for `1130:f211` treat the unit as having no usable volume channels. Tests: PCM2702 fixture attenuates per channel, not the master.
- **VOL-2 (High):** discover every Feature Unit with a usable volume control on any path from the stream's USB input terminal to a non-USB output terminal. Start-up attenuation, original-value capture and hand-back cover all of them; the user-facing control drives all of them in step (or, if their ranges differ, a documented mapping). If the set cannot be handled safely, refuse as ambiguous (no verified volume). Tests: a fan-out fixture (IT → FU_a → OT_hp, IT → FU_b → OT_spk) attenuates both units.
- **VOL-3 (Medium):** in `refresh_stream_volume_control` (`transport/volume_hw.rs:914-920`), keep the previous route only when the new stream resolves to the same unit set; otherwise uninstall it so the required-volume guard refuses. Test.
- **VOL-4 (High):** add exact-ID "do not touch unit" rules from `mixer_maps.c`: SCMS USB3318 FU 10 for `27ac:1000` and `25c4:0003` (`mixer_maps.c:325-331, 659-666`), Dell `0bda:4014` FUs from `mixer_maps.c:364-375`, and Audient iD14/iD24 FU 12 (`mixer_maps.c:516-540`) treated as not a master volume. Discovery must not send any request to a skipped unit. Tests: no control transfer reaches the skipped unit.

### Task 4: Volume robustness (VOL-5, VOL-6, VOL-7, VOL-8/CAP-U1)

Appendices: `VOL.md` (VOL-5 to VOL-8), `CAP.md` (CAP-U1).

- **VOL-5 (Medium):** read-back verification accepts a value within one device resolution step of the target (UAC1 §5.2.2.4.3.2, `uac1_audio10.txt:3914-3921`), and handles devices that report a finer RES than they apply (ALSA's probe, `mixer.c:1366-1396`). Attenuation must still be proven to be at least the requested amount below the original level — never accept a read-back that is louder than the target by more than one step. Tests.
- **VOL-6 (Medium):** port ALSA's per-device volume range and dB corrections for the devices listed in the VOL-6 appendix entry (`mixer.c` `volume_control_quirks`, `mixer_quirks.c`), exact IDs. Tests per device row.
- **VOL-7 (Medium):** a failed UAC1 GET_RES falls back to resolution 1 (`mixer.c:462-465`); one bad Feature Unit no longer aborts the whole search (try the next candidate); mismatched per-channel ranges use the intersection or the master where ALSA would. Hearing-safety rule: a unit that cannot be attenuated and verified is not counted as controlled. Tests.
- **VOL-8 / CAP-U1 (Medium):** the topology walk traverses Processing, Extension and Effect units (UAC1/UAC2) and Mixer/Selector units (UAC3 full) as pass-through for finding a downstream or upstream Feature Unit (`mixer.c:3202-3234`, `1056-1072`; UAC3 `uac3_audio30.txt:3471-3483`). Tests for each unit kind.

### Task 5: Sample format fixes (FMT-2, DESC-1/FMT-3, DESC-2, FMT-1)

Appendices: `FMT.md` (FMT-1 to FMT-3), `DESC.md` (DESC-1, DESC-2).

- **FMT-2 (High):** add exact-ID, per-alternate big-endian PCM from `quirks.c:1809-1831` (`0763:2003` per its rule including the `chip->setup == 0` default meaning all alternates; `0763:2012` alternates 2, 3, 5, 6; `0763:2001` is capture-only and needs the capture path to byte-swap too if it supports that device) and pack those alternates big-endian in `transport/encode.rs`. Bit-perfect paths must carry the swap. Tests: encoded bytes for a big-endian alternate.
- **DESC-1 / FMT-3 (Medium):** treat UAC2 `bmFormats == 0` and UAC1 `wFormatTag` 0 or ≥ 64 as PCM, as `format.c:43-47, 91-97` does, with a log line. Tests.
- **DESC-2 (Medium):** size the container from bSubslotSize; accept bBitResolution values other than 16/24/32 (e.g. 20) and treat bBitResolution > subslot*8 as subslot*8 (Frmts20 §2.3.1.3, `uac2_frmts20.txt:500-510`; `format.c:56-58`). Encoding must pack left-justified into the subslot exactly as today's masked path does. Tests.
- **FMT-1 (Medium):** the DoP marker phase must continue correctly across a flush that cancels in-flight transfers: rewind the marker state to the first cancelled frame (or re-stamp from the last frame actually sent). Test: after a flush with cancellation, the first frame sent carries the marker opposite to the last frame that reached the bus.

### Task 6: Interface lifecycle fixes (LIFE-3/DESC-4, LIFE-4, LIFE-5)

Appendices: `LIFE.md` (LIFE-3 to LIFE-5), `DESC.md` (DESC-4).

- **LIFE-3 / DESC-4 (Medium):** the Valid/Active Alternate Setting controls are optional and ALSA reads them only with `QUIRK_FLAG_VALIDATE_RATES` (`format.c:556-561`). Make a stall, short or padded reply, or a bad bit pair non-fatal: log it and continue without that information. Keep any place where the information is genuinely needed for correctness working when the reply is good. Tests.
- **LIFE-4 (Medium):** retry SET_INTERFACE on `-EPROTO` (libusb `LIBUSB_ERROR_IO` from usbfs) up to 5 times with 5·2^(n-1) ms backoff (`endpoint.c:937-947`). Tests with a fake that fails twice then succeeds.
- **LIFE-5 (Medium):** implement `QUIRK_FLAG_FORCE_IFACE_RESET` (`usbaudio.h:215-217`, `endpoint.c:1714-1719`) for the flagged rows, including on the flush/restart path (seek, track change): reset the interface to alt 0 and back before restarting the OUT endpoint. Tests: flush on a flagged device issues alt 0 then alt N; unflagged devices are unchanged.

### Task 7: Quirk default policy and table refresh (LIFE-1, LIFE-6 incl. FMT-4)

Appendices: `LIFE.md` (LIFE-1, LIFE-6), `FMT.md` (FMT-4).

- **LIFE-1 (High):** make exact-ID ALSA flags that only add delays or skip a read-back active by default (e.g. `CTL_MSG_DELAY*`, `IFACE_DELAY`, `GET_SAMPLE_RATE`), keeping the opt-in policy for flags that change stream behaviour. A `GET_SAMPLE_RATE` device opens in the existing rate-unverified tier under the default config (never reported as rate-verified). Update `docs/sdk/source-backed-quirks.md` and the config docs to state the new default. Tests: default config applies a delay flag; a `GET_SAMPLE_RATE` device opens unverified by default; a behaviour-changing flag is still off by default.
- **LIFE-6 + FMT-4 (Medium):** regenerate `quirk/source.rs` from the pinned `references/linux/sound/usb/quirks.c` `quirk_flags_table`: add the 21 missing rows listed in the LIFE-6 appendix (including the `DSD_RAW` rows for `262a:0001`, `262a:1a0b`, `3302:39c3`, `35d8:011d`), update the provenance comment from v7.3 to the pinned commit. Do not add `SWAP_RATES` (Task 2 owns it). Flags the code does not implement are recorded as unimplemented the same way existing unimplemented flags are. Test: a table-consistency test against the listed rows.

### Task 8: Capture fixes (CAP-1, CAP-2, CAP-3)

Appendix: `CAP.md` (CAP-1 to CAP-3).

- **CAP-1 (High):** UAC1 capture and UAC1 duplex use the rate-unverified tier when the endpoint rate cannot be read back (`clock.c:495-525`; UAC1 §5.2.3.2.3.1 `uac1_audio10.txt:5041-5045`), refusing only when the device reads back a different rate. Mirror the playback tier (`transport/stream_open.rs:1299-1306`) and respect `GET_SAMPLE_RATE` from Task 7. Tests.
- **CAP-2 (Medium):** offer an adaptive capture endpoint without a sync OUT pipe as a capture candidate when the interface has only that endpoint (`pcm.c:356-364`). Test.
- **CAP-3 (Medium):** on host-paced UAC1 capture, one bad packet must not discard ≥ 100 ms; drop only the bad packet's frames (or ALSA's equivalent, `pcm.c:1335-1339`). Test.

### Task 9: Android capture/MIDI hand-back (LIFE-2)

Appendix: `LIFE.md` (LIFE-2).

- **LIFE-2 (Medium):** in `android/usbdac/src/main/kotlin/dev/usbdac/internal/UsbInterfaces.kt`, the session must not leave capture and MIDI interfaces detached from the kernel driver after `close()`: either do not claim interfaces the session does not use, or release them so Android re-binds them. Keep the claim/release order rules the file documents. Add or extend the JVM unit tests for the claim set. If the Android build or tests cannot run in this environment, say so in the report and keep the change minimal and reviewable.
