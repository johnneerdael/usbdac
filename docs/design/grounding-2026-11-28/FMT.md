# FMT: sample encoding on the wire and format selection

Scope: PCM, PCM8, float, DoP and native DSD wire encoding, silence, channel maps and alternate/format selection.
Files read: `crates/usbdac-core/src/transport/{encode,ring,output,native_dsd,playback_map,scan,negotiate,shared}.rs`, `flush_cancel.rs`, `format.rs`, `stream.rs`, `playback.rs` (DSD repack and DoP), `dsd_pcm.rs`, `capture.rs` (ChannelMap), `quirk.rs`, `quirk/source.rs`.
ALSA reference: `references/linux/sound/usb/{format.c,quirks.c,pcm.c,endpoint.c,stream.c}`.

---

### FMT-1: A flush with in-flight cancellation breaks DoP marker alternation on the wire
- Severity: Medium · Type: bug · Confidence: medium (the code path is certain; how much each DAC reacts varies)
- Our code:
  - `crates/usbdac-core/src/transport/ring.rs:532-547` (`stamp_dop_markers`). The marker phase advances once per frame, when the transfer is *prepared*:
    `let marker = if self.dop_marker_is_fa { 0xFAu32 } else { 0x05 }; ... self.dop_marker_is_fa = !self.dop_marker_is_fa;`
  - `crates/usbdac-core/src/transport/ring.rs:374-383` (`clear`): "The DoP marker phase is wire state and survives, so the stream stays continuous across the flush."
  - `crates/usbdac-core/src/transport/output.rs:1613-1636`: on flush with `cancel_in_flight_on_flush` (the default is true, `config.rs:254`), every in-flight transfer from an earlier epoch is cancelled (`slots[index].cancel_for_flush()`). `flush_cancel.rs:33-48` keeps in-flight transfers that were filled after the flush.
  - `crates/usbdac-core/src/transport/output.rs:1890-1900`: a `CancelledByFlush` slot is only refilled ("the audio was never played"). Nothing rewinds `dop_marker_is_fa`. It is the only writer (`grep dop_marker_is_fa`: ring.rs:131/360/541/545).
- ALSA reference: `references/linux/sound/usb/pcm.c:1446-1457` (`fill_playback_urb_dsd_dop`) also advances `subs->dsd_dop.marker` at fill time. ALSA never cancels queued URBs while the endpoint keeps running, though: a seek is drop+prepare, which stops the stream. So ALSA never puts a phase break inside a running DoP stream.
- Spec: none from USB-IF (DoP 1.1 is a dCS open standard). The project's own contract says the phase "survives pause, flush and underrun" (`stream.rs:276-277`, `docs/sdk/bit-perfect.md:8`, `docs/design/reviewer-findings-recheck.md:32`: "Direct DoP maintains continuous wire marker phase").
- What goes wrong for the user: during DoP playback, the user seeks or changes track. The old-epoch transfers are cancelled, but their frames already consumed marker phase. If the cancelled transfers held an odd number of frames, the first frame of the next transfer that reaches the bus repeats the marker of the last frame that played. At DoP64 a 125 µs packet carries 22 or 23 frames, so this happens about half the time. It also happens whenever the controller had already sent part of a cancelled transfer. A DoP decoder that sees two equal markers drops out of DSD mode and re-locks. Depending on the DAC, the user hears a mute, a click, a relay click or a brief burst of the carrier played as PCM, and the DSD indicator flickers on every seek.
- Suggested fix: record each slot's starting marker phase and frame count. On `CancelledByFlush`, set the ring phase from the last frame that really completed (use per-packet `actual_length` for a partly sent transfer), then re-stamp any kept new-epoch transfers that have not been submitted yet. A simpler option is to skip in-flight cancellation for DoP, or to cancel and re-prepare every in-flight transfer, including new-epoch ones.

