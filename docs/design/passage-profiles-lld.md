# Passage Profiles low-level design

Status · 29 November 2026: Rust crate, embedded catalogue, JNI bridge and Kotlin
`dev.passage.profiles` package implemented. Rust and Kotlin unit tests pass;
JNI symbols are present in all four Android ABIs. The full catalogue is checked
in for evaluation; release distribution and physical-device qualification remain
blocked on the licence review and a real phone run.

**Goal.** Add a module that owns the listener's *personalisation* layer and sits
immediately before the DAC driver. The first capability is AutoEq headphone
correction; the model is deliberately wider so hearing compensation, crossfeed,
loudness and per-DAC preferences can be added later without a second settings
system in every player. At the same time, stop treating "bit-perfect" as a mode
the listener switches on. It becomes a computed property of the source, the
transforms in the path, and the transport.

**Why "Passage Profiles" and not "Passage EQ".** EQ is one stage. The thing an
app stores, names and selects should be a profile that can contain more than one
stage. The catalogue of headphone corrections is data inside the module; it is
not the module's identity.

**Decisions in one line each**

- A profile is an app-owned, versioned document; the library validates and
  applies it, and never stores it.
- The first stage is AutoEq headphone correction, customisable with bass boost,
  treble boost and a max-gain ceiling; the graph is computed from the same
  biquads that run.
- The catalogue is embedded and searchable; an app never embeds the headphone
  list and never needs the network.
- Bit-perfect is a computed result over source × transforms × transport, not a
  setting. A profile yields **Personalized**; a lossy source is labelled even
  when the transport is verified.
- Raw filters, arbitrary DSP, storage, network loading, positive gain and a
  "bit-perfect" toggle are deliberately not exposed.

## 1. Context

### 1.1 What the driver already promises

`usbdac-core` never resamples, dithers or scales samples unless the host asks.
`DacStream::is_bit_perfect()` is a transport claim: stream state, lost frames,
wire format, clock verification, feedback lock, software gain, pacing and the
payload audit. `bit_perfect_blocker()` names the first failing check. The
Kotlin `BitPerfectState` carries the same verdict to an app, and the existing
guides already tell apps to combine it with two things the library cannot see:
what the engine did before `write`, and whether the source was lossy.

Passage Profiles lives on exactly that boundary. It is a transform the library
*can* see and label, unlike a decoder's float-to-int conversion.

### 1.2 What AutoEq gives us

Verified against the AutoEq repository at commit `7ae0f56d5307` (MIT licence):

| Fact | Value |
|---|---|
| Recommended models in `results/README.md` | 6,033 |
| `ParametricEQ.txt` files in the full results tree | 8,850 |
| Bands per recommended profile | 10 (1 `LSC` + 8 `PK` + 1 `HSC`) |
| Filter types used | `PK`, `LSC`, `HSC` only |
| Preamp range | -9.3 to -0.8 dB, median -5.9 dB |
| Fc range | 20 Hz to 10 kHz |
| Q range | 0.18 to 6.0 |
| Gain range | -20 to +20 dB |
| Recommended parametric text | 2.90 MB (average 480 bytes) |
| Compact shipped catalogue | 1.52 MB for 6,033 entries |
| Names with variants in the full tree | 1,531 (e.g. `(ANC On)`, `(2020)`) |

AutoEq also publishes `GraphicEQ.txt` (127 log-spaced points) and measurement
CSVs. Those are not shipped: the parametric fits are small, editable by the
listener, and already what most EQ apps consume. GraphicEQ and convolution
profiles are explicitly out of scope for v1 (see §8).

### 1.3 What is confusing apps today

Two different questions have been collapsed into one switch:

1. *Is this path transparent?* (source lossless, no processing, transport
   verified) — a fact.
2. *Should this path be transparent?* — a preference, and not always yes: a
   listener with an HD 650 may prefer the corrected response to the untouched
   one.

Once "bit-perfect" is a setting, the app has to explain why enabling EQ turns
the badge off, which sounds like a downgrade. It also invites a false claim:
many apps show "bit-perfect" whenever direct USB is open, regardless of what
their engine did. The design separates the fact from the preference.

## 2. Product model

### 2.1 Two nouns, kept separate

| Noun | Owner | Persisted by | Meaning |
|---|---|---|---|
| **Correction profile** | Library catalogue | Library (embedded) | One headphone model's fitted bands, preamp and attribution. Identified by a path such as `oratory1990/over-ear/Sennheiser HD 650`. |
| **Passage profile** | App / listener | App | A named, versioned document with an ordered list of stages. Today it can contain one `headphoneCorrection` stage; later it can contain more. |

A Passage profile references a correction profile by id. It does not copy the
bands by default, so a catalogue update can improve the correction without a
migration. The stage records the catalogue version it was chosen against so the
app can tell the listener when the correction changed.

### 2.2 Stage model

A stage is a typed, versioned DSP block. The v1 schema has one:

```json
{
  "schema": "usbdac.profiles/v1",
  "enabled": true,
  "stages": [
    {
      "type": "headphoneCorrection",
      "profile": "oratory1990/over-ear/Sennheiser HD 650",
      "catalogVersion": "autoeq-7ae0f56d5307",
      "extraHeadroomDb": 0.0,
      "bassBoostDb": 3.0,
      "trebleBoostDb": -1.5,
      "maxGainDb": 6.0
    }
  ]
}
```

The three AutoEq-style customisations are part of the stage, not separate
stages, because they modify the same fitted correction and must share one
headroom budget and one graph:

| Field | Range | Meaning |
|---|---|---|
| `bassBoostDb` | -12..+12 dB, default 0 | Extra low shelf at 105 Hz, Q 0.70, on top of the fit. AutoEq's default bass-boost shelf. |
| `trebleBoostDb` | -12..+12 dB, default 0 | Extra high shelf at 10 kHz, Q 0.70. AutoEq's default treble-boost shelf. |
| `maxGainDb` | 0..24 dB or `null`, default `null` | A ceiling for every positive band, matching AutoEq's optimizer parameter. `null` keeps the shipped fit. |

`maxGainDb` is a **post-fit constraint**, not a re-optimisation: the library
clamps positive band gains and reports how many bands it clamped and what the
final peak is. AutoEq's optimizer would redistribute the remaining gain across
the other bands; without the measurement and target data on the device, the
library cannot do that. The UI must call the result "customized" and show the
actual curve. It must not present a clamped profile as the AutoEq fit.

Rules that make later stages possible without breaking old apps:

- **Stages are a set, applied in a canonical order** defined by the module, not
  in the order the app writes them. DSP order changes the result; an app should
  not be able to produce a different sound by reordering JSON.
- **A stage this build does not know is refused by name**, not ignored. Playing
  without a stage the listener saved is worse than saying "this profile needs a
  newer library". `Error::UnsupportedStage("crossfeed")`.
- **Optional `id` and `name` are app-owned and preserved** across a JSON round
  trip; the library does not generate or resolve them. Other unknown top-level
  fields are ignored so an app can add its own metadata without a schema change.
- **A disabled profile keeps its stages.** Turning a profile off must not erase
  the listener's settings.
- **One headphone correction per profile in v1.** Two corrections would stack
  and are almost always a mistake. The schema rejects a second one rather than
  summing two headphone models.

Future stages reserved by this design, not implemented:

| Stage | What it would do | Why the profile model fits |
|---|---|---|
| `hearingCompensation` | Age/hearing threshold curve, per ear | Needs per-channel state and a medical-claim boundary |
| `crossfeed` | Stereo-to-headphone crossfeed | Needs a small latency budget and its own level guard |
| `loudness` | Volume-dependent bass/treble compensation | Needs the DAC's current level as an input |
| `perDac` | Preferred filter mode, volume cap, channel map | Device-scoped settings are still listener settings |
| `customCorrection` | Listener-entered bands | The advanced escape hatch, validated and bounded |

### 2.3 What the module owns, and what it does not

Owns: the catalogue, profile schema and validation, the DSP, the headroom guard,
the bass/treble/max-gain customisation and the correction curve used by a UI.

Does not own: storage, user accounts, profile naming, network access, the DAC,
the bit-perfect transport verdict, the decision to convert DSD, or the app's
settings UI.

## 3. Architecture

### 3.1 Placement

```
decoder / source
      │  PCM in the format the app writes
      ▼
ProfileProcessor          ← Passage Profiles (headphone correction today)
      │  same frames, same counters, f64 DSP
      ▼
ConvertingOutput          ← optional, existing (rate/depth)
      │  wire format
      ▼
DacStream                 ← existing USB driver
```

The profile is applied **at the format the app writes** and **before** any rate
conversion. That order matters:

- The correction's preamp reduces level before a resampler can overshoot.
- The profile's bands are evaluated at the source rate they were fitted for;
  resampling afterwards does not change the intended response.
- The driver's frame counters and the converter's position arithmetic stay
  unchanged; the profile adds no frames.

For a DSD source, there is no PCM rate to correct until the existing
`DsdPcmOutput` has converted it. The profile then wraps the PCM leg:

```
native DSD / DoP → DsdPcmOutput → PCM → ProfileProcessor → DacStream
```

DoP and native DSD are never corrected directly. `ProfileProcessor` refuses a
DoP/DSD layout; the app must either leave the profile off for that track or
explicitly choose the existing DSD-to-PCM conversion. No silent conversion is
allowed: it is a quality decision the listener should see.

### 3.2 Modules and artifacts

| Layer | Name | Contents |
|---|---|---|
| Rust | `crates/usbdac-profiles` | Catalogue parser, profile schema, biquad DSP, headroom guard. No USB dependency, no Android dependency. |
| JNI | `crates/usbdac-jni/src/profiles.rs` | Handles for catalog/processor; maps `WriteFormat` JSON to `PcmFormat`; rejects DoP/DSD. Exports from the existing `libusbdac.so`. Implemented. |
| Kotlin | `dev.passage.profiles` in the existing `usbdac` AAR | `PassageProfiles`, `PassageProfile`, `ProfileOutput` (a `PcmOutput` decorator), `SignalPath`. Implemented; `dev.usbdac.internal.Native` carries the native entry points. |
| Data | `crates/usbdac-profiles/assets/catalog.bin` | The full 1.52 MB recommended catalogue is checked in for evaluation. Tests use `tests/fixtures/catalog.bin` (766 bytes, three profiles) so they do not depend on AutoEq. CI regenerates the full asset and verifies the SHA. |

Keeping the JNI in the existing library avoids a second `.so` and a second
release artifact. The Rust crate remains usable on its own (Linux, tests), and
the catalogue can later move to a separate AAR/asset if APK size demands it.
The release tooling already whitelists only `usbdac` and `usbdac-media3`; a new
Gradle module would need an explicit release change (see §12).

**Namespace.** The public Kotlin package is `dev.passage.profiles`. The native
entry points stay on the existing `dev.usbdac.internal.Native` object, whose R8
consumer rule already keeps it, so the package rename does not add a second JNI
surface or a second `.so`. `dev.passage` follows reverse-DNS convention only if
the project controls `passage.dev`; that is a product/domain decision, not a
technical one. If a separate `dev.passage:profiles` artifact is published later,
the native class should move with it and get its own keep rule.

### 3.3 The output decorator

`ProfileOutput` mirrors `ConvertingOutput` and `DsdPcmOutput`:

- `write` processes only whole frames and only what the target can take. It
  keeps the processed remainder in a pending buffer if the target returns a
  short count, so filter state never advances past audio that was not delivered.
- `writableBytes`, `playedFrames` and `latencyFrames` pass through unchanged:
  the profile is not a buffer. `addedLatencyFrames()` is 0; the filters are
  causal. Their phase shift is real and documented, but it is not latency.
- `flush` resets the filter state and clipping counters before flushing the
  target: the filter history belongs to the old position.
- `drain` passes through; a causal IIR has no tail to flush beyond the samples
  already written.
- `close` closes the target and the native processor.
- `bitPerfect` is always `NotVerified(null, "Personalized profile: …")` while
  the profile is enabled. `transportBitPerfect` exposes the target's verdict so
  the signal-path model can still say the USB transport itself was verified.

A disabled profile is an identity output; the app should wrap unconditionally
and let the catalogue/profile state decide. This keeps the transport verdict
intact when the listener turns the profile off.

## 4. Bit-perfect is a result, not a setting

### 4.1 The model

Three independent inputs produce one verdict:

```
SignalPath = SourceFidelity × ActiveStages × TransportState
```

- **SourceFidelity** is supplied by the app: `LOSSLESS`, `LOSSY` or `UNKNOWN`.
  The library cannot inspect a codec. A decoded AAC stream can be transported
  perfectly and still not be a lossless source.
- **ActiveStages** are reported by the module (`ProfileOutput.stages`), plus the
  existing `decision.conversion` and any software gain.
- **TransportState** is the existing `BitPerfectState`: `Verified`,
  `RequestedViaPlatform`, `Unverifiable`, or `NotVerified(blocker, reason)`.

Hardware volume and mute are not transforms: they are the DAC's own control and
do not change the samples. Software gain is a transform. The profile's preamp is
part of the profile stage, not a second, separate gain; the stage reports its
effective preamp.

`FidelityVerdict`:

| Source | Active transforms | Transport | Verdict | Headline example |
|---|---|---|---|---|
| lossless | none | `Verified` | `BIT_PERFECT` | **Bit-perfect** |
| lossless | profile only | `Verified` | `PERSONALIZED` | **Personalized · HD 650** |
| lossless | conversion only | `Verified` | `CONVERTED` | **Converted 44.1 → 48 kHz** |
| lossless | profile + conversion | `Verified` | `PERSONALIZED_AND_CONVERTED` | **Personalized · HD 650 · converted** |
| lossless | software gain only | `Verified` | `SOFTWARE_GAIN` | **Software gain · -3.0 dB** |
| lossy | none | `Verified` | `SOURCE_LOSSY` | **Direct USB · AAC 256** |
| lossy | profile | `Verified` | `PERSONALIZED` (source is lossy) | **Personalized · HD 650 · AAC 256** |
| lossy | conversion | `Verified` | `CONVERTED` (source is lossy) | **Converted 44.1 → 48 kHz · AAC 256** |
| unknown | none | `Verified` | `SOURCE_UNKNOWN` | **Direct USB · source not declared** |
| unknown | profile | `Verified` | `PERSONALIZED` (source unknown) | **Personalized · HD 650** |
| any | any | not `Verified` | `NOT_VERIFIED` | the blocker's sentence |

`BIT_PERFECT` has one definition and no exceptions:

```text
source == LOSSLESS
&& stages.isEmpty()
&& conversion == null
&& softwareGainDb == 0
&& transport is BitPerfectState.Verified
```

Everything else is named for what it is. In particular, a deliberate profile is
not described as "not bit-perfect" in the headline; it is described as
"Personalized". The detailed line can still say the transport is verified and
that samples were intentionally changed.

### 4.2 Is EQ "better" than bit-perfect?

No, and the UI must not rank them. They answer different questions:

- **Bit-perfect** preserves the master exactly. It is the right default when the
  listener wants the recording, the DAC and their own downstream chain to do the
  work.
- **A correction profile** changes the response toward a target measured for the
  headphone. It is a linear, reversible-in-principle filter, not a lossy codec.
  It can be more faithful to the *intended* response and less faithful to the
  *master's samples*. Both are legitimate; the listener chooses.

What the library must never do is call the corrected path "lossless" or "bit-
perfect". It also must not call it worse. The honest statement is: "the source
is unchanged; the samples sent to the DAC were adjusted by this profile."

### 4.3 What changes in an app

| Old app setting | New model |
|---|---|
| "Bit-perfect mode" toggle | Removed. Show `SignalPath.headline`; `BIT_PERFECT` appears automatically when nothing is applied and the source is lossless. |
| "EQ on/off" | `PassageProfile.enabled` plus a headphone-correction stage. |
| "Choose headphone" | `PassageProfiles.search` / `browse`; the app stores the chosen id. |
| "Preamp" slider | `extraHeadroomDb` in `[-24, 0]`; no positive gain. |
| "Take over the DAC" | Unchanged: `OutputPolicy.allowDirectUsb`; it is a real ownership choice. |
| "Convert unplayable formats" | Unchanged: `OutputPolicy.allowConversion`; it is a real quality trade. |
| "Disable EQ for DSD" | The profile is off for DoP/native DSD unless the listener explicitly enables DSD-to-PCM conversion. |

The settings screen becomes three listener choices: use the DAC directly,
choose a sound profile, and allow conversion. The indicator becomes a sentence.

Backwards compatibility: `BitPerfectState`, `Guarantee`, `OutputDecision` and
`OutputPolicy` do not change. An app that had a "bit-perfect mode" can express
the same intent as `allowConversion = false`, profile disabled; the difference
is that the UI no longer presents transparency as a mode.

## 5. Rust API

The prototype is the contract. Names may be adjusted before merge; semantics
should not.

```rust
pub struct Catalog<'a>;

impl<'a> Catalog<'a> {
    pub fn embedded() -> &'static Catalog<'static>;
    pub fn from_bytes(bytes: &'a [u8]) -> Result<Self>;
    pub fn version(&self) -> &'a str;                 // "autoeq-7ae0f56d5307"
    pub fn profile_count(&self) -> usize;
    pub fn search(&self, query: &str, limit: usize) -> Vec<CorrectionProfileSummary<'a>>;
    pub fn browse(&self, offset: usize, limit: usize) -> Vec<CorrectionProfileSummary<'a>>;
    pub fn correction(&self, id: &str) -> Option<CorrectionProfile<'a>>;
}

pub struct CorrectionProfileSummary<'a> {
    pub id: &'a str,
    pub name: &'a str,
    pub source: &'a str,      // measurement source, e.g. "oratory1990"
    pub rig: &'a str,         // e.g. "711 in-ear"
    pub kind: ProfileKind,    // OverEar | InEar | Earbud | Other
    pub preamp_db: f32,
    pub filter_count: u8,
    pub design_rate_hz: u32,
    pub max_gain_db: f32,
}

pub struct CorrectionProfile<'a> {
    pub summary: CorrectionProfileSummary<'a>,
    pub fn filters(&self) -> &[Filter];
    pub fn response_db(&self, freq_hz: f64) -> f64;
    pub fn curve(&self, points: usize) -> Vec<f32>;   // raw fit, preamp excluded
    pub fn max_gain_db_at(&self, sample_rate_hz: u32) -> f64;
}

pub struct HeadphoneCorrection {
    pub profile: String,
    pub extra_headroom_db: f32,
    pub bass_boost_db: f32,        // -12..=12
    pub treble_boost_db: f32,      // -12..=12
    pub max_gain_db: Option<f32>,  // 0..=24, per-band ceiling
    pub catalog_version: Option<String>,
}

pub struct PassageProfile {
    pub schema: String,
    pub id: Option<String>,       // app-owned, preserved
    pub name: Option<String>,     // app-owned, preserved
    pub enabled: bool,
    pub stages: Vec<Stage>,
}
pub enum Stage { HeadphoneCorrection(HeadphoneCorrection) }

pub struct PcmFormat { sample_rate_hz, channels, valid_bits, subslot_bytes, encoding }
pub enum SampleEncoding { SignedInt, Unsigned8, Float32 }

pub struct ProfileCurve {
    pub frequencies_hz: Vec<f32>,   // log-spaced 20 Hz..20 kHz
    pub magnitude_db: Vec<f32>,     // filters only, preamp excluded
    pub output_db: Vec<f32>,        // magnitude + effective preamp
    pub effective_preamp_db: f32,
    pub max_gain_db: f32,           // actual peak of the final cascade
}

pub struct ProfileProcessor;

impl ProfileProcessor {
    pub fn new(catalog: &Catalog<'_>, profile: &PassageProfile, format: PcmFormat) -> Result<Self>;
    pub fn process(&mut self, bytes: &mut [u8]) -> usize;
    pub fn reset(&mut self);
    pub fn stages(&self) -> &[StageInfo];
    pub fn bands(&self) -> &[Filter];              // final bands, read-only
    pub fn customized(&self) -> bool;
    pub fn clamped_bands(&self) -> u8;
    pub fn bass_boost_db(&self) -> f32;
    pub fn treble_boost_db(&self) -> f32;
    pub fn requested_max_gain_db(&self) -> Option<f32>;
    pub fn effective_preamp_db(&self) -> f64;
    pub fn max_gain_db(&self) -> f64;              // actual peak, not the request
    pub fn curve(&self, points: usize) -> ProfileCurve;
    pub fn response_db(&self, freq_hz: f64) -> f64;
    pub fn clipped_samples(&self) -> u64;
    pub fn invalid_samples(&self) -> u64;
    pub fn added_latency_frames(&self) -> u32;     // 0
}
```

`Error` is exhaustive and typed: `InvalidConfig`, `UnsupportedStage`,
`ProfileNotFound`, `UnsupportedFormat`, `UnsupportedChannelCount`,
`CatalogCorrupt`. The JNI bridge maps each to a Kotlin error code; none is a
panic and none silently falls back to another headphone.

`process` takes bytes in the same wire layout the app already writes: signed
little-endian, left-justified in the subslot; `PcmU8`; or float32. It returns
the whole frames consumed and leaves a trailing partial frame untouched.

## 6. Kotlin API

### 6.1 Catalogue and config

