# CAP: capture, duplex, UAC3/ADC3/BADD, routing and vendor paths

Scope: crates/usbdac-core/src/capture.rs, transport/capture_stream.rs, transport/capture_rate.rs, transport/duplex.rs, transport/adc3.rs, descriptors/uac3.rs, transport/routing_hw.rs, routing.rs, transport/uac2_live_alternate.rs (+ alternate_controls.rs), scarlett*.rs, pioneer.rs, plus the callers named below (output.rs, stream_open.rs, clock.rs, implicit.rs, volume_hw.rs, vendor_pcm.rs).
Reference: ALSA mainline 7cd8495c0f16 under references/linux, USB-IF text under references/usb-if/text.

The UAC3/ADC3 findings (CAP-U*) and the vendor findings (CAP-V*) come from two scoped sub-reviews. I re-read the code for CAP-U1 myself.

---

### CAP-1: UAC1 capture and UAC1 duplex need a working endpoint GET_CUR. Webcams and headsets that ALSA flags GET_SAMPLE_RATE, or that cannot read back the rate, cannot record at all
- Severity: High · Type: bug · Confidence: high
- Our code:
  - `crates/usbdac-core/src/transport/capture_stream.rs:1622-1640` (`configure_capture_endpoint_guarded`, UAC1 branch). A SET_CUR error is tolerated, but the rate must then be read back and match exactly:
    ```rust
    // A read-only endpoint may stall SET_CUR. Its active rate still
    // needs an exact positive readback before capture can proceed.
    let reported = match get_uac1_sampling_frequency(..) { Ok(r) => Some(r), Err(Error::DeviceLost) => .., Err(_) => None };
    if rate == 0 || reported != Some(rate) { return Err(Error::ClockUnverified { .. }); }
    ```
    The check runs whenever the CS endpoint sets bit 0, including on single-rate alternates where reading the rate back proves nothing.
  - `crates/usbdac-core/src/transport/clock.rs:807-809` (`get_uac1_sampling_frequency`). With the source-backed `GET_SAMPLE_RATE` quirk the readback is skipped and returns an error: `if settings().has(crate::Quirk::SkipSampleRateReadback) { return Err("frequency GET_CUR omitted ...") }`. On those devices capture therefore always fails with `ClockUnverified`.
  - `crates/usbdac-core/src/transport/duplex.rs:621-624` (`Attachment::configure_uac1`). Before any write, duplex needs a positive GET_CUR of the original rate on both endpoints: `let original = get_uac1_sampling_frequency(&claimed.handle, interface, address).or_control()?;`. Lines 744-770 then need an exact final readback.
  - Playback does not apply this rule. `transport/stream_open.rs:1299-1306` and `settings.rs:112-132` (`allow_unusable_clock_readback`) admit an "unverified tier" when SET succeeded and the readback is unusable, explicitly including `is_uac1 && self.has(Quirk::SkipSampleRateReadback)`. Capture has no such tier.
- ALSA reference: `references/linux/sound/usb/clock.c:495-525` (`set_sample_rate_v1`):
  ```c
  if (chip->quirk_flags & QUIRK_FLAG_GET_SAMPLE_RATE) return 0;
  ...
  if (err < 0) { ...; chip->sample_rate_read_error++; return 0; /* some devices don't support reading */ }
  if (!crate) { ...; return 0; }
  if (crate != rate) { dev_warn(...); }   // continue processing
  return 0;
  ```
  The GET_CUR is advisory: a failed read, a zero reply or a mismatch never blocks the stream. The quirk table lists capture devices for this flag, for example `quirks.c:2503-2504` (HP 320 FHD Webcam), `:2509-2510` (Creative Live Cam), `:2511-2512` (MS USB Link headset), `:2534-2535` (Logitech ConferenceCam Connect) and `:2538-2539` (Logitech HD Pro Webcam C920).
