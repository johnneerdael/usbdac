# Configured signal snapshot: additive event 15

Status: approved by the engineering director for connected implementation, including the reviewed separation of original source precision from actual decoded precision. Approval covers additive event 15, coherent typed capture, explicit counter domains and restoration outcomes, bounded publication and unchanged legacy events below. Implementation and grouped verification remain outstanding; no device qualification or release is claimed.

Expose one coherent public configured playback snapshot in Kotlin and Rust, including requested/effective policy, real decoded/output PCM, ledger progress, logical volume and bounded continuity limitations. Reuse the current StateFlow/report callbacks and configured event machinery. This is an additive typed report, not a new observer framework or a PCM-block telemetry stream.

## Existing contracts and new identifier

Source inspection confirms event IDs 1..14 are currently assigned through `PlaybackWireIds`/`crates/usbdac-player/src/android/wire.rs`; configured event 14 is PLATFORM_DRM_VISIT_DETAIL. **Event15 is free in the event namespace.** Command 15 is already SET_PLAYER_MUTE in the separate command namespace and remains unchanged. Name event 15 `CONFIGURED_SIGNAL_SNAPSHOT` in explicit Kotlin/Rust constants; never serialize enum ordinals.

Leave event 14's existing exact schemaVersion 1 active nine-key object and inactive two-key object unchanged, including its positionContinuity=null rule. Leave minor<=1.5 event 9 PLATFORM_DRM_REPORT, every legacy event and their strict decoders unchanged. Event15 is emitted/accepted only when `wireMinor==CONFIGURED_MINOR==6 && configuredMode` and the configured binding is live. Older runtimes receive no event 15, and no legacy decoder is asked to ignore its unknown keys. Negotiate minor 6 only through its existing configured runtime gate.

Actual current sources are `SignalPathReport`, `ConfiguredProtectedPcmPolicy` and configured `EffectiveConfiguredProtectedPcmPolicy.fromFrozenConfiguration`, `LogicalDacVolumeSession.Snapshot`, `PlayerPcmProgress`, `PcmFrameRange` and `PlayerPcmTransformDependencies.snapshot/summaries`, plus actual selected target/Android route and retirement receipts. `PlayerPcmProgress` explicitly separates source ingestion, generated frames, nullable acceptedWireFrames/globalAcceptedWireFrames, pendingWireFrames, outputEpoch and poison/history/tail state. Dependency records are co-observed ranges with potentially shared SRC dependencies, not a proof of disjoint source-to-wire cuts. Reuse those facts; do not derive resampled source progress by scaling a physical counter.

## Public model and coherent capture

Add public immutable `ConfiguredSignalSnapshot`/nested value types to player-core and equivalent Rust model structs/enums exported from `lib.rs`. Expose `UsbDacPlayback.configuredSignal: StateFlow<ConfiguredSignalSnapshot?>` and Rust Android playback handle `configured_signal_snapshot() -> Option<&ConfiguredSignalSnapshot>`. Keep existing signalPath, platform_drm_visit_details and control-result accessors intact. New Kotlin type fields and Rust fields map exactly to the schema below; unavailable facts are nullable in both APIs.

Assemble the snapshot on the existing owned playback thread at a source/sink/route checkpoint, after the bounded write/transition operation and its receipts settle. Source/ledger fields are sampled there; asynchronous route/control/release callbacks post their immutable tagged fact to that same owner. Each fact must match the current diagnostic visit/selection/configuration/output/flush/volume generation before inclusion. A stale fact is null or retained only in its explicitly identified predecessor summary; it is never combined with a new output into one apparent live path. Publish one immutable object atomically. Do not combine independently timed flows in RustPlaybackHandle and call their latest values a coherent physical receipt.

Use monotonically increasing **diagnostic** IDs/revisions allocated by the existing Player report owner, with no equality/open authority. Do not serialize NativePcmOccurrence observer tokens, lease tokens, MediaPeriod UID objects, DacSession/stream identities, storage identities, native handles/pointers, source URIs/headers, license/crypto/key material or raw PCM. Public diagnostic visit/selection/output IDs are copied from report-safe IDs or freshly assigned counters; they are not capability tokens and cannot authorize any command.

