# Grounding validation: usbdac against Linux ALSA and the USB Audio Class specifications

**Date:** 2026-11-28 · **Code reviewed:** branch `grounding-references` at `e347026` (= `main` `d45fbae`, usbdac 0.1.20, plus the reference snapshot) · **Method:** static source review, no hardware runs

> **Resolution (2026-11-28):** every Critical, High and Medium finding below is fixed on branch `fix/grounding-findings`. See [grounding-fix-resolution-2026-11-28.md](grounding-fix-resolution-2026-11-28.md) for per-finding commits, deviations, follow-ups and the rulings made.

## Grounding sources

| Source | Location | Pin |
|---|---|---|
| Linux ALSA `snd-usb-audio` (`sound/usb`) and the USB audio headers | [`references/linux/`](../../references/linux/README.md) | mainline `7cd8495c0f16` (2026-11-27) |
| USB-IF Audio Device Class 1.0 (+ Formats, Terminal Types) | `references/usb-if/text/uac1_*.txt` | SHA-256 in [`references/usb-if/MANIFEST.tsv`](../../references/usb-if/MANIFEST.tsv) and `text.sha256` |
| USB-IF Audio Device Class 2.0 (+ Formats, Terminal Types) | `references/usb-if/text/uac2_*.txt` | same |
| USB-IF Audio Device Class 3.0 (+ BADD 3.0, Formats, Terminal Types) | `references/usb-if/text/uac3_*.txt` | same |

The USB-IF text is not committed (USB-IF licence: internal use only). Run `references/usb-if/fetch.sh` to recreate it; the line numbers cited here hold when its hash check passes. No RFCs apply to USB audio class devices. USB 2.0 §5.12.4.2 (feedback) and three Linux USB core rules (`drivers/usb/core/urb.c`, `devio.c`, `config.c`) are outside the snapshot; where a finding depends on them, it says so.

Citation format: our code as `crates/...:line` at `e347026`; ALSA as `references/linux/sound/usb/<file>:line`; specs as `references/usb-if/text/<file>.txt:line` plus the section number.

## How to read the ranking

Severity is set by **what the end user experiences**, not by how far the code is from the spec:

| Severity | Meaning for the listener |
|---|---|
| **Critical** | No sound at all for a whole, ordinary class of devices; or a crash, loud noise or hearing risk |
| **High** | A common device or feature does not work, loud noise on specific devices, playback at a level the library says it attenuated, or a stream that dies during playback |
| **Medium** | Fails or degrades on some devices, misleading reports, recoverable glitches, gaps with a workaround |
| **Low** | Edge-case spec deviations or robustness hardening with little practical effect |
| **Info** | Parity notes; no change needed |

Seven reviewers each covered one area. This report merges their findings, removes duplicates and adjusts severities. Counts below are of merged rows; a row such as `DESC-1 / FMT-3` covers the same defect found by two reviewers. Each finding's full write-up (quotes from our code, ALSA and the spec, the failure scenario and a suggested fix) is in the area appendix: [DESC](grounding-2026-11-28/DESC.md) (descriptors), [CLK](grounding-2026-11-28/CLK.md) (clocks and rates), [ISO](grounding-2026-11-28/ISO.md) (isochronous data path), [FMT](grounding-2026-11-28/FMT.md) (formats, DSD and channel maps), [VOL](grounding-2026-11-28/VOL.md) (volume), [LIFE](grounding-2026-11-28/LIFE.md) (lifecycle and quirks), [CAP](grounding-2026-11-28/CAP.md) (capture, duplex, UAC3 and vendor devices).

**Confirmation key.** ✔ = re-read end to end by the integrating reviewer against both our code and the reference. Unmarked findings rest on one area reviewer's trace, which was checked against its callers.

## Summary

| Severity | Count | IDs |
|---|---|---|
| Critical | 1 | ISO-1 |
| High | 8 | CLK-1, VOL-1, VOL-2, VOL-4, FMT-2, ISO-2, LIFE-1, CAP-1 |
| Medium | 21 | listed below |
| Low | 25 | listed below |
| Info | 3 | CLK-11, LIFE-8, VOL-13 |

The three biggest risks to users:

1. **Some ordinary DACs never start.** One cause is ISO-1: full-speed UAC1 asynchronous DACs with a standard 3-byte feedback endpoint. Another is CLK-1: fixed-rate UAC2 DACs whose rate control is read-only, as the spec permits. Both come from small mismatches with ALSA at a single line of code and should be cheap to fix.
2. **The start-up volume guarantee can fail silently** (VOL-1, VOL-2, VOL-4, VOL-3). The library reports that it lowered the volume, but the sound actually plays through a control it never touched, or one that does nothing. On a headphone amplifier this is a hearing-safety problem.
3. **ALSA device knowledge is off by default or missing** (LIFE-1, LIFE-6). Every ALSA quirk row is opt-in, and the table is a release behind the pinned mainline. DACs that work on Linux only because of a quirk are refused or misbehave by default.

