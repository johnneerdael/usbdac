# DESC (second pass): descriptor parsing, stream/format discovery, per-alternate rate filters

Checkout: `review-wt` at `03ca642`. Read end to end:
- the DESC-1, DESC-2, CLK-3 and CLK-4/R2 commits (`c3d1e59`, `c997a60`, `a0a561a`, `6cc12d6`, `e11ff78`, `e985c23`);
- `scan::parse_streaming_extra`, `select_stream_candidates`, `build_usb_capability_model`, `alternate_rate_ranges` and `cached_stream_rate_ranges`;
- `rate_filters.rs`, `capture_stream::capture_format` and `retain_capture_alternate_rates`;
- the negotiate shape, certification and model predicates, the `api.rs` candidate loops and `playback.rs` planning;
- the ADC3 PCM admission and `descriptors/uac3.rs::parse_as_header`;
- the Kotlin `OutputSelector`/`PcmAlternateSupport`, as the Android consumer of the DESC-2 change.

---

### DESC2-1: The DESC-2 fix never reaches the transport: the cached-model gates and the Kotlin selector still match `valid_bits` exactly, so a 20-bit-only DAC is still refused
- Medium · regression (incomplete fix) · Confidence: high
- Our code:
  - `crates/usbdac-core/src/transport/negotiate.rs:1519-1527` (`model_excludes`):
    `alt.format == expected && alt.channels == format.channels && alt.valid_bits == format.bit_depth` … `if matching.peek().is_none() { return model.exclusion_snapshot_complete; }`
  - `negotiate.rs:1458-1462` (`rates_for_format`): `|| alt.valid_bits != format.bit_depth { continue; }`
  - `crates/usbdac-core/src/transport/api.rs:196-210` (`model_refusal`) runs `model_excludes` before every candidate:
    - in `negotiate_candidate_batch` (`api.rs:332`, `map_while(model_refusal)`) and `negotiate_batch_ranked` (`api.rs:398-403`, `if let Some(error) = excluded(request) { … continue; }`), which `resolve_playback` → `negotiate_playback_candidates` (`playback.rs:793-795`, `api.rs:282-285`) and `Dac::negotiate_candidates` use;
    - in the `NearestSupported` path of `negotiate` (`api.rs:171-179`).
  - Kotlin, the Android library (unchanged on this branch):
    - `android/usbdac/src/main/kotlin/dev/usbdac/OutputSelector.kt:828` `if (alt.validBits !in listOf(16, 24, 32)) continue`;
    - `PcmAlternateSupport.kt:20` `alt.validBits != request.bitDepth || …` → false.
  - The DESC-2 change itself sits only in the selector and the Rust planner. `negotiate.rs:1694-1708` (`alternate_carries_depth`) and `capabilities.rs:197-206` (`pcm_request_depth`) map 3/20 to a 24-bit request. `playback.rs:408-419` builds `StreamRequest::pcm(rate, ch, 24)` for that alternate. `api.rs:576-585` (`negotiation_matches`) accepts the result.
- ALSA reference: `references/linux/sound/usb/format.c:88` `fp->fmt_bits = sample_width;` and `format.c:111-125`, `switch (sample_bytes) { … case 3: … pcm_formats |= SNDRV_PCM_FMTBIT_S24_3LE;`. The format table that `hw_rule_format` checks comes from the subslot alone, so a 3/20 alternate is S24_3LE in it.
- Spec: `references/usb-if/text/uac2_frmts20.txt:506-510` (Frmts20 §2.3.1.3): "a valid transfer can take place as long as the reported audio subslot size (bSubslotSize) is respected … the device will either discard trailing significant bits … or interpret trailing zeros as significant bits".
- Introduced by: DESC-2 (`a0a561a`). The change updated `transport_compatibility_penalty`, `descriptor_exclusion`, `alt_shape_evidence` and `uac1_type_i_excludes`. It did not update `model_excludes`, `rates_for_format` or the Kotlin selector.
- What goes wrong for the user: take the DAC DESC-2 targeted, whose only PCM alternate is 3/20 (or 4/20, 2/12, 4/28). Its descriptors parse fully, so `exclusion_snapshot_complete` is true (`scan.rs:1806-1836`).
  - Rust: `resolve_playback` plans the 24-bit request. `model_refusal` then refuses it with "the DAC's capability model excludes 48000 Hz 24-bit 2-channel PCM; no USB request was made", and every other planned candidate the same way.
  - Android: `negotiatePcmCandidates` drops the alternate before it negotiates and throws "no descriptor-proven permitted PCM candidate". Meanwhile `PcmSupportSnapshot.support` (`OutputSelector.kt:209-211`) widens to `bitDepth = 20` and reports `WITH_PROCESSING`, so the app is promised a route that then fails.
  - Only an `Exact` `Dac::negotiate` call outside the planners reaches `select_stream_candidates`. The user-visible outcome is the one DESC-2 described: no playback. The planner test (`playback.rs` `a_20_bit_alternate_is_planned_as_a_24_bit_request_and_never_exact`) uses a model negotiator, so it does not catch this.