The Kotlin runtime subscribes to this already-coherent configuredSignal flow and encodes event 15 through the existing bounded JSON event envelope helper (`PlaybackWire.dsdEvidence` or a renamed shared helper preserving all old layouts). RustPlaybackHandle emits only in its current BUILT configured state, with the existing global event nextSequence/ACK discipline. The Rust callback dispatch in `android/jni.rs` checks minor 6, kind 15, envelope and snapshot revision, then stores the typed latest value. Reuse current bridge-failure handling for malformed report bytes; do not hide parse failure as an empty snapshot.

## Exact event envelope

All integers in the envelope are big-endian. Body is UTF-8 compact JSON with no BOM/trailing data. Event bytes are:

| Offset | Type | Meaning |
|---|---|---|
| 0 | u8 | kind=15 |
| 1 | u64 | Existing positive global event sequence, at most i64::MAX |
| 9 | u32 | JSON byte length 1..8192 |
| 13 | exact length bytes | Schema below |

Require total length exactly 13+length. Reject malformed UTF-8, duplicate object keys, unknown/missing keys, unknown enum spellings, wrong JSON types, nonfinite floats, out-of-range integers and trailing bytes. JSON integers are parsed losslessly (Kotlin Long/Rust integer visitor), never via Double. No numeric strings or permissive JSONObject.opt coercion. The existing event 14 decoder remains untouched; event 15 uses small typed strict serializers/deserializers at its existing report seam, including duplicate-key rejection rather than parsing into a map that has already overwritten duplicates.

SchemaVersion is1. Active snapshot root has **exactly 12 keys**, serialized in the listed order for canonical Kotlin output (Rust decoding is object-order independent):

`schemaVersion`, `active`, `revision`, `terminal`, `binding`, `routing`, `decoded`, `target`, `progress`, `volume`, `codec`, `limitations`.

Values are schemaVersion=1, active=true, positive revision, boolean terminal, then the exact nested structures below. Every listed field is present even when null. An inactive clear object has exactly four keys: `{"schemaVersion":1,"active":false,"revision":N,"terminal":false}`. No other inactive fields are allowed. `active` means an available bound report, not playWhenReady; a final bound report can have active=true and terminal=true. Terminal capture precedes a later explicit clear/new visit when necessary.

### binding: exact six keys

| Key | Type/value |
|---|---|
| visit | Positive diagnostic visit ID |
| selectionRevision | Positive revision of selected source/period binding |
| configurationRevision | Nullable positive actual PCM/configured revision |
| ledgerEpoch | Nullable nonnegative source/ledger epoch |
| outputEpoch | Nullable nonnegative actual physical counter epoch |
| volumeGeneration | Nullable positive logical DAC-volume generation |

No public token string is added as a substitute for unknown binding. Null records absence of the corresponding actual mechanism; zero is not an unknown sentinel.

### routing: exact nine keys

| Key | Value |
|---|---|
| requestedPcm | `ANDROID_SYSTEM`, `SELECTED_DIGITAL`, `USB_PREFERRED`, `USB_REQUIRED` |
| requestedDrm | `FOLLOW_PCM`, `ANDROID`, `USB_PLATFORM_SECURITY`, `USB_PREFER_L3` |
| requestedSecurity | `PLATFORM_DEFAULT`, `PREFER_L3` |
| effectivePcm | Nullable one of the requestedPcm values, after current policy resolution |
| effectiveDrmTarget | Nullable `ANDROID`, `SELECTED_DIGITAL`, `USB_PREFERRED`, `USB_REQUIRED` |
| effectiveSecurity | Nullable `PLATFORM_DEFAULT`, `PREFER_L3` (effective **requested preference**, not proven CDM security level) |
| sessionTrust | Nullable `UNKNOWN`, `READABLE_PCM`, `SECURE_DECODER_REQUIRED` |
| actualOutput | Nullable `DIRECT_USB`, `ANDROID_SYSTEM`, `SELECTED_DIGITAL` |
| phase | `PENDING`, `ACTIVE`, `DRAINING`, `RETIRING`, `WAITING`, `ENDED`, `FAILED`, `UNRESOLVED` |

Requested fields come from the frozen configured intent, not guessed from actual output. Effective fields come from ConfiguredProtectedPcmPolicy and applied current route. Report actual platform security level only through a separately reviewed authoritative field in a future schema; this schema does not equate PREFER_L3, readable buffers or trust with measured L3. A clear source may have sessionTrust=null while its routing intent is still known.

### decoded: nullable object, exact eight keys when present

`kind`, `containerBits`, `validBits`, `sourceValidBits`, `rateHz`, `channels`, `layout`, `layoutEvidence`.

