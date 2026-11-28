# VOL: Feature Unit volume / mute review

Scope read end to end: `volume.rs`, `async_volume.rs`, `volume_control.rs`, `transport/volume_hw.rs` (whole file), `transport/stream_open.rs:399-430` (caller), `transport/scan.rs:3231-3261` (`first_playback_stream`), `transport/adc3.rs:4584-4631` (BADD topology), `transport/audio_status.rs:140-220, 344-420, 756-944`, `transport/usbfs.rs:284-419`, `descriptors/audio_control_parser.rs:108-205`, `descriptors/uac3.rs:404-423`, `quirk/source.rs` (rows for 08bb:2702, 12d1:3a07), `config.rs:225,256`. Docs checked: `docs/sdk/decisions-volume.md`, `docs/sdk/source-backed-quirks.md`, `docs/sdk/controls.md:211-223`, `docs/design/alsa-parity.md`.

Context that raises the impact of every "discovery fails" finding below: `DacConfig::require_hardware_volume` defaults to `true` (`crates/usbdac-core/src/config.rs:256`). When no usable volume route exists, `open_stream` returns `VOLUME_UNAVAILABLE` (`transport/stream_open.rs:424-430`, `transport/volume_hw.rs:1385-1396`). So by default, a volume-discovery failure means no sound until the host opts out.

---

### VOL-1: ALSA's quirks for non-functional Feature Unit volume controls are not applied (PCM2702 master volume, Tenx TP6911): start-up attenuation can "succeed" on a control that does nothing
- Severity: High  · Type: missing-functionality  · Confidence: medium
- Our code: `crates/usbdac-core/src/volume_control.rs:28-31` (`volume_channels`) picks the master control whenever its volume bit is set:
  `if self.writable(*controls.first()?, 2) { return Some(vec![0]); }`
  `transport/volume_hw.rs:371-376` (`build_hardware_volume_control_from_feature_unit`) uses that choice directly. The only row for 08bb:2702 is `flags: &[AlsaQuirkFlag::IGNORE_CTL_ERROR]` (`quirk/source.rs:753-760`). Nothing in `crates/` clears the master volume bit.
- ALSA reference: `references/linux/sound/usb/mixer.c:2267-2279` (`parse_audio_feature_unit`):
  `case USB_ID(0x08bb, 0x2702): ... /* disable non-functional volume control */ master_bits &= ~UAC_CONTROL_BIT(UAC_FU_VOLUME);`
  `case USB_ID(0x1130, 0xf211): ... /* disable non-functional volume control */ channels = 0;`
  The same device's map, `mixer_maps.c:212-216` (`linex_map`), reads `{ 3, "Master" }, /* FU: master volume - left / right / mute */`: the volume that works is per channel.