- Suggested fix:
  - Rust: in `model_excludes` and `rates_for_format`, replace `alt.valid_bits == format.bit_depth` with the same rule as `alternate_carries_depth`. That is `pcm_request_depth(alt.subslot_bytes, alt.valid_bits) == Some(format.bit_depth)` for signed PCM, and exact for float/U8.
  - Kotlin: mirror `pcm_request_depth`. Admit an alternate whose request depth equals `request.bitDepth`, add its pair under that depth at line 828, and match the negotiated `validBits` to the alternate's own bits, not the request's. Also keep `PcmSupportSnapshot` from widening to a non-standard depth.
  - Add one test that drives `resolve_playback` through `model_refusal` with a cached model holding a 3/20 alternate.

### DESC2-2: Capture rejects Focusrite's 10-byte Format Type I, so the R2 max-rate rule is dead code and those capture alternates are invisible under any policy
- Medium · bug (residual DESC-9 now blocks the R2 fix) · Confidence: high on the code path, medium on which models carry the extension
- Our code:
  - `crates/usbdac-core/src/transport/capture_stream.rs:344` (`capture_format`, UAC2): `if general.len() != 16 || general[5] != 1 || pcm.len() != 6 { return None; }`. A 10-byte Format Type I yields no `CaptureEndpoint`.
  - R2's rule: `capture_stream.rs:1189-1245` (`retain_capture_alternate_rates`) calls `AlternateRateRule::for_alternate`. That function's max-rate branch needs `format[0] == 10` (`rate_filters.rs:71-77`), but it only ever sees candidates that `capture_candidates` built, and those all have 6-byte formats. The R2 tests (`capture_stream.rs:4496-4588`) use only 6-byte fixtures and the alt-number convention.
  - Playback accepts the same bytes: `scan.rs:3176-3179` `} else if extra.len() >= 6 { subslot_size = Some(extra[4]); …`.
- ALSA reference:
  - `references/linux/sound/usb/format.c:328-329` (the Focusrite rule needs "Format Type descriptor bLength == 10: non-standard extension with max sample rate in bytes 6..9") and `format.c:368-369` `if (fmt[0] == 10) { /* bLength */ max_rate = combine_quad(&fmt[6]);`.
  - The no-extension convention is "only seen in Scarlett 18i8 3rd Gen playback" (`format.c:336-338`). So the 10-byte form is the normal case on multi-alternate Focusrite interfaces, capture included.
  - ALSA requires only a minimum length: `references/linux/sound/usb/stream.c:823-829` `((protocol == UAC_VERSION_2) && (fmt->bLength < 6))`.
- Introduced by: not a regression. First-pass DESC-9 (Low) was left open, but R2 (`e985c23`) depends on it: the residual "a Focusrite or PreSonus Studio capture at a rate one alternate excludes" cannot be validated, because a Focusrite input alternate with the extension never becomes a candidate. DESC-9 rated prevalence low. The Focusrite extension makes it a mainstream device family, and the project ships Scarlett routing support (`crates/usbdac-core/src/scarlett/`).
- What goes wrong for the user: on a Focusrite interface whose input alternates carry the 10-byte Format Type, capture and duplex find no class capture candidate, under every quirk policy. The microphone or instrument input is unavailable. Playback on the same device works.
- Suggested fix: in `capture_format`, accept `pcm.len() >= 6` for UAC2 and `>= 8` / `>= 8 + 3n` / `>= 14` for UAC1 (the DESC-9 fix). Add an R2 test with a 10-byte Focusrite capture format, with and without VAL_ALT.