kind=`SIGNED_INTEGER` or `IEEE_FLOAT` describes the **actual decoded producer**. containerBits is its actual 8/16/24/32/64-bit sample container. validBits is nullable 1..containerBits for actual decoded integer precision when positively established, and always null for decoded float; an integer container alone does not prove every bit meaningful. Obtain these actual decoded facts from the current decoder output descriptor/Format and its bound numeric/padding evidence.

sourceValidBits has a separate immutable meaning: positively known **original integer source precision before this decoder/output conversion**, nullable 1..64, independent of decoded kind and containerBits. Populate it from the original admitted header/source descriptor or backend.sourcePrecisionBits whose provenance describes that original integer source. Do not populate it from PcmNumericDescriptor.validBits without an explicit original-source provenance binding, the current carrier width, codec.bits_per_coded_sample for an unrelated compressed representation, or legacy display fallbacks such as `sourceValidBits ?:32`. It remains null for an original floating source, a lossy encoded source without an original integer precision contract, or genuinely unknown provenance; decoding a known integer source to float does **not** make the original precision unknown.

Thus original integer 32 decoded to PCM16 reports `kind=SIGNED_INTEGER, containerBits=16, validBits=16` only when that decoded integer precision is actually known, and `sourceValidBits=32`. The same source decoded to float32 reports `kind=IEEE_FLOAT, containerBits=32, validBits=null, sourceValidBits=32`. Original integer24 transported in known MSB-aligned PCM32 can report containerBits=32/validBits=24/sourceValidBits=24 when each has its own evidence. A lossy codec returning PCM32 or float32 does not acquire original 32-bit integer precision. These facts must remain visible even when the conversion fails to preserve the source contract; never erase sourceValidBits to satisfy a decoded-width check.

rateHz 1..768000 and channels 1..32 are report representation bounds, not new decoder/destination support claims. layout is null or an ordered unique array of exactly channels known canonical role strings (maximum 32); layoutEvidence is null or `SOURCE_HEADER`, `DECODER_LAYOUT`, `TRUSTED_CALLER`, `UNKNOWN`. Unknown layout stays null even if channelCount is known; UNKNOWN evidence does not supply a named layout. Preserve decoded producer order separately from target order. No floating-original mantissa-depth field is added in schema 1; its existing source/codec descriptor can identify that format without inventing an integer valid-bit count.

Freeze this complete schema 1 canonical speaker-role map from the current `CaptureChannelPosition` source. For every listed enum value, serialize the exact same literal string through an explicit mapping table in Kotlin/Rust; never serialize enum ordinals or infer names from a later enum addition:

```text
FRONT_LEFT FRONT_RIGHT FRONT_CENTER LOW_FREQUENCY BACK_LEFT BACK_RIGHT
FRONT_LEFT_OF_CENTER FRONT_RIGHT_OF_CENTER BACK_CENTER SIDE_LEFT SIDE_RIGHT
TOP_CENTER TOP_FRONT_LEFT TOP_FRONT_CENTER TOP_FRONT_RIGHT TOP_BACK_LEFT
TOP_BACK_CENTER TOP_BACK_RIGHT TOP_FRONT_LEFT_OF_CENTER TOP_FRONT_RIGHT_OF_CENTER
LEFT_LOW_FREQUENCY RIGHT_LOW_FREQUENCY TOP_SIDE_LEFT TOP_SIDE_RIGHT
BOTTOM_CENTER BACK_LEFT_OF_CENTER BACK_RIGHT_OF_CENTER
SURROUND_DIRECT_LEFT SURROUND_DIRECT_RIGHT WIDE_LEFT WIDE_RIGHT LOW_FREQUENCY_2
```

These 32 literal names cover every currently named speaker role, including top-side/front-of-centre, bottom and separate left/right LF positions. `UNSPECIFIED`, `ADC3_INFORMATION` and `ADC3_AMBISONIC` are intentionally not speaker-role encodings: if any lane has one of those or an otherwise unrepresentable role, publish layout=null plus layout_unknown while preserving channels. Informational purpose/relationship and ambisonic topology do not become guessed speaker locations. Every known role string is ASCII and at most 32 bytes. Later enum additions require a reviewed schema mapping/version decision; ordinary current roles do not wait for implementation-time interpretation.

### target: nullable object, exact nine keys when present

