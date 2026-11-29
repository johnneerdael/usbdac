# VOL: second grounding pass (Feature Unit volume / mute)

Checkout: `review-wt` at `03ca642`. Read end to end: `transport/volume_route.rs` (whole), `transport/volume_hw.rs` (whole), `volume_control.rs` (whole), `volume.rs`, `async_volume.rs`, `quirk/mixer_units.rs`, `transport/adc3.rs:4585-4632` (BADD topology), `transport/stream_open.rs:580-611` (caller), `transport/api.rs:612-617, 700-830` (route signature, capabilities, idle discovery), `dac.rs:700-840` (reconfigure route check), `crates/usbdac-jni/src/json.rs` volume encoders, `android/usbdac/.../DacVolume.kt`, `DacSession.kt:100-131`, `controls/DacVolumeProvider.kt`. Base code compared with `git show 3025f25:...`. ALSA: `mixer.c` 125-151, 1140-1300, 1601-1641, 2221-2353, 3183-3241, 3280-3520; `mixer_maps.c` 40-400, 540-820; `mixer_quirks.c` 1815-1870, 4490-4502, 4650-4830; `quirks.c` 802-811, 1750-1765.

Not re-reported: VOL-10 (no FU interrupt handling, still Low and documented), VOL-11/12, the VOL-5 louder-direction ruling (15), the VOL-6 tiers (14), selectors passing all inputs (16), unit-free line/digital outputs (17), the PDP Riffmaster non-port (documented in `docs/sdk/source-backed-quirks.md:111`).

---

### VOL2-1: A failed SET on the second channel of a one-unit route is no longer rolled back, and the split it leaves blocks the next stream
- Medium · regression · Confidence: high (code path), medium (how often a second-channel SET fails)
- Our code: `crates/usbdac-core/src/transport/volume_hw.rs:814-824` (`apply_android_usb_hardware_volume`):
  ```rust
  if let Err(error) = write_feature_unit_i16_control(device, unit.interface_number, unit.feature_unit_id, channel, UAC2_FEATURE_UNIT_VOLUME_CONTROL, target) {
      if !multi {
          return Err(error);
      }
  ```
  The rollback (`stop_route_write`, `volume_hw.rs:916-952`) and the honest publish (`honest_route_state`, `664-706`) only run for routes with more than one unit. A one-unit, per-channel route (no master volume: every PCM2702 after VOL-1, BADD FU2, many UAC2 DACs) returns straight away. The channels already written stay at the new level and nothing is published or forgotten, so `cached_volume_state()` keeps the old, quieter level. The same holds for the one-unit read-back mismatch (`884-888`).
  Follow-on: `read_hardware_volume_snapshot` refuses split channels (`volume_control.rs:522-526`, `"USB volume readback channels disagree"`).
  - `step_volume` reads that snapshot first (`volume_hw.rs:1092-1093`), so the volume keys (`DacVolumeProvider.onAdjustVolume` calls `volume.step`) fail on every press.
  - At the next stream open, `adopt_volume_control` reads the same snapshot (`volume_hw.rs:1411-1431`). The start-up step is not pending for that route (`startup_volume_pending`, `1655-1662`), so nothing brings the channels back together. The snapshot fails, `install_volume_control(None)` runs, and `ensure_volume_if_required` refuses the stream with `VOLUME_UNAVAILABLE` (`stream_open.rs:605-611`).
  - Every later open in the session fails the same way. `set_fraction` cannot repair it either: once the route is gone, `volume_route()` fails (`volume_hw.rs:954-965`). Only closing and reopening the DAC, which reruns the start-up step and `single_level`, recovers.
- Base (`git show 3025f25:crates/usbdac-core/src/transport/volume_hw.rs`, lines 669-687): every channel already written was put back:
  `for (&channel, &raw) in control.volume_channels[..=index].iter().zip(&previous) { let _ = write_feature_unit_i16_control(...raw); } return Err(error);`
- Documented contract the code now breaks: `crates/usbdac-core/src/volume.rs:77-78` ("a failed multi-channel write restores the channels already written"), `docs/API.md:1017` ("A one-unit route behaves as before"), `docs/API.md:1043-1044`, `docs/sdk/decisions-volume.md:41`.
- ALSA reference: none applies. ALSA has no rollback (`references/linux/sound/usb/mixer.c:1611-1631`, `mixer_ctl_feature_put`, returns on the first failing channel), but it also never refuses playback because channels are split.
- Introduced by: `093c3e2` ("roll back only raises"). That commit swapped the old `undo` closure for `stop_route_write` on multi-unit routes only. Its message says "The single-unit transfer transcript test still passes unchanged", but no test covers a partial per-channel failure on one unit (`transport/tests.rs` has only the two-unit cases at 4238 and 4281).
- What goes wrong for the user:
  1. A volume-up whose right-channel SET STALLs or times out leaves the left channel at the requested, louder level.
  2. The app keeps showing the old level.
  3. The hardware volume keys stop working.
  4. The next track that opens a stream fails with `VOLUME_UNAVAILABLE` until the DAC is closed and reopened.