### DESC2-3: No fixed 48 kHz table for UAC2 devices whose clock RANGE request fails (Line 6 Helix family, RØDECaster Pro); with no rates published, no planner offers any PCM
- Medium · missing-functionality · Confidence: high on the code path, medium on how these devices fail through usbfs
- Our code:
  - A failed GET_RANGE becomes an empty list: `crates/usbdac-core/src/transport/clock.rs:1294-1305` (`discover_stream_sample_rate_ranges`), `Err(error) => { dev_eprintln!("[USB] GET_RANGE probe failed …"); Vec::new() }`, and likewise `scan.rs:959` (`.unwrap_or_default()`).
  - The capability alternate then has no `sample_rates` and no `rate_ranges`.
  - The Rust planner enumerates rates only from those lists (`playback.rs:296-335`). Kotlin builds `pairs` only from them (`OutputSelector.kt:827-831`), then `throw … "no descriptor-proven permitted PCM candidate"` (`OutputSelector.kt:864`). The exact-only branch at `OutputSelector.kt:779` is taken only when `altSettings` is empty.
  - No code references `0e41:*` or `19f7:0011`.
- ALSA reference:
  - `references/linux/sound/usb/format.c:486-509` (`line6_parse_audio_format_rates_quirk`): "Line6 Helix series and the Rode Rodecaster Pro don't support the UAC2_CS_RANGE usb function call. Return a static table of known clock rates." It covers `0e41:4241/4242/4244/4246/4253/4247/4248/4249/424a/424b` and `19f7:0011` → `return set_fixed_rate(fp, 48000, SNDRV_PCM_RATE_48000);`.
  - It is applied when the RANGE read fails, at `format.c:638-660` (`/* line6 helix devices don't support UAC2_CS_CONTROL_SAM_FREQ call */ ret_l6 = line6_parse_audio_format_rates_quirk(chip, fp);`).
- What goes wrong for the user: on Android, `OutputSelector` refuses direct USB output for these devices at every rate. That includes 48 kHz, the only rate they run. Rust `resolve_playback` cannot plan a fallback either. Only an exact 48 kHz `negotiate` happens to work. Linux plays them at 48 kHz out of the box.
- Suggested fix: add an exact-ID rule. When the clock RANGE read fails on these 11 IDs, publish `{48000, 48000, 0}` for the alternate. Under the "only removes or fixes rates" reasoning used for LIFE-1, this could apply under the default policy. Optionally, publish nothing for any other UAC2 alternate whose RANGE read failed, which is ALSA's behaviour, instead of an empty "no information" list the planners cannot use.

### DESC2-4: The per-alternate rate rule is skipped on two playback paths: an empty or failed clock RANGE, and the standard implicit-feedback grid
- Low · bug (incomplete CLK-4 port) · Confidence: high on the code path, medium on which devices take these paths
- Our code:
  - **Empty RANGE:**
    - `crates/usbdac-core/src/transport/scan.rs:880-882` (`alternate_rate_ranges`): `if is_uac1 || ranges.is_empty() { return Some(ranges); }`. No rule applies.
    - `select_stream_candidates` then admits any rate (`scan.rs:2028-2036`, `!sample_rate_ranges.is_empty() && …`).
    - Negotiation programs the rate when the RANGE is still unreadable (`negotiate.rs:867-870`, `… || supported_ranges.is_none()`).
    - Capture applies the rule in the same case: `capture_stream.rs:1234` `if rule.allows(rate) || clock_ranges(candidate).iter().any(|range| range.res == 1)`, which is R2's documented "an unreadable RANGE applies the rule".
  - **Implicit grid:**
    - For an `only_standard_implicit` alternate, `scan.rs:1201-1203` sets `sample_rate_ranges` to empty, so the rule is skipped as above.
    - The published rates then come from `standard_grid_cache` → `get_wire_frequency_ranges(...)` unfiltered (`scan.rs:1307-1325`), through `standard_implicit_routes` (`scan.rs:628-665`), into each `alt.rate_ranges` (`scan.rs:1488-1505`).
- ALSA reference:
  - `references/linux/sound/usb/format.c:448-466`: the rules run inside the RANGE parser for every audioformat.
  - `format.c:280-284`, PreSonus: "If we don't filter out the unsupported rates and attempt to configure the card, it will hang refusing to do any further audio I/O until a hard reset is performed".
  - When the RANGE read fails, ALSA does not offer the alternate at all (`format.c:653`, `goto err`).