`encoding`, `rateHz`, `counterRateHz`, `channels`, `slotBytes`, `validBits`, `layout`, `observedRoute`, `routeEvidence`.

encoding=`PCM_SIGNED`, `PCM_UNSIGNED8`, `PCM_FLOAT32`, `DOP`, `NATIVE_DSD` or `PLATFORM_ENCODED`; rateHz/counterRateHz are nullable positive rates at most12,288,000 (include actual DSD counter units), channels 1..32, slotBytes nullable 1..8, validBits nullable 1..64, layout nullable ordered unique roles as above. PCM_SIGNED validBits is the target's negotiated containing valid-bit contract, not original source precision. Float integer validBits is null. PLATFORM_ENCODED uses null PCM slot/valid bits/counter unless a genuinely separately defined carrier contract supplies them; do not infer decoded PCM from encoded channel metadata. Native DSD/DoP reports retain their existing distinct authoritative counters and may leave this general summary nullable rather than reinterpret DSD bits as PCM frames.

observedRoute is null or a sanitized public device label at most 64 UTF-8 bytes, never URI/address/serial/token. routeEvidence is null or `DIRECT_ATTACHMENT`, `OBSERVED_AUDIO_TRACK`, `REQUEST_ONLY`, `UNKNOWN`; REQUEST_ONLY never asserts the preferred endpoint was routed. Physical tuple comes from current selected/actual AudioOutput receipt, with no use of a stale requested Format as actual output. An encoded target's codec/payload identity is in codec below, separate from this tuple.

### progress: nullable object, exact eight keys when present

`source`, `playable`, `generated`, `accepted`, `presented`, `pendingFrames`, `certainty`, `summaries`.

Each range is null or an exact four-key object `{domain,epoch,start,endExclusive}`. domain is one of `SOURCE`, `PLAYABLE`, `TRANSFORM`, `WIRE`, `ANDROID`; epoch>=0; 0<=start<=endExclusive<=i64::MAX. SOURCE/playable/generated fields require their respective named domains; accepted and presented require the actual physical WIRE or ANDROID domain and matching output epoch. A target change may have separate predecessor and current physical epochs; never sum those counters into one range. pendingFrames is nullable nonnegative integer in the current transform target frame domain (documented by generated/current output contract); it is not a source-frame estimate. certainty=`EXACT_ACCEPTANCE`, `ACCEPTANCE_UNKNOWN`, `PRESENTATION_ESTIMATE`, `PRESENTATION_UNKNOWN` or `UNAVAILABLE`. This classification does not change the per-range authority: presented is populated only from an actual bound presentation receipt; estimated presentation is null here and explained by PRESENTATION_ESTIMATE/limitations.

summaries contains at most two co-observed compact dependency summaries. Each has exactly six keys: `source`, `playable`, `generated`, `accepted`, `sharedDependencies`, `terminal`; ranges follow the same rules, nullable where the actual PlayerPcmTransformSummary lacks originalSource. sharedDependencies is boolean and preserves resampler overlap semantics; terminal is boolean proven only by actual occurrence/physical terminal receipts. It is not a disjoint source-to-wire bijection. Choose the current occurrence and most recent retired predecessor, with explicit older-summary count in limitations if omitted. Never serialize 8192 dependency records, block keys, storage identities or PCM samples. Do not manufacture original source ranges from playable ingestion, playedFrames scaling or sourceTotal.

Use PlayerPcmProgress before/after receipts and PlayerPcmTransformDependencies ranges at the same capture checkpoint. acceptedWireFrames=null/poison state produces accepted=null and the corresponding limitation, not zero acceptance. Source end, converter tail completion, acceptance and presentation are distinct; terminal publication cannot be inferred solely from a fully copied ByteBuffer.

### volume: nullable object, exact eight keys when present

`playerGain`, `deviceLevel`, `muted`, `duck`, `desiredDb`, `observedDb`, `continuity`, `restoration`.