- Suggested fix: route the one-unit failure paths through the same direction-aware logic. On a raise, write back the channels already raised. Then either publish the honest per-channel maximum or forget the cache. Separately, let `adopt_volume_control` bring split channels down to their quietest with `single_level`, as the start-up step does, instead of dropping the route. Add a fake-DAC test: a one-unit stereo raise whose second SET STALLs.

### VOL2-2: Plantronics GameCom 780 FU 9 is missing from the "do not touch" rules; ALSA fixes its level because other values are "too loud or silent"
- High · missing-functionality (hearing safety) · Confidence: medium (ALSA's statement; the exact values that are loud are unknown)
- Our code: `crates/usbdac-core/src/quirk/mixer_units.rs:59-80` (`FEATURE_UNIT_RULES`) lists KEF/Arcam FU 10, Dell 4/16/19 and Audient FU 12, but has no `0x047f:0xc010` row. The comment at `mixer_units.rs:56-58` says only "Rename-only rows ..., dB-map rows (VOL-6) and capture-only units are not here". FU 9 is none of those. No other code mentions the device: a grep for `047f`/`c010`/`gamecon` in `crates/` finds only the vendor-wide row `quirk/source.rs:2049-2056`, which is `reference_only: true` and carries no volume flag. So `walk_volume_paths` (`transport/volume_route.rs:516-538`) offers FU 9 to `take`. Discovery reads its RANGE. The start-up step writes the -40 dB ceiling (`transport/volume_hw.rs:1378-1393`, `1911-1938`) and verifies it by read-back, and every slider write lands on it.
- ALSA reference:
  - `references/linux/sound/usb/mixer_maps.c:319-322`: `/* Plantronics Gamecom 780 has a broken volume control, better to disable it */ ... { 9, NULL }, /* FU, speaker out */`, applied at `mixer_maps.c:578-581` (`USB_ID(0x047f, 0xc010)`). This is a `check_ignored_ctl` entry (`mixer.c:133-139`), so no control is built.
  - `references/linux/sound/usb/quirks.c:802-811` (`snd_usb_gamecon780_boot_quirk`): `/* set the initial volume and don't change; other values are either too loud or silent due to firmware bug (bko#65251) */ u8 buf[2] = { 0x74, 0xe3 }; ... UAC_SET_CUR, ... UAC_FU_VOLUME << 8, 9 << 8, buf, 2);`, called from `quirks.c:1757-1758`.
- What goes wrong for the user: on this gaming headset, the start-up "attenuation" to -40 dB and every slider position the library writes are, per ALSA, values that are either too loud or silent. The read-back still matches, so `StartupVolumeReport.attenuated` is true while the headset may be loud. This is the same failure class as VOL-1 (a control that takes the write but does not act on it as reported), with the added risk of excessive level in a headset.
- Suggested fix: add `entry(0x047f, 0xc010, 9, DoNotTouch, 321)`.
  - With that row, the walk passes FU 9 through. A unit-free headset path then makes the route a refused listener route, so the device is `VOLUME_UNAVAILABLE` by default, the safe direction.
  - For hosts that opt out with `requireHardwareVolume = false`, also port the boot write: SET_CUR on FU 9, master channel, raw `0xe374` (-28.55 dB), sent once at open. The device then plays at ALSA's fixed level, not at whatever the firmware holds.

### VOL2-3: Start-up alignment refuses a safe multi-unit state for good, although the loudest-unit report would already make it honest
- Low · bug · Confidence: high (code), low (prevalence: needs a multi-unit route whose units have different minima)
- Our code: `crates/usbdac-core/src/transport/volume_hw.rs:1746-1759` (`align_route_units`):
  ```rust
  if primary.curve().db(primary_now, &primary.ranges) < floor {
      return Err(format!("feature unit {} is below the minimum of another unit of the route; one level would need raising it", ...));
  ```
  `adopt_volume_control` then installs no route (`1394-1403`). `set_startup_volume` runs only on success (`1392`), so `startup_volume_pending` (`1655-1662`) stays true. Every later stream open and every reopen repeats the same refusal. The library never moves the primary, so the state never changes.
- Documented as intended in `docs/API.md:994-995` ("A primary below another unit's minimum could only be made honest by raising it, so such a route is not offered"). The premise does not hold for the code as it stands. The published level of a multi-unit route is the loudest unit's (`refresh_route_snapshot`, `volume_hw.rs:620-633`; `honest_route_state`, `664-706`). So bringing each other unit down to `min(its level, its minimum)` and reporting the loudest unit is honest, and nothing is raised. The control paths already handle units that are out of step: the bottom-of-control keep-quieter rule (`1025-1041`) and the multi-unit step down (`1129-1143`).
- ALSA reference: none (ALSA has no start-up step).
- What goes wrong for the user: take a fan-out DAC whose primary unit is, at connect, below another unit's minimum. For example, the primary is at -100 dB (set low by another host) and a second unit has a minimum of -60 dB. That state is quiet and safe, yet the DAC gets `VOLUME_UNAVAILABLE` by default, so it gets no sound on every open until another driver raises the primary.
- Suggested fix: in that case, lower every other unit to `follow_db(primary_db)`, which is clamped to its minimum. Accept the route, with the loudest unit as the reported level, and drop the error.

### VOL2-4: The Kotlin `DacVolume` freezes range, mute and start-up report at open, while routes now change per stream
- Low · missing-functionality · Confidence: medium
- Our code: `android/usbdac/src/main/kotlin/dev/usbdac/DacSession.kt:119-130` builds `DacVolume` once, from the route the idle discovery found (`range`, `hasMute = capabilities.hasMute`, `startup`). It is `null` when that discovery found none. On the Rust side the route is replaced per stream (`transport/stream_open.rs:591-601`, then `refresh_stream_volume_control`). A multi-unit route's mute exists only when every unit has one (`transport/volume_route.rs:744-746`). Its range floor is the highest minimum of its units (`volume_hw.rs:984-998`, `volume_route.rs:782-788`).
- What goes wrong for the user: after a stream picks another unit set, the panel can offer mute where `setMute` now fails (`VolumeWriteFailed`). The slider's `range` and `startup` describe a route that is no longer installed. Where the idle discovery fails but the stream's own discovery succeeds, the session has no `DacVolume` at all. One example is two UAC2 AudioControl interfaces, which the idle discovery cannot tell apart because it passes `clock_interface: None` (`volume_hw.rs:1456-1463`, `476-492`). The stream then plays at the -40 dB start-up level with no slider. The doc at `DacSession.kt:102-105` says such a session cannot stream at all, which is not always true.
- Suggested fix: re-read the volume range, `has_mute` and the start-up report after each `openStream`, and expose them as state, or create `DacVolume` lazily. Alternatively, document that the handle follows the route found at open.

### VOL2-5 (Info): The reason given for not porting the M-Audio Fast Track C400/C600 range override is inaccurate
- Info · parity note · Confidence: high on the discrepancy, low on user impact
- Our docs: `docs/sdk/source-backed-quirks.md:111` says "Not ported: the M-Audio Fast Track rows (effect controls, not the playback volume)".
- ALSA reference: `references/linux/sound/usb/mixer.c:1185-1190` (`volume_control_quirks`, `USB_ID(0x0763, 0x2030/0x2031)`): `if ((strstr(kctl->id.name, "Playback Volume") != NULL) || (strstr(kctl->id.name, "Effect Send") != NULL)) { cval->min = 0xb5fb; cval->max = 0xfcfe; cval->res = 0x0073; }`. The C400/C600 rows also rewrite every "Playback Volume" control: -74 dB to -3 dB, in steps of 115/256 dB. These are class-compliant devices (`implicit.c:51-52`).
- Suggested fix: either port the row as a `SourceBacked` range correction next to the other `volume_control_quirks` rows, or correct the stated reason.

---

## Verified correct

- **Pass-through units:**
  - Descriptor offsets (`transport/volume_route.rs:246-261`, `267-290`) match the spec layouts and ALSA:
    - Mixer and Selector: bNrInPins at 4.
    - UAC1/2/3 Processing and Extension: bNrInPins at 6.
    - UAC2/3 Effect: bSourceID at 6.
  - The UAC3 subtypes match `references/linux/include/linux/usb/audio-v3.h:376-386`.
  - A descriptor too short for its pins adds no edge, as ALSA's "skip invalid unit" does (`mixer.c:3197-3200`). ALSA does not walk Sample Rate Converters either (`mixer.c:3236-3240`).
- **DoNotTouch and NotMasterVolume rows** are checked before `take` in both the descriptor walk and the probing walk, so the unit gets no request at all (`volume_route.rs:516-529`, `649-659`). ALSA's `check_ignored_ctl` does the same (`mixer.c:133-139`).
- **PCM2702 and TP6911 rules:**
  - `mixer_units.rs:111-141` matches `mixer.c:2265-2279` (master volume bit 1 cleared; channels set to 0).
  - They are applied to every Feature Unit of the device under every policy (`volume_route.rs:671-676`).
  - `build_hardware_volume_control_from_feature_unit` takes the mute bit from the rule-adjusted master word (`volume_hw.rs:241-281`).
- **Merges:**
  - Merge de-duplication removes only units that another chosen unit covers on every path, and `conflict` flags two chosen units in series (`volume_route.rs:545-572`).
  - The bare-path checks refuse a listener output, or a merge into an output a chosen unit feeds (`591-617`).
  - The listener set is 0x0300-0x04FF, 0x0500, 0x0502 and 0x0503 (`398-406`), as F2 states.
- **Structural vs transient:**
  - A descriptor conflict yields `unit_set: None` (`volume_hw.rs:373`, `428-433`).
  - A probing failure carries the descriptor set only when the descriptors accept the route (`389-392`, `413-420`).
  - `settle_discovered_volume_route` keeps the installed route only on an equal set (`volume_hw.rs:1324-1343`).
- **VOL-7:**
  - The UAC1 GET_RES fallback to 1 keeps a gone device fatal (`volume_hw.rs:183-190`, `mixer.c:462-465`).
  - Differing channel ranges are intersected (`205-224`).
  - A failed unit is passed over, and `uncovered` refuses a branch left with no unit (`volume_route.rs:558-565`).
- **Multi-unit writes:**
  - Rollback restores only channels that were being raised (`volume_hw.rs:926-946`).
  - The published level is the loudest unit's: from a fresh read, or from what the library last knew, counting a write that may have landed at the louder of its two possible values (`664-706`, `825-842`).
  - A step down never raises (`1124-1143`), and the bottom of the control keeps quieter units where they are (`1025-1041`).
- **Mute:**
  - Muting several units reads nothing first; an unmute is rolled back on failure (`volume_hw.rs:1164-1198`).
  - F1 forgets the cache after a failed one-unit unmute (`1231-1233`).
  - A failed read-back after successful SETs is handled (`1242-1249`).
- **Start-up:**
  - Originals are recorded for every unit before any write (`volume_hw.rs:1360-1374`).
  - The start-up step runs before the first snapshot and before `ensure_volume_if_required` (`1378-1405`; `stream_open.rs:591-611`).
  - `apply_startup_volume` only lowers, keeps 0x8000 as it is, and verifies with the quieter-only VOL-5 tolerance (`volume_hw.rs:1911-1955`, `volume_control.rs:221-250`).
- **R3:** originals are kept per (interface, unit, channel); a re-adoption records only the new channels, and each channel is restored once (`volume_control.rs:419-487`, `volume_hw.rs:564-578`).
- **VOL-6:**
  - The tier gate is in `volume_hw.rs:324-335`.
  - `never_quieter_than_raw` checks both ends of an affine map (`mixer_units.rs:419-424`).
  - The DragonFly table matches `mixer_quirks.c:4661-4671`.
  - The MV-SILICON 0/4096/1 condition and its MIN_MUTE exception match `mixer_quirks.c:4691-4699`.
  - The `volume_control_quirks` row values match `mixer.c:1213-1294`.
- **BADD:** FU 2 has a master mute (0x3) and a per-channel volume (0xC) for 1-2 channels (`transport/adc3.rs:4599-4630`). This matches `references/usb-if/text/uac3_badd30.txt:993-999` (§6.2.2.9) and `mixer.c:3492-3499`. FU 2 sits after Mixer ID8 in the BAIOF topology (`uac3_badd30.txt:651-656`), so it also covers the sidetone.
- **Request encoding** is unchanged from the verified first pass:
  - wValue = CS<<8 | CN and wIndex = unit<<8 | interface (`volume_hw.rs:28-30`, `55-57`).
  - UAC2/3 RANGE is read as the count, then exactly 2+6n bytes (`137-165`).
  - UAC1 uses GET_MIN/MAX/RES (`166-190`).
- **Reconfiguration:** the route-signature check compares the installed route. `install_volume_control` keeps the old object for a `same_route` match (`volume_hw.rs:1267-1283`), so a channel-count-only change does not spuriously fail a reconfigure (`dac.rs:722, 765, 832`).
- **JNI and async:** the JNI JSON encodes -inf as `"-Infinity"` for the level, range and start-up report (`crates/usbdac-jni/src/json.rs:131-165`). The async worker is unchanged: bounded at 32, FIFO, and it does not cancel an accepted write (`async_volume.rs:22-61`).
