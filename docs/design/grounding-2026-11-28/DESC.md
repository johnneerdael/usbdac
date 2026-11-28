# DESC: descriptor parsing and stream/format discovery (UAC1/UAC2/UAC3)

Scope read end to end: `transport/scan.rs` (`parse_streaming_extra`, `build_usb_capability_model`, `select_stream_candidates`, `audio_functions`, `implicit_source_inventory`), `transport/clock.rs` (GET_RANGE parse, representative rates, UAC1 rate profile), `transport/capture_stream.rs::capture_format`, `transport/alternate_controls.rs` + `usbfs.rs` (alt controls), `transport/negotiate.rs::transport_compatibility_penalty`, `playback.rs` planner filter, `transport/adc3.rs` (PCM encoding, HC cluster fetch), `descriptors/*` and `descriptors/uac3.rs`. Note: the production UAC1/UAC2 AS path is `scan::parse_streaming_extra`. The generic `descriptors::parse_format_type_*` parsers are called only from `fuzzing.rs` (see DESC-11).

---

### DESC-1: UAC2 `bmFormats == 0` and UAC1 `wFormatTag` 0 or >= 64 alternates are unusable; ALSA plays them as PCM
- Severity: Medium · Type: bug · Confidence: high on the code path, medium on prevalence
- Our code:
  - `crates/usbdac-core/src/transport/native_dsd.rs:655-665` (`uac2_primary_format`) returns `0` for a zero bitmap. It is stored as the tag at `scan.rs:2980`: `format_tag = Some(uac2_primary_format(bits));`. UAC1 stores the raw tag at `scan.rs:2971`.
  - `scan.rs:1858-1868` (`select_stream_candidates`): `.map_or(stream_format.format_tag == tag, |bits| { bits & (1 << (tag - 1)) != 0 }); if !present { continue; }`. A PCM request skips the alternate.
  - The capability model publishes it as `AltFormat::Other` (`scan.rs:3173-3181` `alt_format`), and the planner keeps only `Pcm | PcmFloat32` (`playback.rs:275`).
  - Capture rejects it as well: `capture_stream.rs:293` `general[5..7] != [1, 0]` and `capture_stream.rs:334` `if formats & 1 == 0 { return None; }`.
- ALSA reference: `references/linux/sound/usb/format.c:43-47` (`parse_audio_format_i_type`): `if (format >= 64) { ... "invalid format type 0x%llx is detected, processed as PCM" ... format = UAC_FORMAT_TYPE_I_PCM; }`. Also `format.c:92-97`: `if ((pcm_formats == 0) && (format == 0 || format == BIT(UAC_FORMAT_TYPE_I_UNDEFINED))) { /* some devices don't define this correctly... */ ... format = BIT(UAC_FORMAT_TYPE_I_PCM); }`.
- Spec: `references/usb-if/text/uac1_frmts10.txt:1404` `TYPE_I_UNDEFINED 0x0000`. This is a non-conformant value, which ALSA tolerates on purpose.
- What goes wrong for the user: on a device whose Type I alternate declares bmFormats=0 or wFormatTag=0 (cheap firmware, the "don't define this correctly" class), every PCM request returns `NoMatch`. The device shows no PCM formats and plays nothing. Under Linux it works as S16/S24/S32 picked from bSubslotSize.
- Suggested fix: in `parse_streaming_extra`, treat UAC2 `bits & 0x7fff_ffff == 0` (with no RAW_DATA) and UAC1 tag `0` or `>= 64` as PCM (bit 0 or tag 1), keeping the raw value for diagnostics. Apply the same in `capture_format`.