Gain/deviceLevel/duck are nullable finite numbers 0..1; muted nullable boolean; desiredDb/observedDb nullable finite numbers in the actual control range and report bound [-256,64] dB. Prefer null plus typed limitation if a device reports outside that range; never clamp a hardware fact to look valid. These are requested logical factors versus actual readback, not proof of acoustic loudness. continuity is null or `RETAINED_HARDWARE`, `LIMITED_HARDWARE_GAIN`, `BEST_EFFORT_OTHER_ROUTE`; restoration is null or `NOT_REQUESTED`, `KEPT`, `OWNED_SESSION`, `DEFERRED`, `COMPLETE`, `UNAVAILABLE`, `UNRESOLVED`. Map these explicitly using the original HandBack policy and actual transaction/retirement receipts, not the internal Restoration enum name alone: KEEP before final hand-back is NOT_REQUESTED, acknowledged KEEP plus actual final retirement is KEPT; OWNED_SESSION/DEFERRED/UNRESOLVED describe an actual pending RESTORE_ORIGINAL obligation; UNAVAILABLE describes a known inability to fulfil that obligation. Original per-control raw snapshots/addresses are not exported by this summary. COMPLETE is reserved for actual RESTORE_ORIGINAL writes/readback (or positively confirmed already-original values) **and** actual final retirement. KEEP can never serialize as COMPLETE, even when the current internal logical-session implementation returns Restoration.COMPLETE for KEEP. KEPT does not claim original values were restored. No policy field is needed to disambiguate these explicit outcome spellings; null remains unknown/no applicable logical control session. Null is allowed when no DAC logical session exists; ordinary player gain may still be reported from an actual current Player intent.

### codec: nullable object, exact eight keys when present

`inputMime`, `decoder`, `engineVersion`, `settings`, `processing`, `payload`, `jocMetadataPresent`, `receiverAtmos`.

inputMime nullable canonical lowercase audio MIME at most96 ASCII bytes; decoder nullable sanitized public name<=128 bytes, engineVersion<=96 and settings<=128 UTF-8 bytes without control characters. No raw configuration/extradata/DRM properties are exported. processing is null or `NONE`, `BIT_EXACT_REPACK`, `LOSSLESS_CONVERSION`, `LOSSY_CONVERSION`, `UNKNOWN`; populate from actual decoder/output-conversion facts, not a guess from filename. Include a proven decoder precision reduction in this classification, even when the final output adapter itself performs no further conversion. With known original integer precision 32 and actual PCM16 decode, or normalized float32 decode that cannot preserve all 32-bit integer values, report LOSSY_CONVERSION and source_precision_not_preserved; this is failure to preserve the numeric source contract, not an assertion that every particular sample changed. Proven actual bit-exact conversion may override such a general prospect only through its existing stronger receipt. Unknown original precision never grants a lossless/bit-perfect claim. A lossy source codec is not called bit-perfect because its PCM container is 32 bits; codec identity and transport conversion are separate facts. payload is null or `DECODED_CHANNEL_PCM`, `PLATFORM_ENCODED_ORIGINAL`, `CUSTOM_IEC`; only the actually authorized current output may supply it. jocMetadataPresent is nullable boolean from positively parsed original provenance. receiverAtmos is **null in schema 1**: neither JOC metadata, an encoded write, receiver capability advertisement nor audible output proves receiver object rendering. Preserve an explicit limitation if users need that distinction. Do not add receiver claims to old reports.

### limitations: exact four keys

`codes`, `omittedSummaryCount`, `acceptedPresentationUnknown`, `sourceRangeMapping`.

codes is a sorted unique array containing any/all applicable members of this closed 17-code list (maximum 17 entries): `source_precision_unknown`, `layout_unknown`, `output_tuple_unavailable`, `route_not_observed`, `physical_acceptance_unknown`, `accepted_tail_presentation_unknown`, `presentation_counter_estimate`, `source_to_wire_not_invertible`, `gain_limited`, `hardware_readback_unknown`, `restoration_deferred`, `retirement_unresolved`, `summary_omitted`, `receiver_rendering_unknown`, `report_fact_unavailable`, `report_detail_omitted`, `source_precision_not_preserved`. Each<=48 ASCII bytes. Map additional internal reasons to report_fact_unavailable while retaining existing detailed typed error reports; never leak exception messages. omittedSummaryCount is nonnegative<=i64::MAX; acceptedPresentationUnknown nullable boolean from actual loss-tail knowledge; sourceRangeMapping is null or `FRAME_PRESERVING`, `COOBSERVED_SHARED_DEPENDENCIES`, `UNAVAILABLE`. Codes are limitations, not fallback or trust grants.

## Bounds, publication and terminal updates