- Spec: `references/usb-if/text/uac1_audio10.txt:5041-5045` (§5.2.3.2.3.1): "The Sampling Frequency Control can support all possible Control attributes (CUR, MIN, MAX, and RES)". Support is permissive ("can"), so a readable CUR is not guaranteed, which is consistent with ALSA treating the read as advisory.
- What goes wrong for the user: the microphone on a Logitech C920, HP 320 webcam, ConferenceCam or MS/Plantronics-class UAC1 headset fails to open with `ClockUnverified`. The same happens on any UAC1 mic whose endpoint GET_CUR stalls. In duplex, the same headset cannot do call-style simultaneous playback and capture. Linux records normally on all of these.
- Suggested fix: give capture and UAC1 duplex the same unverified tier playback already has: SET acknowledged, readback unusable or quirk-suppressed, PCM, so admit it as "rate unverified". Only refuse on a positive mismatching readback. Drop the "original GET_CUR required" precondition in `configure_uac1` when the readback is unusable, and restore to the target instead.

### CAP-2: An adaptive capture endpoint without a sync OUT pipe is never offered as a capture candidate. ALSA streams it
- Severity: Medium · Type: missing-functionality · Confidence: high on the divergence, medium on how many devices are affected
- Our code: `crates/usbdac-core/src/transport/capture_stream.rs:418-427` (`standard_capture_feedforward`):
  ```rust
  if !matches!(interface.protocol, 0 | 0x20) || (ep[3] >> 2) & 3 != 2 { return Ok(None); }
  ...
  if interface.declared_endpoints != 2 {
      return Err("adaptive capture requires exactly two declared endpoints".into());
  }
  ```
  Callers drop the alternate on that error: `claimable_capture_input` at `:459-461` returns false (so the interface is not even claimable for capture), and `capture_candidates` at `:511-513` does `let Ok(timing) = ... else { continue; }`.
- ALSA reference: `references/linux/sound/usb/pcm.c:356-364` (`snd_usb_audioformat_set_sync_ep`):
  ```c
  if (fmt->ep_idx > 0 || altsd->bNumEndpoints < 2)
      return 0;
  ```
  A single-endpoint adaptive IN streams with no sync endpoint at the device's own cadence. ALSA returns `-EINVAL` only when a second endpoint exists and is not a valid sync pipe (`pcm.c:378-390`).
- Spec: `references/usb-if/text/uac1_audio10.txt:1458-1459` (§3.7.2.2): "An adaptive audio source IN endpoint is accompanied by an associated isochronous synch OUT endpoint". These devices are therefore non-compliant, but Linux tolerates them.
- What goes wrong for the user: a UAC1 or UAC2 microphone or interface that labels its IN endpoint Adaptive (bmAttributes 0x09) without a feedforward pipe shows no capture route. Opening capture fails as unsupported, even though the device records under Linux.
- Suggested fix: when `declared_endpoints == 1`, treat an adaptive IN like a synchronous or asynchronous source: no feedforward, device-paced, rate set through the normal SET_CUR path. Keep the strict pairing only when a second endpoint is present.

### CAP-3: On host-paced UAC1 capture, one bad packet discards at least 100 ms of audio
- Severity: Medium · Type: bug · Confidence: high on the mechanism. The affected device class is narrow: a multi-rate adaptive UAC1 IN with a sync OUT pipe and no SR control.
- Our code: `crates/usbdac-core/src/transport/capture_rate.rs:173-181` and `:186, :211-212` (`CaptureRateProof::observe_packets`):
  ```rust
  if packets.iter().any(|packet| !packet.succeeded || ... || packet.actual_bytes % stride != 0) {
      self.suppress();          // frames = 0, elapsed = 0, qualified = false
      return Ok(false);
  }
  let publish = self.qualified;
  ...
  // The qualifying window itself must never enter the capture buffer.
  Ok(publish)
  ```
  `run_capture` (`transport/capture_stream.rs:3421-3436, 3458-3468`) and `duplex::InputPool::pump` (`transport/duplex.rs:1704-1722`) discard every URB the proof does not admit. A single packet with an error status anywhere in a URB (an xHCI missed-service `-EXDEV`, or a CRC error) clears `qualified`. Capture stays muted until a full new 100 ms window (`WINDOW_US`, `:7`) completes, and that window is also thrown away.
