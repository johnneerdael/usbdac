# Second grounding validation pass

**Date:** 2026-11-28 · **Code reviewed:** `fix/grounding-findings` at `03ca642`, after the first pass's fixes (see [the resolution doc](grounding-fix-resolution-2026-11-28.md)) · **Grounding:** `references/linux/` (mainline `7cd8495c0f16`) and `references/usb-if/text/` · **Method:** static review in seven areas against ALSA and the UAC 1/2/3 specs, looking for regressions from the fixes, divergences the first pass missed, and missing functionality

The full write-ups, with quotes from our code, from ALSA and from the spec, are in [`grounding-pass2-2026-11-28/`](grounding-pass2-2026-11-28/): [DESC](grounding-pass2-2026-11-28/DESC.md), [CLK](grounding-pass2-2026-11-28/CLK.md), [ISO](grounding-pass2-2026-11-28/ISO.md), [FMT](grounding-pass2-2026-11-28/FMT.md), [VOL](grounding-pass2-2026-11-28/VOL.md), [LIFE](grounding-pass2-2026-11-28/LIFE.md), [CAP](grounding-pass2-2026-11-28/CAP.md). Severity uses the same scale as the first report: impact on the end user. Each appendix ends with a "Verified correct" section that records which first-pass fixes were re-checked and found sound.

## Summary

| Severity | Count | IDs |
|---|---|---|
| Critical | 0 | none |
| High | 2 | ISO2-1, VOL2-2 |
| Medium | 8 | DESC2-1 (= FMT2-1, with FMT2-2), VOL2-1, LIFE2-1, CLK2-1, CAP2-1, DESC2-2, DESC2-3, ISO2-2 |
| Low | 17 | CAP2-2, CAP2-3, FMT2-3, FMT2-4, DESC2-4, DESC2-5, DESC2-6, ISO2-3, ISO2-4, ISO2-5, VOL2-3, VOL2-4, CLK2-2, CLK2-3, LIFE2-2, LIFE2-3, LIFE2-4 |
| Info | 3 | VOL2-5, LIFE2-5, LIFE2-6 |

Two of the findings are regressions introduced by first-pass fixes:
- **VOL2-1**, from `093c3e2`: a failed SET on the second channel of a one-unit route is no longer rolled back.
- **FMT2-2**, latent: it only appears once DESC2-1 is fixed.

Several other findings show a first-pass fix that is incomplete:
- DESC-2 never reaches the transport (DESC2-1);
- the FMT-1 deferral covers only DoP (ISO2-1);
- ISO-5 is half fixed (ISO2-2);
- CLK-11 applies to playback only (CLK2-1);
- LIFE-5 applies only under `SourceBacked` (LIFE2-1);
- R1 cannot be reached from `DacCaptureSession` (CAP2-1).

## High

| ID | Finding | User impact | Our code | ALSA / spec |
|---|---|---|---|---|
| ISO2-1 | The FMT-1 empty-bus deferral covers only DoP streams | A seek on an implicit-feedback PCM stream can end it with `implicit_xrun: empty OUT bus queue` | `transport/output.rs:2141-2147, 2641-2653, 106-108` | `endpoint.c:575-584` (an implicit sink never treats an empty OUT queue as an xrun) |
| VOL2-2 | Plantronics GameCom 780 (`047f:c010`) FU 9 is missing from the "do not touch" rules | The -40 dB start-up level and every slider value are written to a unit ALSA pins to one level because other values are "too loud or silent", and the start-up step is reported as done | `quirk/mixer_units.rs:59-80`; `transport/volume_route.rs:516-538` | `mixer_maps.c:319-322`; `quirks.c:802-811` |

## Medium