### DESC-2: Playback refuses alternates whose bBitResolution is not exactly 16/24/32, or exceeds the subslot; ALSA sizes the container from bSubslotSize
- Severity: Medium · Type: bug / spec-nonconformance · Confidence: high on the code path, medium on prevalence
- Our code:
  - `crates/usbdac-core/src/transport/negotiate.rs:1717-1730` (`transport_compatibility_penalty`): `let Some(min_subslot_size) = bytes_per_sample(playback_format.bit_depth) else { return u32::MAX; }; if stream_format.bit_resolution != playback_format.bit_depth { return u32::MAX; } ... if u32::from(stream_format.bit_resolution) > container_bits { return u32::MAX; }`.
  - Planner: `crates/usbdac-core/src/playback.rs:277` `&& [16, 24, 32].contains(&a.valid_bits)` and `:281` `&& u16::from(a.valid_bits) <= u16::from(a.subslot_bytes) * 8`.
  - UAC3 playback applies the same rule: `transport/adc3.rs:223-227` `matches!(header.bit_resolution, 16 | 24 | 32)`. The UAC3 parser rejects bitres > slot at `descriptors/uac3.rs:72`.
  - `StreamRequest.bit_depth` documents only 16/24/32 (`format.rs:47-49`), so no request can name 20 or 18. Capture is lenient (`capture.rs:173-174`).
- ALSA reference: `references/linux/sound/usb/format.c:56-58` `sample_width = fmt->bBitResolution; sample_bytes = fmt->bSubslotSize;`, `:88` `fp->fmt_bits = sample_width;`, `:105-108` (only logs `"sample bitwidth %d in over sample bytes %d"`), and `:111-130` choose S16_LE/S24_3LE/S32_LE from `sample_bytes` alone. bBitResolution becomes msbits only.
- Spec: `references/usb-if/text/uac2_frmts20.txt:506-510` (Frmts20 §2.3.1.3): "a valid transfer can take place as long as the reported audio subslot size (bSubslotSize) is respected during transmission. If the reported bits per sample (bBitResolution) do not correspond ... the device will either discard trailing significant bits ... or interpret trailing zeros". UAC1 says the same at `uac1_frmts10.txt:323-331`.
- What goes wrong for the user: a DAC that reports, for example, 3/20, 4/20 or 2/18 (or 2/24 with a wrong subslot) has its alternate shown in capabilities but never chosen. If that is the only PCM alternate, the user gets no playback. ALSA plays 24- or 32-bit containers into it.
- Suggested fix: match on container (`subslot_bytes`) and treat bBitResolution as significant bits. Accept a request whose depth fits the subslot, whether bitres is lower (device discards trailing bits) or higher (zero-extend). Report `valid_bits` for bit-perfect status rather than using it as an admission key.

### DESC-3: An endpoint with `bInterval == 0` is skipped, and full-speed `bInterval > 1` is taken as 2^(n-1) ms; ALSA always uses 1 ms at full speed
- Severity: Medium · Type: bug (ALSA divergence on non-conformant devices) · Confidence: medium
- Our code:
  - `crates/usbdac-core/src/transport/scan.rs:1968-1976` (`select_stream_candidates`): `if endpoint.interval() == 0 { dev_eprintln!("...skipping invalid isochronous endpoint...bInterval=0"); continue; }`.
  - `scan.rs:2739-2746` (`service_interval_micros`): `let exponent = interval.saturating_sub(1).min(15) ... _ => 1_000u32.saturating_mul(multiplier)`. This interval feeds `required_max_packet_bytes` (`scan.rs:2063-2067`) and the `max_packet_bytes < required_max_packet_bytes` rejection (`scan.rs:2090`).
  - Capture and implicit paths require `(1..=16).contains(&ep[6])` (`capture_stream.rs:367`, `scan.rs:336`).