```kotlin
package dev.passage.profiles

public object PassageProfiles {
    /** AutoEq revision embedded in this build, for an About screen. */
    public val catalogVersion: String
    public val profileCount: Int

    /** The fixed AutoEq boost shelves: 105 Hz and 10 kHz, Q 0.70. */
    public const val BASS_BOOST_FREQUENCY_HZ: Int = 105
    public const val TREBLE_BOOST_FREQUENCY_HZ: Int = 10_000
    public const val BOOST_Q: Float = 0.70f
    /** AutoEq's optimizer default, a suggested initial max-gain value. */
    public const val DEFAULT_MAX_GAIN_DB: Float = 6.0f

    /** Name search; empty query returns the first page. Call off the main thread. */
    public fun search(query: String, limit: Int = 50): List<CorrectionProfileSummary>
    public fun browse(offset: Int = 0, limit: Int = 50): List<CorrectionProfileSummary>
    public fun correction(id: String): CorrectionProfile?

    /** A template with schema + disabled profile. */
    public fun defaultProfile(): PassageProfile
    public fun profileFromJson(json: String): PassageProfile
    public fun profileToJson(profile: PassageProfile): String

    /** Builds a processor; throws ProfileException with a typed code. */
    public fun processor(format: WriteFormat, profile: PassageProfile): ProfileProcessor

    /** Convenience: wrap an output and return the profile-aware output. */
    public fun wrap(
        target: PcmOutput,
        format: WriteFormat,
        profile: PassageProfile,
        transport: StateFlow<BitPerfectState> = target.bitPerfect,
    ): ProfileOutput

    /** Graph for a profile document. `sampleRateHz` is the preview rate; the
     *  live `ProfileOutput.curve()` uses the output's real rate. */
    public fun curve(
        profile: PassageProfile,
        points: Int = 128,
        sampleRateHz: Int = 48_000,
    ): ProfileCurve

    /** Pure function; no I/O, no state. */
    public fun describeSignalPath(
        decision: OutputDecision,
        transport: BitPerfectState,
        stages: List<ProfileStageInfo>,
        source: SourceFidelity,
        sourceLabel: String? = null,
        softwareGainDb: Float = 0f,
    ): SignalPath
}

public data class CorrectionProfileSummary(
    val id: String,
    val name: String,
    val source: String,
    val rig: String,
    val kind: CorrectionKind,
    val preampDb: Float,
    val filterCount: Int,
    val peakGainDb: Float,
)

public interface ProfileStage {
    public val kind: String
}

public class PassageProfile {
    public val id: String?
    public val name: String?
    public val enabled: Boolean
    public val stages: List<ProfileStage>
    public val headphoneCorrection: HeadphoneCorrection?

    public fun withEnabled(enabled: Boolean): PassageProfile
    public fun withHeadphoneCorrection(correction: HeadphoneCorrection?): PassageProfile
    public fun toJson(): String
}

public data class HeadphoneCorrection(
    val profileId: String,
    val extraHeadroomDb: Float = 0f,
    val bassBoostDb: Float = 0f,      // -12..=12
    val trebleBoostDb: Float = 0f,    // -12..=12
    val maxGainDb: Float? = null,     // 0..=24, per-band ceiling
    val catalogVersion: String? = null,
)

public class CorrectionProfile internal constructor(
    public val summary: CorrectionProfileSummary,
) {
    /** Raw AutoEq fit, preamp excluded, 20 Hz–20 kHz log-spaced. */
    public fun curve(points: Int = 128): FloatArray
}

public data class ProfileCurve(
    val frequenciesHz: FloatArray,   // 20 Hz..20 kHz, log-spaced
    val magnitudeDb: FloatArray,     // correction filters, preamp excluded
    val outputDb: FloatArray,        // magnitude + effectivePreampDb
    val effectivePreampDb: Float,
    val peakGainDb: Float,           // actual peak of the final cascade
)

public enum class CorrectionKind { OVER_EAR, IN_EAR, EARBUD, OTHER }
```

`ProfileCurve` is the correction graph an app draws, generated from the exact
biquads the processor runs. It includes the listener's bass/treble boosts, the
max-gain clamp and the effective preamp, so it matches the sound rather than a
static image. `peakGainDb` is the actual final peak; `requestedMaxGainDb` is the ceiling
the listener set. It is the **correction response**, not the headphone's absolute
measured response with the target overlay; see §9.5.

`PassageProfile` is a Kotlin value type mirroring the JSON document. It exposes
`id`, `name`, `enabled`, `stages`, `headphoneCorrection` and `stageKinds`. The
correction stage exposes `profileId`, `bassBoostDb`, `trebleBoostDb`, `maxGainDb`
and `extraHeadroomDb`. The JSON document is the stable contract; the Kotlin type
is a convenience. Because the stage list will grow, the type is a final class
with `withEnabled(...)` / `withHeadphoneCorrection(...)` methods rather than a
data class whose constructor changes every release.

### 6.2 Output wrapper

```kotlin
public class ProfileOutput internal constructor(
    private val target: PcmOutput,
    private val processor: ProfileProcessor,
) : PcmOutput {
    /** The stages actually applied, for the signal-path display. */
    public val stages: List<ProfileStageInfo>
    public val effectivePreampDb: Float
    public val peakGainDb: Float           // actual peak of the final cascade
    public val requestedMaxGainDb: Float?  // the listener's per-band ceiling
    public val bassBoostDb: Float
    public val trebleBoostDb: Float
    public val customized: Boolean
    public val clampedBands: Int
    public val clippedSamples: Long
    public val invalidSamples: Long

    /** Graph of the exact final cascade, including boosts and preamp. */
    public fun curve(points: Int = 128): ProfileCurve

    /** The target's transport verdict, not the profile's. */
    public val transportBitPerfect: StateFlow<BitPerfectState>

    /** Always NotVerified while the profile is on: samples were changed. */
    override val bitPerfect: StateFlow<BitPerfectState>

    // write/play/pause/flush/drain/close delegate, with the rules in §3.3.
}

public data class ProfileStageInfo(
    val kind: String,          // "headphone_correction"
    val profileId: String,
    val name: String,
    val label: String,         // "Headphone correction · Sennheiser HD 650"
    val customized: Boolean,
)
```

`ProfileException` carries `ProfileErrorCode`:
`PROFILE_NOT_FOUND`, `UNSUPPORTED_STAGE`, `INVALID_PROFILE`,
`UNSUPPORTED_FORMAT`, `UNSUPPORTED_CHANNELS`, `CATALOG_UNAVAILABLE`.
`write` on a live output still throws the target's `DacException` unchanged.

### 6.3 Signal path

```kotlin
public enum class SourceFidelity { LOSSLESS, LOSSY, UNKNOWN }
public enum class FidelityVerdict {
    BIT_PERFECT, PERSONALIZED, CONVERTED, PERSONALIZED_AND_CONVERTED,
    SOFTWARE_GAIN, SOURCE_LOSSY, SOURCE_UNKNOWN, NOT_VERIFIED,
}

public data class SignalPath(
    val verdict: FidelityVerdict,
    val source: SourceFidelity,
    val sourceLabel: String?,
    val stages: List<ProfileStageInfo>,
    val conversion: String?,
    val softwareGainDb: Float,
    val transport: BitPerfectState,
    val headline: String,
    val detail: String,
)
```

The rules in §4.1 are enforced in one pure function, not in each app. Suggested
strings:

| Verdict | Headline | Detail |
|---|---|---|
| `BIT_PERFECT` | Bit-perfect | Lossless source, no processing, transport verified. |
| `PERSONALIZED` | Personalized · HD 650 | Source unchanged; the HD 650 correction is applied. USB transport verified. |
| `CONVERTED` | Converted · 44.1 → 48 kHz | The DAC cannot run the source rate; the library resampled it. |
| `PERSONALIZED_AND_CONVERTED` | Personalized · HD 650 · converted | Correction and rate conversion are both active. |
| `SOURCE_LOSSY` | Direct USB · AAC 256 | The decoded stream is transported untouched, but the source is lossy. |
| `SOURCE_UNKNOWN` | Direct USB · source not declared | The app did not say whether the source is lossless. |
| `NOT_VERIFIED` | the blocker sentence | The transport could not vouch for the path. |

### 6.4 Integration sketch

```kotlin
val catalog = PassageProfiles
val profile = catalog.profileFromJson(savedJson) // app-owned storage
val selected = selector.open(context, request)   // existing OutputSelector

// The raw USB transport verdict, before this module and any conversion wrapper.
val transport = selected.stream?.bitPerfect ?: selected.bitPerfect
val output = if (profile.enabled) {
    catalog.wrap(selected, selected.format, profile, transport)
} else {
    selected
}

// The app knows the codec; the library does not.
val path = catalog.describeSignalPath(
    decision = selected.decision,
    transport = transport.value,
    stages = (output as? ProfileOutput)?.stages.orEmpty(),
    source = SourceFidelity.LOSSLESS,        // e.g. FLAC/ALAC/WAV
    sourceLabel = "FLAC 24/96",
)
statusLine.text = path.headline
```

The profile editor draws `output.curve()` (or `PassageProfiles.curve(profile)`)
directly; the arrays are already log-spaced from 20 Hz to 20 kHz. Draw
`outputDb` as the audible correction, `magnitudeDb` as the filter shape, and a
horizontal line at `effectivePreampDb`. The same call updates when the listener
moves the bass, treble or max-gain controls; there is no image to regenerate.

Media3: wrap the `PcmOutput` the sink writes to, in `UsbDacAudioSink` or in the
app's `OutputSource`, at the same place it already wraps `ConvertingOutput`.
The profile’s format is the sink’s input format, not the negotiated wire format.
For native DSD, wrap the PCM target of `DsdPcmOutput`, never the DSD input.

## 7. API surface: what to expose, what not to

### 7.1 Expose

| Surface | Why |
|---|---|
| Catalogue search/browse/get + version | Apps should never embed 6,000 names; a list field is populated by the library. |
| Profile JSON schema + validate + template | One stable config for app makers; profiles can grow. |
| Stage list and labels | The signal-path display needs to say what is active, and whether it is customized. |
| Curve for UI | AutoEq's graph is expected; the library returns the exact biquad response, including boosts and preamp. |
| Bass boost, treble boost, max-gain ceiling | The three AutoEq-style controls apps ask for, with fixed 105 Hz / 10 kHz shelves and a validated range. |
| Processor/output wrapper | DSP stays in Rust, allocation-free on the audio path. |
| Effective preamp, actual peak and clipping counters | The app can explain a loud or clipped result and draw the line. |
| `describeSignalPath` | One implementation of the honesty rules. |
| Bypass? | **Follow-on.** See §7.2; v1 switches at the next track boundary. |

### 7.2 Do not expose

| Not exposed | Reason |
|---|---|
| Raw biquad coefficients or `addFilter(...)` | Unbounded Q/gain can be unstable, clip, or cost unbounded CPU. The catalogue is validated at build time. |
| Bass/treble shelf frequency or Q | AutoEq fixes them at 105 Hz / 10 kHz, Q 0.70. Exposing them turns a profile into a filter designer; a future `customCorrection` stage can do that explicitly. |
| Arbitrary app-supplied DSP stages | A stage would be unvalidated and untestable; profiles would stop being portable. Official stages only. |
| Filesystem or network profile loading | No arbitrary parsing, no INTERNET permission, no silent data updates, no licence bypass. Apps ship the library; the library ships the data. |
| A full `List<CorrectionProfile>` by default | 6,033 entries and their bands; search/browse pages keep memory and UI bounded. |
| Positive preamp or disabling the guard | Clipping is the one thing a correction can do that damages the result. The library keeps the guard. |
| A "bit-perfect" toggle | It is a computed property. Exposing a setter would make the library lie or the listener confused. |
| Per-band enable/disable for a fitted profile | AutoEq's fit assumes all ten bands; toggling one invalidates the target. Custom bands are a separate, explicitly advanced stage. |
| Auto-detect the connected headphone | USB does not carry the headphone model; guessing from a DAC name is wrong. The listener chooses. |
| EQ on DoP/native DSD directly | There is no PCM sample to filter. Silent DSD-to-PCM conversion is a quality decision; make it explicit. |
| Raw GraphicEQ / convolution / measurement CSV | Size, CPU, latency and licensing; v1 supports the parametric subset. |
| "Lossless EQ" / "bit-perfect EQ" wording | False. The source is unchanged; the samples are not. |
| A global `PassageProfiles.enabled` singleton | Apps own profiles and persistence; global state makes two players fight. |
| Per-channel/room correction in v1 | Stereo headphones only; multichannel would need a channel map and a different contract. |
| Android `AudioEffect` session control | It would apply outside our output pipeline and cannot be verified; the module only touches its own path. |

## 8. Catalogue design

### 8.1 Binary format

`assets/catalog.bin`, little-endian:

| Part | Size | Contents |
|---|---|---|
| Header | 40 B + version | `UPR1`, format version, count, index/string offsets, version length + `autoeq-<commit12>` |
| Entry | 166 B × 6,033 | id/name/search/source/rig string offsets, kind, filter count, design rate, preamp, max gain, up to 10 × (kind, Fc, gain, Q) |
| String pool | ~0.52 MB | Null-terminated UTF-8, deduplicated |

The parser validates every offset, string terminator, UTF-8 sequence, filter
kind and finite value at load, so a bad asset is a typed error, not a panic in
the UI. Search uses a **pre-normalised** name stored at build time (lower-case,
alphanumeric only), so a query never allocates a string per entry.

- `hd650` matches `Sennheiser HD 650`.
- `sony xm5` matches `Sony WH-1000XM5` (every token must occur).
- Exact name, then prefix, then substring, then token matches; ties by name/id.
- `limit` is clamped to 1..=200; empty query is the first page in name order.
- 27 normalised-name collisions exist in the full catalogue (variants such as
  `Apple AirPods Pro 2` from two sources). Results include `source` and `rig`;
  the UI must show them, not just the model name.

### 8.2 Identity and updates

- The id is the AutoEq results path without `results/` and without the file
  name: `oratory1990/over-ear/Sennheiser HD 650`.
- IDs are stable within a catalogue version. If AutoEq renames a path, the id
  disappears; the app must show "profile no longer available" and offer search.
  **Never auto-select a similarly named headphone**: the wrong correction is
  worse than none.
- A library update can change the bands for the same id. The profile stores
  `catalogVersion`; the app can notify the listener. Exact reproduction across
  library versions requires pinning the library or a future embedded snapshot.