- ALSA reference: `references/linux/sound/usb/pcm.c:1335-1339` (`retire_capture_urb`). A packet status error is only logged (`dev_dbg_ratelimited(... "frame %d active: %d\n" ...)`) and its `actual_length` bytes are still copied. ALSA has no rate proof that can mute capture.
- What goes wrong for the user: the device described above produces a gap of about 100-110 ms every time the bus drops or corrupts a single packet. That is an audible dropout on Android hosts under load, where ALSA would lose at most one packet's worth.
- Suggested fix: count failed packets as elapsed service time with zero frames, or exclude them from the window without resetting it. Keep `qualified` unless the measured rate itself is off. Reserve `suppress()` for geometry changes.

### CAP-4: A packet with an error status, or one that is not a whole number of frames, is dropped entirely. ALSA keeps the data and truncates to whole frames
- Severity: Low · Type: bug (robustness) · Confidence: high
- Our code:
  - `crates/usbdac-core/src/capture.rs:320-324` (`CaptureStats::record_completion`) classifies `!packet.succeeded` as failed and `packet.actual_bytes % frame_bytes != 0` as malformed. `:540-546` (`CaptureBuffer::ingest_completion`) then pushes only packets that are `packet.succeeded && ... && packet.actual_bytes % frame_bytes == 0`.
  - Duplex does the same at `crates/usbdac-core/src/transport/duplex.rs:1090-1094` (`Attachment::ingest`).
  - `transport/capture_stream.rs:2482`: `succeeded: source.status == LIBUSB_TRANSFER_COMPLETED`.
- ALSA reference: `references/linux/sound/usb/pcm.c:1335-1373` (`retire_capture_urb`):
  ```c
  if (urb->iso_frame_desc[i].status) dev_dbg_ratelimited(...);   // no continue
  bytes = urb->iso_frame_desc[i].actual_length;
  ...
  frames = bytes / stride;
  if (!subs->txfr_quirk) bytes = frames * stride;                // truncate partial frame
  ```
- What goes wrong for the user: a device that occasionally sends a packet with a trailing partial frame, or an HCD that flags a packet but still delivers its bytes, loses the whole packet (about 1 ms or 125 µs) instead of a sub-frame tail. The result is extra clicks and a capture position that slips against the device clock. The `ALIGN_TRANSFER` (txfr_quirk) behaviour is documented as unsupported in `quirk/source.rs:56` and is not re-reported here.
- Suggested fix: for a successful packet whose length is not frame-aligned, push `actual_bytes / frame_bytes` whole frames and count the remainder as malformed bytes. Optionally deliver the bytes of status-error packets when `actual_length` is non-zero and frame-aligned, as ALSA does.

### CAP-5: Capture descriptor parsing is stricter than ALSA and silently drops whole capture alternates
- Severity: Low · Type: bug (robustness) · Confidence: medium (each check is clear; how often devices violate them is unknown)
- Our code: `crates/usbdac-core/src/transport/capture_stream.rs` (`capture_format`):
  - `:270-281`: needs exactly one Output Terminal with ID bTerminalLink and `wTerminalType == 0x0101` (`d[4..6] == [1, 1]`).
  - `:293`: UAC1 `general.len() != 7` is rejected. `:301` and `:311` need Type I bLength to be exactly 14, or exactly `8 + 3*n`.
  - `:330`: UAC2 `general.len() != 16 || ... || pcm.len() != 6` is rejected.
  - `:337-341`: `ChannelMap::uac2(bNrChannels, bmChannelConfig).ok()?`, which `capture.rs:85-88, 120-121` rejects when more mask bits are set than there are channels, when reserved bits 27-30 are set, or when bit 31 is combined with others. The UAC1 path falls back to an unlabelled map (`:317-321`); the UAC2 path does not.
- ALSA reference: `references/linux/sound/usb/stream.c:744-818` (`snd_usb_get_audioformat_uac12`). Only minimum lengths are checked (`as->bLength < sizeof(*as)`, `fmt->bLength < 8` / `< 6`). For UAC1 the terminal lookup is optional, and for UAC2 any Input or Output Terminal with that ID is accepted (`:789-805`). `stream.c:303-321` (`convert_chmap`) stops after `channels` labels and fills `SNDRV_CHMAP_UNKNOWN`, never failing.
- Spec: these are descriptor-correctness rules (uac2_audio20.txt Table 4-27 / 4-28). The devices that break them are non-compliant.
- What goes wrong for the user: a mic or interface with padded class descriptors or a sloppy bmChannelConfig, for example a mono UAC2 mic advertising FL|FR, shows no capture route on Android, while Linux records from it.
- Suggested fix: use minimum-length checks, and for UAC2 accept any IT or OT with that ID. Replace a channel mask ALSA would tolerate with labels for the first `channels` set bits and `Unspecified` for the rest, as `uac1(channels, 0)` already does on the UAC1 path.