- Introduced by: CLK-4 (`e11ff78`).
- What goes wrong for the user:
  - A PreSonus Studio 1810c/1824c/1824 or Focusrite device whose RANGE read fails transiently, under SourceBacked, can be programmed to a rate that ALSA forbids on the chosen alternate. On the PreSonus that hangs the device until a power cycle.
  - If such a device uses implicit feedback on playback, `Dac::capabilities` advertises rates per alternate that the selector will refuse. The Kotlin and Rust planners may then build candidates that fail at negotiation.
  - In practice, ranking by smallest spare packet capacity (`scan.rs:2285-2310`) usually steers to the right alternate.
- Suggested fix:
  - On playback, apply the rule to the requested rate when the list is empty, as capture does, and treat an alternate the rule leaves with nothing as not offered.
  - Run `filter_alternate_rates` on the grid's ranges per alternate before `standard_implicit_routes`.

### DESC2-5: ALSA's UAC1 rate-table device corrections are not ported (Jabra Evolve 65, C-Media CM6501/CM6206/Ozone Z90, Creative VF0420/VF0470)
- Low · missing-functionality · Confidence: high that they are absent, low on impact
- Our code: `crates/usbdac-core/src/transport/scan.rs:3157-3173` (`parse_streaming_extra`, UAC1 discrete rates) publishes every rate verbatim. No code references `0b0e:030b/030c`, `0d8c:0201/0102/0078`, `0ccd:00b1` or `041e:4064/4068`.
- ALSA reference: `references/linux/sound/usb/format.c:234-248`:
  - C-Media alt 5 with `maxpacksize == 392` that reports 48 kHz is `rate = 96000;`.
  - Creative VF0420/VF0470 16 kHz is `rate = 8000;`.

  `format.c:266-271`, Jabra Evolve 65: "only 48kHz for playback while keeping 16kHz for capture", `return set_fixed_rate(fp, 48000, SNDRV_PCM_RATE_48000);`.
- What goes wrong for the user:
  - On a CM6501-family card, a 48 kHz request can land on the mislabelled 96 kHz alternate and play at the wrong speed.
  - On the Jabra Evolve 65, a non-48 kHz playback rate from its table is accepted and plays wrongly or not at all.
  - The Creative webcam's capture rate is mislabelled.
- Suggested fix: port the three corrections as exact-ID rate rewrites on the UAC1 table, applied where CLK-3 builds the per-alternate table.

### DESC2-6: DESC-1 and DESC-2 were not carried to UAC3 (ADC3): playback needs bBitResolution exactly 16/24/32, and the AS header parser drops bitres > slot and bmFormats == 0
- Low · spec-nonconformance (incomplete fix) · Confidence: high on the code path, low on prevalence (full UAC3 devices are rare)
- Our code:
  - `crates/usbdac-core/src/transport/adc3.rs:223-227` (`adc3_pcm_encoding`, playback): `(!capture && matches!(header.subslot_size, 2..=4) && matches!(header.bit_resolution, 16 | 24 | 32))`. The admission at `adc3.rs:4556-4559` is exact (`requested.bit_depth == candidate.bit_resolution`).
  - `crates/usbdac-core/src/descriptors/uac3.rs:72` (`parse_as_header`): `if formats == 0 || d[18] == 0 || d[19] == 0 || u16::from(d[19]) > u16::from(d[18]) * 8 { return Err(invalid("invalid AS format geometry")); }`. This applies to both directions.
- ALSA reference:
  - `references/linux/sound/usb/format.c:71-75`: UAC3 uses `sample_width = as->bBitResolution; sample_bytes = as->bSubslotSize;`. It then takes the same subslot-sized path (`format.c:105-125`, which only logs "sample bitwidth %d in over sample bytes %d").
  - For bmFormats with no Type I bit, `format.c:913-916` sets `fp->fmt_type = UAC_FORMAT_TYPE_III`, which `format.c:750-767` plays as S16_LE.
- Spec: `references/usb-if/text/uac3_frmts30.txt:416-422`: "AudioStreaming endpoints shall be constructed in such a way that a valid transfer can take place as long as the reported audio subslot size (bSubslotSize) is respected … the device will either discard trailing significant bits … or interpret trailing zeroes as significant bits".
- Introduced by: DESC-2 (`a0a561a`) and DESC-1 (`c3d1e59`) cover UAC1/UAC2 only. The first-pass DESC-2 row named `adc3.rs:223-227`, and the resolution does not list UAC3 as a residual.
- What goes wrong for the user: a full UAC3 DAC with a 20-bit alternate, or one with bitres > subslot*8, is still refused as UAC1/UAC2 devices were before. One with bmFormats 0 fails discovery for that alternate.
- Suggested fix: reuse `container_bit_resolution` and `pcm_request_depth` in `adc3_pcm_encoding` and `adc3_candidate_matches_ranges`. In `parse_as_header`, clamp rather than reject bitres > slot. Either treat bmFormats 0 as PCM, or document it as a deliberate deviation from ALSA's Type III fallback.