| ID | Finding | User impact | Our code | ALSA / spec |
|---|---|---|---|---|
| DESC2-1 / FMT2-1 (+FMT2-2) | The cached-model pre-checks and the Kotlin selector still match `valid_bits` exactly | A 20-bit-only DAC is still refused on `resolve_playback`, `negotiate_candidates` and `NearestSupported`. Once fixed, Android DSD-to-PCM must handle that wire layout | `transport/negotiate.rs:1457-1462, 1517-1527`; `transport/api.rs:196-210, 332, 398-403`; `OutputSelector.kt:828, 1055-1058`; `PcmAlternateSupport.kt:20`; `playback.rs:283-291, 600` | `format.c:56-58`; Frmts20 §2.3.1.3 |
| VOL2-1 | Regression from `093c3e2`: a failed SET on the second channel of a one-unit route is no longer rolled back | One channel is left louder while the cached level stays at the old value. `step` then fails, and the next open is refused with `VOLUME_UNAVAILABLE` | `transport/volume_hw.rs:814-824, 884-888, 1092-1093, 1411-1431`; `volume_control.rs:522-526` | docs contract in `volume.rs:77-78`, API.md |
| LIFE2-1 | `FORCE_IFACE_RESET` applies only under `SourceBacked` | Under the default policy a seek still cancels the whole OUT queue on flagged dongles (AB13X, HUAWEI, TTGK, XIBERIA, RYDZ, TEAC UD-701/507) without resetting the interface | `quirk/source.rs:80-90`; `settings.rs:73-74`; `transport/iface_reset.rs:71`; `transport/output.rs:1170-1174, 1845` | `usbaudio.h:215-217`; `endpoint.c:1714-1719` |
| CLK2-1 | The CLK-11 single-rate "always invalid" exception exists only on playback | Recording and non-implicit duplex refuse those clocks (Denon DJ controllers); Linux records on them | `transport/clock.rs:2852-2858`; `transport/capture_stream.rs:2060-2066, 2099-2106` | `clock.c:197-207` |
| CAP2-1 | An Android capture session never owns the whole audio function | Standalone UAC2 capture cannot change the clock on an input+output device. NAI-24 standalone capture (R1) is refused at every rate, with a misleading reason | `transport/clock.rs:3060, 3072-3074, 3163-3173`; `transport/capture_stream.rs:1561-1589`; `UsbDac.kt:274-276` | `clock.c:612-613` (rate programming), `card.c` (claim scope) |
| DESC2-2 | Capture requires a UAC2 Format Type I of exactly 6 bytes | Focusrite's 10-byte extension is rejected, so R2's max-rate rule never runs and those capture alternates are invisible | `transport/capture_stream.rs:344`; `transport/rate_filters.rs:71` | `format.c:311-406`; `stream.c` (minimum lengths) |
| DESC2-3 | ALSA's fixed 48 kHz table for UAC2 devices whose RANGE request fails is not ported | Line 6 Helix/HX/Pod Go and RØDECaster Pro publish no rates, so no planner offers any PCM | `transport/clock.rs:1294-1305`; `OutputSelector.kt:827-831, 864` | `format.c:490-508, 646-660` |
| ISO2-2 | With no bSynchAddress (every UAC2 alternate), a usage-00 feedback endpoint is still refused | That asynchronous DAC gets `implicit_feedback_unsupported` and plays nothing | `endpoint.rs:65-74`; `tests/endpoint_tests.rs:165-170` | `pcm.c:355-406` |

## Low and Info

See the appendices for full details. Low: CAP2-2, CAP2-3, FMT2-3, FMT2-4, DESC2-4, DESC2-5, DESC2-6, ISO2-3, ISO2-4, ISO2-5, VOL2-3, VOL2-4, CLK2-2, CLK2-3, LIFE2-2, LIFE2-3, LIFE2-4. Info: VOL2-5, LIFE2-5, LIFE2-6.

## Confirmed sound on re-check

Each appendix's "Verified correct" section lists the checks with file:line. In brief, the re-check confirmed:
- **Isochronous feedback:** ISO-1, ISO-2, ISO-3, ISO-4, ISO-7, and ISO-5's forced IN bit.
- **Flush and reset ordering:** the FORCE_IFACE_RESET flush order, the DoP span capture and refill holding.
- **Clocks:** read-only clocks, the shared `rate_gate`, `SWAP_RATES` and the rate filters.
- **Formats:** big-endian M-Audio, format-0 alternates, DESC-2 wire packing, DoP framing, and all 37 `DSD_RAW` rows (script-checked).
- **Quirk table:** all 222 rows match `quirks.c` (an independent parse).
- **Volume:** the topology walk, listener and bypass refusals, rollback in the raise direction only, the loudest-unit report, the start-up step, per-channel hand-back, and the BADD FU 2 path.
- **Lifecycle:** the LIFE-4 retry, the advisory alternate-setting reads, and the LIFE-2 hand-back order and its `GETDRIVER` gating.
- **Capture:** the CAP-1, CAP-2 and CAP-3 fixes, and `rate_verified` plumbed through Rust, JNI and Kotlin.