### CAP-6: The UAC1 capture Sampling Frequency control is only looked for after the data endpoint
- Severity: Low · Type: bug (robustness) · Confidence: medium
- Our code: `crates/usbdac-core/src/transport/capture_stream.rs:521-526` (`capture_candidates`):
  ```rust
  let sampling_control = interface.descriptors[index + 1..].iter().take_while(|d| d[1] != 5)
      .find(|d| d.len() >= 7 && d[1] == 0x25 && d[2] == 1).is_some_and(|d| d[3] & 1 != 0);
  ```
  `uac1_capture_sampling_control` (`:695-728`) scans the same scoped bytes and returns `Err` when no CS endpoint is found. The filter at `:552-558` and the activation at `:1594-1599` then refuse multi-rate alternates.
- ALSA reference: `references/linux/sound/usb/stream.c:595-607` (`parse_uac_endpoint_attributes`): "Creamware Noah has this descriptor after the 2nd endpoint"; "Some devices have it directly *before* the standard endpoint". It falls back to searching the whole interface extra.
- What goes wrong for the user: a multi-rate UAC1 capture device whose CS endpoint descriptor is misplaced gets no capture candidate, so recording is unavailable.
- Suggested fix: when no CS endpoint follows the data endpoint, look after the second endpoint and then in the interface extras, as ALSA does.

### CAP-U1: Full-ADC3 hardware volume is not found when the Feature Unit sits behind a Mixer, Selector or other unit
- Severity: Medium · Type: missing-functionality · Confidence: high (re-read by the parent reviewer)
- Our code: `crates/usbdac-core/src/transport/volume_hw.rs:48-104` (`parse_audio_control_topologies`, UAC3 branch). Only `Some(2)` IT, `Some(3)` OT and `Some(7)` FU record anything; `_ => {}` (`:97`) drops Mixer 0x05, Selector 0x06, Effect 0x08, Processing 0x09, Extension 0x0a and SRC 0x0e. Those units therefore add no `sources` edges. The UAC2 branch records mixer and selector edges (`:165`). `discover_hardware_volume_control_for_terminal` (`:421-488`) walks `topology.sources`, so with USB IT → MU → FU → OT it returns `Ok(None)`. Full ADC3 reaches this path because `adc3_badd_volume_topology` returns `None` for the Full profile (`adc3.rs:4594-4596`).
- ALSA reference: `references/linux/sound/usb/mixer.c:1056-1072` (`check_input_term`) walks `UAC3_MIXER_UNIT`, `UAC3_SELECTOR_UNIT`, `UAC3_PROCESSING_UNIT`, `UAC3_EFFECT_UNIT` and `UAC3_EXTENSION_UNIT`.
- Spec: `references/usb-if/text/uac3_audio30.txt:3471-3483` (Table 4-29, Mixer Unit, bNrInPins/baSourceID at offsets 4/5) and `:3520-3532` (Table 4-30, Selector Unit).
- What goes wrong for the user: a full-ADC3 headset with sidetone (USB IT → Mixer → FU → headphone OT), or one with an SRC or processing unit in front of the FU, gets no hardware volume or mute and no startup attenuation. Playback falls back to software volume.
- Suggested fix: record edges for 0x05 and 0x06 (pins at offset 4, sources from 5), 0x09 and 0x0a (pins at 6, sources from 7), and 0x08 and 0x0e (single source at 6 and 4). Keep the UAC2 rule of not guessing the branch of a multi-input selector.