### FMT-2: Big-endian PCM alternates (M-Audio Audiophile USB, Fast Track Pro) are sent little-endian
- Severity: High (loud noise, but on a narrow and older device class) · Type: missing-functionality · Confidence: medium (ALSA behaviour and our code path are both confirmed; not tried on hardware)
- Our code:
  - `crates/usbdac-core/src/transport/encode.rs:233-271` (`encode_usb_pcm_slots`). Every PCM subslot is emitted with `to_le_bytes()` (lines 254, 261, 338). `ring.rs:450-458` (`push_bytes_encoding`) always decodes `i32::from_le_bytes`. `transport/` has no byte-swap or BE path (`grep swap_bytes|to_be_bytes` finds nothing outside tests).
  - The public contract states "Samples are little-endian" (`stream.rs:259`).
  - The Audiophile USB does reach the standard UAC1 path: `transport/clock.rs:560` already carries its sampling-frequency attribute correction `(0x0763, 0x2003) => Some(true)`.
- ALSA reference:
  - `references/linux/sound/usb/format.c:114-125`: `if (snd_usb_is_big_endian_format(chip, fp)) pcm_formats |= SNDRV_PCM_FMTBIT_S16_BE; /* grrr, big endian!! */` and the same for `S24_3BE`.
  - `references/linux/sound/usb/quirks.c:1819-1829`: `case USB_ID(0x0763, 0x2003): /* M-Audio Audiophile USB */ if (chip->setup == 0x00 || fp->altsetting == 1 || ... == 3) return 1;` and `case USB_ID(0x0763, 0x2012): /* M-Audio Fast Track Pro */ if (fp->altsetting == 2 || 3 || 5 || 6) return 1;`. With the default `device_setup`, every Audiophile alternate is BE. Fast Track Pro alts 2, 3, 5 and 6 (24-bit) are BE.
  - `references/linux/sound/usb/quirks.c:1700-1701` and `1583-1620` (`fasttrackpro_skip_setting_quirk`): with the default setup ALSA keeps only alt 1 (16-bit LE) on the Fast Track Pro, so the BE alternates are not even offered.