---

## Verified correct
- **DESC-1 (UAC2 bmFormats 0, UAC1 tag 0 or >= 64 as PCM):**
  - `scan.rs:3046-3066` (`uac1_type_i_format_tag`, `uac2_type_i_formats`) matches `format.c:43-49` and `91-97`.
  - RAW_DATA alone (`0x8000_0000`) stays non-PCM, as `format.c:60-66` marks it SPECIAL first. Tags 2-63 keep their value, so A-law, mu-law and the undefined tags never become PCM.
  - The tag maps to PCM only for Type I: UAC1 subslot and bitres come only from a Type I Format descriptor (`scan.rs:3138-3143`), so a Type II or III alternate with tag 0x1001 or 0x2001 still fails `subslot_size?` (`scan.rs:3192`).
  - Applied in capture at `capture_stream.rs:303-305` and `345`. `complete_uac2_type_i` agrees (`negotiate.rs:398-405`).
  - The internal `FORMAT_TAG_DSD = 0xffff` (`mod.rs:104`) can no longer be produced from a UAC1 descriptor tag. That is correct.
  - The compatibility DSD profiles stay native-only regardless of bmFormats (`native_dsd.rs:614-618`, `591-594`), so a zero-bitmap DSD alternate is never offered for PCM, matching `format.c:154-156`.
- **DESC-2 container clamp:**
  - `container_bit_resolution` (`scan.rs:3075-3085`) clamps only for subslots 1-4, and the encoder applies the same clamp (`encode.rs:238`).
  - The masked 4-byte path keeps the top `bit_resolution` bits (`encode.rs:262-270`).
  - Truncating alternates rank last: penalty +8 (`negotiate.rs:1762-1770`), and with `prefer_padded_24bit` the container rank is 2 (`scan.rs:3375-3379`).
  - `pcm_truncated` blocks the bit-perfect claim (`stream_open.rs:1895`). DoP, U8 and float keep exact matching (`negotiate.rs:1694-1708`).
  - `complete_uac2_type_i` and `uac1_type_i_excludes` treat bitres > slot as uncertified, never as absent (`negotiate.rs:414`, `121`). That is conservative.
- **CLK-3:** `cached_stream_rate_ranges` (`scan.rs:916-929`) returns a descriptor-parsed UAC1 table per alternate and caches only the clock query. Both discovery passes use it (`scan.rs:1204`, `1988`).
- **CLK-4 rule semantics** (`rate_filters.rs`):
  - VAL_ALT is read as bmControls D2 (`rate_filters.rs:70`), matching `audio-v2.h:34-37` with `UAC2_AS_VAL_ALT_SETTINGS = 0x02` (`audio-v2.h:430`).
  - The bLength==10 max-rate branch with and without VAL_ALT, including the fallthrough set, matches `format.c:368-389`.
  - The convention needs `num_altsetting > 2` and alternates 1-3 only (`format.c:393-406`). The callers pass `interface.descriptors().count()`, which includes alt 0, as `num_altsetting` does.
  - PreSonus matches `format.c:288-305` and `450-461`. RES=1 leaves the table alone (`format.c:436-446`), and RES=0 yields the minimum only (`format.c:477-479`). The rule applies to UAC2 only, never to the UAC1 tables (`format.c` runs it only in the v2/v3 parser).
  - The alternate number is `bAlternateSetting` (`descriptor.setting_number()`), as `fp->altsetting` is.
- **Selection and live recovery use the filtered list:** `select_stream_candidates` applies the rule before the rate check (`scan.rs:2005-2036`), and `uac2_live_alternate` re-selects only through it (`uac2_live_alternate.rs:49`, `90`).
- **R2 capture:** `alt_count` counts alt 0 (`capture_stream.rs:1212-1215`). The rule reads only the alternate's CS_INTERFACE descriptors (`1216-1221`), applies only to protocol 0x20 (`1204`), and is SourceBacked only (`1197-1199`).