### CAP-U2: BADD FU2 volume is sized from the negotiated stream's channel count instead of the stereo cluster
- Severity: Low · Type: bug · Confidence: medium
- Our code: `crates/usbdac-core/src/transport/adc3.rs:4598-4602` (`adc3_badd_volume_topology`): `if terminal != 1 || !(1..=2).contains(&channels)` … `controls.extend(std::iter::repeat(12).take(usize::from(channels)))`. Here `channels` is the negotiated stream's channel count (`volume_hw.rs:888-904`).
- ALSA reference: `references/linux/sound/usb/mixer.c:3424-3466` derives `p_chmask` from altsetting 1's wMaxPacketSize. Headphone and Headset Adapter force `p_chmask = 3` (`:3301-3305`, `:3330-3336`), and FU2 volume is built over `p_chmask` (`:3494-3498`).
- Spec: `references/usb-if/text/uac3_badd30.txt:1566-1567` (Headphone: one stereo configuration, mono alternates allowed). `:994-1018` (FU2 has a Volume control per cluster channel). `:1474-1475` (topology derived from the widest configuration).
- What goes wrong for the user: a mono stream on a stereo BADD headphone, speaker or headset adapter attenuates channel 1 only. FU2 channel 2 stays at the device level, so one side can be louder than the attenuated level.
- Suggested fix: size FU2 from the widest OUT alternate (or alt 1, as ALSA does), independent of the negotiated stream.

### CAP-U3: Strict ADC3 descriptor checks refuse whole streams over optional or off-path metadata
- Severity: Low · Type: bug (robustness) · Confidence: medium
- Our code:
  - `crates/usbdac-core/src/transport/adc3.rs:1316-1325` (`domains`): a malformed or overlapping Power Domain fails the route even when it is not on the selected path. This runs for every alternate (`:1777-1779`).
  - `crates/usbdac-core/src/descriptors/uac3.rs:639-760` (`parse_cluster`): a reserved segment type (`:741`), an Information segment with wLength other than 6 (`:711`) or a missing End segment refuses the stream.
  - `uac3.rs:305-306` (`parse_clock_source`) rejects reserved bmAttributes bits.
- ALSA reference: `references/linux/sound/usb/power.c:28-35` skips an invalid Power Domain descriptor (`continue`). `stream.c:348-361` (`convert_chmap_v3`) scans segments leniently, and the channel count comes from bNrChannels (`stream.c:1030`).
- Spec: `uac3_audio30.txt:4252` ("Power Domains never overlap"), `:2276-2279` (channel block segment rules), `:4129-4130` (clock attribute rule). Our checks match the spec; what differs is how the code reacts to a device that breaks them.
- What goes wrong for the user: a full-ADC3 device with one sloppy optional descriptor is reported as "ADC3 playback unavailable", while Linux plays it.
- Suggested fix: ignore malformed or overlapping Power Domains that do not contain the selected terminal or clock path. Skip unknown segment types and the surplus bytes of a longer Information segment. Warn rather than refuse on reserved clock attribute bits.

### CAP-V1: Focusrite (scarlett2/FCP) requests do not retry a transient `-EPROTO`, and a short notification fails the session (latent: vendor routing is compiled off)
- Severity: Low (latent; Medium once vendor routing ships) · Type: bug · Confidence: high on the divergence, medium on how often it occurs
- Our code: `crates/usbdac-core/src/scarlett.rs:770` (`transact_mode`): `io.send_request(&request).map_err(ReadError::Io)?` makes a single attempt. `transport/routing_hw.rs:525` (`UsbScarlettIo::send_request`) has no retry. `scarlett.rs:784-785` fails when `n != notification.len()`, and `routing_hw.rs:509` fails with "short Scarlett initialization notification". Any error poisons the session (`scarlett.rs:882-885`). The fence is `routing_hw.rs:14` `const VENDOR_ROUTING_RELEASED: bool = false;`.
- ALSA reference: `references/linux/sound/usb/mixer_scarlett2.c:2642-2643` (`scarlett2_usb_nopm`): `if (err == -EPROTO && ++retries <= max_retries) { msleep(5 * (1 << (retries - 1))); goto retry; }`. `fcp.c:221-222` (`fcp_usb`) retries with 1 ms·2^n. `mixer_scarlett2.c:8557` and `fcp.c:948` requeue an odd-length notification (`if (ustatus != 0 || len != 8) goto requeue;`).
- What goes wrong for the user (once shipped): a single bus `-EPROTO` fails a Scarlett Gen 2/3/4, Clarett, Vocaster or FCP read, and a failed write triggers rollback, where Linux retries and succeeds.
- Suggested fix: retry `send_request` up to 5 times on EPROTO with the ALSA backoff, reusing the sequence number. Ignore notifications that are not 8 bytes.