All IDs/counters are nonnegative signed 64-bit on the Kotlin/wire boundary; diagnostic visit/revision/sequence fields are positive. Use checked range arithmetic. Object nesting is fixed to this schema (maximum depth 6), with no recursive values or extra fields. The encoder enforces every string/role/array bound and checks the complete serialized body <=8192 before emission. Include no unbounded descriptions, per-sample arrays or exception text. All 17 applicable closed limitation codes are allowed together; their presence alone is never a report/protocol failure. Use this deterministic bounded fact-selection procedure, with the same public typed result delivered by Kotlin StateFlow and Rust event15:

1. Assemble the coherent typed snapshot, retaining all actual numeric/control/routing facts, both ordered speaker layouts and up to two dependency summaries. Apply the schema's existing byte/string caps at fact production, never truncate a UTF-8 string in the encoder.
2. Encode compact UTF-8 with canonical bounded JSON escaping. If it exceeds 8192 bytes, omit optional **display detail** in fixed order: codec.settings, codec.engineVersion, codec.decoder, target.observedRoute, setting each to null and adding report_detail_omitted. These fields are documented as omitted-from-summary or unavailable when null; their omission does not change actual route/codec/numeric authority.
3. If still oversized, omit the older predecessor summary, then the current optional dependency summary, incrementing omittedSummaryCount exactly and adding summary_omitted/report_detail_omitted. Never drop accepted/presented top-level ranges or applicable limitation codes to force an apparent continuity result.
4. The remaining fixed schema with all 64-bit counters, all 17 limitation codes and both 32-role arrays is the bounded core. The earlier 3962-byte core arithmetic predates the additional decoded.validBits field and source_precision_not_preserved code. Those additions contribute at most 64 compact-JSON bytes in the bounded core; adding the previously reserved boolean/enum/finite-double spelling allowance gives a conservative 4352-byte core bound (canonical finite-double number spellings remain capped at 32 ASCII bytes). The optional display strings and summaries can therefore always be omitted by the stated order to fit 8192 without dropping numeric/role/limitation facts or affecting audio. Preserve this source-size arithmetic alongside the serializer when fields change; it is not a new validation framework.

An unexpected local encoder contradiction preserves the prior published report and emits the existing non-playback diagnostic/log outcome; it must not close the Player, change routing or promote an invalid body to the Rust callback. If a bounded terminal report is needed after that internal diagnostic, publish the same binding/revision/terminal/routing core with unavailable optional sections and report_fact_unavailable/report_detail_omitted; this explicit reduced report remains coherent and is not a false successful restoration/continuity claim. Malformed bytes **received** by a strict decoder still use existing bridge-integrity error handling, distinct from valid local detail omission. Add no new report or validation framework.

Publish ordinary changing progress at most once per 250ms while active and only when the immutable snapshot differs; exact sink receipts remain internal at their real frequency. Policy/configuration/route/security changes, failure, final drain/retirement/restoration and terminal source outcomes publish immediately at their actual coherent checkpoint. Maintain one replaceable pending ordinary snapshot plus a bounded FIFO of at most four mandatory terminal/boundary updates in the existing runtime callback owner. Deliver terminal update before its inactive clear or successor binding. On overflow/backpressure, use existing bridge-failed handling; do not silently drop terminal evidence or enqueue every PCM block. Coalescing never changes counters or their domains.

A terminal report may first contain unresolved retirement/restoration; a later definitive cleanup result can publish another terminal=true snapshot with a higher revision for that same diagnostic binding. This records actual late outcome without reopening playback. Closing the runtime must publish any already-known final checkpoint through its current event/ACK path before callback teardown, while unresolved facts remain honestly unresolved. Do not wait indefinitely for hardware solely to populate a report. Rust retains only its latest typed snapshot plus the existing delivered-event handling; it needs no unbounded history or per-block queue. Kotlin StateFlow exposes the same coherent latest/terminal states.

## Connected implementation and review boundary

Implement model/capture, strict event 15 encoding/decoding, Kotlin StateFlow/Rust accessor and configured callback coalescing as one source batch. Update actual runtime event dispatch/export/capability tables, leaving event 9/event 14 encoders/decoders byte-for-byte unchanged. Use the existing required grouped unit/static/build gate only after connected implementation; later checks must cover exact key sets, null source precision, mixed counter epochs, SRC dependency overlap, partial/error acceptance, terminal late cleanup, event order/bounds and minor 5 rejection/minor 6 acceptance. This writing task runs none of those checks and adds no fixtures/runners/validation observers/frameworks. No release or hardware qualification is requested.