- ALSA reference: `references/linux/sound/usb/helper.c:107-121` (`snd_usb_parse_datainterval`). Only HIGH/SUPER/SUPER_PLUS use `bInterval - 1`, and only when `bInterval >= 1 && bInterval <= 4`. Everything else, including every full-speed endpoint and bInterval 0, returns `0` (one packet per frame or microframe).
- Spec: `references/usb-if/text/uac1_audio10.txt:3129-3131` (UAC1 §4.6.1.1, standard AS iso endpoint): "bInterval ... expressed in milliseconds. Must be set to 1."
- What goes wrong for the user: a UAC1 full-speed dongle with bInterval=0 never gets a playback candidate and fails with "No isochronous OUT endpoint can carry ...". A bogus bInterval=4 gives an 8 ms service interval, needs 8x the packet capacity, and is rejected the same way. Linux plays both at 1 ms. usbfs and libusb expose the raw descriptor (the kernel's bInterval fix-up is applied only to its parsed copy), so the raw value reaches us.
- Suggested fix: at full speed, use a 1 ms service interval for audio data endpoints regardless of bInterval (ALSA parity), or at least clamp 0 to 1. At high speed, mirror ALSA's handling of bInterval outside 1..=4, or log it and fall back to 125 µs when capacity otherwise fails.

### DESC-4: Valid/Active Alternate Settings replies are validated strictly, and any deviation aborts the stream; ALSA does not issue these requests by default
- Severity: Medium · Type: bug (robustness vs ALSA) · Confidence: medium
- Our code:
  - `crates/usbdac-core/src/transport/alternate_controls.rs:36-37`: a bmControls pair other than 0b00 or 0b01 gives `Err("... control must be absent or read-only")`.
  - `:63-88`: `Err` when bSize does not cover every declared alternate, when bit 0 is clear (`"does not mark alternate zero valid"`), or when any bit is set for an undeclared alternate.
  - `:96-100`: the Active readback must be exactly one byte equal to the requested alternate.
  - `usbfs.rs:576-582` (`try_set_alternate_setting`, documented as "Control errors ... remain hard errors"), `usbfs.rs:665-704` (`inspect_alternate_availability`) and `usbfs.rs:611-620` (Active readback after SET_INTERFACE) propagate these errors with `?`.
- ALSA reference: `references/linux/sound/usb/format.c:556-561` (`validate_sample_rate_table_v2v3`): "performing the rate verification may lead to unexpected USB bus behavior afterwards by some unknown reason. Do this only for the known devices." It runs only under `QUIRK_FLAG_VALIDATE_RATES` (MOTU only, `quirks.c:2892-2893`). Even then `check_valid_altsetting_v2v3` (`format.c:533-538`) tests only the requested bit and returns false on any error, never fatal. ALSA never reads AS_ACT_ALT_SETTING.
- Spec: `references/usb-if/text/uac2_audio20.txt:4053-4057` (§4.9.2): 0b11 and 0b10 "not allowed". `:6435-6437` (§5.2.6.1.2): "Bit D0 ... must always be set ... All bits that do not correspond to an existing Alternate Setting must be set to 0."
- What goes wrong for the user: a UAC2 device whose AS_GENERAL bmControls marks these controls 0b11, or whose firmware returns an all-ones bitmap, a clear D0, or a short bitmap, fails at every stream open with a control error. The same happens if the control stalls although advertised. Linux plays it normally. ALSA's comment shows this request itself has misbehaved on real devices. The project documents the abort as intended (`docs/design/alsa-parity.md:148-170, 225-233`, "Control errors and malformed replies abort the check"). That reasoning does not address ALSA's explicit default-off decision.
- Suggested fix: treat an advertised-but-failing or non-conformant control as "no information" and proceed with the descriptor-selected alternate, with a warning. Keep only a cleanly decoded clear bit for the requested alternate as a reason to pick another alternate. Do not fail the stream on an Active readback mismatch, or downgrade it to a diagnostic.

### DESC-5: The Focusrite per-alternate rate filter is missing, so every alternate advertises the shared clock's full rate list
- Severity: Medium · Type: missing-functionality · Confidence: medium
- Our code: `scan.rs:3026-3029` reads only bytes 4 and 5 of the UAC2 Format Type I (`} else if extra.len() >= 6 { subslot_size = Some(extra[4]); bit_resolution = Some(extra[5]); }`). The 10-byte Focusrite extension (max rate at bytes 6..9) is ignored. Rates are cached per `(interface, terminal_link)` and shared by every alternate (`scan.rs:1150-1164`, `scan.rs:1909-1921`). No code references vendor 0x1235 in discovery.
- ALSA reference: `references/linux/sound/usb/format.c:311-406` (`focusrite_rate_pair`, `focusrite_valid_sample_rate`: "Focusrite devices report all supported rates in a single clock source but only a subset is valid per altsetting ... Format Type descriptor bLength == 10 ... max sample rate in bytes 6..9"), applied at `format.c:464-466` for `USB_ID_VENDOR == 0x1235`.
- What goes wrong for the user: on a multi-alternate Scarlett, a rate can be negotiated on an alternate that only supports a lower rate pair, for example 96 kHz on the 48 kHz alternate. The result is silence, garbled audio or a refused SET_INTERFACE. This depends on the ranking and on whether packet capacity happens to exclude it. The live Valid Alternate Settings path (DESC-4) mitigates this only when the device advertises that control. ALSA uses the descriptor extension even when it does not.
- Suggested fix: port `focusrite_valid_sample_rate` as a VID-scoped rate filter per alternate in `build_usb_capability_model` and `select_stream_candidates`, using the bLength==10 max-rate field and the AS bmControls VAL_ALT bit, as ALSA does.

### DESC-6: GET_RANGE and UAC1 rate tables do not discard invalid entries, and the single 512-byte read caps a reply at 42 triplets
- Severity: Low · Type: bug · Confidence: high
- Our code:
  - `crates/usbdac-core/src/transport/clock.rs:1012-1066` (`parse_sampling_frequency_ranges`) accepts any triplet, including max < min and values >= 2^31. `representative_sample_rates_from_ranges` then publishes `range.min` and `range.max` verbatim (`clock.rs:1115-1119`). A triplet {48000, 0, 0} reports supported rates `[0, 48000]` although `sampling_frequency_ranges_support_rate` admits neither.
  - UAC1 discrete rates of 0 are pushed as `{0,0,0}` (`scan.rs:3009-3022`).
  - `clock.rs:973` `let mut data = [0u8; 512];` is a single read, and `clock.rs:1031` returns an error when `2 + 12*n > 512` (n > 42), so the alternate ends up with no rates.
- ALSA reference: `references/linux/sound/usb/format.c:433-434` `if ((max < 0) || (min < 0) || (res < 0) || (max < min)) continue;` and `format.c:232-233` `if (!rate) continue;`. `format.c:637-665` first reads 2 bytes to learn `nr_triplets`, then reads `2 + 12 * nr_triplets` bytes.
- What goes wrong for the user: capability reports can list 0 Hz or absurd maxima, for example up to 4294967295 Hz. A host may then request a rate the device cannot run, and the request fails at negotiation. A device listing every rate as its own triplet beyond 42 entries shows no rate list.
- Suggested fix: drop triplets with max < min or any field >= 0x8000_0000 (after the existing res==0 normalization) and skip zero UAC1 rates. Use the ALSA two-stage RANGE read, or size the buffer from the 2-byte count.

### DESC-7: PCM+IEEE_FLOAT on a 4/32 alternate drops the whole alternate
- Severity: Low · Type: bug (documented deviation, consequence understated) · Confidence: high
- Our code: `scan.rs:15-23` (`ambiguous_type_i_pcm`: signed 32 and float 32 together count as ambiguous) and `scan.rs:3050-3051` `if ambiguous_type_i_pcm(...) { return None; }`. As a result, the later "publish distinct layouts" code at `scan.rs:1628-1662` can never emit a float variant for a signed alternate.
- ALSA reference: `references/linux/sound/usb/format.c:127-128,146-147` sets both `SNDRV_PCM_FMTBIT_S32_LE` and `SNDRV_PCM_FMTBIT_FLOAT_LE` for the alternate.
- What goes wrong for the user: a device advertising bmFormats=0x05 on its 32-bit alternate loses 32-bit playback entirely, and falls back to lower-resolution alternates or none. The code comment documents the rejection. The cost of losing the integer path is not documented.
- Suggested fix: keep the alternate as signed PCM (the overwhelmingly common interpretation). Optionally use the read-only Audio Data Format control after activation to detect a float-only device.

### DESC-8: Audio IAD membership requires exact bFunctionSubClass=0 and protocol 0x20, and the NuForce misplaced-IAD case is not handled
- Severity: Low · Type: missing-functionality · Confidence: medium
- Our code: `crates/usbdac-core/src/transport/scan.rs:265` `if d[1] == 0x0b && len >= 8 && d[4] == USB_CLASS_AUDIO && d[5] == 0 && d[6] == 0x20 {`. It is used for implicit-feedback inventory (`scan.rs:296,317-323`), `standard_output_clock` (`scan.rs:614-622`) and `owning_clock_graph` (`clock.rs:1610-1630`, which also requires the AC interface inside the IAD range).
- ALSA reference: `references/linux/sound/usb/card.c:401-417` uses `usb_ifnum_to_if(dev, ctrlif)->intf_assoc`, which the USB core assigns with no class, subclass or protocol check. ALSA also falls back to the IAD of `ctrlif + 1` ("Firmware writers cannot count to three ... NuForce UDH-100").
- What goes wrong for the user: on a UAC2 device with a sloppy IAD, implicit-feedback sources are not found, so an async OUT without an explicit feedback endpoint is refused. Owner-proven clock-selector routing also degrades to the legacy global lookup. Explicit-feedback playback still works through the global clock fallback.
- Suggested fix: accept any IAD of function class 1 whose range contains the AC interface (log the subclass/protocol deviation). Add the ALSA `ctrlif + 1` fallback.

### DESC-9: Capture format discovery requires exact descriptor lengths where ALSA requires only a minimum
- Severity: Low · Type: bug · Confidence: high on the code path, low on prevalence
- Our code: `crates/usbdac-core/src/transport/capture_stream.rs:293` `if general.len() != 7 || ...`, `:301` `if pcm.len() != 14`, `:311` `if pcm.len() != 8 + 3 * rate_count`, `:330` `if general.len() != 16 || general[5] != 1 || pcm.len() != 6`.
- ALSA reference: `references/linux/sound/usb/stream.c:743-748,774-779` (`as->bLength < sizeof(*as)`), `stream.c:823-829` (`fmt->bLength < 8` / `< 6`) and `format.c:211` (`fmt[0] < offset + 1 + 3 * n`). All of these are lower bounds.
- What goes wrong for the user: a capture alternate whose class-specific descriptors carry trailing padding or vendor bytes, for example the 10-byte Focusrite Type I in DESC-5 on an input interface, gives no capture candidate. Playback (`parse_streaming_extra`) accepts the same bytes.
- Suggested fix: use `>=` minimum-length checks consistent with `parse_streaming_extra` and ALSA.

### DESC-10: CS isochronous endpoint attributes (MaxPacketsOnly D7, Pitch Control) are not consumed for playback
- Severity: Low · Type: spec-nonconformance / missing-functionality · Confidence: high on the code path, low on impact
- Our code: the playback path parses EP_GENERAL only for D0 Sampling Frequency (`transport/clock.rs:617-626`, `uac1_rate_profile`). No playback code reads bit 7 (MaxPacketsOnly) or issues the Pitch Control SET_CUR. The only `max_packets_only` consumer is capture (`capture_stream.rs:698-714`). `descriptors/types.rs:232-238` defines `max_packets_only()` and `pitch_control()`, and nothing calls them. Unlike ALSA, there is no fallback that looks for EP_GENERAL before the endpoint or on endpoint[1].
- ALSA reference: `references/linux/sound/usb/stream.c:595-608,621-625` (`parse_uac_endpoint_attributes`: FILL_MAX and PITCH, plus the Creamware and "directly before the standard endpoint" fallbacks), `endpoint.c:1382` `ep->fill_max = !!(fmt->attributes & UAC_EP_CS_ATTR_FILL_MAX);`, `endpoint.c:169-170` and `191-192`, and `pcm.c:237-245` (`snd_usb_init_pitch`). ALSA clears FILL_MAX for Shanling UP4 and MOTU MicroBook IIc (`quirks.c:2393-2407`) because some firmware sets it wrongly.
- Spec: `references/usb-if/text/uac1_audio10.txt:3153-3156` (UAC1 §4.6.1.2): "This bit must be used by the Host software to determine if the driver should pad all potential short packets ... to wMaxPacketSize". UAC2 says the same at `uac2_audio20.txt:4657-4660` (§4.10.1.2).
- What goes wrong for the user: a device that requires full-size OUT packets (D7=1, genuine) may drop short packets, which is audible. An adaptive sink that needs Pitch enabled may track host rate variation poorly. Our current behaviour matches ALSA's quirk outcome for UP4 and MOTU.
- Suggested fix: record D7 and Pitch per alternate. Enable Pitch on activation when advertised (UAC1 endpoint request). Gate MaxPacketsOnly behind a source-backed or host opt-in, given the known wrongly set devices.

### DESC-11: The public `descriptors::parse_format_type_i/ii`, `parse_as_general*` and `parse_endpoint_specific` decode neither the UAC1 nor the UAC2 layout
- Severity: Low · Type: bug (public API, no in-tree production caller) · Confidence: high
- Our code: `crates/usbdac-core/src/descriptors/audio_streaming_parser.rs:84-114`. MIN_LEN is 8, so every valid 6-byte UAC2 Type I is rejected. It reads subslot/bitres at 4/5 (UAC2 offsets) but bSamFreqType at 6 and 4-byte rates at `7 + i*6`, so a UAC1 Type I yields subslot=bNrChannels and bitres=bSubframeSize.
  - `:116-146` (Type II): bSamFreqType is read at 9, rates at `10 + i*6`, with MIN_LEN 10. UAC1 has bSamFreqType at 8 with 3-byte rates, and UAC2 Type II is 8 bytes.
  - `:30-44` / `:64-70` (UAC2 AS_GENERAL): `bm_controls: read_u16_le(data, 5)`, `w_format_tag: read_u16_le(data, 7)`. UAC2 actually has bmControls as one byte at 4, bFormatType at 5 and bmFormats at 6..9.
  - `:174-182`: `b_endpoint_address: data[2]` is bDescriptorSubtype, and the UAC2 lock-delay fields are shifted by one.
  - The module is exported as `pub mod descriptors` (`lib.rs:40`) and only `fuzzing.rs:46-49` calls these parsers.
- ALSA reference: `references/linux/include/uapi/linux/usb/audio.h:523,550` (Type I sizes 14 and `8 + n*3`). The UAC2 struct `uac2_as_header_descriptor` is in `include/linux/usb/audio-v2.h`.
- What goes wrong for the user: an SDK consumer, or future in-tree code, using these exported helpers gets wrong formats or errors on every real device.
- Suggested fix: make them version-aware (UAC1 and UAC2 layouts), or delegate to the `parse_streaming_extra` logic, or remove them from the public API.

### DESC-12: An AS alternate with an unknown bInterfaceProtocol is dropped; ALSA parses it as UAC1
- Severity: Low · Type: bug (ALSA divergence) · Confidence: high on the code path, low on prevalence
- Our code: `crates/usbdac-core/src/transport/scan.rs:2953-2957` `let is_uac1 = match protocol { 0x00 => true, 0x20 => false, _ => return None };` (0x30 goes to `adc3`).
- ALSA reference: `references/linux/sound/usb/stream.c:1178-1184` `default: dev_dbg(... "unknown interface protocol %#02x, assuming v1\n" ...); protocol = UAC_VERSION_1; fallthrough;`.
- What goes wrong for the user: a class-1 AS interface with a bogus protocol byte gets no stream.
- Suggested fix: fall back to the UAC1 parse for protocols other than 0x20 and 0x30, with a warning.

---

## Info / parity notes (not findings)
- Vendor-class (0xFF) AS interfaces, for example Roland, are not admitted (`scan.rs:1081-1085` requires class 1 / subclass 2). ALSA admits them (`stream.c:1143-1148`, `stream.c:1173-1176`). This is a documented release boundary (`transport/vendor_pcm.rs:1` "this release admits standard UAC only").
- UAC1 truncated discrete rate tables are kept partially (`scan.rs:3008-3023`). ALSA rejects the alternate (`format.c:211-216`). We are more lenient, which is acceptable.
- GET_RANGE failure leaves the alternate in place with an empty range list, and the rate is verified at negotiation. ALSA drops the alternate (`format.c:645-662`). More lenient, acceptable.
- The UAC3 HC cluster parser (`descriptors/uac3.rs:639-748`) enforces the "shall" rules of ADC3 §4.3.2 (`uac3_audio30.txt:2276-2279`: each Channel Block "shall contain either an Information Segment or an Ambisonic Segment"). It also checks the HC header type (0x26), the subtype and the ID. ALSA's `convert_chmap_v3` (`stream.c:327-...`) tolerates malformed segments and needs only bNrChannels. That is stricter than ALSA, but UAC3 full devices are rare.

## Verified correct
- UAC1 AS_GENERAL: wFormatTag at offset 5..6 (`scan.rs:2969-2972`). Matches `stream.c:751` (`format = le16_to_cpu(as->wFormatTag)`).
- UAC2 AS_GENERAL (16 bytes): bFormatType at 5, bmFormats at 6..9, bNrChannels at 10 (`scan.rs:2973-2980`). Matches `stream.c:781-783`. Channels come from AS_GENERAL for UAC2 and from Format Type I bNrChannels for UAC1 (`scan.rs:2991`), as `format.c:779-785` does.
- UAC1 Format Type I: bSubframeSize at 5, bBitResolution at 6, bSamFreqType at 7, 3-byte rates from 8, continuous tLower/tUpper at 8/11 needing 14 bytes (`scan.rs:2987-3025`). Matches `format.c:206-264` (offset 7).
- UAC2 Format Type I: bSubslotSize at 4, bBitResolution at 5, minimum 6 bytes (`scan.rs:3026-3029`). Matches `stream.c:823-829`.
- UAC2 bmFormats bit meaning: D0 PCM, D1 PCM8, D2 IEEE_FLOAT, D3 A-law (not DSD), D31 RAW_DATA (`native_dsd.rs:653-665`, `scan.rs:2852`). Matches `audio-v2.h:197` / `format.c:59-66`.
- UAC2 GET_RANGE request: 0xA1 / GET_RANGE (0x02), wValue 0x0100, wIndex `(clock<<8)|iface`, `2 + 12n` LE triplets (`clock.rs:965-1066`). The res==0 range collapses to min only (`clock.rs:989-1003`), matching ALSA's `if (res == 0) break` (`format.c:478-479`). res==1 behaves as continuous (`clock.rs:1127-1139`, `format.c:441-446`).
- UAC1 continuous rates are modelled as inclusive 1 Hz ranges (`scan.rs:2994-3006`), consistent with `SNDRV_PCM_RATE_CONTINUOUS` (`format.c:259-263`).
- Zero-bandwidth handling: alternate 0 is never a playback candidate (`scan.rs:1960-1962`). A zero wMaxPacketSize fails the capacity check (`scan.rs:2090`), the equivalent of ALSA's `wMaxPacketSize == 0` skip (`stream.c:1149`).
- Interfaces with several endpoints: every OUT iso endpoint is evaluated, and feedback is bound through bSynchAddress (`checked_standard_feedback`, `scan.rs:2365-2438`). Too-small feedback-usage OUT endpoints are excluded by capacity.
- A missing EP_GENERAL still results in a UAC1 SET_CUR (`stream_open.rs:1061` `profile.sampling_control != Some(false)`), so the "CS endpoint before the standard endpoint" layout does not lose rate programming.
- UAC2 AS bmControls Active/Valid alt pairs are read at the correct offset (byte 4, D1..0 / D3..2), and the request uses CS 0x01/0x02 at wValue<<8 with wIndex=interface (`alternate_controls.rs:5-6,31-37`, `usbfs.rs:708-720`). Matches `format.c:525-530`.
- UAC3 AS_GENERAL layout (23 bytes: bmControls 4..7, wClusterDescrID 8..9, bmFormats 10..17, bSubslotSize 18, bBitResolution 19, bmAuxProtocols 20..21, bControlSize 22) at `descriptors/uac3.rs:63-86`. Matches `uac3_as_header_descriptor` (ALSA reads it at `stream.c:945-961`).
- UAC3 High Capability cluster fetch: 0xA1, bRequest 0x06, wValue=cluster ID, wIndex=AC interface. A 6-byte header read comes first, then a body read of exactly wLength, with the length bounded (`transport/adc3.rs:1142-1172`, `descriptors/uac3.rs:434-455`). Matches `stream.c:974-1031`.
- The BADD wMaxPacketSize-to-format table (96/98, 144/147, 192/196, 288/294) at `descriptors/uac3.rs:880-883` matches `audio-v3.h:438-445` and `stream.c:897-922`. The BADD profile range check is at `descriptors/uac3.rs:785-796` (`card.c:425-431`).
- IAD parsing requires bInterfaceCount > 0 and a bounded range (`descriptors/iad_parser.rs:7-22`, `scan.rs:268`).
- Descriptor walking stops on bLength 0 or overrun (`descriptors/parse.rs:26-37`), and `descriptor_bytes` bounds each parser to its declared length (`descriptors/helpers.rs:16-29`).