### CAP-V2: Pioneer DDJ-SZ (08e4:0191) and DJM-S11 (2b73:0037) in the pinned ALSA tree are not modelled or tracked
- Severity: Low (vendor PCM and routing are fenced) · Type: missing-functionality · Confidence: high
- Our code: `crates/usbdac-core/src/transport/vendor_pcm.rs:155-182` (`pioneer_model`) only matches `0x017f | 0x0163` under vendor 0x08e4. `crates/usbdac-core/src/pioneer.rs:89-100` (`from_usb_id`) has no 0x0037. Neither device appears in `docs/design/device-compatibility-candidates.md`.
- ALSA reference: `references/linux/sound/usb/quirks-table.h:3818` and following (DDJ-SZ vendor PCM). `quirks.c:1899-1933` (`ddj_sz_arm_quirk`): six `0x40/0x03` writes, without which capture "delivers a hard zero on every channel". `quirks.c:2123-2125` runs that before `pioneer_djm_set_format_quirk(subs, 0x0082)`. `quirks-table.h:3620` (DJM-S11, 14 out / 10 in, IN 0x82 implicit feedback); `mixer_quirks.c` `snd_djm_ctls_s11`.
- What goes wrong for the user: there is no DDJ-SZ PCM path and no S11 routing. If the DDJ-SZ profile were later copied without the arm sequence, capture would be silent.
- Suggested fix: add both devices to the compatibility ledger now. When vendor PCM ships, model the DDJ-SZ with its arm sequence and give the S11 its own routing table.

---

## Info notes
- BADD mono is reported as `ChannelPosition::FrontCenter` (`adc3.rs:3006-3007`). The BADD mono cluster has bChRelationship Mono (`uac3_badd30.txt:468-481`), and ALSA uses `SNDRV_CHMAP_MONO` (`stream.c:933-934`).
- On close, a power domain is restored to the state found at open (`adc3.rs:3593-3609`, called from `usbfs.rs:849-856`), while ALSA forces D1 on close (`pcm.c:1300`). This is documented as intentional in `docs/design/alsa-parity.md:687` and not re-reported.
- ALSA does not poll after a power-domain SET_CUR: it does one GET_CUR, one SET_CUR and a fixed recovery delay (`power.c:63-101`). Our wait followed by a read-back is stricter.
- UAC1 duplex inside one function requires equal rates (`duplex.rs:49-62`). ALSA has no such constraint for UAC1. This is a documented conservative choice (alsa-parity.md "UAC1 duplex endpoint rates") and is not re-reported.
- Out of scope, seen in passing: `quirk/source.rs` `source_line` values (for example 2571-2595) do not match the pinned `quirks.c` lines, so they look generated from an older tree. E-Mu 0202/0404/0204/Tracker Pre (`quirks-table.h:146-153`, vendor-class) and their 4-byte capture packet header at 176.4/192 kHz (`quirks.c:1883`, `pkt_offset_adj`) are not supported. E-MU 0204 is only listed as a control candidate in device-compatibility-candidates.md.