---

## Critical

### ISO-1 ✔: Feedback packets are requested larger than the endpoint allows, so UAC1 full-speed asynchronous DACs cannot start
- **User impact:** No sound. Opening the stream fails on the first feedback transfer for any asynchronous DAC whose explicit feedback endpoint declares `wMaxPacketSize = 3`. That is the standard UAC1 synch endpoint: cheap full-speed "Class 1" DACs, and Class 2 DACs switched to Class 1 mode.
- **Our code:** `crates/usbdac-core/src/transport/iso.rs:918` (`FeedbackTransferSlot::new`): `let packet_bytes = endpoint.max_packet_bytes.max(4);`. This value becomes every ISO packet length at `iso.rs:1010` (`packet.length = self.packet_bytes as u32`). The 3-byte decoder (`iso.rs:1930-1938`) cannot be reached, and no test uses a 3-byte feedback pipe.
- **ALSA:** `references/linux/sound/usb/endpoint.c:400` (`prepare_inbound_urb` / sync case): `urb->iso_frame_desc[0].length = min(4u, ep->syncmaxsize);`
- **Spec:** `references/usb-if/text/uac1_audio10.txt:1440` (UAC1 §3.7.2.2): "The information carried over the synch path consists of a 3-byte data packet … in a 10.14 format".
- **Kernel rule (outside the snapshot):** for isochronous URBs, `usb_submit_urb` returns `-EMSGSIZE` when any packet length exceeds the endpoint maximum (`drivers/usb/core/urb.c`). usbfs passes that error back to libusb.
- **Fix:** request `min(max_packet_bytes, 4)` per packet (8 for a SuperSpeed Q32.32 pipe), never more than the endpoint maximum. Add a full-speed UAC1 test with a 3-byte feedback endpoint. Confirm on one physical full-speed UAC1 asynchronous DAC.

## High

### CLK-1 ✔: UAC2 playback writes the rate to a read-only clock, so spec-conformant fixed-rate DACs are refused
- **User impact:** No sound on a UAC2 DAC with a single fixed-frequency clock, even at its native rate. The rate write is stalled, every one of the three attempts fails, and the open returns `ClockUnverified`. Our capture and ADC3 paths already skip the write. Playback does not.
- **Our code:** `crates/usbdac-core/src/transport/clock.rs:1315-1325` (`apply_sampling_frequency`) calls `set_sampling_frequency` without checking that the CS_SAM_FREQ bit pair is `0b11`. The clock's `bmControls` is read at `clock.rs:1189` and used only for the validity check. After a failed write the loop `continue`s without reading the rate back, so `negotiate.rs:932-937` (`!set_cur_succeeded && !clock_ok`) returns `Error::ClockUnverified`.
- **ALSA:** `references/linux/sound/usb/clock.c:607-610` (`snd_usb_set_sample_rate_v2v3`): `writeable = uac_v2v3_control_is_writeable(bmControls, UAC2_CS_CONTROL_SAM_FREQ); if (!writeable) return 0;`
- **Spec:** `references/usb-if/text/uac2_audio20.txt:5319-5320` (UAC2 §5.2.5.1.1): "In many cases, the Clock Source Entity represents a crystal oscillator based generator with a single fixed frequency. In that case, the Set request is not supported."
- **Fix:** when the SAM_FREQ control is read-only, skip SET_CUR, read the rate back and accept the stream when it matches (the same tier capture uses).

### VOL-1 ✔ (code path): Dead master volume on PCM2702 and Tenx TP6911 makes the start-up attenuation report success with no real effect
- **User impact:** Hearing risk. TI PCM2702 (`08bb:2702`, a default VID:PID used by many generic DACs) has a non-functional master volume. The library may "verify" -40 dB on that control while the per-channel volumes that actually work stay at 0 dB. The first track then plays at full level, and the slider does nothing.
- **Our code:** `crates/usbdac-core/src/volume_control.rs:28-31` (`volume_channels`) prefers the master control whenever its volume bit is writable. `quirk/source.rs:753-760` gives `08bb:2702` only `IGNORE_CTL_ERROR`.
- **ALSA:** `references/linux/sound/usb/mixer.c:2267-2279` (`parse_audio_feature_unit`): for `0x08bb:0x2702`, `master_bits &= ~UAC_CONTROL_BIT(UAC_FU_VOLUME)` ("disable non-functional volume control"); for `0x1130:0xf211`, `channels = 0`.
- **Fix:** port both exact-ID rules into `volume_channels`.
- **Unverified:** whether the dead control accepts SET_CUR and reads back the written value. That is the case where the failure is silent.