- What goes wrong for the user: TI PCM2702-based DACs (08bb:2702 is TI's default VID:PID, which many generic DACs ship with) and the Tenx TP6911 headset. If the dead master control still takes SET_CUR and reads it back, which the quirk's wording ("non-functional", not "erroring") suggests, then `run_startup_volume` "verifies" -40 dB, `StartupVolumeReport.attenuated == true`, and the first track plays at whatever the working per-channel volumes hold, often 0 dB. Later slider moves do nothing audible. This is the hearing-safety failure the start-up step exists to prevent, and the library reports it as done.
- Suggested fix: Port the two `parse_audio_feature_unit` master/channel quirks into `volume_channels` (clear the master volume bit for 08bb:2702, so the per-channel L/R path is used; treat channels as 0 for 1130:f211). Keep them as exact-ID rules like the other source-backed quirks.

### VOL-2: Only one playback Feature Unit is discovered and attenuated, even when the USB input terminal fans out to several outputs with their own FUs
- Severity: High  · Type: bug  · Confidence: medium (the code path is certain; how many devices have this topology is not)
- Our code: `crates/usbdac-core/src/transport/volume_hw.rs:447-487` (`discover_hardware_volume_control_for_terminal`) walks forward from the streaming IT and returns the first usable FU it pops off the stack:
  `Ok(Some(control)) => return Ok(Some(control)),`
  `HardwareVolumeControl` (built at `volume_hw.rs:408-418`) holds one `feature_unit_id`. Start-up attenuation (`volume_hw.rs:951-977`, `1243-1277`), user writes (`write_volume_raw_locked`) and hand-back all target that single unit.
- ALSA reference: `references/linux/sound/usb/mixer.c:3183-3241` (`parse_audio_unit`) and `2221-2353` (`parse_audio_feature_unit`) build a control for every FU reachable from every Output Terminal. ALSA's maps also show devices with two parallel playback FUs, e.g. KTMicro 31b2:0022 (`mixer_maps.c:396-401`, `799-801`): `{ 23, "Speaker Playback" }, { 18, "Headphone Playback" }`.
- Spec: `references/usb-if/text/uac2_audio20.txt:5591-5594` §5.2.5.7.2: a Volume Control is addressed per Unit ID. Nothing ties one stream to a single FU.
- What goes wrong for the user: Take a dongle or interface whose USB IT feeds both IT→FU_a→OT(headphone) and IT→FU_b→OT(speaker/line), as the KTMicro map suggests. The library lowers and controls whichever FU the stack visits first. If the listener's jack hangs off the other FU, the first sound plays at that FU's level, possibly 0 dB, while the report says -40 dB, and the slider does nothing audible.
- Suggested fix: Collect every FU on any IT→non-USB-OT path. Run the start-up step and record originals on all of them, or, as a minimum, attenuate all of them and expose the one nearest the OT as the user control. If the paths can't be told apart, treat the route as ambiguous (no verified volume) instead of picking one.

### VOL-3: A failed rediscovery keeps the previous route installed, so a stream on a different terminal can start through an unattenuated FU
- Severity: Medium  · Type: bug  · Confidence: medium
- Our code: `crates/usbdac-core/src/transport/volume_hw.rs:914-920` (`refresh_stream_volume_control`):
  `Err(error) => { ... set_hardware_volume_error(Some(error)); // Keep whatever route was found before; ... return; }`
  The caller (`transport/stream_open.rs:410-430`) then runs `ensure_volume_if_required`, which only checks `has_hardware_volume()` (`volume_hw.rs:720-725`, `1385-1388`). The route found at open comes from the *first* PCM playback AS interface (`scan.rs:3231-3261`).
- ALSA reference: not applicable (ALSA has no start-up attenuation). This is a gap in our own safety invariant ("before any stream can start", `docs/sdk/decisions-volume.md` §11).
- What goes wrong for the user: On a DAC with two playback AS interfaces whose terminal links reach different FUs, a stream on the second one whose discovery returns Err (a STALLed RANGE read, `"per-channel USB volume ranges differ"`, `"topology is missing or ambiguous"`, a parse error) still passes the required-volume check. It plays through FU_B, which was never attenuated, while the volume slider moves FU_A.
- Suggested fix: Keep the old route only when the stream's terminal resolves to the same FU. Otherwise call `install_volume_control(None)` on discovery error, so the required-volume guard refuses.

### VOL-4: The ALSA mixer-map "skip this unit" entries and partial-coverage renames are not honoured, including a firmware lock-up on FU 10 of KEF X300A and Arcam rPAC
- Severity: High  · Type: missing-functionality  · Confidence: medium (the lock-up is ALSA's statement; whether FU 10 is on our playback path for these models is unverified)
- Our code: `transport/volume_hw.rs:378-385` issues GET_RANGE (UAC2) or GET_MIN/MAX/RES (UAC1, `volume_hw.rs:336-362`) on any FU found in the path, and SET_CUR during start-up. No per-device unit deny list exists: a grep for 27ac/25c4/2708/0bda:4014 in `crates/` finds nothing in the volume path.
- ALSA reference: `references/linux/sound/usb/mixer_maps.c:325-331`: `/* some (all?) SCMS USB3318 devices are affected by a firmware lock up when anything attempts to access FU 10 (control) */ { 10, NULL },` applied to KEF X300A 27ac:1000 and Arcam rPAC 25c4:0003 (`mixer_maps.c:659-666`). `mixer.c:1913-1915` (`__build_feature_ctl`): `if (check_ignored_ctl(map)) return;`. Also `mixer_maps.c:364-375` (Dell ALC4020 dock 0bda:4014: "got screwed up when zero volume is passed", FUs 16/19 skipped) and `mixer_maps.c:516-540` (Audient iD14/iD24 FU 12 "does not apply volume to all of its channels ... left main output stays at 0 dB").
- What goes wrong for the user: On KEF X300A or Arcam rPAC (both DACs), the volume probe at `Dac::open` can lock the firmware, so no sound until power-cycle. On Audient iD14/iD24, if FU 12 is the one picked, start-up attenuation and the slider act on only part of the channels (one main channel stays at 0 dB), which is again a silent failure of the start-up guarantee.
- Suggested fix: Import the `mixer_maps.c` entries whose name is NULL (skip) as an exact-ID "do not touch unit N" rule in discovery, and treat the Audient FU 12 entries as "not a master volume". The source-backed quirk table is the natural home.

### VOL-5: Exact read-back equality turns spec-permitted rounding, and RES under-reporting, into a hard failure (start-up then marks the control unusable)
- Severity: Medium  · Type: spec-nonconformance  · Confidence: medium
- Our code: `crates/usbdac-core/src/transport/volume_hw.rs:691-701` (`apply_android_usb_hardware_volume`):
  `if snapshot.raw != target_raw { ... return Err(format!("volume verification failed: wrote raw {target_raw}, the DAC reads {}", snapshot.raw)); }`
  Start-up: `volume_hw.rs:1326-1332` (`if after != targets { return Err(... "the attenuation could not be verified" ...) }`) leads to `volume_hw.rs:967-976`, which calls `install_volume_control(None)` and so produces `VOLUME_UNAVAILABLE`. Hand-back: `volume_hw.rs:1206-1209`.
- ALSA reference: `references/linux/sound/usb/mixer.c:1366-1396` (`check_volume_control_res`): "Some devices report smaller resolutions than actually reacting. They don't return errors but simply clip to the lower aligned value." ALSA probes and doubles `res` until a write reads back (`mixer.c:1442-1443`). UAC1 also tries finer resolutions with SET_RES (`mixer.c:467-476`).
- Spec: `references/usb-if/text/uac1_audio10.txt:3914-3921` §5.2.2.4.3.2: "The Volume Control honors the request to the best of its abilities. It may round the wVolume attribute value to its closest available setting. It will report this rounded setting when queried during a Get Control request."
- What goes wrong for the user: A UAC1 DAC that rounds as the spec allows, or a device whose advertised RES is finer than its real step, fails `set_fraction`/`step`/`set_db` with `Control("volume verification failed")` on most slider positions, even though the level did change. The cached state is not published on that path, so the UI goes stale. If the -40 dB start-up target is off the real lattice, the whole control is declared unusable and playback is refused by default.
- Suggested fix: Accept a read-back that lies on the lattice within one advertised step, or within a probed true resolution (do ALSA's res-doubling probe once at discovery, with a write to a *quieter* value only). Publish the read-back level as the result. For start-up, accept any read-back at or below the ceiling.

### VOL-6: The per-device volume range and dB corrections in ALSA are absent, so dB is misreported and some DACs reject the start-up step
- Severity: Medium  · Type: missing-functionality  · Confidence: high (that the corrections are absent); medium (the exact device effect)
- Our code: dB is always `raw / 256` (`crates/usbdac-core/src/volume.rs:279-281`). The only curve variants come from quirk flags (`transport/volume_hw.rs:10-18`, `playback_volume_curve`). No range override exists for the devices below, and nothing detects "MV-SILICON".
- ALSA reference:
  - `references/linux/sound/usb/mixer.c:1145-1295` (`volume_control_quirks`): ESS "Asus USB DAC" 0495:3042 `cval->min >>= 8; cval->max = 0; cval->res = 1;`. MOONDROP Quark2 3302:12db `min = -14208 /* Mute under it */`. MOONDROP JU Jiu 31b2:0111 `-10880`. Huawei CM-Q3 12d1:3a07 `-11264`. CM102-A+/102S+ 0d8c:0103 `min = -256`. UDA1321/N101 `max = -256`. MS LifeChat `res = 192`.
  - `references/linux/sound/usb/mixer_quirks.c:4777-4779, 4654-4686`: AudioQuest DragonFly 21b4:0081, FU 7, raw 0..50, with a measured dB table.
  - `mixer_quirks.c:4783-4785, 4689-4705`: MV-SILICON 0/4096/1 means linear volume.
  - `mixer_maps.c:333-362, 387-394`: dB overrides for Bose Companion 5 ("conversion factor is 16 instead of 256"), Bose Revolve+, Razer/Corsair, Sennheiser PC8, MS USB Link.
- What goes wrong for the user: DragonFly (a very common DAC) reports a range of 0 to +0.2 dB. The start-up step clamps to the minimum (`clamped_to_minimum`), the UI shows "0.1 dB" for what is really about -20 dB, and `set_db(-20)` lands at the -53 dB bottom. MV-SILICON dongles show "+16 dB" maximum, and start-up sends them to raw 0, which is silence. The ESS Asus DAC's real range is 256x narrower than advertised, so the -40 dB write (raw -10240) falls outside it, the read-back cannot match, and the control is refused, which means no playback by default. On Moondrop Quark2/JU Jiu the bottom ~25-30% of the slider is silent.
- Suggested fix: Add a small exact-ID range/curve override table (min/max/res overrides, DragonFly table curve, MV-SILICON 0/4096/1 → `LinearAmplitude`). Apply it before the start-up step and the dB mapping.

### VOL-7: Range-read and validation failures are fatal where ALSA degrades, and one bad FU aborts the whole search
- Severity: Medium  · Type: bug  · Confidence: high
- Our code:
  - UAC1 GET_RES failure propagates with `?` (`transport/volume_hw.rs:353-360`, `read_feature_unit_volume_range`).
  - `RawRange::validate` rejects `min > max` and negative RES (`volume_control.rs:49-54`).
  - Per-channel ranges that differ are refused: `"per-channel USB volume ranges differ; unified control refused"` (`volume_hw.rs:386-392`).
  - Any `Err` from one FU returns from the whole walk: `Err(error) => return Err(error),` (`volume_hw.rs:476`), unless the IGNORE_CTL_ERROR quirk is set.
- ALSA reference: `references/linux/sound/usb/mixer.c:462-465`: `if (request_get_ctl_v1(cval, UAC_GET_RES, validx, &cval->res) < 0) { cval->res = 1; return 0; }`. A GET_MIN/MAX failure returns `-EAGAIN`, and the control is kept and retried (`mixer.c:2020-2029`: `if ((ret < 0 && ret != -EAGAIN) || cval->max <= cval->min) { ... skip ...}`). A bogus dB range is repaired, not refused (`mixer.c:1470-1479`). The range is read once, from the first channel in the mask (`mixer.c:1416-1425`). A failing FU only skips that control; the other FUs are still built.
- What goes wrong for the user: A UAC1 DAC that STALLs GET_RES (ALSA's fallback exists for such devices), a device with a reversed or slightly different per-channel range, or a topology with a broken FU in front of a good one ends up with no volume route, and by default `open_stream` fails with `VOLUME_UNAVAILABLE` on hardware ALSA drives normally.
- Suggested fix: On a UAC1 GET_RES failure use RES=1. On a range failure or invalid range in one FU, log it and `continue` the walk. Accept differing per-channel ranges by intersecting them, or by using the first channel's as ALSA does.

### VOL-8: The topology walk does not traverse Processing, Extension or Effect Units (UAC1/2), or Mixer/Selector Units on full ADC3, so a FU behind them is never found
- Severity: Medium  · Type: bug  · Confidence: high (the code); medium (how many devices)
- Our code: `crates/usbdac-core/src/transport/volume_hw.rs:120-178` (`parse_audio_control_topologies`) records `sources` only for OT, FU and `Some(4 | 5)` (mixer/selector). UAC1 0x07/0x08, UAC2 0x07/0x08/0x09 hit `_ => {}`. The UAC3 branch (`volume_hw.rs:58-99`) records only IT (2), OT (3) and FU (7), so UAC3 Mixer 0x05 and Selector 0x06 (`references/linux/include/linux/usb/audio-v3.h:377-382`) are dropped. Multi-input selectors are skipped on purpose (`volume_hw.rs:170-175`). The forward walk (`volume_hw.rs:481-485`) needs every hop to be present in `sources`.
- ALSA reference: `references/linux/sound/usb/mixer.c:3202-3234` (`parse_audio_unit`) recurses through mixer, selector, feature, processing and extension units for UAC1/2/3 (effect units are skipped but do not break the walk, `3232-3234`).
- What goes wrong for the user: For IT→Processing/Extension Unit→FU→OT (up/down-mix or vendor extension units are common on C-Media/Realtek-class chips), or a full-ADC3 IT→Mixer→FU→OT, discovery returns `Ok(None)` ("no writable volume on the active USB playback topology"), and playback is refused by default.
- Suggested fix: Parse bNrInPins/baSourceID for processing and extension units (offset 6/7) and bSourceID for effect units (offset 6), and add UAC3 mixer/selector subtypes to the UAC3 branch. Consider walking backwards from the OT, as ALSA does, so a selector's inputs are visited without having to guess the active pin.

### VOL-9: No retry for UAC1 control requests (ALSA retries 10 times) and none for any SET_CUR
- Severity: Low  · Type: missing-functionality  · Confidence: medium
- Our code: `transport/volume_hw.rs:190-215` (`read_feature_unit_i16_control`) and `217-240` (`write_feature_unit_i16_control`) make one attempt each. Only the GET_CUR snapshot retries (3 times, 10 ms, `volume_hw.rs:545-602`). Range reads and start-up writes do not.
- ALSA reference: `references/linux/sound/usb/mixer.c:321-334` (`request_get_ctl_v1`: `while (timeout-- > 0) { ... if (err >= val_len) ... else if (err == -ETIMEDOUT) return err; }`, `timeout = 10`) and `mixer.c:565-575` (`snd_usb_mixer_set_ctl_value`, 10 tries for every protocol).
- What goes wrong for the user: A UAC1 device that answers the first request after enumeration or SET_INTERFACE with a STALL or short reply loses its volume at open, and so its default playback.
- Suggested fix: Retry non-timeout GET/SET failures a bounded number of times (for example 3 to 10) in the two helpers, keeping `is_device_gone` short-circuiting.

### VOL-10: Feature Unit change notifications on the AC interrupt endpoint are ignored (hardware knobs or buttons do not update state)
- Severity: Low  · Type: missing-functionality  · Confidence: high
- Our code: `transport/audio_status.rs:819-838` reacts only to registered clock/format reads and endpoint faults (`triggered_reads`, `triggered_faults`, `926-944`). A UAC2 message for a FU volume or mute (entity = FU id, CS 1/2) is dropped and the endpoint re-armed. UAC1 status words go to `uac1_status.rs`, which is likewise route-only. This is documented: `docs/sdk/controls.md:212` ("a physical knob is noticed only by `refresh()`").
- ALSA reference: `references/linux/sound/usb/mixer.c:3737-3802` (`snd_usb_mixer_interrupt_v2`: on `UAC2_CS_CUR` it invalidates the cache and calls `snd_ctl_notify`) and `3813-3832` (UAC1 `snd_usb_mixer_notify_id`).
- Spec: `references/usb-if/text/uac2_audio20.txt:7092-7097` §6.1: "It is then the responsibility of the Host to query the audio function for more detailed information about the cause of the interrupt".
- What goes wrong for the user: On a dongle with volume buttons (many IEM dongles), the app's slider and `VolumeChanged` events lag until the host polls. The limitation is already documented, so this is listed for parity only.
- Suggested fix: While a stream's status endpoint is armed, map interface notifications whose entity is the installed FU id (CS 1 or 2) to a `read_volume_state()`, which emits `VolumeChanged`.

### VOL-11: Descriptor strictness: one odd or malformed AC descriptor disables volume for the whole device
- Severity: Low  · Type: bug  · Confidence: medium
- Our code: `descriptors/audio_control_parser.rs:115-119` (UAC2 FU: `(len - 6) % 4 != 0` is an error), `183-187` (UAC1 FU: `(len - 7) % size != 0` is an error), and `volume_hw.rs:165-169` (malformed mixer/selector is an error). Each one propagates with `?` out of `parse_audio_control_topologies` (`volume_hw.rs:129-168`), even for units on capture paths.
- ALSA reference: `references/linux/sound/usb/validate.c:191-211` only requires `bLength >= header + one control + iFeature`. Channels use integer division (`mixer.c:2232-2238`), and an invalid unit is skipped, not fatal (`mixer.c:3197-3200`: `return 0; /* skip invalid unit */`).
- What goes wrong for the user: A device with a padded or truncated FU (for example a UAC1 FU missing its iFeature byte with bControlSize=2), or a broken capture-side unit, gets no volume, and so no default playback.
- Suggested fix: Accept lengths at or above the minimum (truncate to whole control words), and skip invalid units instead of failing the whole topology.

### VOL-12: A GET_CUR outside the advertised RANGE (or in a gap between subranges) makes the control unusable
- Severity: Low  · Type: bug  · Confidence: medium
- Our code: `crates/usbdac-core/src/volume_control.rs:439-447` (`read_hardware_volume_snapshot`: `return Err("USB volume readback is out of range")`). At adopt, `volume_hw.rs:984-1004` turns that into `install_volume_control(None)`. Start-up writes nothing when CUR is already below the ceiling, so a below-MIN CUR (not 0x8000) is never repaired.
- ALSA reference: `references/linux/sound/usb/mixer.c:257-267` (`get_relative_value` clamps: `if (val < cval->min) return 0; else if (val >= cval->max) return ...`).
- What goes wrong for the user: A device that boots with CUR slightly below MIN (for example a firmware default of -32767 with MIN -32512), or between two subranges, gets no volume, and playback is refused by default.
- Suggested fix: Clamp or snap an out-of-range CUR at or below MIN to "quietest" for reporting (it is already at least as quiet as the ceiling). Reject only CUR above MAX, or write the ceiling once in that case.

### VOL-13 (Info): Sticky-GET_CUR devices fail verification instead of being served from a cache
- Severity: Info  · Type: parity note  · Confidence: high
- Documented intentional deviation: `docs/sdk/source-backed-quirks.md:53` (`MIXER_GET_CUR_OK` row). ALSA: `references/linux/sound/usb/mixer.c:1316-1364` (`check_sticky_volume_control`). The reasoning (no cache-based claims) is consistent. The consequence worth recording is that, through VOL-5's path (`volume_hw.rs:1326-1332`, then `967-976`), such devices (ALSA mentions "some wireless headphones") end up `VOLUME_UNAVAILABLE`, so they play only with `requireHardwareVolume = false`, at whatever level they hold. That is the safe failure.

---

## Verified correct

- wValue = CS<<8 | CN and wIndex = entity<<8 | interface, with class/interface recipient: IN 0xA1, OUT 0x21 (`transport/volume_hw.rs:198-200, 225-227, 250-252, 310-312`). These match `mixer.c:324-327, 566-570, 416-418`. Constants: MUTE 0x0100, VOLUME 0x0200, SET_CUR 0x01, RANGE 0x02, UAC1 GET_MIN/MAX/RES 0x82/0x83/0x84 (`transport/mod.rs:88-109`).
- UAC1 GET_CUR 0x81 vs UAC2/3 CUR 0x01 (`volume_control.rs:13-18`, matching `mixer.c:404-410`). Volume is 2 bytes and mute 1 byte (`volume_hw.rs:201, 253`, matching `mixer.c:282-295, 313`).
- bmaControls: UAC1 one bit per control (mute bit 0, volume bit 1). UAC2/3 two bits per control, with only 0b11 treated as writable (`volume_control.rs:20-26`, matching `mixer.c:2283-2349`). FU control-word counts: UAC1 `data[6..len-1]` in `bControlSize` chunks, UAC2 `(len-6)/4`, UAC3 `(len-7)/4` with a trailing wFeatureDescrStr (`audio_control_parser.rs:120-124, 189-196`; `descriptors/uac3.rs:404-423`), matching `mixer.c:2231-2246`.
- UAC2/3 RANGE layout: wNumSubRanges, then signed 16-bit triplets, with all subranges honoured (ALSA uses only the first, `mixer.c:499-506`). The RANGE is fetched as count first, then exactly `2+6n` bytes (`volume_control.rs:101-123`, `volume_hw.rs:307-334`). The spec's single-value subrange with RES=0 is handled by `resolution.max(1)` (`volume_control.rs:60, 74, 84`; spec `uac2_audio20.txt:4848-4850`), matching `mixer.c:1429-1430`.
- A range with min == max is skipped (`volume_hw.rs:394-397`), matching `mixer.c:2023`.
- CUR 0x8000 is read as silence (-inf), MIN 0x8000 stays -128 dB (`volume.rs:258-281`, `volume_control.rs:1268-1277`), and read-back accepts the 0x8000 silence code (`volume_control.rs:441-444`). Spec: `uac2_audio20.txt:5585-5586`, `uac1_audio10.txt:3916-3918`.
- Start-up protection: every channel is lowered to min(level, floor(-40 dB on the lattice)), never raised, with a CUR of 0x8000 left alone. Read-back verification runs before any stream, and the control is refused on failure (`volume_control.rs:209-239`, `volume_hw.rs:929-977, 1289-1357`, ordering at `stream_open.rs:409-430`). This is stricter than ALSA, which only writes MIN when GET_CUR fails (`mixer.c:1298-1314`).
- Multi-channel write rollback on partial failure (`volume_hw.rs:661-689`), route generation fencing (`volume_hw.rs:662-668, 840-844, 866-882`), and original-level record and hand-back per device/route (`volume_control.rs:325-411`, `volume_hw.rs:1071-1211`).
- Mute: master only, 1-byte bool, read-back checked, and failure of the optional mute does not disable volume (`volume_hw.rs:398-402, 834-862`; `volume_control.rs:423-460`).
- UAC3 BADD: FU ID2, master mute (0x3), and per-channel volume (0xC) for 1 or 2 channels, terminal 1 (`transport/adc3.rs:4598-4630`). This matches `uac3_badd30.txt:994-1021` (§6.2.2.9) and the §7.1.2.3 Set/Get requirement (`uac3_badd30.txt:1399-1403`).
- MIXER_PLAYBACK_MIN_MUTE and MIXER_PLAYBACK_LINEAR_VOL keep the raw lattice, and the start-up ceiling rounds down on it (`volume_control.rs:1240-1318`), matching `mixer_quirks.c:4787-4808, 4753-4770`.
- The CTL_MSG_DELAY quirks are applied after every class control transfer (`transport/usbfs.rs:401-417`).
- The async volume worker is bounded FIFO (32), keeps order, and dropping a handle does not cancel an accepted write (`async_volume.rs:12-81`).