## Verified correct
- **Implicit-feedback duplex start order.** The independent capture pool is started and primed first. The implicit IN source is started and primed before OUT data (`transport/output.rs:1182-1206, 1246-1291`). PLAYBACK_FIRST only for the source-backed or vendor pair, using nominal silence (`output.rs:842-845, 1152-1180`). Equivalent to ALSA: the data EP starts but holds URBs for an implicit sink unless PLAYBACK_FIRST, then the sync EP starts (`pcm.c:283-305`, `endpoint.c:1615-1620`).
- **Stop order.** OUT slots are cancelled and drained first, then the capture pool, then the implicit IN, then explicit feedback (`output.rs:2565-2589`). This matches ALSA, which stops the data endpoint before the sync endpoint.
- **Capture packet walk.** Offsets advance by the submitted packet length, never by actual_length (`capture.rs:539-549`), matching `iso_frame_desc[i].offset` (`pcm.c:1334`). `actual_length > length` is rejected (`capture.rs:323`, `pcm.c:1340-1345`). Completions are delivered in submission order even when callbacks arrive out of order (`capture_stream.rs:3378-3388`, `duplex.rs:1629-1647`).
- **Shared implicit IN feeding capture.** It is only ingested after the entire implicit timing pattern is admitted (`implicit.rs:636-645`). A transfer-level failure is recorded as a recoverable gap rather than latched (`duplex.rs:1132-1137`).
- **Interface and rate ordering.** UAC1 capture sets the alternate before the endpoint SET_CUR (`capture_stream.rs:1605-1621`), and UAC2 programs the clock before the alternate (`:1760-1858`). This matches `endpoint.c:1501-1531` (iface_first for UAC1).
- **Routing requests.** UAC1 Selector uses wValue 0 and GET as 0x81. UAC1 Mixer uses wValue (ICN<<8)|OCN. UAC2/ADC3 use CS 0x01 with MCN in the low byte. wIndex is (entity<<8)|interface (`routing.rs:503-528`). MCN = (u−1)·m + (v−1), capped at 256 cells (`routing.rs:289-294, 359-360`), matching `uac2_audio20.txt:2863-2865`. The programmable bitmap is read MSB-first (`routing.rs:361`), as in ALSA `check_matrix_bitmap`. Mixer descriptor offsets are correct for UAC1 (10+p+N), UAC2 (13+p+N) and ADC3 (13+p+N) (`routing.rs:181-213, 294-301`).
- **Valid Alternate Settings.** The reply is parsed as bControlSize plus a bitmap, D0 must be set, and undeclared alternates must be clear (`alternate_controls.rs:58-96`), per `uac2_audio20.txt:6428-6452`. AS_GENERAL bmControls offsets are byte 4 for UAC2 and u32 at 4 for ADC3 (`alternate_controls.rs:15-45`).
- **UAC3 (sub-review).** Power Domain request: CUR with wValue 0x0200, wIndex (pd<<8)|ac, 1 byte, read-first, journalled, recovery×50 µs, D0 reached before clock programming and SET_INTERFACE, alternate 0 set before restore (`adc3.rs:3279-3290, 3565-3609`; `power.c:61-101`). HC cluster: GET with bRequest 0x06, wValue = cluster ID, two-step header then wLength, type and ID validated (`adc3.rs:1142-1172`, `uac3.rs:434-454`; `stream.c:976-1028`). Control widths match: SAM_FREQ CUR 4 bytes, RANGE 2+12n, FU volume RANGE 2+6n. BADD profile IDs 0x20-0x26, fixed 48 kHz, 16/24-bit, wMaxPacketSize table, PD10/PD11, FU2 bitmap (`uac3.rs:773-911`, `adc3.rs:3162-3168`; `stream.c:897-943, 1069-1089`, `uac3_badd30.txt:1459-1472`).
- **Vendor (sub-review).** scarlett2 16-byte header, command codes, control transfers (0x21/2, 0xa1/3, step-0 0xa1/0), init order and seq numbering incl. the seq-1 → reply-seq-0 exception, FCP seq 0/1, GET/SET_MIX/MUX payloads, gain table (all 185 entries), model port and mux geometry, devmap block reads (`scarlett.rs:652-969`, `fcp.rs:52-97` vs `mixer_scarlett2.c:2522-2708, 8822-8870`, `fcp.c:165-299, 1037-1063`). Gen1 addresses and widths (`gen1.rs:144-169` vs `mixer_scarlett.c:1338-1440`). Pioneer DJM rate request 0x22/0x01/0x0100 to the IN endpoint after alt 1, and DJM routing 0x40/0x03 with wIndex 0x8002/0x8003/0x8016 (`vendor_pcm.rs:603-683`, `pioneer.rs:182-198` vs `quirks.c:1942-1956, 2114-2121`, `mixer_quirks.c:4339-4354`).