- Spec: `references/usb-if/text/uac1_frmts10.txt:451` (PCM is left-justified two's complement; USB is LE). These devices violate it, and ALSA's quirk exists for that reason.
- What goes wrong for the user: on an Audiophile USB, any PCM stream is sent byte-swapped and plays as full-scale noise. On a Fast Track Pro, a 24-bit request selects alt 2 or 3 (BE) and plays as loud noise. A 16-bit request picks alt 1 and works. This is a hearing and speaker risk at normal volume settings.
- Suggested fix: add a per-(VID, PID, alt) big-endian PCM flag that matches `snd_usb_is_big_endian_format`, and byte-swap in `encode_usb_pcm_slots` (2- and 3-byte slots). Alternatively, refuse those alternates, and for Fast Track Pro mirror ALSA's default alt-1-only policy. Playback must not go through unchanged.

### FMT-3: Type I "format 0" alternates are discarded; ALSA plays them as PCM
- Severity: Medium (the affected device plays no sound at all, but such devices are uncommon) · Type: missing-functionality · Confidence: medium
- Our code:
  - `crates/usbdac-core/src/transport/native_dsd.rs:655-665` (`uac2_primary_format`) returns `0` when bmFormats has none of D0-D2 set. `crates/usbdac-core/src/transport/scan.rs:2967-2971` copies UAC1 `wFormatTag` as is (0 stays 0).
  - `crates/usbdac-core/src/transport/scan.rs:1859-1868` (stream selection): `bits & (1 << (tag - 1)) != 0` / `format_tag == tag`, otherwise `continue`. `transport/negotiate.rs:1685-1692` refuses the same alternates, `scan.rs:3173-3180` (`alt_format`) maps tag 0 to `AltFormat::Other`, and `descriptors/validation.rs:54-59` rejects `w_format_tag == 0`.
- ALSA reference: `references/linux/sound/usb/format.c:91-97`: `if ((pcm_formats == 0) && (format == 0 || format == BIT(UAC_FORMAT_TYPE_I_UNDEFINED))) { /* some devices don't define this correctly... */ ... processed as PCM; format = BIT(UAC_FORMAT_TYPE_I_PCM); }`. It also treats an invalid UAC1 tag `>= 64` as PCM (`format.c:43-49`).
- Spec: `references/usb-if/text/uac2_audio20.txt:4072-4075` (bmFormats must have a bit set for each usable format). Such devices violate it, and ALSA works around them.
- What goes wrong for the user: on a DAC whose AS descriptor reports bmFormats = 0 (UAC2) or wFormatTag = 0 (TYPE_I_UNDEFINED, UAC1), every alternate is ignored. The device shows no playable PCM format and cannot be opened, though it works on Linux.
- Suggested fix: when the RAW_DATA bit is clear and no D0-D4 bit is set (UAC2), or when wFormatTag is 0 (UAC1), treat the alternate as PCM. Follow ALSA here, gated on valid Type I subslot/bit-resolution geometry.

### FMT-4: QUIRK_FLAG_DSD_RAW exact rows missing compared with the pinned reference
- Severity: Low · Type: missing-functionality · Confidence: high
- Our code: `crates/usbdac-core/src/quirk/source.rs` (199 rows; the header says "ALSA v7.3"). `resolve()` (`source.rs:2100-2107`) stops at the first exact row, so these devices get no `Quirk::RawDsd32Be` (`source.rs:101`), which `native_dsd.rs:597-610` (`source_native_dsd_policy`) needs.
- ALSA reference (`references/linux/sound/usb/quirks.c`, commit 7cd8495c0f16): `2811 DEVICE_FLG(0x262a, 0x0001, /* Fosi Audio DS2 */ QUIRK_FLAG_DSD_RAW)`, `2815 DEVICE_FLG(0x262a, 0x1a0b, /* iBasso Macaron */ ...DSD_RAW)`, `2853 DEVICE_FLG(0x3302, 0x39c3, /* NiceHCK Octave */ ...DSD_RAW)`, `2859 DEVICE_FLG(0x35d8, 0x011d, /* MOONDROP DAWN PRO2 */ ...DSD_RAW)`. These rows are applied through `quirks.c:2341` `if ((chip->quirk_flags & QUIRK_FLAG_DSD_RAW) && fp->dsd_raw) return SNDRV_PCM_FMTBIT_DSD_U32_BE;`.
- What goes wrong for the user: with `QuirkPolicy::SourceBacked`, these four current DAC dongles offer only DoP (or PCM) where Linux offers native DSD_U32_BE. The default `VerifiedOnly` policy is not affected.
- Suggested fix: regenerate `SOURCE_QUIRKS` against the pinned reference (other non-DSD rows are also missing, for example `0644:8047`, `2bdf:0280` and `3703:2000`; the QUIRK area covers those). Note that 262a:0001 already has a built-in clock entry in `quirk.rs:97-102`.

### FMT-5: Channel map turns over-populated or zero masks into "unnamed" where ALSA still labels channels
- Severity: Low (reporting only; wire order is unchanged) · Type: spec-nonconformance (partial) / parity · Confidence: high
- Our code:
  - `crates/usbdac-core/src/capture.rs:123`: `if channels == 0 || mask >> bits != 0 || mask.count_ones() > u32::from(channels) { return Err(InvalidChannelMap) }`, which `playback_map.rs:116` turns into `unnamed(channels)`. Any set reserved bit (UAC1 D12-D15, UAC2 D27-D30) also makes the whole map unnamed.
  - `playback_map.rs:157`: a zero mask with no usable terminal leaves every channel `Unspecified`, stereo included.
- ALSA reference: `references/linux/sound/usb/stream.c:303-317` (`convert_chmap`). It assigns positions for set bits until `c == chmap->channels` (truncation) and ignores unknown high bits. With no mask, it guesses `MONO` for 1 channel, otherwise FL, FR, FC... ("guess something to make sure the channel map is not skipped entirely").
- Spec: `references/usb-if/text/uac2_audio20.txt:2163-2170` §4.1: "the first [Number_Of_Bits_Set] channels take the spatial positions". The spec does not define the case with more bits than channels, and ALSA truncates there.
- What goes wrong for the user: a 2-channel alternate that copies a 5.1 `bmChannelConfig` (seen on multi-alt XMOS firmware) is reported with no positions instead of FL/FR. A host that routes by the reported map may refuse the device or down-mix needlessly. Audio itself is unaffected.
- Suggested fix: when popcount > channels, label the first `channels` set bits, and ignore reserved bits rather than rejecting the whole map. A zero-mask guess is optional, since the unnamed policy is documented in `alsa-parity.md:807-821`.

### FMT-6: PLAYBACK_FIRST bootstrap silence is all-zero bytes even for unsigned 8-bit streams
- Severity: Low · Type: bug · Confidence: high (code), low (practical exposure)
- Our code: `crates/usbdac-core/src/transport/output.rs:5-31` (`nominal_pcm_silence`): `transfer_buffer: vec![0; bytes]`. It is used for every bootstrap transfer at `output.rs:1157-1162` and `1325-1330`. The gate at `output.rs:842-845` excludes only DSD/DoP (`playback_format.dsd_transport == DsdTransportMode::None`), not PCM8, while `scan.rs:236` admits PCM8 for standard implicit feedback.
- ALSA reference: `references/linux/sound/usb/endpoint.c:1135-1136` uses `case SNDRV_PCM_FORMAT_U8: ep->silence_value = 0x80;` for every silent packet (`endpoint.c:309-310`).
- What goes wrong for the user: a U8 stream on a PLAYBACK_FIRST implicit-feedback device starts with a burst of full-negative DC (0x00), which causes a pop at stream start.
- Suggested fix: build the bootstrap through `wire_silence_sample` and the encoder, or fill with 0x80 when `candidate.format_tag == FORMAT_TAG_PCM8`.

### FMT-7: An alternate advertising both PCM and IEEE_FLOAT at 4/32 is dropped entirely
- Severity: Low · Type: parity (conservative deviation) · Confidence: medium
- Our code: `crates/usbdac-core/src/transport/scan.rs:15-23` (`ambiguous_type_i_pcm`) and `scan.rs:3050-3052` (`if ambiguous_type_i_pcm(uac2_formats, subslot_size, bit_resolution) { return None; }`). The alternate is removed from discovery and selection, so even a plain signed-PCM request cannot use it.
- ALSA reference: `references/linux/sound/usb/format.c:127-128` and `146-147` add both `S32_LE` and `FLOAT_LE` to the same alternate and let the application pick.
- Spec: `references/usb-if/text/uac2_audio20.txt:4072-4075` allows several formats per alternate ("only allowed to group related Audio Data Formats ... handled by one decoder"). The active format can be read with the AS Audio Data Format Control (`uac2_audio20.txt:6456-6468`).
- What goes wrong for the user: on a device whose only 32-bit alternate reports bmFormats = 0x05, 32-bit playback disappears (or the device has no playable alternate) even for ordinary integer PCM.
- Suggested fix: keep the alternate and select PCM for integer requests, as ALSA does. If proof is wanted, read the AS Audio Data Format Control when it is advertised. Refuse only a float request whose format cannot be confirmed.

---

## Verified correct

- **PCM subslot layout**: left-justified, LE, low bits padded/masked for 2/3/4-byte slots and bBitResolution below the container (`encode.rs:233-271`, `encode.rs:313-341`; ring decode `ring.rs:450-458`). This matches `uac2_frmts20.txt:570-574` §2.3.1.7.1 and `uac1_frmts10.txt:451`. Write/encode round-trips exactly for 16/2, 24/3, 24/4, 32/4 and 8/1.
- **PCM8**: bias via `^0x80` and wire silence 0x80 (`ring.rs:453-455`, `encode.rs:132-140`; `wire_silence_sample(None)=0` → 0x80). This matches `uac2_frmts20.txt:577-580` §2.3.1.7.2 and `endpoint.c:1135-1136`. Selection requires subslot 1 / 8 bits (`negotiate.rs:1710-1716`).
- **IEEE float**: bits are preserved exactly (subslot 4, `bit_resolution >= 32`, `encode.rs:251-255`), silence is +0, and software gain is refused for float/U8/DSD (`shared.rs:182-189`).
- **DoP word layout**: `[newer, older, marker]` LE for 3-byte slots and `[0, newer, older, marker]` for 4-byte slots (`encode.rs:278-293`; pack `playback.rs:1906-1915`, unpack `playback.rs:1985-1992`). This matches `pcm.c:1430-1471` (DSD_U16_LE source, marker as MSB). One marker is shared by all channels of a frame and alternates per frame (`ring.rs:538-546`), as in `pcm.c:1452-1456`.
- **DoP silence**: 0x69 payload with valid alternating markers during pause, flush refill and underrun padding (`ring.rs:503-528`, `550-556`). ALSA's own silent URBs memset the marker bytes to 0x69 too (`endpoint.c:309-310`, `1138-1143`). Our behaviour is better there, and the only discontinuity is FMT-1.
- **Native DSD byte grouping**: chronological MSB-first bytes are grouped per channel. BE gives oldest byte first (DSD_U32_BE / U16_BE), LE gives oldest byte as the word MSB (DSD_U32_LE / U16_LE), and optional bit reversal is applied per byte (`encode.rs:162-204`). UAC3 uses an 8-byte LE64 word with D63 oldest (`adc3.rs:258-263`), matching `uac3_frmts30.txt:494-501` §2.3.1.6.5.
- **Native DSD wire rate**: `bit_rate / (8*word_bytes)` (`native_dsd.rs:629-639`), for example DSD64 U32 = 88.2 kHz, as ALSA uses. DSD silence is 0x69 (`ring.rs:552`, `endpoint.c:1138-1143`). The drain tail is padded with 0x69 (`playback.rs:1845-1855`).
- **Built-in DSD alternate tables**: the exact XMOS alt-2/alt-3 BE lists, 16d0:0a23 and the Amanero 071a revision split (0x199 LE, 0x19b/0x203 BE) all match `quirks.c:2251-2321` row for row (`native_dsd.rs:40-78`). A matched DSD alternate drops its PCM spelling (`native_dsd.rs:614-618`, `scan.rs:1883-1888`), as in `format.c:158-160` (`if (dsd_formats && !fp->dsd_dop) pcm_formats = dsd_formats;`). The RAW_DATA rule requires the D31 bit (`native_dsd.rs:597-610`), as in `quirks.c:2341`.
- **DSD to PCM converter bit order**: the coefficient index grows with sample age across bytes and bits (`dsd_pcm.rs:103-110`, `157-168`), which is consistent with the oldest bit being in bit 7.
- **Channel-map sources**: UAC2 uses the AS bmChannelConfig, falling back to the linked input terminal only when the channel counts are equal. UAC1 uses the linked input terminal's wChannelConfig at equal count (`playback_map.rs:107-157`). This matches `stream.c:758`, `783-795` and `862-865`. Bit-to-position tables match `stream.c:242-287` (UAC1 12 bits, UAC2 27 bits). D31 Raw Data is treated as non-positional (`capture.rs:80-88`, `uac2_audio20.txt:2162`).
- **Alternate selection**: requires the exact format bit and channel count, valid bits equal to the requested depth (a documented bit-perfect policy), and the smallest sufficient container (`negotiate.rs:1680-1740`). Candidates are ranked by sync admission, container preference, penalty and packet headroom (`scan.rs:2192-2214`). The packet-capacity check uses the per-service-interval maximum (`scan.rs:2090`).