- The catalogue is recomputed at the *active* rate; the stored design rate is
  44.1 kHz (AutoEq's default). See §9.3.

### 8.3 Build and provenance

```sh
# Pinned AutoEq checkout, recommended results only
python3 crates/usbdac-profiles/scripts/build_catalog.py \
  --autoeq /path/to/AutoEq --out crates/usbdac-profiles/assets/catalog.bin --version auto
```

Observed on commit `7ae0f56d5307`:

```text
wrote assets/catalog.bin: 6033 profiles, 1519974 bytes,
sha256 675fb890539c9859525ba0e7e5afb52bd36852d68a5769ae09667ceb78dc6a8f
```

The build is stdlib-only and takes about 18 s for the recommended set. CI should
regenerate from the pinned commit and compare the SHA. The checkout is fetched
sparsely (`results/**/ParametricEQ.txt` + `results/README.md`), not as a 4.4 GB
submodule.

**Licensing.** AutoEq is MIT (`Copyright (c) 2018-2022 Jaakko Pasanen`). The
catalogue is a derived, transformed subset of its results, and the app should
credit AutoEq and the measurement source shown in `source`. The measurements
originate with oratory1990, crinacle, Rtings, Innerfidelity and others; their
terms are not identical to AutoEq's code licence. **Do not distribute the full
catalogue in a release before legal review of redistributing derived filters.**
The working-tree asset is present for evaluation and testing. The crate ships a
`NOTICE` entry and a copy of AutoEq's MIT text; the About screen should say
"Correction data from AutoEq (MIT), measurements by …".

## 9. DSP design

### 9.1 Biquads

Every coefficient is the RBJ Audio EQ Cookbook form, computed as Equalizer APO
computes it (`references/dsp/equalizer-apo/filters/BiQuad.cpp`). AutoEq's `PK`,
`LSC` and `HSC` are its peaking and Q-shelf forms; an imported Equalizer APO
file may also use `LS`/`HS` (corner frequency, see 9.6), a slope or `BW Oct`,
and `LP`/`HP`/`BP`/`NO`/`AP`:

```
H(z) = (b0 + b1 z^-1 + b2 z^-2) / (1 + a1 z^-1 + a2 z^-2)
```

Each channel has one transposed direct-form II state per band:

```
y  = b0*x + z1
z1 = b1*x - a1*y + z2
z2 = b2*x - a2*y
```

Coefficients and state are `f64` for every stream depth. PipeWire keeps both in
`float` (`references/dsp/pipewire/spa/plugins/audioconvert/biquad.c`). For a
20 Hz, +6 dB shelf at 192 kHz (`w0` = 6.5e-4 rad), a `float` cascade measured
0.012 dB below the design at 10 Hz; the `f64` cascade matches it to 0.0001 dB,
and `tests/equalizer.rs` holds it to 0.002 dB. At or above Nyquist, where Equalizer APO's formula is
undefined, each type takes PipeWire's limit: a peak, high shelf, notch or
all-pass becomes flat, a low shelf its full gain, a low-pass unity, a high-pass
or band-pass silence.

Ten bands × two channels × 48 kHz is about 1 M biquad operations per second.
Measured in release on an Apple Silicon host: **19.6 ns per stereo frame,
1,064× realtime** for the HD 650 profile. The prototype's arithmetic is `f64`;
a phone is expected to remain tens of times faster than realtime.

### 9.2 Headroom and clipping

AutoEq's printed preamp is `-max(response)` rounded to 0.1 dB; the measured
steady-state margin is essentially zero (median -0.001 dB across all 8,850
profiles, with up to +0.33 dB at 48 kHz from sampling and rounding). Full-scale
content at the loudest frequency can therefore clip by a small amount. The
processor recomputes the cascade peak at the **active** rate and applies:

```
effective_preamp = min(profile.preamp + extraHeadroom,
                       -(max_gain_at_rate + 0.2 dB))
```

It never raises the profile's preamp, and a quieter request is kept. A full-
scale sine at the cascade's loudest frequency does not clip in the prototype
test. Intersample peaks and transients can still exceed full scale; the
processor saturates (never wraps) and counts every clipped sample. The app can
show "clipping: lower headroom" and offer `extraHeadroomDb` down to -24 dB.

`max_gain_at_rate` is the cascade's peak anywhere from DC to Nyquist: a
2,048-point log grid from 1 Hz, DC and Nyquist themselves, every band's design
frequency, and a golden-section refinement around each local maximum
(`biquad.rs` `cascade_peak_db`). A coarse audible-band grid missed a Q 10
room-EQ peak by 0.3 dB and ignored boosts below 20 Hz and above 20 kHz, which
an imported file can contain; `tests/equalizer.rs` plays a full-scale sine at
each such peak without clipping. It is recomputed from the **final** bands: the
catalogue fit, the two boost shelves, the max-gain clamp and any imported EQ. A +6 dB bass boost therefore
lowers the preamp by roughly 6 dB, keeping the same peak; the boost is relative
to the rest of the curve, not an increase in absolute level.

There is no dither in v1. A 24-bit requantisation is below the DAC's noise
floor; 16-bit rounding is a real but small effect, and dither is a separate
decision that changes the noise character. It can be added later without
changing the profile schema.

### 9.3 Sample rate

AutoEq fits at 44.1 kHz by default. The coefficients are recomputed at the rate
the app writes:

- A peaking band keeps its gain at its centre frequency at any rate.
- A shelf near 10 kHz changes shape slightly at 96/192 kHz because the RBJ shelf
  Q is rate-dependent near Nyquist. The processor recomputes the peak and the
  guard at the actual rate, so it does not clip; the audible difference is
  small but real.
- Rates below 32 kHz are refused: the profile's top octave is at or beyond
  Nyquist, and silently warping it would be worse than saying "no profile".
- If the DAC needs a different rate, the profile runs at the source rate and the
  existing converter resamples afterwards. The profile is not rebuilt when the
  DAC renegotiates.

### 9.4 Layout, channels, phase

- Signed little-endian, left-justified in the subslot: 16-in-2, 24-in-3,
  24-in-4, 16-in-4 and 32-bit are covered; unsigned 8-bit and float32 are
  covered. DoP and native DSD are refused.
- Mono is corrected with one chain; stereo with two identical chains; more than
  two channels is refused rather than guessing which pair is the headphones.
- The filters are minimum-phase. They add no buffered latency and change phase.
  A future linear-phase option would add latency and must be reported through
  `addedLatencyFrames`.
- `flush`/seek resets state; `drain` passes through; `close` releases the native
  processor.

### 9.5 Customisation and the graph

**Bass and treble.** AutoEq's CLI and web app expose `--bass-boost` and
`--treble-boost`; the defaults are a low shelf at 105 Hz and a high shelf at
10 kHz, both Q 0.70. The stage adds the same shelves after the catalogue fit
when `bassBoostDb` / `trebleBoostDb` are non-zero. The frequency and Q are fixed
on purpose: the listener gets the control they recognise, not a filter designer.
Negative values are cuts, so the same slider can reduce a peak.

**Max gain.** `maxGainDb` clamps every positive band gain before the cascade is
built. It is the same idea as AutoEq's optimizer `--max-gain`, applied after the
fit because the device does not have the measurement and target needed to
re-optimise. The processor reports:

- `requested_max_gain_db()` — the ceiling the listener set;
- `clamped_bands()` — how many positive bands were reduced;
- `max_gain_db()` — the actual peak of the final cascade, which can be above
  the per-band ceiling when several bands overlap.

The UI should say "customized" and draw the final curve. It should not call a
clamped profile "the AutoEq result".

**The graph.** AutoEq's results include a plot of the measured response, the
target and the equalised response. The library ships the **correction curve**
from the exact biquads that run, sampled at 20 Hz–20 kHz on a log axis:

- `magnitude_db` — the filters alone, preamp excluded;
- `output_db` — the filters plus the effective preamp;
- `effective_preamp_db` and `max_gain_db` — the lines a good graph draws.

Because it is computed from the processor, it reflects bass/treble boosts and
the max-gain clamp; a static AutoEq PNG would not. The app can render it as a
path or SVG with no image assets.

![HD 650 correction curve, customized](passage-profiles-hd650.svg)

*Generated by `cargo run -p usbdac-profiles --example curve_svg -- out.svg 3 -1.5 6`:
blue is the filter response, white is the output including the -8.86 dB preamp,
yellow is the preamp line. The same `ProfileCurve` arrays are what the Kotlin
API returns.*

It is **not** the full AutoEq before/after plot. That needs the per-profile
measurement series and target curve, which are much larger than the fitted
parameters, have per-source terms, and would change the catalogue from 1.5 MB to
hundreds of MB. Shipping them is a separate decision (§13). If the product wants
the full plot, the honest compromise is to fetch the AutoEq image for the chosen
profile on demand outside the audio library, not to bloat every install.

### 9.6 Equalizer APO import

`ParametricEq::from_equalizer_apo` (`crates/usbdac-profiles/src/eqapo.rs`)
follows Equalizer APO's parser, file by file in `references/dsp/equalizer-apo/`:

| Rule | Equalizer APO source |
|---|---|
| Split at the first `:`, trim the command; lines without `:` are ignored | `FilterEngine.cpp` |
| Each `Preamp:` adds a gain stage | `PreampFilterFactory.cpp` |
| Type table (`PK`, `PEQ`, `Modal`, `LP`, `LPQ`, `HP`, `HPQ`, `BP`, `LS`, `LSC`, `HS`, `HSC`, `NO`, `AP`) | `BiQuadFilterFactory::BiQuadFilterFactory` |
| `Fc`, `Gain`, `Q`, `BW Oct` and the shelf slope (`<n>dB` after the type, S = n/12) | `BiQuadFilterFactory::createFilter` |
| Defaults: Q 1/√2 for LP/HP/BP, Q 30 for NO, S 0.9 for a shelf with no width | same |
| `LS`/`HS` with a width are corner frequencies, moved to the midpoint with `10^(|g|/80/S)` | `BiQuadFilter::initialize` |
| Comma decimals; `Fc 1.500` is 1,500 Hz | `createFilter`, `getFreq` |

It is stricter where Equalizer APO is silent: a band it would drop (no
frequency, gain or width) or an unknown type is an error naming the line, and so
are commands a stereo parametric EQ cannot represent (`GraphicEQ`,
`Convolution`, `Delay`, `Copy`, `Include`, per-channel `Channel:` sections).
`OFF` bands are kept, disabled; an `OFF` line that would not build a filter is
skipped. Any other unknown command is ignored as Equalizer APO ignores it, so
Room EQ Wizard's export headers (`Dated:`, `Notes:`, `Equaliser:`) import.
Keywords are read without regard to case. A number Equalizer APO's `wcstod`
would read as 0 (`Gain --3 dB`) is refused rather than taken as 0.

`scripts/reference/generate_reference_vectors.py` compiles Equalizer APO's own
factory and `BiQuad`, and PipeWire's `biquad.c`, runs AutoEq's `peq.py`
classes, and writes `tests/fixtures/reference_vectors.json`; `reference_vectors.rs`
requires our parser and coefficients to match them (1e-12 for Equalizer APO and
AutoEq, `float` precision for PipeWire). `tests/equalizer.rs` recomputes every
shipped AutoEq preamp from our cascade: all 6,033 agree within 0.2 dB, the
rounding of the printed file.

## 10. Errors and app actions

| Code | When | App action |
|---|---|---|
| `PROFILE_NOT_FOUND` | Saved id is absent from this catalogue | Keep the profile disabled; open search; never substitute a similar model |
| `UNSUPPORTED_STAGE` | Profile has a stage this build does not implement | Tell the listener the profile needs a newer library; do not apply the rest |
| `INVALID_PROFILE` | Schema, empty stage, bad headroom | Offer "reset profile"; log the field message |
| `UNSUPPORTED_FORMAT` | DoP/DSD, odd depth/slot, below 32 kHz | Disable the profile for this track or choose conversion explicitly |
| `UNSUPPORTED_CHANNELS` | More than two channels | Disable; a future multichannel contract is needed |
| `CATALOG_UNAVAILABLE` | Embedded asset corrupt (should be a build error) | Fall back to no profile and report a bug |

No error path silently changes the audio. A profile that cannot be applied is
off, and the signal path says why.

## 11. Threading and lifecycle

- `Catalog` is immutable and `Sync`; search may run on any thread. It takes about
  0.9 ms in release for 6,033 entries on the host; debounce a text field and do
  it off the main thread on Android.
- `ProfileProcessor` is `Send`, not `Sync`: one writer thread owns it, matching
  `PcmOutput`. `process` allocates nothing after construction.
- Build the processor off the audio thread; it evaluates 10 bands and the
  headroom curve once.
- A profile change during playback is a hand-over, not a coefficient swap.
  `ProfileOutput.updateProfile` builds the next processor on the caller's
  thread and publishes it through an `AtomicReference`; the writer takes it at
  its next `write` and calls `crossfade_to`. The new cascade first runs over the
  last 20 ms of input, kept in a ring allocated with the processor, so its
  filters start in their steady state; the output then fades from the old
  cascade to the new along a raised cosine over 20 ms. Both see the same input,
  so the outputs are correlated and weights that add up to 1 keep the level.
  `tests/clicks.rs` measures it: around a change the signal above 2 kHz stays
  at the settled floor (about -102 dBFS for a -12 dBFS low-frequency
  programme), where a linear ramp left -77 dBFS and an abrupt switch with
  cleared filter history, as PipeWire and Equalizer APO do, -31 dBFS. A hand-over during
  a fade waits for it (only the latest waiting one is kept), so a dragged slider
  never cuts a fade short. Equalizer APO rebuilds its filter engine on a change
  and PipeWire's `biquad_set` clears the filter history; both can click.
- Enabling or disabling a profile still means wrapping the target again,
  because the output's bit-perfect verdict changes with it.
- The app owns persistence and the active profile id. The library never writes
  files, reads `SharedPreferences` or asks for a context.
- Multiple profiles may be stored by the app; only one is active per output.
  A/B bypass is a UI convenience for the follow-on; the profile document itself
  has one `enabled` flag.

## 12. Verification and rollout

### 12.1 Prototype evidence (already run)

```text
cargo test -p usbdac-profiles
22 unit tests + 15 integration tests + 1 doc test: all passed

cargo run -q --release -p usbdac-profiles --example catalog_stats -- catalog-full.bin
version=autoeq-7ae0f56d5307 profiles=6033 bytes=1519974
query="hd650" matches=5 elapsed_us=886
query="sony xm5" matches=2 elapsed_us=884

cargo run -q --release -p usbdac-profiles --example bench_processing
60 s of 48 kHz stereo in 56.4 ms (1064x realtime, 19.6 ns per frame)
preamp -6.27 dB, max gain 6.07 dB, clipped 0
```

Android/JNI (implemented in this change):

```text
./gradlew :usbdac:compileDebugKotlin --offline
BUILD SUCCESSFUL

./gradlew :usbdac:testDebugUnitTest --offline --tests 'dev.passage.profiles.*'
15 tests, 0 failures (9 PassageProfiles + 6 SignalPath), including partial
target writes that leave pending audio and deferred target drain.

USBDAC_TEST_HOST_JNI=target/debug/libusbdac.dylib \
  ./gradlew :usbdac:testDebugUnitTest --tests 'dev.passage.profiles.ProfilesHostJniTest'
1 test, 0 failures: catalogue version/count/search, processor create/process,
stats, curve, reset and close through the real JNI bridge.
```

`nm` on `android/usbdac/src/main/jniLibs/arm64-v8a/libusbdac.so` shows all 14
`Java_dev_usbdac_internal_Native_profiles*` symbols. The full `usbdac` unit
suite currently has one unrelated, pre-existing failure in
`ConvertingOutputTest.whenTheTargetIsFull...`; this change only added an
explicit `: Unit` to that class and did not alter its write path.

The tests cover: catalogue parse/search/browse, stored vs fresh max gain, curve
shape, declared response vs measured RMS, the headroom guard on a full-scale
sine, identity when disabled, reset equivalence, 24-in-4 left-justification, a
typed missing-profile error, rejected layouts, bass/treble shelf deltas, the
max-gain clamp and its actual peak, a zero max gain leaving only cuts, and the
graph matching `response_db` point for point.

### 12.2 Gates before merge

1. **Golden response:** for every one of the 6,033 entries, the Rust curve must
   match an independent AutoEq-formula evaluation within 0.05 dB at 20 Hz–20
   kHz. The fixture test proves the arithmetic; the full sweep proves the data.
2. **Null test:** a disabled profile must be byte-identical on every supported
   layout; an enabled profile with all-zero gains must differ only by
   requantisation, never by more than 1 LSB.
3. **No clipping:** a full-scale sine at the cascade peak, at 44.1/48/96/192 kHz,
   leaves `clipped_samples == 0` at 0 dB extra headroom, with bass/treble boosts
   and a max-gain ceiling applied.
4. **Customisation:** +6 dB bass adds 6 ±0.15 dB at 20 Hz; +4 dB treble adds
   4 ±0.4 dB at 20 kHz; every positive band is ≤ the requested `maxGainDb`;
   `clamped_bands` and the actual peak are reported; a +6 dB boost lowers the
   preamp by about 6 dB.
5. **Graph:** `ProfileCurve` is 20 Hz–20 kHz log-spaced, `output_db` equals
   `magnitude_db + effective_preamp_db`, and every point equals the processor's
   response within 0.01 dB.
6. **Rate sweep:** profiles at 32/44.1/48/88.2/96/176.4/192 kHz; no NaN, no
   denormal blow-up, bounded max gain.
7. **JNI roundtrip:** Kotlin `ProfileOutput` over a fake native target; partial
   writes, flush/reset, drain, close; no audio loss when the target is full;
   `curve` returns the same arrays as Rust.
8. **Android UI:** search on a mid-range phone under 50 ms with debounce; a
   6,000-row list never allocates all entries.
9. **DSD:** DoP/native DSD with a profile is refused with a typed error; with
   explicit DSD-to-PCM it processes the PCM leg and labels both transforms.
10. **Licence:** legal sign-off on derived measurement data and the About-screen
    attribution.

### 12.3 Delivery phases

| Phase | Scope | Exit |
|---|---|---|
| 0 (this design) | Rust crate + fixture catalogue + tests | Reviewed semantics and API |
| 1 | Full catalogue generator + CI SHA gate + licence review | Generator and SHA proven; licence review and checked-in full asset pending |
| 2 | JNI + Kotlin `PassageProfiles` + `ProfileOutput` | Implemented; 12 JVM tests pass; AAR size still to measure |
| 3 | App integration in the sample/Media3 player; signal-path display | Search, choose, enable/disable, About |
| 4 | DSD explicit conversion + profile; live switch/bypass; future stages | Separate decisions, not implied by v1 |

## 13. Open decisions

1. **Crate name.** `usbdac-profiles` follows the workspace; `passage-profiles`
   would match the product name. Recommend the former until a rename of the
   family is decided.
2. **Artifact.** Ship inside the `usbdac` AAR (one `.so`, one release path) or a
   separate `usbdac-profiles` AAR. The embedded 1.52 MB is per ABI; the arm64
   `libusbdac.so` measured 5.7 MB with the full catalogue, so an App Bundle's
   per-device download grows by about 1.5 MB while the universal AAR grows by
   about 6 MB across four ABIs. Measure the release AAR before choosing;
   compressed-asset or single-asset loading are the fallbacks if that is too
   much. The AAR path needs release-script changes.
3. **Catalogue scope.** Recommended 6,033 vs all 8,850 measurements. Recommend
   recommended: one entry per model, still 6,033 choices, no duplicate-model
   confusion.
4. **Catalogue update policy.** A library update can change a saved profile's
   sound. Recommend: keep the id, record `catalogVersion`, tell the listener,
   and document that exact reproduction needs a pinned library (a future
   snapshot stage could change that).
5. **Graph scope.** The library ships the correction curve computed from the
   final biquads. The full AutoEq before/after/target plot needs measurement and
   target series, which are large and have per-source terms. Recommend: in-app
   graph from `ProfileCurve`; if the full plot is required, fetch AutoEq's image
   for the chosen profile on demand outside the audio library.
6. **Max-gain semantics.** Shipping one fitted profile per model and clamping
   positive bands after the fit is predictable but not a re-optimisation.
   Precomputing exact variants for 6/12/24 dB would multiply the catalogue and
   still not cover arbitrary bass/treble combinations. Recommend the clamp,
   labelled "customized", with the actual curve and `clampedBands` shown.
7. **DSD.** Keep the profile off for DoP/native DSD (recommended default) and
   require an explicit DSD-to-PCM choice. Do not silently convert.
8. **Live switching.** Next-track in v1; add bypass/fade in phase 4. Confirm
   that apps can accept a track-boundary switch.
9. **GraphicEQ/convolution.** Not in v1. They need much larger data, a different
   CPU/latency budget and a different clipping story.
10. **Hearing compensation.** A future stage needs a medical-claim review and a
    per-ear model; the profile schema can hold it, the module should not imply
    diagnosis.

## 14. References

- AutoEq: <https://github.com/jaakkopasanen/AutoEq>, MIT, commit
  `7ae0f56d5307`; results `results/README.md` and
  `results/**/*ParametricEQ.txt`.
- RBJ audio EQ cookbook: the peaking and shelf coefficient forms used in
  `biquad.rs`.
- Existing usbdac contracts: [`docs/API.md`](../API.md) §7 (bit-perfect), §14
  (conversion), [`docs/sdk/integration-app.md`](../sdk/integration-app.md)
  (signal-path display and settings), and
  [`docs/sdk/decisions-reporting.md`](../sdk/decisions-reporting.md).
- Prototype: `crates/usbdac-profiles/` (Rust), `assets/catalog.bin` (full
  catalogue), `tests/fixtures/catalog.bin` (test fixture),
  `scripts/build_catalog.py`, `tests/profiles.rs`; Kotlin in
  `android/usbdac/src/main/kotlin/dev/passage/profiles/`.