### VOL-2 ✔ (code path): Only one Feature Unit is attenuated when the USB stream fans out to several outputs
- **User impact:** Hearing risk on devices where one USB input feeds, for example, both a speaker and a headphone path, each with its own Feature Unit (ALSA's KTMicro `31b2:0022` map shows this). If the headphone jack hangs off the unit that was not chosen, the first sound plays at that unit's level while the report says -40 dB.
- **Our code:** `crates/usbdac-core/src/transport/volume_hw.rs:447-487` (`discover_hardware_volume_control_for_terminal`) returns the first usable unit found on any input-terminal-to-output-terminal path: `Ok(Some(control)) => return Ok(Some(control))`. `HardwareVolumeControl` stores a single `feature_unit_id` (`volume_hw.rs:408-418`).
- **ALSA:** `references/linux/sound/usb/mixer.c:3183-3241` (`parse_audio_unit`) builds controls for every Feature Unit reachable from every output terminal. `mixer_maps.c:396-401` names the KTMicro speaker (FU 23) and headphone (FU 18) units.
- **Spec:** `references/usb-if/text/uac2_audio20.txt:5591-5594` (UAC2 §5.2.5.7.2): volume is addressed per unit, and nothing ties a stream to one Feature Unit.
- **Fix:** attenuate every Feature Unit on any path from the USB input terminal to a non-USB output terminal. If the paths cannot be told apart, treat the route as ambiguous and report no verified volume.

### VOL-4 ✔ (code path): ALSA's "never touch this unit" rules are missing, including a firmware lock-up on KEF X300A and Arcam rPAC
- **User impact:** Opening the device probes and writes Feature Unit 10. On KEF X300A (`27ac:1000`) and Arcam rPAC (`25c4:0003`), ALSA says any access to FU 10 locks the firmware until a power cycle. On Audient iD14/iD24, FU 12 does not attenuate every channel, so the start-up guarantee fails silently. Dell ALC4020 (`0bda:4014`) misbehaves when it is sent zero volume.
- **Our code:** `crates/usbdac-core/src/transport/volume_hw.rs:336-385` sends GET_RANGE or MIN/MAX/RES, then SET_CUR, to any unit on the path. No per-device unit deny list exists.
- **ALSA:** `references/linux/sound/usb/mixer_maps.c:325-331` (`scms_usb3318_map`: `{ 10, NULL }`, "firmware lock up when anything attempts to access FU 10"), applied at `mixer_maps.c:659-666`; skipped through `mixer.c:1913-1915` (`check_ignored_ctl`). Also `mixer_maps.c:364-375` (Dell) and `516-540` (Audient).
- **Fix:** import the `mixer_maps.c` entries that skip a unit as exact-ID "do not touch unit N" rules. Treat Audient FU 12 as "not a master volume".
- **Unverified:** whether FU 10 is on our playback path on these models.

### FMT-2 ✔: Big-endian PCM alternates are sent little-endian, producing full-scale noise
- **User impact:** Loud noise. This affects the M-Audio Audiophile USB (`0763:2003`, every alternate in ALSA's default setup; our clock code already supports this device) and the M-Audio Fast Track Pro (`0763:2012`, alternates 2, 3, 5 and 6). The device population is old and small, but the symptom is the worst kind.
- **Our code:** `crates/usbdac-core/src/transport/encode.rs:233-271` always packs PCM little-endian. No big-endian PCM path exists in `crates/`.
- **ALSA:** `references/linux/sound/usb/quirks.c:1809-1831` (`snd_usb_is_big_endian_format`) and `format.c:116-123`, which advertises S16_BE/S24_3BE for those alternates.
- **Spec:** `references/usb-if/text/uac1_frmts10.txt:451` (Formats 1.0 §2.2.6.1 PCM Format): PCM samples are little-endian. These devices violate it, and ALSA's quirk compensates.
- **Fix:** add an exact-ID, per-alternate big-endian quirk to the encoder. Until then, refuse those alternates rather than play noise.

### ISO-2 ✔ (code path): A DAC whose feedback slightly exceeds packet capacity is dropped after one second
- **User impact:** The stream stops about one second after starting. Typical case: an asynchronous DAC at 48, 96 or 192 kHz with no spare frame of packet capacity whose clock runs slightly fast. Its feedback reports keep arriving but are never counted as live. ALSA ignores out-of-range reports and keeps playing at the last valid or nominal rate.
- **Our code:** `crates/usbdac-core/src/transport/iso.rs:1569-1574` (`inspect_feedback_packets_with_compatibility`) and `transport/output.rs:1766-1771`, which enforces the one-second deadline. The project's documented reason for that deadline covers feedback that stops entirely, not reports that keep arriving out of range.
- **ALSA:** `references/linux/sound/usb/endpoint.c:1930-1943` (`snd_usb_handle_sync_urb`): an out-of-range value is not applied (`freqshift = INT_MIN`, re-detect), and the stream continues.
- **Spec:** `references/usb-if/text/uac2_frmts20.txt:436-438` (packet size bounds per service interval).
- **Fix:** count a well-formed report as a live signal even when it is clamped. Clamp to capacity, and reserve the one-second failure for feedback that has really stopped.

### LIFE-1 ✔: Every ALSA quirk row is off by default, so broken-readback DACs are refused and delay-quirk DACs get no delays
- **User impact:** With the default policy (`VerifiedOnly`, `require_verified_rate = true`), UAC1 DACs that ALSA flags `GET_SAMPLE_RATE` (for example AudioQuest DragonFly, Benchmark DAC1, Audioengine D1, Bose Companion 5) fail with `ClockUnverified`. DACs that need control-message delays get none: TEAC/Esoteric, Denon/Marantz, Luxman, iBasso DC-Elite/DC07 Pro, the Samsung AKG headset and others. Linux plays all of these out of the box.
- **Our code:** `crates/usbdac-core/src/config.rs:235,241` (defaults); `settings.rs:112-127,239-243`; `transport/stream_open.rs:1315-1318`.
- **ALSA:** `references/linux/sound/usb/quirks.c:3033-3053` (`snd_usb_init_quirk_flags`, applied unconditionally); `clock.c:495-498` (`QUIRK_FLAG_GET_SAMPLE_RATE` skips the readback).
- **Fix:** enable flags that only add delays or skip a readback by default; they cannot make playback less correct. Keep the opt-in for behaviour-changing flags. This is a documented decision, but its stated reasoning does not cover delay-only flags.

### CAP-1 ✔: UAC1 capture and duplex require a rate readback that many webcams and headsets cannot give
- **User impact:** Recording fails on UAC1 devices whose rate cannot be read back. ALSA lists Logitech C920, HP 320, ConferenceCam and Microsoft headsets as unable to report it. Playback on the same device already tolerates a missing readback.
- **Our code:** `crates/usbdac-core/src/transport/capture_stream.rs:1622-1640` (`if rate == 0 || reported != Some(rate) { return Err(Error::ClockUnverified …) }`); `transport/duplex.rs:621-624`; `transport/clock.rs:807-809`.
- **ALSA:** `references/linux/sound/usb/clock.c:495-525` (`set_sample_rate_v1`): the readback is advisory, skipped for `GET_SAMPLE_RATE` devices, and abandoned after repeated errors.
- **Spec:** `references/usb-if/text/uac1_audio10.txt:5041-5045` (UAC1 §5.2.3.2.3.1): the GET_CUR on the sampling-frequency control is optional.
- **Fix:** give capture and UAC1 duplex the "rate unverified" tier playback already uses (`transport/stream_open.rs:1299-1306`). Refuse only when the device reads back a different rate.

---

## Medium

| ID | Finding | User impact | Our code | ALSA | Spec |
|---|---|---|---|---|---|
| CLK-2 | An invalid clock after SET_CUR falls back to FixedClock and opens as "verified" | Wrong or no audio while the report says bit-perfect; the post-switch validity check only logs | `transport/clock.rs:1373-1377`; `negotiate.rs:1048-1083`; `stream_open.rs:676-684,1450` | `clock.c:692-694` (fails with `-ENXIO`) | `uac2_audio20.txt:5328-5329` §5.2.5.1.2 |
| FMT-1 | A seek flush with in-flight cancellation breaks the DoP 0x05/0xFA marker alternation | About half of seeks on DoP DACs put two equal markers on the bus: click, mute or a short burst of PCM noise as the DAC leaves DSD mode | `transport/ring.rs:532-547`; `output.rs:1613-1636,1890-1900` | `pcm.c:1446-1457` (marker state persists) | DoP 1.1 (dCS, not USB-IF) |
| DESC-1 / FMT-3 | Alternates with format type 0 (UAC2 `bmFormats == 0`, UAC1 `wFormatTag` 0 or ≥ 64) are discarded | That device has nothing to play; Linux plays it as PCM | `transport/scan.rs:1858-1868,2971,2980`; `native_dsd.rs:655-665`; `descriptors/validation.rs:54-59` | `format.c:43-47,91-97` | `uac2_audio20.txt:4072-4075` |
| DESC-2 | Playback requires bBitResolution to be exactly 16, 24 or 32, and no larger than the subslot | Devices declaring e.g. 20-bit or bit resolution > slot are refused | `transport/negotiate.rs:1717-1730`; `playback.rs:277,281`; `adc3.rs:223-227` | `format.c:56-58` (container from `bSubslotSize`) | `uac2_frmts20.txt:506-510` Frmts20 §2.3.1.3 |
| LIFE-3 / DESC-4 | Valid/Active Alternate Setting controls are read around every SET_INTERFACE; any stall or odd reply is fatal | Stream open fails on devices that stall or pad these optional requests | `transport/usbfs.rs:581-583,612-619,665-702`; `alternate_controls.rs:36-97` | `format.c:556-561` (only with `VALIDATE_RATES`: "may lead to unexpected USB bus behavior") | `uac2_audio20.txt:4053-4057` |
| LIFE-4 | SET_INTERFACE is not retried on `-EPROTO` | Occasional open or track-change failure on marginal links and hubs | `transport/usbfs.rs:594-597` | `endpoint.c:937-947` (5 retries, backoff) | — |
| LIFE-5 | `FORCE_IFACE_RESET` is not implemented, yet a flush (seek/track change) restarts OUT transfers without an interface reset | Silence or garbled audio after seeking on the dongles and TEAC models flagged in ALSA | `transport/output.rs:1610-1636`; `flush_cancel.rs:33-48`; `quirk/source.rs:74` | `usbaudio.h:215-217`; `endpoint.c:1714-1719` | — |
| LIFE-6 (+FMT-4, CLK-5, ISO-7) | The quirk table is from v7.3: 21 device rows and the `SWAP_RATES` flag from the pinned mainline are missing | Fosi DS2, MOONDROP Dawn Pro 2, iBasso Macaron, NiceHCK Octave lose native DSD; NUX NAI-24 plays 44.1 kHz material about 8.8 % sharp or is refused; Mayflower ARC AMP pops every 1-2 s; TASCAM US-16x08, PreSonus AudioBox and Logitech rows are missing | `quirk/source.rs:15-49,90-111,138`; `transport/iso.rs:757-767` | `quirks.c:2484-2952` (`quirk_flags_table`); `clock.c:551-571,612-613`; `quirks.c:2209-2217` + `endpoint.c:1914-1928` | — |
| CLK-3 | The rate cache is keyed by (interface, terminal), so every UAC1 alternate gets the first alternate's rate list | Wrong rates offered; a valid rate refused or an invalid one accepted on multi-alternate UAC1 devices | `transport/scan.rs:1067,1152-1164,1845,1909-1921` | `format.c` (per-`audioformat` rate tables) | `uac1_frmts10.txt` §2.2.5 |
| CLK-4 / DESC-5 | Per-alternate rate filters for Focusrite and PreSonus 1810c/1824c are missing | Every alternate advertises the shared clock's full rate list; picking one that cannot carry the rate fails or plays wrong | `transport/scan.rs:879-914,1150-1164,3026-3029` | `format.c:311-406,464-466` | — |
| ISO-3 | An implicit-feedback IN packet larger than the OUT capacity ends the stream | Dropout and stop on implicit-feedback interfaces with a burst of large IN packets | `transport/implicit.rs:342-343` | `endpoint.c:1838-1843` (clamps to `maxframesize`) | `uac2_frmts20.txt:436-438` |
| ISO-4 | Feedback format detection covers fewer cases than ALSA's power-of-two search | High-speed per-frame reports at 125 µs, 3-byte high-speed reports, and 1 ms high-speed endpoints without clock readback are rejected, leading to ISO-2 | `transport/iso.rs:1414-1420,1450-1455,1541-1544` | `endpoint.c:1894-1908` | USB 2.0 §5.12.4.2 (outside the snapshot) |
| ISO-5 | Sync endpoint discovery is stricter than ALSA (bSynchAddress without D7; feedback usage 00) | Such async DACs are refused by default; ALSA plays them with feedback | `endpoint.rs:36-58` | `pcm.c:366-399` | `uac1_audio10.txt:1461-1463`; `uac2_audio20.txt:4760-4767` |
| VOL-3 | A failed rediscovery keeps the previous volume route installed | A stream on another terminal passes the required-volume guard through an unattenuated unit (hearing safety) | `transport/volume_hw.rs:914-920`; `stream_open.rs:410-430` | n/a (ALSA has no start-up attenuation) | — |
| VOL-5 | Exact read-back equality rejects rounding the spec permits | Start-up attenuation fails and the device is refused with `VOLUME_UNAVAILABLE` (hardware volume is required by default) | `transport/volume_hw.rs:691-701,1326-1332` | `mixer.c:1366-1396` (resolution probe) | `uac1_audio10.txt:3914-3921` §5.2.2.4.3.2 |
| VOL-6 | ALSA's per-device volume range and dB corrections are missing (ESS Asus DAC, Moondrop Quark2/JU Jiu, CM-Q3, DragonFly, MV-SILICON, Bose …) | Wrong dB readout; some DACs fail the start-up step | `volume.rs:279-281`; `transport/volume_hw.rs:10-18` | `mixer.c` `volume_control_quirks`; `mixer_quirks.c` | — |
| VOL-7 | A failed UAC1 resolution read, a bad range, or a single bad unit aborts volume discovery | Device refused by default (`require_hardware_volume = true`, `config.rs:256`) | `transport/volume_hw.rs:353-360,386-392,476` | `mixer.c:462-465` (`res = 1` fallback) | — |
| VOL-8 / CAP-U1 | The topology walk skips Processing, Extension and Effect units (UAC1/2) and Mixer/Selector units (full UAC3) | No hardware volume found behind those units; device refused by default | `transport/volume_hw.rs:48-104,120-178` | `mixer.c:3202-3234`; `mixer.c:1056-1072` | `uac3_audio30.txt:3471-3483` |
| LIFE-2 | Closing the session leaves capture and MIDI interfaces bound to the torn-down kernel driver | Android rebuilds the card without the microphone until replug | `android/usbdac/src/main/kotlin/dev/usbdac/internal/UsbInterfaces.kt:110-114,217-222` | `card.c` (disconnect/probe) | — |
| CAP-2 | An adaptive capture endpoint without a sync OUT pipe is never offered | That microphone or interface cannot record | `transport/capture_stream.rs:418-427,459-461,511-513` | `pcm.c:356-364` | `uac1_audio10.txt:1458-1459` |
| CAP-3 | Host-paced UAC1 capture discards ≥ 100 ms on one bad packet | Audible holes in recordings on a narrow device class | `transport/capture_rate.rs:173-181,186,211-212` | `pcm.c:1335-1339` | — |

## Low

| ID | Finding | Our code | ALSA / Spec |
|---|---|---|---|
| CLK-6 | The MOTU AVB clock-validity wait (`07fd:0004/0005`) exists only under `cfg(test)`; three docs say it ships (currently masked by CLK-2) | `transport/clock.rs:937-963` | `clock.c:221-244` |
| CLK-7 | A Clock Multiplier without numerator/denominator controls makes the device unusable | `clock_resolution.rs:226-233`; `transport/clock.rs:51-59,350-354` | `clock.c:434-439`; `uac2_audio20.txt:2622-2626` §4.7.2.3 |
| CLK-8 / DESC-10 / ISO-6 | Endpoint attributes ignored on playback: Pitch Control is never enabled; MaxPacketsOnly (D7) is never honoured | `transport/clock.rs:617-631`; `descriptors/types.rs:232`; `iso_packet_scheduler.rs:260-274` | `pcm.c:206-262`; `endpoint.c:1382`; `uac1_audio10.txt:3153-3156,3188-3190,5064-5068`; `uac2_audio20.txt:4700-4702` |
| CLK-9 | The third UAC1 rate-SET fallback addresses an interface numbered after the endpoint; the second sets reserved wIndex bits | `transport/clock.rs:742-760` | `clock.c:477-481`; `uac1_audio10.txt:5041-5056` §5.2.3.2.3.1 |
| CLK-10 | Line 6 Helix/HX/Pod Go and RØDECaster Pro fixed-48 kHz rule not ported | `transport/clock.rs:1068-1097`; `scan.rs:1936-1944` | `format.c:490-508,646-660` |
| DESC-3 † | Endpoints with `bInterval == 0` are skipped; full-speed `bInterval > 1` is taken as 2^(n-1) ms | `transport/scan.rs:1968-1976,2739-2746` | `helper.c:107-121`; `uac1_audio10.txt:3129-3131` §4.6.1.1 |
| DESC-6 | Bad GET_RANGE triplets (max < min, ≥ 2^31) and zero UAC1 rates are kept; a single 512-byte read caps replies at 42 triplets | `transport/clock.rs:973,1012-1066,1115-1119`; `scan.rs:3009-3022` | `format.c:433-434` |
| DESC-7 / FMT-7 | An alternate advertising PCM and IEEE float at 4 bytes/32 bits is dropped entirely, losing 32-bit integer playback | `transport/scan.rs:15-23,3050-3052` | `format.c:127-128,146-147` |
| DESC-8 | IAD grouping requires subclass 0 / protocol 0x20 exactly; no NuForce UDH-100 fallback | `transport/scan.rs:265` | `card.c:401-417` |
| DESC-9 / CAP-5 | Capture descriptors need exact lengths, terminal type and channel mask; whole capture alternates are silently dropped | `transport/capture_stream.rs:270-281,293,301,311,330,337-341` | `stream.c:743-748,774-779` |
| DESC-11 | Public `descriptors::parse_format_type_i/ii`, `parse_as_general*`, `parse_endpoint_specific` decode neither the UAC1 nor the UAC2 layout (only fuzzing calls them) | `descriptors/audio_streaming_parser.rs:30-44,84-146,174-182` | `include/uapi/linux/usb/audio.h:523,550` |
| DESC-12 | An AS alternate with an unknown protocol byte is dropped; ALSA parses it as UAC1 | `transport/scan.rs:2953-2957` | `stream.c:1178-1184` |
| FMT-5 | The channel map becomes all-unnamed when bmChannelConfig has more bits than channels, or a reserved bit set (report only) | `capture.rs:123`; `transport/playback_map.rs:116` | `stream.c:303-317`; `uac2_audio20.txt:2163-2170` |
| FMT-6 | PLAYBACK_FIRST start-up silence is 0x00 even for unsigned 8-bit streams (silence is 0x80), giving a pop at start | `transport/output.rs:5-31,842-845` | `endpoint.c:1135-1136` |
| LIFE-7 | bcdDevice is rebuilt from rusb's decimal version (0x0A00 becomes 0x1000); only logs are affected today | `transport/usbfs.rs:756-760,793-797,1076-1080`; `native_dsd.rs:492` | — |
| VOL-9 | No retries on UAC1 control requests or on any SET_CUR (ALSA tries 10 times) | `transport/volume_hw.rs:190-240` | `mixer.c:321-334` |
| VOL-10 | Volume/mute change notifications on the interrupt endpoint are ignored (hardware knobs don't update state; already documented in `controls.md:212`) | `transport/audio_status.rs:819-838` | `mixer.c:3737-3802`; `uac2_audio20.txt:7092-7097` §6.1 |
| VOL-11 | One malformed AC descriptor, even on the capture side, disables volume for the whole device | `descriptors/audio_control_parser.rs:115-119,183-187` | `validate.c:191-211` |
| VOL-12 | A GET_CUR outside the range (or in a sub-range gap) makes the control unusable; ALSA clamps | `volume_control.rs:439-447` | `mixer.c:257-267` |
| CAP-4 | Capture packets with error status or a partial frame are dropped whole; ALSA keeps and trims them | `capture.rs:320-324,540-546`; `transport/duplex.rs:1090-1094` | `pcm.c:1335-1373` |
| CAP-6 | The UAC1 capture rate control is looked for only after the data endpoint | `transport/capture_stream.rs:521-526` | `stream.c:595-607` |
| CAP-U2 | BADD headphone volume is sized from the stream's channel count; a mono stream on a stereo device attenuates one channel | `transport/adc3.rs:4598-4602` | `mixer.c:3424-3466`; `uac3_badd30.txt:1566-1567` |
| CAP-U3 | Strict ADC3 checks refuse a whole stream over optional or off-path descriptors (power domains, cluster segments, clock attributes) | `transport/adc3.rs:1316-1325`; `descriptors/uac3.rs:305-306,639-760` | `power.c:28-35`; `uac3_audio30.txt:2276-2279,4129-4130,4252` |
| CAP-V1 | Scarlett/FCP requests don't retry a transient `-EPROTO`; a short notification fails the session (latent: vendor routing is compiled off) | `scarlett.rs:770,784-785`; `transport/routing_hw.rs:509,525` | `mixer_scarlett2.c:2642-2643` |
| CAP-V2 | Pioneer DDJ-SZ (`08e4:0191`) and DJM-S11 (`2b73:0037`) are not modelled (latent: vendor PCM is fenced) | `transport/vendor_pcm.rs:155-182`; `pioneer.rs:89-100` | `quirks-table.h:3818` |

† **DESC-3 was downgraded from Medium to Low.** It is mostly a limit of running in user space, not a bug ALSA's way could fix. Through usbfs the kernel sets the isochronous URB interval from its own parsed copy of `bInterval`, as `1 << (bInterval - 1)` frames (`drivers/usb/core/devio.c`). At enumeration it rewrites an out-of-range value; at full speed, 0 becomes 4, i.e. 8 ms (`drivers/usb/core/config.c`). Neither file is in the snapshot. ALSA can force 1 ms only because it sets `urb->interval` itself inside the kernel. So our 2^(n-1) ms service interval matches what usbfs will actually schedule, and a `bInterval = 0` endpoint would be scheduled at 8 ms rather than 1 ms. The action is to document the limit and give a clearer refusal message, not to copy `snd_usb_parse_datainterval`.

## Info

- **CLK-11:** ALSA treats a UAC2 clock with a single rate, wired directly to the terminal, as valid even when it reports invalid; the Denon DJ devices depend on this (`clock.c:197-207`). Today they work only through CLK-2. **Fixing CLK-2 requires porting this exception in the same change**, or those devices break.
- **LIFE-8:** On Android, `DISABLE_AUTOSUSPEND`, boot quirks and probe-time setup are applied by the kernel driver before we claim the device (`card.c:952,1021-1022,1121-1122`). Our open usbfs fd keeps the device awake, so no change is needed.
- **VOL-13:** Devices whose volume read-back never changes fail verification. This is documented and deliberate (`docs/sdk/source-backed-quirks.md:53`); the effect is that they are refused by default.

## Specification conformance summary

Where our code departs from a normative ("shall"/"must") statement or a defined behaviour in the USB-IF documents:

| Spec clause | Status | Finding |
|---|---|---|
| UAC1 §3.7.2.2: synch endpoint sends a 3-byte 10.14 packet | **Violated in practice**: we request 4 bytes | ISO-1 |
| UAC2 §5.2.5.1.1: a fixed-frequency Clock Source does not support Set | **Violated**: we always Set | CLK-1 |
| UAC2 §5.2.5.1.2: Clock Validity | Read, but a FALSE result is not fatal | CLK-2 |
| UAC2 §4.7.2.3: Clock Multiplier controls may be absent | Not handled | CLK-7 |
| UAC1 §5.2.2.4.3.2: the device may round a volume setting to its resolution | Not tolerated | VOL-5 |
| UAC1 §5.2.3.2.3.1: Sampling Frequency Control is an endpoint request | Third fallback misaddressed | CLK-9 |
| UAC1 §4.6.1.2 / UAC2 §4.10.1.2: the host must pad to wMaxPacketSize when MaxPacketsOnly is set | Not honoured | DESC-10 / ISO-6 |
| UAC1 §5.2.3.2.3.2: Pitch Control | Never enabled | CLK-8 |
| Frmts20 §2.3.1.3: bBitResolution need not equal the bits in the subslot | Treated as an exact match | DESC-2 |
| UAC2 §5.2.5.7.2: Feature Unit controls are per unit | Only one unit controlled | VOL-2 |
| Formats 1.0 §2.2.6.1: PCM is little-endian (devices break this) | No compensation for known big-endian devices | FMT-2 |

Areas checked against the spec and found conformant, from the appendices' "Verified correct" sections:
- UAC1/UAC2 AS_GENERAL and Format Type I layouts and bmFormats meanings
- UAC2/UAC3 RANGE parameter block layout
- Feature Unit request encoding (wValue = CS<<8 | CN; wIndex = entity<<8 | interface)
- UAC1 1-bit vs UAC2/3 2-bit bmaControls
- the 0x8000 silence value
- clock selector, sampling-frequency and validity request layouts
- UAC3 AS header and High Capability cluster fetch
- BADD packet sizes and profiles
- UAC3 power-domain handling
- packet-size arithmetic per (micro)frame
- feedback window and capacity cap
- PCM slot packing for 2, 3 and 4-byte subslots
- DoP word layout and the 0x69 silence pattern
- native DSD byte grouping and bit order

## Coverage: behaviour confirmed to match ALSA

The appendices list each item with file and line. In brief:
- **Order of operations:** interface activation (alt 0, then clock, then alt N on UAC2/3; alt, then rate, on UAC1), `SET_IFACE_FIRST`, `IFACE_DELAY`, control-message delays applied only to class requests, first-match quirk lookup, reverse-order alt-0 reset on close.
- **Duplex:** implicit-feedback start order (IN first; `PLAYBACK_FIRST` only when quirked) and stop order.
- **Capture:** packet walk and actual-length bounds.
- **Formats and DSD:** XMOS/Amanero native-DSD tables row for row; DoP marker layout; unsigned 8-bit offset; float bit patterns kept exactly.
- **Volume:** start-up attenuation ordering and rollback; mute; BADD Feature Unit; min-mute and linear-volume quirks.
- **Vendor protocols:** Scarlett/FCP packet layout, sequence numbers and init handshake; Pioneer DJM rate and routing messages.
- **Lifecycle:** shared-clock exclusivity, per-device ownership with multiple DACs, unplug mapped to `DeviceLost`.

## Recommended order of work

1. **ISO-1** and **CLK-1**: one-line fixes that each unblock a whole device class. Add descriptor-fixture tests: a full-speed UAC1 async DAC with a 3-byte feedback endpoint, and a UAC2 DAC with a read-only clock.
2. **Volume safety: VOL-1, VOL-4, VOL-2, VOL-3.** Port the `mixer.c` / `mixer_maps.c` exact-ID rules, attenuate every unit on the path, and drop a stale route on a failed rediscovery.
3. **Default quirk policy and table refresh: LIFE-1, LIFE-6, CLK-5, ISO-7, FMT-4.** Turn on the delay-only and readback-skip flags by default, and regenerate the table from `references/linux/sound/usb/quirks.c`.
4. **FMT-2**: refuse or byte-swap the known big-endian alternates.
5. **ISO-2 and ISO-4**: keep streams alive on out-of-range feedback.
6. **CAP-1**: the unverified-rate tier for capture.
7. **CLK-2 together with CLK-11**, then the remaining Medium items.

## Limitations

- **Static review only.** No finding was reproduced on hardware. Device-specific impacts (VOL-1, VOL-4, ISO-2, LIFE-5, ISO-7) rely on ALSA's comments and quirk tables for how those devices behave.
- **Kernel rules outside the snapshot.** ISO-1 relies on the `usb_submit_urb` length rule; DESC-3 on the `devio.c`/`config.c` interval handling; LIFE-2 on Android re-attaching drivers on `releaseInterface`. These are cited from knowledge and marked as such.
- **Moving targets.** Line numbers in our code refer to `e347026`. ALSA line numbers refer to the snapshot commit `7cd8495c0f16`. After `references/linux/refresh.sh`, use the function names to find the same code.
- **Scope.** Vendor-class (non-UAC) interfaces such as Roland, and the AAudio/JNI layer beyond the interface hand-back, were out of scope.
