# Grounding fixes: resolution handover

**Date:** 2026-11-28 · **Branch:** `fix/grounding-findings` (local, not pushed) · **Range:** `3025f25..4258a7b` (76 commits, plus this record)
**Report this resolves:** [`grounding-validation-2026-11-28.md`](grounding-validation-2026-11-28.md) · **Plan:** [`grounding-fix-plan-2026-11-28.md`](grounding-fix-plan-2026-11-28.md)

All 30 Critical, High and Medium findings are fixed: 1 Critical, 8 High and 21 Medium rows. Each fix follows the pinned ALSA source (`references/linux/`, mainline `7cd8495c0f16`) or the USB-IF spec text (`references/usb-if/`). Each was test-first, then reviewed for spec compliance and code quality, and taken through fix rounds until approved. A final whole-branch review and one fix wave followed, then the two follow-ups F1 and F2 that the last re-review found, then four of the residual items (R1-R4 below), one follow-up to R1 (`1fb799a`) and four minor follow-ups (M1-M4 below). The branch was then validated on one physical DAC (iBasso DC04 Ultra on macOS) and in the Linux USB/IP lifecycle harness; see [On-device and kernel-level validation](#on-device-and-kernel-level-validation). The other device classes listed under follow-ups are still untested on hardware.

The second grounding pass's fixes, its integration with `origin/main` and the Low and Info wave followed on `pass2-integration` (see [Pass-2 fixes](#pass-2-fixes) and [Low and Info fixes](#low-and-info-fixes)); the [Low-wave verification](#low-wave-verification-at-9a206d8) below was followed by three more fixes (D and E, [below](#uac3-function-claims-d-and-the-unreadable-original-refusal-e), and F, [a shared full-UAC3 capture clock](#shared-full-uac3-capture-clock-f)), and the [verification at `c033ccf`](#verification-at-c033ccf) is the latest run.

## Verification at head `4258a7b`

| Check | Result |
|---|---|
| `cargo fmt --all -- --check` | clean |
| `cargo +1.91.1 clippy --workspace --all-targets --locked -- -D warnings` (the toolchain CI pins) | clean |
| `cargo test --workspace --locked` | 1400 passed, 0 failed (baseline 1161; 1383 at `0b82938`; 1397 at `cfe5c74`; 1398 at `1fb799a`) |
| `./gradlew --offline :usbdac:testDebugUnitTest` | 382 passed, 0 failed, 2 skipped (run at `7501e66`; the fix wave, the F1/F2 follow-ups, R1-R4, the R1 follow-up and M1-M4 changed no Kotlin or JNI code) |
| Trial merge with `origin/main` (PR #25, Topping D10) | textually clean; usbdac-core tests pass on the merge (final review, `7501e66`; not repeated for R1-R4 or M1-M4) |

The fmt, clippy and test rows were run in a clean worktree of `4258a7b`, because the main working tree held another session's uncommitted edits.

At `bbe1c65` (the USB/IP grounding modes and the FMT-1 cancel-order fix `a9ed290`, below), again in a clean worktree: `cargo fmt --all -- --check` clean, `cargo +1.91.1 clippy --workspace --all-targets --locked -- -D warnings` clean, `cargo test --workspace --locked` 1401 passed, 0 failed.

### Low-wave verification at `9a206d8`

The Low and Info wave, the whole-Low-wave review minors A1-A8 and the follow-ups B and C, run in the clean integration worktree at `9a206d8` (the code head is `1e33ea2`; `9a206d8` regenerates `docs/sdk/status.md` only):

| Check | Result |
|---|---|
| `cargo fmt --all -- --check` | clean |
| `cargo +1.91.1 clippy --workspace --all-targets --locked -- -D warnings` | clean |
| Linux glibc clippy (`rustup run 1.91.1 cargo clippy --locked -p usbdac-core --all-targets --target x86_64-unknown-linux-gnu --features libusb1-sys/vendored -- -D warnings`, zig cc) | clean |
| `cargo test --workspace --locked` | 1553 passed, 0 failed, 0 ignored (usbdac-core lib 1378) |
| `./gradlew --offline :usbdac:assembleRelease :usbdac:testDebugUnitTest :sample:assembleDebug :usbdac-media3:testDebugUnitTest :usbdac-media3:assembleRelease :media3-example:assembleDebug :media3-example:testDebugUnitTest` | success; `usbdac` 399 run, 0 failed, 2 skipped; `usbdac-media3` 33 passed; `media3-example` 1 passed |
| `./gradlew --offline :validator:compileDebugKotlin -Pusbdac.skipNative=true` | success |
| `check_docs_snippets.py` | 66 excerpts checked, 7 marked uncompiled, 0 failures |
| `generate_evidence.py --check` | clean after regenerating `docs/sdk/status.md` (`9a206d8`) |
| `generate_descriptor_quirks.py --check` | clean |
| `pin_release_adapter.py --check` | pinned (no workflow change) |
| Release-script unit tests (repository root and their directory) | 31 + 31 passed |
| `build_site.py` + `check_site_links.py` (stub Dokka directories) | 33 pages, 3233 relative links, 0 problems |
| USB/IP lifecycle harness, full list (`run.sh build`, `run.sh run`) | all 42 modes print `USBIP_MODE_PASS`, `USBIP_AGGREGATE failures=0`, guest poweroff after 169 s. Manifest `source_sha` `1e33ea2`, `source_diff_sha256` the empty digest. `serial.log` SHA-256 `09ea6db51e822ace12ebd9e70ed0b46de3a9293ac77b64fb1a97032475642be9` |

USB/IP modes in that run: `normal`, `bad-cur`, `stale-cur`, `badd`, `full-uac3`, `duplex`, `retire`, `jni-retire`, `full-uac3-clock`, `reconfigure`, `selector`, `zero-res`, `full-uac3-clock-bad`, `full-uac3-clock-stale`, `full-uac3-volatile`, `refuse-set`, `full-uac3-nearest`, `dop-carrier32`, `dop-stereo24`, `dop-no-carrier`, the eight grounding modes (`fs-uac1-async-fb3`, `uac2-fixed-clock`, `pcm2702-volume`, `fanout-volume`, `bare-listener-volume`, `uac1-capture-no-rate-get`, `dop-seek`, `maudio-be`), the full-UAC3 clock faults and opt-outs (`full-uac3-clock-zero`, `full-uac3-clock-bad-optout`, `full-uac3-clock-bad-allowset`, `full-uac3-clock-bad-skipval`, `full-uac3-clock-stale-optout`, `full-uac3-clock-zero-optout`), and the eight new full-UAC3 capture modes (`full-uac3-capture`, `full-uac3-capture-bad`, `full-uac3-capture-zero`, `full-uac3-capture-bad-optout`, `full-uac3-capture-zero-optout`, `full-uac3-capture-stale-optout`, `full-uac3-duplex`, `full-uac3-capture-unread`). The `retire` and `jni-retire` modes print main's forwarded `libusb: warning [handle_timeout] async cancel failed -5` lines (12 in all), as at `f2309eb`.

### Verification at `ab924a6`

After D (`8fff8eb`) and E (`ab924a6`), in the clean integration worktree at `ab924a6` (the code head; `e846d9b` regenerates `docs/sdk/status.md` and this record follows it):

| Check | Result |
|---|---|
| `cargo fmt --all -- --check` | clean |
| `cargo +1.91.1 clippy --workspace --all-targets --locked -- -D warnings` | clean |
| Linux glibc clippy (`rustup run 1.91.1 cargo clippy --locked -p usbdac-core --all-targets --target x86_64-unknown-linux-gnu --features libusb1-sys/vendored -- -D warnings`, zig cc) | clean |
| `cargo test --workspace --locked` | 1555 passed, 0 failed, 0 ignored (usbdac-core lib 1380) |
| `./gradlew --offline :usbdac:assembleRelease :usbdac:testDebugUnitTest :sample:assembleDebug :usbdac-media3:testDebugUnitTest :usbdac-media3:assembleRelease :media3-example:assembleDebug :media3-example:testDebugUnitTest` | success; `usbdac` 400 run, 0 failed, 2 skipped; `usbdac-media3` 33 passed; `media3-example` 1 passed |
| `./gradlew --offline :validator:compileDebugKotlin -Pusbdac.skipNative=true` | success |
| `check_docs_snippets.py` | 66 excerpts checked, 7 marked uncompiled, 0 failures |
| `generate_evidence.py --check` | clean after regenerating `docs/sdk/status.md` (`e846d9b`: Rust core 1414, Kotlin SDK 414 annotations) |
| USB/IP lifecycle harness, full list (`run.sh build`, `run.sh run`) | all 42 modes print `USBIP_MODE_PASS`, `USBIP_AGGREGATE failures=0`, guest poweroff after 169 s. Manifest `source_sha` `ab924a6`, `source_diff_sha256` the empty digest. `serial.log` SHA-256 `485411b79bc0c1c19512cd1d038354b9f006aed952f4fe5b92cace9656dcb3bd` |

The modes are the 42 listed above. The six standalone full-UAC3 capture modes now print `UAC3_CAPTURE_PREFLIGHT configuration=3 controls=[0] inputs=[2] function=[1]` and run with claims 0, 2 and 1 (D); `full-uac3-capture` and the two opt-out modes that open set the shared clock 9 to 96 kHz (`rates=[96000]`). `full-uac3-capture-unread` prints the two default refusals E names: capture `Control("ADC3 clock source 9 rate cannot be read before programming, and the host requires a verified rate; DacConfig::require_verified_rate = false or ClockReadbackPolicy::AllowUnusableAfterSuccessfulSet would admit it rate-unverified")`, negotiation the same followed by `; selector alternatives not tried: ADC3 alternate clock requires complete function claims`. The `retire` and `jni-retire` modes print 11 forwarded `async cancel failed -5` warnings (12 at `1e33ea2`).

### Verification at `c033ccf`

After F (`c033ccf`, the code head; the record and `docs/sdk/status.md` follow it), in the clean integration worktree. F touches no Kotlin or JNI code, so the Gradle set was not run for it (the `origin/main` 0.1.26 merge at `8363ecd` did change Kotlin and JNI; on that merged tree the full CI Gradle set passed: `usbdac` 416 tests with 3 skipped, `usbdac-media3` 33, `media3-example` 1, and `:validator:compileDebugKotlin`; CI was green on `6d74f23`).

| Check | Result |
|---|---|
| `cargo fmt --all -- --check` | clean |
| `cargo +1.91.1 clippy --workspace --all-targets --locked -- -D warnings` | clean |
| Linux glibc clippy (`rustup run 1.91.1 cargo clippy --locked -p usbdac-core --all-targets --target x86_64-unknown-linux-gnu --features libusb1-sys/vendored -- -D warnings`, zig cc) | clean |
| `cargo test --workspace --locked` | 1594 passed, 0 failed, 0 ignored (usbdac-core lib 1381) |
| `check_docs_snippets.py` | 66 excerpts checked, 14 marked uncompiled, 0 failures |
| `generate_evidence.py --check` | clean after regenerating `docs/sdk/status.md` (Rust core 1415 annotations) |
| USB/IP lifecycle harness, full list (`run.sh build`, `run.sh run`) | all 43 modes print `USBIP_MODE_PASS`, `USBIP_AGGREGATE failures=0`, guest poweroff after 173 s. Manifest `source_sha` `c033ccf`, `source_diff_sha256` the empty digest. `serial.log` SHA-256 `ee4e686713e8e239b59e2b375679434242cc0c8c69a6e9a5d0d5377b546fe8aa` |

The modes are the 42 listed above plus `full-uac3-capture-partial`, which prints `EXPECTED_FAILURE mode=full-uac3-capture-partial code=control error=Control("capture clock change needs the whole audio function claimed: ADC3 clock source 9 also clocks interface 1, and this session does not own interface 1 of the function; selector alternatives not tried: ADC3 alternate clock requires complete function claims")` and then opens at 48 kHz with `rates=[]`. The six standalone capture modes claim 0, 2 and 1 as before; `full-uac3-capture` and the two opt-out modes that open still print `rates=[96000]`. RED: the same mode run alone against a build with `transport/adc3.rs` at `c033ccf^` failed (`full-uac3-capture-partial changed the shared clock without interface 1`, `USBIP_AGGREGATE failures=1`). The `retire` and `jni-retire` modes print 9 forwarded `async cancel failed -5` warnings (11 at `ab924a6`).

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

This device does not exercise ISO-1's 3-byte full-speed case, CLK-1, VOL-1, the multi-unit volume routes, LIFE-1, CAP-1, FMT-1 (a seek during DoP) or LIFE-2. The USB/IP grounding modes below now cover most of them against synthetic devices; LIFE-2 and the rest of the list stay under "Hardware validation still needed".

**Linux USB/IP lifecycle harness** (`.github/usb-lifecycle/run.sh build` then `run`), 28 Nov 2026.
- **Build and guest:** source `3461e05` (clean tree; manifest `source_diff_sha256` is the empty digest), Rust 1.91.1, Alpine 3.22.1 / Linux 6.12.119 guest under QEMU with no network.
- **Result:** all 20 modes print `USBIP_MODE_PASS`, with `USBIP_AGGREGATE failures=0` and guest poweroff. `serial.log` SHA-256 `5dd6e3d79e0751256fb9b410b7146bc1ad1b7c1450ac46bb0492ec787aaedcb7`.
- **Path:** the production driver goes through real Linux usbfs and kernel isochronous submission, completion and cancellation against a synthetic UAC2/UAC3 device.
- **Modes:** `normal`, `bad-cur`, `stale-cur`, `badd`, `full-uac3`, `full-uac3-clock`, `full-uac3-clock-bad`, `full-uac3-clock-stale`, `full-uac3-nearest`, `full-uac3-volatile`, `selector`, `zero-res`, `refuse-set`, `reconfigure`, `duplex`, `retire` and `jni-retire`, plus the three DoP carrier modes.
- **Fault cases:** the bad or stale clock read-backs refuse with `ClockUnverified`, as required.

This covers the capture, duplex and retirement call sites end to end at the kernel boundary. Unit tests could not reach them (see the test-depth note under "Later"). It is synthetic: it does not establish physical-device or Android behaviour.

**USB/IP grounding-fix modes** (`.github/usb-lifecycle/README.md`, "Grounding-fix modes"), 29 Nov 2026.
- **Build and guest:** source `bbe1c65`, a clean worktree (manifest `source_diff_sha256` is the empty digest). Rust 1.91.1, the same Alpine 3.22.1 / Linux 6.12.119 guest under QEMU with no network.
- **Result:** all 28 modes print `USBIP_MODE_PASS`: the 20 earlier modes, unchanged, and 8 new ones. The run ends with `USBIP_AGGREGATE failures=0` and guest poweroff. `serial.log` SHA-256 `13baaf5fab4ba5c1416aeff07e7b35ed6649f5ec38e2349155725f9437d120b1`.
- **Identities:** the vendor VID:PIDs below exist only inside the disposable guest, on a loopback-only virtual host controller.
- **Revert check:** each new check fails when its fix is reverted. One build at `bbe1c65` with all of these reverts failed all 8 new modes: ISO-1 back to `max(4)`, the CLK-1 read-only branch skipped, the PCM2702 rule removed, VOL-2 cut to one unit with no listener refusal, `GET_SAMPLE_RATE` back to `SourceBacked`, no DoP rewind, and no M-Audio swap. CAP-1 alone was not reverted; `LIFE-1` stands in for that path.

| Mode | Finding | Synthetic device | Result at the fixture |
|---|---|---|---|
| `fs-uac1-async-fb3` | ISO-1 | Full-speed (`USB_SPEED_FULL`) UAC1 async sink, 48 kHz; feedback `0x81` with `wMaxPacketSize` 3 returning 10.14 | 112 of 112 feedback packets requested 3 bytes, so the kernel accepted every URB. Playback ran, and feedback locked at 48000 Hz after 10 reports. Reverted, the feedback URB is refused and playback never starts. |
| `uac2-fixed-clock` | CLK-1 | Clock 16 internal fixed, SAM_FREQ read-only (`bmControls` `0b0101`), reads 48 kHz | 48 kHz plays verified by read-back. 96 kHz is outside the single-rate RANGE (`Unsupported`). After the RANGE lists 96 kHz and the device reopens, 96 kHz is refused as `ClockUnverified { requested 96000, reported 48000 }`. The fixture saw zero SAM_FREQ SET_CUR. |
| `pcm2702-volume` | VOL-1 | UAC1 `08bb:2702`, FU 3 with master mute+volume (master volume ignored) and per-channel volume | Start-up writes went to channel 1 and channel 2 at -40 dB, none to channel 0. The reported -40.0 dB equals both channels. Close restored both to 0 dB. |
| `fanout-volume` | VOL-2 | UAC2 IT → FU 5 → headphones `0x0302`, IT → FU 6 → speaker `0x0301`; FU 5 at 0 dB, FU 6 at -6 dB | Both units went to -40 dB, and the reported -40.0 dB is at least each unit's level. Close restored FU 5 to 0 dB and FU 6 to -6 dB. |
| `bare-listener-volume` | VOL-2 / F2 | IT → FU 5 → line `0x0603`, IT → headphones `0x0302` with no unit | No volume route was found, and `open_stream` returned `VolumeUnavailable`. There were no volume or mute writes. |
| `uac1-capture-no-rate-get` | CAP-1, LIFE-1 | UAC1 `046d:08e5` (exact `GET_SAMPLE_RATE` row, `quirks.c:2538-2539`), mono capture at 16/32/48 kHz; endpoint GET_CUR stalls | Under the default `DacConfig`, capture opened with `rate_verified` false and delivered 4800 frames of the fixture's samples. There was one 48 kHz SET_CUR and zero GET_CUR. |
| `dop-seek` | FMT-1 | The `dop-carrier32` device; each OUT URB plays after its bus time, and an unlink reaching it first removes it (`-ECONNRESET`) | 6 seeks, 29 URBs cancelled before they played. All 6 restarts follow `phase_after_flush` given the fates Linux reported. 95254 frames, no invalid marker, and 1 repeated marker, which is the documented residual (below). |
| `maudio-be` | FMT-2 | UAC1 `0763:2003`, stereo 16-bit (alt 1) and 24-bit (alt 2) | Every frame on the wire was the test signal byte-swapped: 8064 frames at 16-bit and 9600 at 24-bit, with no little-endian or other frames. |

**Driver bug found by `dop-seek`, fixed in `a9ed290`.** Before the fix the mode failed. Each run had one marker repeat on the wire outside every restart. usbfs cancels one URB at a time and waits for it: `USBDEVFS_DISCARDURB` is `proc_unlinkurb` calling `usb_kill_urb` (Linux v6.12 `drivers/usb/core/devio.c:2005-2026`). The controller keeps playing the other URBs meanwhile; xHCI turns a cancelled TD into No-op TRBs and restarts the ring (`xhci-ring.c:1083-1091, 1179-1185`). The flush cancelled in slot order. It could therefore cut a transfer out of the middle of the queue while a later one still played, and that later transfer's first frame repeated the marker. The flush now cancels newest first (`flush_cancel::newest_first`, with a unit test). What plays is then a prefix of the queue, as `phase_after_flush` assumes. Three single-mode runs and the full run after the fix showed no repeat outside the residual.

**Residual observed.** In the full run, one marker repeated at a restart. The URB before it was consumed by the device, but its unlink still reached Linux first. Linux then gives the URB back unlinked (`usb_hcd_giveback_urb` keeps `urb->unlinked`, `drivers/usb/core/hcd.c:1724-1731`), so the driver counts it as not played, and the restart repeats its last marker. This is the accepted FMT-1 residual of ruling 20. Here the whole transfer had been sent, not just part of it. Closing the residual needs the per-packet results of the cancelled transfer.

**What these modes do not establish.** They use synthetic descriptors, and the vhci host controller has no real frame clock: the `dop-seek` pacing is the fixture's own. They establish nothing about physical devices, Android, the TEAC/Denon delay rows or an implicit-feedback DoP seek.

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
| FMT-1 | Medium | The DoP marker phase after a cancelling flush continues from the last frame that reached the bus (`transport/dop_phase.rs`). Implicit DoP no longer fails with an xrun on a seek. The flush cancels newest first, so no transfer is cut out of the middle of the queue (found by the USB/IP `dop-seek` mode). | `01a20a1` `620319f` `a9ed290` | A cancelled transfer that was partly or wholly sent can still repeat one marker (seen once in the USB/IP run). |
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

### Pass-2 integration with `origin/main` (0.1.24), at `f2309eb`

The pass-2 fixes, three review fixes (`eaed68a` CAP2-1 force gate, `194045c` ISO2-2 SuperSpeed positional fallback, `2860b5e` DESC2-3 device-gone error) and a merge of `origin/main` at `a14e75e` (PRs #25-#28, release 0.1.24; the workspace version stays 0.1.24). Run in the clean integration worktree:

| Check | Result |
|---|---|
| `cargo fmt --all -- --check` | clean |
| `cargo +1.91.1 clippy --workspace --all-targets --locked -- -D warnings` | clean |
| `cargo test --workspace --locked` | 1434 passed, 0 failed, 0 ignored (usbdac-core lib 1259) |
| `./gradlew --offline :usbdac:testDebugUnitTest` | 387 run: 385 passed, 0 failed, 2 skipped |
| USB/IP lifecycle harness, all modes (`run.sh build`, `run.sh run`) | all 28 modes print `USBIP_MODE_PASS`, `USBIP_AGGREGATE failures=0`, guest poweroff. Manifest `source_sha` `f2309eb`, `source_diff_sha256` the empty digest. `serial.log` SHA-256 `02d03087d288fe62b6f210695ad8bc1aa1391243a3f5c6e1d663e12dd1e034c0` |

The `retire` and `jni-retire` modes now print `libusb: warning [handle_timeout] async cancel failed -5` (7 times each) after the held unlink is released. That is main's PR #27 forwarding libusb warnings (`usbfs::forward_libusb_warnings`), not a change in behaviour: a `retire`-only run of `origin/main` prints 6, one of the pre-merge branch (`2860b5e`) prints none, and both modes still pass.

## Pass-2 fixes

Findings of the [second grounding pass](grounding-pass2-2026-11-28.md) fixed on this branch:

| ID | Sev | Resolution | Commit | Residual |
|---|---|---|---|---|
| ISO2-1 | High | The implicit-feedback empty-OUT-queue check is deferred on every implicit stream, PCM as well as DoP, while a cancelling flush's transfers are outstanding at the start of an event batch or still after it, so the batch that brings them back runs the implicit refill first (`flush_cancel::FlushBatch`; `endpoint.c` 575-584 never counts an empty OUT queue as an xrun on an implicit sink). `FLUSH_CANCEL_TIMEOUT` still bounds it, the newest-first cancel order (`a9ed290`) is unchanged, and an empty queue outside that window still fails. | `7336061` | If that refill finds no IN pattern waiting, the next batch still fails as an empty bus (as before, and as in steady state). Not exercised on implicit-feedback hardware. |
| ISO2-2 | Medium | With no `bSynchAddress` and no usage-01 endpoint, an asynchronous playback alternate's second endpoint is its explicit feedback endpoint whatever its usage bits, as ALSA's generic rule takes it (`pcm.c` 355-406): the OUT data endpoint first, the second an isochronous IN endpoint with no bSynchAddress of its own and not implicit-feedback data (`endpoint::second_endpoint_feedback`, FS/HS and SuperSpeed selectors). The pinned refusal test now covers only a usage-00 endpoint that is not in that position. | `14dd1f7` | A usage-01 endpoint elsewhere in the alternate still wins over the second endpoint, and two usage-01 endpoints are still refused (both stricter than ALSA's position rule, as before). An 8-byte SuperSpeed report still needs usage 01; a SuperSpeed second endpoint taken only by position that fails the SuperSpeed feedback geometry or shape is treated as no feedback endpoint, as before this rule, so the alternate still reaches implicit or unsynchronized handling instead of being refused (`194045c`, `checked_ss_feedback_endpoint`). ALSA's implicit-feedback quirk table, which runs before this rule in Linux, is not implemented here. The feedback-period cap follow-up below still applies after the rebase onto main. |
| LIFE2-1 | Medium | Under the default policy an exact `FORCE_IFACE_RESET` row no longer lets a flush cancel the OUT transfers: the queue plays out (`FlushRestart::PlayOutWithoutReset`, `Settings::interface_reset_tier`), so the endpoint never stops and restarts without the reset Linux sends (`usbaudio.h` 215-217, `endpoint.c` 1714-1719). No request is added. Under `SourceBacked` the full alt 0 → alt N reset is unchanged. | `fc57d44` | Up to `bus_queue_ms` of the old position after a seek on those devices under the default policy. The default tier sends nothing, so whether these devices are fine without the restart is not measured, as for LIFE-5. |
| VOL2-1 | Medium | A one-unit route that fails part-way stops as a multi-unit one does (ruling 12, unchanged): a raise is put back, a cut keeps what it lowered, and the level published is the loudest channel's, read fresh or, where it cannot be read, the louder of before and after. Split channels read as the loudest one instead of failing the snapshot, so `step()`, `get()` and the next stream open keep working; a step down keeps a quieter channel where it is, an absolute level realigns the channels. The read-back is checked channel by channel. | `83723f2` | Restores the base rollback for raises only. A one-unit cut that fails part-way is no longer undone, where the base undid it. A failure path now reads the unit back, so its transfer sequence differs from the base; the in-step success sequence is unchanged (the pinned transcript test passes). |
| VOL2-2 | High | Plantronics GameCom 780 `047f:c010` FU 9 is a do-not-touch unit (`mixer_maps.c` 319-322, 578-581), under every policy (ruling 10). No request reaches it and it is never counted as controlled: its headset path has no other unit, so the device has no hardware volume and `requireHardwareVolume` refuses the stream. | `76c23a1` | Linux's boot write of the fixed level (`quirks.c` 801-811) is not ported: on Android the kernel sends it at probe (`card.c` 952), and the library never changes it afterwards. On a host without that kernel driver, with `requireHardwareVolume = false`, the headset plays at whatever level its firmware holds. |
| DESC2-1 = FMT2-1 | Medium | The cached-model pre-checks (`negotiate::model_excludes`, `rates_for_format`) match a signed-PCM alternate by the depth its container carries (`alternate_carries_depth`, `pcm_request_depth`); DoP, PCM8 and float stay exact. Kotlin mirrors it (`pcmRequestDepth`, `pcmAlternateSupports`, `negotiatePcmCandidates`): a 3/20 alternate is a 24-bit candidate, planned against its own valid bits, never claimed as the request as it is, and the cached verdict reports `DIRECT` only for an alternate of the request's own resolution. Applies under the default policy. | `e096e83` | Full UAC3 (ADC3) playback still needs 16, 24 or 32 bits (DESC2-6 / FMT2-3). |
| FMT2-2 | Low | Android's DSD-to-PCM output targets the wire's own valid bits in its subslot (internal `DsdPcmOutput` constructor), as the core's `engine_for` does; the planner caps `meaningful_depth_bits` at the wire's valid bits. | `638367b` | |
| DESC2-2 | Medium | UAC2 capture accepts a Format Type of 6 bytes or more and an AS_GENERAL of 16 or more (`stream.c` 774-779, 823-829), so Focusrite's 10-byte extension makes a capture candidate and R2's maximum-rate rule applies. The length change applies under every policy; the rule stays SourceBacked. | `eb930e7` | UAC1 capture lengths are still exact (DESC-9). The playback live-alternate re-check (`uac2_live_alternate.rs`) still requires exactly 6 and 16 bytes. |
| DESC2-3 | Medium | Linux's fixed 48 kHz table for the 11 exact IDs whose clock RANGE request fails (Line 6 Helix family, RØDECaster Pro; `format.c` 485-508, 646-661), applied at the GET_RANGE transfer so every consumer sees it. SourceBacked (ruling 38). A failed transfer that reports a vanished device keeps its error (`is_device_gone`), so it is not masked by the table (`2860b5e`). | `cf9e716`, `2860b5e` | Hardware unverified. Under the default policy these devices still publish no rate. Other UAC2 alternates whose RANGE fails still publish an empty list rather than nothing (DESC2-4). |
| CLK2-1 | Medium | UAC2 capture and duplex input take ALSA's single-rate Clock Validity exception, as playback does since CLK-11: a FALSE reading on an internal source with one discrete rate that the terminal names directly is valid (`clock.c` 197-207; capture runs the same `uac_clock_source_is_valid`, 320-326, 692-694). `clock::capture_clock_validity` reuses the playback predicate in the capture route transaction (plain and `SWAP_RATES` frequency steps) and the capture activation before and after the alternate switch; RANGE is read only after a FALSE reading, and a failed read still refuses. | `d1dec12` | UAC3 stays strict (`clock.c` 194). The multiplied current-route proof keeps the strict check, which is equivalent because a multiplied path is never a direct link. Playback selector-route probes (`probe_clock_source`) are not changed. |
| CAP2-1 | Medium | A standalone capture session also claims the other AudioStreaming and MIDIStreaming interfaces of each UAC2 audio function that owns its input, and since D (`8fff8eb`) of each UAC3 one (additive `Dac::capture_function_preflight`, `function_interfaces` in the preflight JSON), so the route transaction may change a clock the function shares with its output, as Linux programs a capture-only clock no other open endpoint holds (`endpoint.c` 1335-1355, 1438-1460). The AudioControl claim had already taken them from Android (`card.c` 1112-1119). Kotlin claims them as optional, gated on `USBDEVFS_GETDRIVER` as LIFE-2 is (ruling 29): force only when the answer is `snd-usb-audio`, a plain claim when no driver is bound, and a logged skip for `usbfs`, another driver or an unreadable answer; the LIFE-2 hand-back resets and releases them before AudioControl. When the function is still not owned, the refusal now says so. | `0b07eff`, `eaed68a` (force gate) | An interface of the function held by another connection, or one whose driver cannot be read, keeps the clock at its current rate (and refuses `SWAP_RATES` capture); since F (ruling 54) full UAC3 capture does the same when another streaming interface of the function uses that clock. A Rust host that claims only `capture_preflight`'s set keeps the old behaviour with the new reason. Duplex claim sets are unchanged. Not checked on hardware (NAI-24 capture, R1, still listed below). |

## Low and Info fixes

The Low and Info findings of both passes, fixed on `pass2-integration` after the pass-2 integration (`f2309eb`) and reviewed as one wave (the "whole-Low-wave review"). Its minors (A1-A8 below) and two follow-ups (B: UAC3 capture on the virtual device; C: the UAC3 unreadable-original residual) close the wave; three later fixes (D: CAP2-1 for UAC3 functions; E: the unreadable-original refusal names its cause; F: a shared full-UAC3 capture clock needs the whole function, ruling 54) follow it. Commit SHAs are on `pass2-integration`; merges of the parallel worktrees are not listed.

### Pass 1 Lows

| ID | Status | Change | Commits |
|---|---|---|---|
| CLK-6 | fixed | The MOTU `07fd:0004/0005` Clock Validity re-read after programming runs in production, in the default tier; it only acts on a FALSE reading (ruling 40). | `65a990c` |
| CLK-7 | fixed | A Clock Multiplier with neither ratio control is a `PassThroughMultiplier` on UAC2 and ADC3: the source is programmed 1:1, never verified, admitted only with `require_verified_rate = false` (ruling 42); a shared-clock proof needs the same pass-throughs on both paths; the stream raises `unverified_clock`. | `9c8313e` `25627e1` `939095f` `68fbeea` `d31fb2a` `9702740` |
| CLK-8 | fixed | An advertised endpoint Pitch Control is enabled after the alternate and replayed after `FORCE_IFACE_RESET` (`transport/endpoint_pitch.rs`); a refused UAC1 request fails the open (A3, ruling 45). | `056896c` `367c840` `0f183b2` |
| DESC-10 / ISO-6 | fixed | UAC1 MaxPacketsOnly is honoured as Linux's `fill_max`, `SourceBacked` (`transport/max_packets_only.rs`); the feedback deadline is a diagnostic while it applies; UAC2 Type I ignores D7 per the spec. | `056896c` `d6f7b9c` `95b0019` `8abd926` |
| CLK-9 | fixed | UAC1 rate requests go to the endpoint only (`clock.c` 477-481, 503-506). | `35a1a8c` |
| CLK-10 | fixed | Covered by DESC2-3 (Linux's fixed 48 kHz table). | `cf9e716` |
| DESC-3 | documented limit | usbfs schedules from the kernel's `bInterval`; the refusal now says so. | `d7254d1` |
| DESC-6 | fixed | Invalid RANGE subranges and zero UAC1 rates are dropped; a long RANGE reply is read whole. | `7885da3` |
| DESC-7 / FMT-7 | fixed | A `PCM\|IEEE_FLOAT` 4/32 alternate plays as signed PCM. | `3a19e17` |
| DESC-8 | fixed | Audio IADs give function membership whatever their own codes; the NuForce fallback takes the IAD the USB core gives the next interface (A8). | `3f4ad10` `ba19b66` |
| DESC-9 / CAP-5 | fixed | Capture descriptors are read at Linux's minimum lengths, any terminal type, channel mask truncated; the duplex and rate-profile records too. | `c704786` `90f5f38` `896b9fb` |
| DESC-11 | fixed | The public AudioStreaming parsers decode UAC1 and UAC2 by `bLength`; the deprecations are additive (see Public API changes). | `d633dbe` |
| DESC-12 | fixed | An unknown AudioStreaming protocol byte is read as UAC1 (`stream.c` 1178-1184), as is an unknown AudioControl protocol, and the status monitor reads it as the open does. | `d6ee33f` `7e14f0c` `c8ee56c` `2e5a7a0` |
| FMT-5 | fixed | An over-populated channel map is truncated as ALSA does. | `ba6d970` |
| FMT-6 | fixed | A U8 `PLAYBACK_FIRST` bootstrap is 0x80 silence. | `b11ac69` |
| LIFE-7 | fixed | `bcdDevice` is read raw (usbfs and the macOS discovery record). | `2cb0784` `0823ce3` |
| VOL-9 | fixed | A failed UAC1 GET and any failed SET is retried up to 10 times, as ALSA does; a timeout is never retried. | `6ba1c7a` |
| VOL-10 | fixed | A Feature Unit change notice is re-read and published as `VolumeChanged`; a re-read that fails sends the level-unknown signal (A1). | `44dfca3` `7aa95c0` `e558ce2` `990518e` |
| VOL-11 | fixed | AudioControl parsing is tolerant; an invalid unit on a path in use refuses the route. | `3cfb804` `890b1c2` |
| VOL-12 | fixed | A CUR below MIN or in a sub-range gap is clamped for position and reported at its real level. | `ed658b3` |
| CAP-4 | fixed | Ragged and error-status capture packets keep their whole frames (ruling 41). | `70032f1` `c5ae0d7` `e5afbf0` |
| CAP-6 | fixed | The UAC1 capture EP_GENERAL is searched where Linux searches, in descriptor order (A6). | `c1e6c08` `90f5f38` `6a490c3` |
| CAP-U2 | fixed | BADD FU 2 and per-channel units are sized from the unit, not the stream. | `f7bc1dd` `5dcf137` |
| CAP-U3 | fixed | Optional or off-path ADC3 descriptors no longer refuse a stream. | `5f62dab` |
| CAP-V1 | fixed (latent) | A Scarlett/FCP request is retried after `EPROTO`; short notifications are skipped. | `0f10559` |
| CAP-V2 | fixed (latent) | The DDJ-SZ and the DJM-S11 are modelled behind the vendor PCM fence. The DJM-S11 follows the pinned `quirks-table.h` entry (3616-3682): 14 out on interface 1, 10 in on interface 2, S24_3LE, 48 kHz, no rate request, OUT paced by IN `0x82`, capture runs the OUT; its routing is `DjmModel::DjmS11` (`mixer_quirks.c` 4273-4286), and `DjmModel` is now `#[non_exhaustive]` (ruling 55). The session also claims interface 0, first: Linux builds the S11 card on that mixer interface and attaches 1-5 as `USB_AUDIO_IFACE_UNUSED`, whose disconnect does nothing (`quirks.c` 58-69, `card.c` 1069-1071, 1132-1141), so claiming 1 and 2 alone left the kernel card up. Kotlin gives 0 back last, after 3 and 4 (gated on `GETDRIVER`) and the streams. Its `lsusb -v` dump is still needed before release ([candidates](device-compatibility-candidates.md)). | `df29eee` `b49373c` `44caef2` `19b5d2a` |

### Pass 2 Lows and Infos

| ID | Status | Change | Commits |
|---|---|---|---|
| CAP2-2 | fixed | UAC2 and UAC3 capture and duplex honour the read-back opt-outs through the shared gate; a UAC3 original that cannot be read is admitted the same way (C), and its default refusal names that cause (E). | `b0424d5` `285c6d8` `d31fb2a` `c44a98d` `d570353` `ab924a6` |
| CAP2-3 | fixed | The FCA1616 silent companion OUT stream, `SourceBacked`; its alternate must carry the capture rate (A5). | `af40237` `c1b69b0` `214af44` |
| FMT2-3 / DESC2-6 | fixed | UAC3 format 0, a bit resolution larger than the slot and non-standard resolutions. | `954e289` |
| FMT2-4 / ISO2-3 | fixed | A DoP refill held before the flush is handled. | `59a9ac8` |
| DESC2-4 | fixed | The per-alternate rate rule applies on an empty RANGE and on the implicit-feedback grid. | `f72609a` |
| DESC2-5 | fixed | Linux's UAC1 rate-table corrections, `SourceBacked`. | `52c9e96` |
| ISO2-4 | fixed | The high-speed -1 feedback shift is adopted except at 250 µs (ruling 39). | `bf39d67` |
| ISO2-5 | fixed | Interrupt feedback requests exactly `wMaxPacketSize`. | `fa740b2` |
| VOL2-3 | fixed | Alignment keeps a safe state below a unit's floor. | `161d962` |
| VOL2-4 | fixed | The Kotlin `DacVolume` follows the route each stream installs; `knownState`. | `c257cfe` `71d50b8` `b4cfe60` `01fcbdb` |
| CLK2-2 | fixed | Clock validity that cannot be established after programming refuses. | `2df1ac2` |
| CLK2-3 | fixed | The UAC1 EP_GENERAL is searched where Linux searches; none found is no rate control and, without a read-back, no verification (A2, ruling 46). | `c1e6c08` `896b9fb` `1538894` |
| LIFE2-2 | fixed | A failed UAC1 rate replay after an interface reset refuses when the open had no read-back. | `3c0ddb4` |
| LIFE2-3 | fixed | Per-device delays on status-monitor requests (`ClassPacer`, per-attachment `ClassGap`). | `fcc07e1` `2ae77f1` `7674939` |
| LIFE2-4 | fixed | The vendor PCM hand-back runs the LIFE-2 detach, gated on `GETDRIVER`; the comments name the Roland `USB_DEVICE` rows (A7). | `b211f8d` `60faa6a` `0c87a67` |
| VOL2-5 (Info) | fixed | The doc reason is corrected; the C400/C600 range is ported, `SourceBacked`. | `2cd8d71` `b8ff7ff` |
| LIFE2-5 (Info) | fixed | Ruling 22's text now names the errors the code retries (below). | this record |
| LIFE2-6 (Info) | fixed | The descriptor quirk JSON is regenerated from the pinned snapshot and checked in CI. | `37085f1` `75496ff` `3460bb9` |

### Newly found during the Low wave (also fixed)

| Item | Change | Commits |
|---|---|---|
| Per-channel units | A UAC1/UAC2/UAC3 unit without a master volume is driven on its own cluster's channels, not the stream's (ruling 43). | `5dcf137` |
| CI and test fakes | The Rust-guide docs snippet; the media3 test fake's `VolumeBackend.control`. | `81db137` `5c70209` `1bee60e` |
| Linux glibc clippy | The `GETDRIVER` ioctl cast that is redundant only on glibc. | `bed51e9` |
| Unknown AudioControl protocol | Read as UAC1. | `2e5a7a0` |
| Exact-7 records | The UAC1 duplex and rate-profile records at Linux's minimum length; the lock delay from the EP_GENERAL Linux finds. | `896b9fb` `11540d9` |
| Shared clock through a pass-through | Proven only when both paths pass the same pass-throughs. | `939095f` `68fbeea` |
| MaxPacketsOnly trace | The filled frames are traced as the applied rate. | `95b0019` |
| Python bytecode cache | Removed and ignored. | `9d4c8b0` `01fcbdb` |
| D: CAP2-1 for UAC3 | A standalone capture also claims the other AudioStreaming and MIDIStreaming interfaces of the UAC3 audio function (an ADC3 IAD, full or BADD, whose first interface is a UAC3 AudioControl interface) that owns its input, as for UAC2; Linux binds both from the same IAD walk (`card.c` 397-441). The ADC3 selector transactions need every interface of the IAD claimed (`adc3_function_streams`), so a full-UAC3 capture can now reach them. Same `GETDRIVER` gate and LIFE-2 hand-back; the USB/IP UAC3 capture probes take their claims from the preflight. | `8fff8eb` |
| E: unreadable UAC3 original refusal | Under the default configuration that refusal (C) named a later step, "ADC3 alternate clock requires complete function claims" (or, with the whole function claimed, capture's `UNSUPPORTED` "no claimed standard PCM IN alternate matches"). It now names the unreadable original and the opt-outs that would admit it, or why none does (multiplied clock, `RequireVerifiedRate` quirk); a selector-step error follows it. | `ab924a6` |
| F: shared full-UAC3 capture clock (CAP2-1) | Standalone full UAC3 capture's rate change on its current route takes UAC2's whole-function rule (ruling 54): with the whole function claimed, every streaming interface of it is set to alternate 0 and confirmed idle before the SET (`guard_adc3_clock_mutation`, as `clock::stop_owned_clock_alternates`); without it, a source that another streaming interface of the function also uses is not changed, and the route is refused naming the clock and the interfaces (`adc3_shared_rate_refusal`). An equal rate, a read-only source and a source no other interface uses are unchanged. | `c033ccf` |

### UAC3 rate gate

Linux programs a UAC3 clock (all but BADD) through UAC2's `set_sample_rate_v2v3` (`clock.c` 698-720), so full UAC3 playback, capture and duplex now take their read-backs through the same gate as UAC2 (`adc3_reading_admission` → `stream_open::source_reading_gate`, ruling 44), and an ADC3 multiplier without ratio controls is a pass-through (CLK-7). The USB/IP harness gained the full-UAC3 clock fault and opt-out modes for playback. Commits: `d31fb2a` (gate and ADC3 pass-through), `6ba954f` (USB/IP opt-out modes), `6200c7f` (docs), `9702740` (`unverified_clock` behind a pass-through). B and C below extend it to capture.

### Whole-Low-wave review minors

| Item | Change | RED → GREEN | Commit |
|---|---|---|---|
| A1 (VOL-10) | A change notice whose re-read fails sends `DacEvent::VolumeLevelUnknown` with the route's upper bound (range maximum, fraction 1.0, mute unknown), JNI event type 10; the Kotlin session sets `DacVolume.state` to that bound and `knownState` to `null`, and does not publish it on `events` (ruling 47). | Rust event test timed out with no event; JNI encoded -1; Kotlin test did not compile → pass | `990518e` |
| A2 (CLK2-3) | A UAC1 endpoint without an explicit EP_GENERAL is never verified without an exact read-back: refused under the default `require_verified_rate`, rate-unverified with its own `unverified_clock` reason under the opt-out; an explicit EP_GENERAL with D0 = 0 keeps descriptor verification (ruling 46). | `uac1_rate_profile` tests did not compile (`ep_general`) → pass | `1538894` |
| A3 (CLK-8) | A refused UAC1 Pitch Control fails the open, the companion OUT activation and a reset replay, as Linux fails the prepare (`endpoint.c` 1521-1523; the cited `stream.c` 1264 is the probe path, which ignores it); a refused UAC2 request stays tolerated, a recorded deviation, because Linux's UAC2 request differs (wIndex 0) (ruling 45). | UAC1 refusal returned `Ok(false)` → `Error::Control` | `0f183b2` |
| A4 | Migration note: a per-channel unit needs a writable volume on every channel; a wide unit with volume-less upper channels fed by stereo now gets `VOLUME_UNAVAILABLE` by default. | docs only | `efeac0c` |
| A5 (CAP2-3) | The companion OUT alternate must carry the capture rate: its rate rule and any format-descriptor table veto it, as `match_endpoint_audioformats` does (`implicit.c` 419-429). | test did not compile (`rate_rule`) → pass | `214af44` |
| A6 | Every EP_GENERAL reader (UAC1 rate profile, Pitch Control, MaxPacketsOnly, lock delay, capture discovery) searches `endpoint[0]`, `endpoint[1]`, then the interface in descriptor order, through one helper (`clock::ep_general_places`); capture records the record Linux finds in place of the data endpoint's own. | sync endpoint first: data endpoint's record returned → Linux's | `6a490c3` `a64736c` |
| A7 (LIFE2-4) | The `planVendorPcmClaims` / `planHandBack` comments name the Roland OCTA-CAPTURE `0582:0120` and QUAD-CAPTURE `0582:012f` `USB_DEVICE` rows (`quirks-table.h` 1245, 1392). | comments only | `60faa6a` `0c87a67` |
| A8 (DESC-8) | The NuForce fallback takes the first IAD in descriptor order holding ctrlif+1 (`find_iad`), and only when that interface exists; an IAD holding ctrlif+1 but not ctrlif starts at ctrlif+1, so this is the first-IAD rule and the existence check. | a later audio IAD behind a non-audio one was associated → not | `ba19b66` |

### UAC3 function claims (D) and the unreadable-original refusal (E)

Two fixes after the Low-wave verification, both in the table above. **D** (`8fff8eb`): `capture_function_interfaces` took its functions from `audio_functions`, which holds UAC2 functions only, so the capture preflight of a full UAC3 input named no function interfaces, registration refused any more, and the session could never take an ADC3 selector route. `uac3_audio_functions` adds each ADC3 IAD whose first interface is a UAC3 AudioControl interface, the ownership `capture_control` and `adc3::owning_function` use; Linux's next-interface fallback stays UAC2-only (`card.c` 402-415). RED: `standalone_capture_claims_the_whole_uac3_function` failed (function `[]`, expected `[1, 3]`); GREEN after. The Kotlin `planCaptureFunctionClaims` is protocol-agnostic, so its UAC3 test is a characterization test. **E** (`ab924a6`): see the table. RED: the USB/IP `capture-uac3` run with D's claims and E's assertions failed `full-uac3-capture-unread` (default capture refused with `Unsupported { reason: "no claimed standard PCM IN alternate matches ..." }`); the unit test did not compile. GREEN after (`full-uac3-capture-unread` passes in the full run above).

### Shared full-UAC3 capture clock (F)

Before F, standalone full UAC3 capture (`adc3::select_standalone_adc3_capture`) set its current route's clock source to the capture rate with only AudioControl and the capture IN claimed, even when the source also clocked the function's playback interface; UAC2 capture refuses any clock change unless the session owns the whole audio function (`clock::stop_complete_capture_clock_function`, `owns_complete_audio_function`). Since D a standalone capture on Android claims the rest of the UAC3 function, so the gap was left only where those claims are skipped: an interface held by `usbfs` or another driver, one whose driver cannot be read, or a Rust host that registers `capture_preflight`'s set. F (`c033ccf`, ruling 54) applies UAC2's rule there; it resolves the open decision D left on whether an ADC3 current-route rate change needs the whole function as UAC2's does. When the step would SET the source (writable, and the original is not already the target, `adc3_capture_rate_changes`), `guard_adc3_capture_rate_change` either quiesces the whole owned function or, when the function is not owned, resolves every other streaming interface's terminal on the current selector pins (`adc3_clock_sharing_interfaces`; an unresolvable one counts as sharing) and refuses if one reaches the same source. The refusal leads, as E's does, and the selector step's "ADC3 alternate clock requires complete function claims" follows it. Linux never changes a clock another open endpoint holds (`endpoint.c` 1335-1355, 1438-1460); an interface outside the session may hold one.

RED: `a_shared_capture_clock_change_needs_the_whole_function` failed against the old behaviour (no refusal: "a shared clock without interface 1 is refused"); GREEN after. USB/IP: the new `full-uac3-capture-partial` mode registers only AudioControl 0 and capture interface 2 and checks that 96 kHz is refused with that reason and no SET_CUR, then that 48 kHz, clock 9's current rate, opens verified with no SET_CUR; the six standalone capture modes, which claim 0, 2 and 1, pass unchanged, and the three that open still set the shared clock to 96 kHz, now after the guard.

### UAC3 capture on the virtual device (B) and the UAC3 residual (C)

**B.** The USB/IP fixture's `full-uac3-capture` daemon mode serves its own third configuration: the full-UAC3 clock function plus ADC3 capture interface 2 (microphone IT 4 → USB streaming OT 5 on clock 9, synchronous IN `0x82`, stereo S16 up to 96 kHz), so the `full-uac3-clock` playback modes are unchanged. Eight modes (`.github/usb-lifecycle/README.md`, "Full-UAC3 capture, duplex and an unreadable original"): `full-uac3-capture` opens verified; `-bad` and `-zero` refuse by default; `-bad-optout` and `-zero-optout` open with `rate_verified` false and deliver frames; `-stale-optout` still refuses, reporting 48 kHz; `full-uac3-duplex` plays and records on the shared clock, verified; `full-uac3-capture-unread` is C's case. Commit `1e33ea2`. The modes found two driver bugs, fixed first:
- **`d570353`.** Standalone UAC3 capture programs the clock during selection, so the activation's read-only check after the switch saw no acknowledged SET and the opt-outs could never admit an unusable read-back there. The selection's SET now counts as the attempt, as UAC2 counts its route owner's (ruling 49). Reverting it fails `full-uac3-capture-bad-optout` with `ClockUnverified`.
- **`bb6457a`.** A different positive rate at a read-only ADC3 check (capture after its switch, a read-only source) was a control error; it is now `ClockUnverified` with the rate, as playback, UAC2 capture and CLK-1 report it (ruling 50).

**C.** ADC3 negotiation and standalone capture selection read the source before programming it, for the hand-back, and failed (or skipped the route) when that read stalled or returned 0, whatever the configuration. Under the host's opt-outs they now run without an original, as UAC2 capture does since CAP2-2: no hand-back of an unknown original, no drift check, and the read-back after the SET decides (`adc3_original_frequency`). Without the opt-outs they refuse as before. Selector transactions keep their readable-original rule (ruling 48). Commit `c44a98d`; checked end to end by `full-uac3-capture-unread`.

## Behaviour that changes under the default configuration

Release notes should call these out:

1. **88 exact ALSA rows now apply by default:** 58 add control-message or interface delays (TEAC/Esoteric, Denon/Marantz, Luxman and others), and 32 skip the rate read-back (`GET_SAMPLE_RATE`). Those devices now open, capture and duplex rate-unverified instead of being refused.
2. **Volume:** every playback path gets its own unit. Routes are refused when a unit-free bypass merges into a controlled output, or when a unit-free path reaches a listener output (speaker, headphones, headset, handset, speakerphone or telephone). Dead or harmful units (PCM2702 master, KEF/Arcam FU 10, Dell, Audient FU 12, and after pass 2 the Plantronics GameCom 780 FU 9) are never touched. Some devices that had a volume route now report `VOLUME_UNAVAILABLE` by default. That is the safe direction.
3. **Clock:** fixed-rate UAC2 DACs now open. A clock that reports invalid after programming is refused.
4. **Feedback:** full-speed UAC1 asynchronous DACs now start. Streams no longer die after 1 s on feedback that is slightly over capacity.
5. **Formats:** M-Audio big-endian alternates play correctly. Format-0 alternates play as PCM.
6. **Android:** closing a session hands capture and MIDI back to Android where the kernel reports `snd-usb-audio`.
7. **Status monitor:** after an Active Alternate Setting interrupt, a stalled or short re-read no longer stops the stream (R4).
8. **Hand-back:** a unit adopted again with more channels hands every channel back to the level it had before the library first wrote to it (R3).
9. **Flush on `FORCE_IFACE_RESET` rows (LIFE2-1):** under the default policy a seek or track change no longer cancels the transfers on the bus on the 20 exact rows that carry the flag (AB13X-family dongles, HUAWEI headset, TEAC/Esoteric and others); the old position plays out for up to `bus_queue_ms`.
10. **20-bit alternates (pass 2, DESC2-1):** a DAC whose PCM alternates have a non-standard resolution (3/20, 4/20, 2/12, 4/28) now plays through `resolve_playback`, `negotiate_candidates`, `NearestSupported` and Android's `OutputSelector`, as the request depth its container carries, never bit-perfect when bits are dropped.
11. **Focusrite capture (pass 2, DESC2-2):** UAC2 input alternates with the 10-byte Format Type extension are now capture candidates.
12. **Android standalone capture (pass 2, CAP2-1; UAC 3.0 since D):** `openCapture` on a UAC 2.0 or UAC 3.0 input also claims the other AudioStreaming and MIDI interfaces of that input's audio function when they are still bound to `snd-usb-audio` (or have no driver), and may then reprogram a clock the function shares with playback. Interfaces held by another connection or driver, or whose driver cannot be read, are left alone, and the capture then refuses a rate change on that clock.
13. **Single-rate capture clocks (pass 2, CLK2-1):** UAC 2.0 capture and duplex input now open on an internal clock with one discrete rate, named directly by the terminal, that reads invalid, as playback has since CLK-11.
14. **Usage-00 feedback endpoints (pass 2, ISO2-2):** an asynchronous playback alternate with no `bSynchAddress` and no usage-01 endpoint now uses its second endpoint, if it is an isochronous IN endpoint, as explicit feedback, where the alternate used to be refused as unsynchronized.
15. **Split channels (pass 2, VOL2-1):** a one-unit volume route whose channels end at different levels no longer fails the snapshot, so `step()`, `get()` and the next stream open keep working; the level reported is the loudest channel's.
16. **Volume (Low wave):** a per-channel Feature Unit is driven on all of its own channels and is used only when each has a writable volume, so a wide unit with volume-less upper channels fed by stereo now gets `VOLUME_UNAVAILABLE` (A4, ruling 43). A failed UAC1 GET or any failed SET is retried up to 10 times (VOL-9); a CUR outside the range is clamped for position (VOL-12); an invalid unit off the path no longer costs the route (VOL-11). A knob change the DAC reports is read back and published; a failed read-back shows the route's upper bound with `knownState` `null` (VOL-10, A1).
17. **Clock (Low wave):** UAC1 rate requests go to the endpoint only (CLK-9). The MOTU `07fd:0004/0005` validity wait runs by default (CLK-6). A UAC1 endpoint without an EP_GENERAL record is rate-unverified, so it is refused under the default `requireVerifiedRate` (A2). Clock validity that cannot be established after programming refuses (CLK2-2). A failed UAC1 rate replay after an interface reset refuses without an earlier read-back (LIFE2-2). A clock multiplier without ratio controls is no longer refused outright; it plays rate-unverified only with `requireVerifiedRate = false` (CLK-7).
18. **Read-back opt-outs (Low wave):** `requireVerifiedRate = false`, `ALLOW_UNUSABLE_AFTER_SUCCESSFUL_SET` and `SkipClockValidation` now also admit an unusable read-back on UAC2 and UAC3 capture and duplex and on full UAC3 playback, and a UAC3 source whose rate cannot be read before programming (CAP2-2, C). With the defaults nothing changes there, except that a UAC3 read-back failure before the switch is `CLOCK_UNVERIFIED` and a different positive UAC3 rate is `CLOCK_UNVERIFIED` with the rate where it used to be a control or transfer error. A UAC3 source whose rate cannot be read before programming is still refused by default, with an error that says so (E); a standalone capture that owns its whole function (D) gets a control error there rather than `UNSUPPORTED`.
19. **Endpoint attributes (Low wave):** an advertised Pitch Control is enabled; a UAC1 device that refuses it fails the open, as on Linux (CLK-8, A3). EP_GENERAL is found where Linux finds it, in descriptor order (CLK2-3, CAP-6, A6).
20. **Descriptors (Low wave):** an unknown AudioStreaming or AudioControl protocol byte is read as UAC1 (DESC-12); a `PCM|IEEE_FLOAT` 4/32 alternate plays as PCM (DESC-7); invalid RANGE subranges are skipped (DESC-6); over-populated channel maps are truncated (FMT-5); capture descriptors are read at Linux's minimum lengths (DESC-9); audio IADs decide function membership (DESC-8, A8).
21. **Feedback and capture (Low wave):** the high-speed -1 feedback shift is adopted except at 250 µs (ISO2-4, ruling 39); 3-byte interrupt feedback requests exactly `wMaxPacketSize` (ISO2-5); ragged and error-status capture packets keep their whole frames (CAP-4); a U8 `PLAYBACK_FIRST` bootstrap is 0x80 silence (FMT-6); class-request delays also follow the status monitor's requests (LIFE2-3).

## Public API changes

- **Not additive:** `AlsaQuirkFlag` is now `#[non_exhaustive]`. **The next release that carries this branch must be 0.2.0**, because Cargo treats `0.1.x → 0.1.y` as compatible. The branch declares 0.2.0 before merging, so the release workflow publishes 0.2.0 rather than an automatic 0.1.27 (`docs/sdk/migration.md`).
- **Additive:**
  - Rust: `DacCaptureStream::rate_verified()`, `AlsaQuirkFlag::applies_under`, `AlsaQuirkFlag::SWAP_RATES`, `Quirk::SwapBaseRate`, `Quirk::ForceInterfaceReset` and `usbfs_interface_driver`.
  - JSON: `captureFormat.rate_verified`.
  - Kotlin: `DacCaptureStream.rateVerified`.
  - Pass 2 and the Low wave:
    - Rust: `Dac::capture_function_preflight` and `function_interfaces` in the capture preflight JSON (CAP2-1); `ClockHopKind::PassThroughMultiplier` (CLK-7; the enum is `#[non_exhaustive]`); `DacEvent::VolumeLevelUnknown(VolumeState)` (A1; `DacEvent` is `#[non_exhaustive]`), JNI event type 10; `descriptors::parse_uac1_as_general`, `parse_uac2_as_general` and `Uac2AsGeneral` (DESC-11).
    - Rust deprecations (DESC-11): the AS_GENERAL decoders that return `AsInterfaceGeneralV2` (`parse_as_interface_general`, `parse_as_general_descriptor`, `AudioStreamingParser::parse_as_general`) and `EndpointSpecific.b_endpoint_address`, `pitch_control()`, `data_overrun_control()` and `data_underrun_control()`. Behaviour fix: `parse_format_type_i`, `parse_format_type_ii`, `parse_format_type_iii` and `parse_endpoint_specific` now decode UAC1 and UAC2 by `bLength`, where they decoded neither layout correctly.
    - Kotlin: `VolumeControlInfo`, `DacVolume.control`, `DacVolume.available` and `DacVolume.knownState` (VOL2-4); the `DacVolume` constructor keeps its positional shape. `DacSession.volume` may become non-null after a stream opens, when the stream's own discovery finds a route. `DacEvent.VolumeChanged` also fires when the DAC reports a change on its status endpoint and the re-read shows another level (VOL-10).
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

Validated against synthetic devices over USB/IP; physical confirmation still recommended (see [the grounding-fix modes](#on-device-and-kernel-level-validation)):
- a full-speed UAC1 asynchronous DAC with 3-byte feedback (ISO-1);
- a fixed-rate UAC2 DAC (CLK-1);
- a PCM2702 DAC (VOL-1);
- a fan-out device such as KTMicro, and a unit-free headphone path (VOL-2);
- one `GET_SAMPLE_RATE` row (LIFE-1), as a webcam capture (CAP-1);
- a DoP DAC seek with explicit or no feedback (FMT-1);
- an M-Audio big-endian alternate (FMT-2);
- full UAC3 playback with an unusable or stale read-back under the opt-outs (`6ba954f`), and full UAC3 capture and duplex, their read-back faults and opt-outs, and a source unreadable before programming (B, C; the `full-uac3-capture` modes);
- a full UAC3 capture without the whole function, refused at a rate that would change the clock playback shares and opened at its current rate (F; `full-uac3-capture-partial`).

Hardware validation still needed:
- one TEAC/Denon delay row (LIFE-1; the delays are not observable over USB/IP);
- a DoP seek on an implicit-feedback DAC (FMT-1);
- an Android microphone and MIDI hand-back on two phones, checking logcat for `left USB interface N alone` (LIFE-2);
- NUX NAI-24 capture and duplex under `SourceBacked`: the swapped SET, the recorded rate and the raw hand-back (R1), now including standalone capture on Android with the function claims (CAP2-1);
- a standalone UAC2 capture at a rate other than the one the clock runs at, on an input+output interface, with logcat showing the function interfaces claimed and handed back (CAP2-1);
- a full UAC 3.0 input+output device on Android, with logcat showing the function interfaces claimed and handed back, ideally one whose capture needs a clock selector change (D; the USB/IP fixture has no selector in its UAC3 capture configuration);
- a Denon DJ controller (or any single-rate internal clock that reads invalid) recording (CLK2-1);
- a Focusrite or PreSonus Studio capture at a rate one alternate excludes, under `SourceBacked` (R2);
- an Active Alternate interrupt from a device that stalls the re-read (R4);
- a MOTU `07fd:0004` or `0005` open, with the validity wait (CLK-6);
- a DAC that advertises an endpoint Pitch Control, UAC1 and UAC2 (CLK-8, A3);
- a UAC1 DAC that sets MaxPacketsOnly, under `SourceBacked` (ISO-6 / DESC-10);
- a DAC that reports a knob change on its status endpoint (VOL-10, A1);
- a Behringer FCA1616 standalone capture under `SourceBacked` (CAP2-3);
- a Scarlett/FCP device that answers `EPROTO` (CAP-V1) and a Pioneer DDJ-SZ (CAP-V2);
- a Roland OCTA-CAPTURE or QUAD-CAPTURE vendor PCM hand-back on Android (LIFE2-4, A7);
- a physical full UAC3 device recording (B; the USB/IP modes are synthetic).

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
22. **LIFE-4.** Retry SET_INTERFACE only on a protocol error, at most five times, with backoff of 5/10/20/40/80 ms (`endpoint.c:937-947`): usbfs `EPROTO` on Android/Linux, and `rusb::Error::Io` (`LIBUSB_ERROR_IO`) on the Darwin libusb source (`transport/usbfs.rs` `send_set_interface`). Every other error, `ENODEV` included, returns at once.
23. **LIFE-5.** Not applied to implicit, duplex, playback-first or vendor-PCM streams on flagged rows. Cost: a little old audio after a seek on those streams. The clock is not re-read after the reset (ALSA parity).
24. **Discarded music on a reset flush.** Counted as diagnostics, not as loss.
25. **LIFE-1 default tier.** Pure delays and `GET_SAMPLE_RATE` only. Cost: those devices play unverified by default, as on Linux, with a 20 ms delay on 58 rows.
26. **CAP-1.** Reuses `rate_gate`. The new `rate_verified` field is additive. Duplex does not hand back an unreadable original.
27. **CAP-2.** Only alternates with a single endpoint. Multi-rate alternates with no rate control need the live rate proof, which is stricter than Linux.
28. **CAP-3.** Drop only the bad packet's frames.
29. **LIFE-2.** Detach only when `USBDEVFS_GETDRIVER` reports `snd-usb-audio`; skip on any other answer or an error. Cost: on builds that refuse the query, the microphone and MIDI return only after a replug.
30. **SWAP_RATES capture.** UAC2 and UAC3 capture and duplex are refused, and originals are restored raw. Cost: NAI-24 capture is unavailable. *Superseded by ruling 33.*
31. **Version.** The branch declares 0.2.0 before merging, so the release workflow publishes 0.2.0, not an automatic 0.1.27.
32. **F1 and F2.** Found after the single fix wave and fixed afterwards (`4772bdc`, `0b82938`). F2 counts the undefined bi-directional and telephony types (0x0400, 0x0500) as listener outputs. Cost: a DAC with such an unlowered branch gets `VOLUME_UNAVAILABLE`.
33. **SWAP_RATES capture (R1).** UAC2 capture and duplex open rate-unverified with one swapped SET; UAC3 capture stays refused; playback route transactions keep not programming the frequency. A swapped source has no drift check on hand-back. The swapped SET is never skipped when the raw GET_CUR already equals the request, which deviates from Linux: `set_sample_rate_v2v3` skips the SET when the current rate equals the request unless `QUIRK_FLAG_ALWAYS_SET_RATE` is set (`clock.c` 654-660), and the NAI-24 row carries only `QUIRK_FLAG_SWAP_RATES` (`quirks.c` 2863-2864). On a swapped device raw equality is no proof of the requested rate: the device applies a SET value to the other base-rate family, so a raw read equal to the request, where it echoes the last value set, means the clock runs in the wrong family. Cost: an external rate change during such a session is overwritten by the raw original on close; NAI-24 UAC3 capture (if any) is unavailable; one SET more than Linux sends when the raw read equals the request.
34. **CLK-4 capture (R2).** The rule is applied in candidate discovery with Linux's RES = 1 exception, reading the clock RANGE only when the rule would drop the alternate; an unreadable RANGE applies the rule. Cost: one extra GET_RANGE per dropped alternate on rule devices.
35. **Originals per channel (R3).** Keyed on (interface, unit, channel), ignoring the channel set, ranges and curve. Cost: none known; a unit whose channel numbering changed meaning between adoptions would restore by channel number.
36. **Active Alternate re-read (R4).** Advisory: a short reply is no information; only a reply of exactly one byte with another value stops the stream. Cost: a device that drops to alt 0 and also stalls the read keeps a stream that may carry no data until the data path fails.
37. **FORCE_IFACE_RESET default tier (LIFE2-1).** Ruling 25 stands for the reset itself, which stays `SourceBacked` because it can end a stream (a Valid Alternate refusal, a UAC1 read-back mismatch). Under the default policy the row maps to play-out instead: it sends no request and never stops the endpoint, which is what `cancel_in_flight_on_flush = false` already ships, so it meets ruling 25's criterion (it cannot make a working device fail). Cost: a seek on those devices hears up to `bus_queue_ms` of the old position.
38. **DESC2-3 tier.** SourceBacked, not default. The table adds a rate the device never reported, and a one-rate table lets an internal clock count as always valid (`clock.c` 197-207); neither is a pure delay or a removal, and no listed device has been tested. Cost: these devices get no published rate, so no planner offers PCM by default; an exact 48 kHz `negotiate` still works as before.
39. **ISO2-4 widens ruling 2.** The high-speed -1 feedback shift is adopted at any interval except 250 µs, where the same value can mean per-service units. Cost: a 250 µs device that sends the full-speed value still needs the read-back proof.
40. **CLK-6 tier.** The MOTU validity wait (`clock.c` 209-244: a re-read every 100 ms, up to 50 times) is in the default tier: it only acts on a FALSE reading that would otherwise refuse the open, and sends no new kind of request. Cost: up to 5 s on a MOTU open whose clock is slow to settle.
41. **CAP-4 error-status packets.** Their data is kept, as ALSA copies it (supersedes ruling 28 for capture data). Cost: a device that sends garbage with an error status delivers it; the packet is still counted in `failedPackets`.
42. **Pass-through multipliers.** Admitted only with `require_verified_rate = false`; the other opt-outs do not admit them. Cost: a device behind such a multiplier needs that option.
43. **Per-channel units.** A per-channel unit needs a writable volume on every one of its channels, otherwise it is not used (hearing safety). Cost: `VOLUME_UNAVAILABLE` where ALSA would control a subset of the channels.
44. **UAC3 rate evidence.** It goes through the same gate as UAC2; UAC3 gets no single-rate validity exception, which Linux applies to UAC2 only (`clock.c` 195-207). Cost: a UAC3 single-rate clock that reads invalid is treated as invalid.
45. **Pitch Control refusal (A3).** A refused UAC1 Pitch Control fails the open, the companion OUT activation and a reset replay, as Linux fails the prepare (`endpoint.c` 1521-1523); its request is Linux's own. A refused UAC2 one is logged and the stream continues, a recorded deviation: Linux's UAC2 request puts 0 in wIndex (`pcm.c` 219-230) where this one names the endpoint, so a device that refuses this request may be one Linux plays. Matching Linux on UAC1 was chosen because a device that refuses it already fails on Linux, so the risk to devices that work today is small; they did work here before CLK-8, which sent no request. Cost: such a UAC1 device no longer plays; a UAC2 device that refuses pitch plays without rate tracking.
46. **No EP_GENERAL (A2).** A missing, short or other-subtype record is "no rate control" (no SET, as Linux), but not evidence of the rate: without an exact read-back the stream is rate-unverified, refused under the default `require_verified_rate = true`, admitted with the opt-out under its own `unverified_clock` reason. An explicit EP_GENERAL with D0 = 0 keeps descriptor verification. Cost: such a malformed UAC1 DAC needs `requireVerifiedRate = false`, where Linux plays it.
47. **Failed notice re-read (A1).** A new additive `DacEvent::VolumeLevelUnknown` carries the route's upper bound; the Kotlin session applies it to `DacVolume` (state at the bound, `knownState` `null`) and does not publish it on `DacSession.events`, since no level was read and adding a public sealed `DacEvent` subtype would break exhaustive `when`s. Cost: a Kotlin app that tracks the level only through events misses it; `DacVolume.state` and `knownState` are the documented source.
48. **Unknown UAC3 original (C).** Admitted only by the host's opt-outs, as UAC2 capture since CAP2-2: nothing is handed back and no drift is checked. Selector transactions keep their readable-original rule, since they hand back every affected source. Cost: under the opt-outs the DAC keeps the stream's rate after close; a UAC3 route that needs a selector change still refuses an unreadable source.
49. **ADC3 capture attempt (B).** The acknowledged SET of the standalone capture selection counts as the attempt for the activation's read-only check after the switch, as UAC2 counts its route owner's SET. A selector transaction reports no attempt. Cost: none known; it is the SET Linux sends.
50. **ADC3 known mismatch (B).** A different positive rate at a read-only ADC3 check, or on a read-only source, is `ClockUnverified` with the rate (wire units), as playback, UAC2 capture and CLK-1 report it, where it was a control or transfer error. Cost: none; it refuses as before.
51. **EP_GENERAL search order (A6).** Every reader searches `endpoint[0]`, `endpoint[1]`, then the interface, in descriptor order (`stream.c` 595-607). Cost: on a device whose first-listed endpoint is a sync endpoint carrying a CS_ENDPOINT record, that record's attributes now apply to the data endpoint, as on Linux.
52. **Companion OUT rate (A5).** The alternate's rate rule and any table in its format descriptor veto it; its clock RANGE is the capture's, which the capture selection already matched. Cost: none known.
53. **NuForce fallback (A8).** The IAD is the first in descriptor order holding ctrlif+1, and the interface must exist (`find_iad`, `usb_ifnum_to_if`). Cost: none known; overlapping IADs are a USB core error.
54. **Shared full-UAC3 capture clock (F).** A standalone full UAC3 capture's rate change on its current route takes UAC2's whole-function rule (CAP2-1). With the whole function claimed, its streaming interfaces are set to alternate 0 and confirmed idle before the SET. Without it, a source that another streaming interface of the function resolves to on the current selector pins, or whose clock cannot be resolved, is not changed and the route is refused with the clock and the interfaces named. An equal rate, a read-only source and a source no other interface uses are unaffected. This resolves the open decision D left. It is narrower than UAC2's check, which refuses any change without the whole function whether or not a sibling uses the clock; ADC3 resolves each peer's clock from the AudioControl descriptors the session holds. Cost: a session that lacks one interface of the function cannot change a clock that interface could use, even while it is idle (Linux, which sees every endpoint, would); a different rate there needs the whole function.
55. **DJM-S11 (CAP-V2).** Modelled from the pinned `quirks-table.h` entry (3616-3682), which wins over the upstream patch where they differ (they do not); `DjmModel` gains `DjmS11` and becomes `#[non_exhaustive]` in the same 0.2.0 break, so later DJM tables are additive. Cost: a Rust `match` on `DjmModel` outside the crate needs a wildcard arm; Kotlin `PioneerDjmModel` gains `DJM_S11`. The OUT pacing from `0x82` follows the format's implicit-feedback usage, where Linux on a vendor-class layout runs the OUT free.
