# Media3 playback engine and digital output proposal

Draft for review, 28 November 2026. Research and architecture only; no playback implementation changes.

Build an opt-in playback layer above the existing USB SDK, with public Kotlin and Rust packages. The library should own input reading, decoder selection, precision, processing, continuity and output negotiation for USB DACs, ordinary Android devices, and Android TVs using HDMI or S/PDIF. Applications can continue to handle their own audio formats and write PCM, DoP or native DSD through the existing driver APIs.

**Each standard playback package includes all four format groups by default:** essential music, audiophile and archival, extended compatibility and surround, and specialist engines. The standard playback dependency in either language includes the complete qualified format registry and bundled MIDI SoundFont. The low-level packages remain independently usable. Custom IEC is included as an available Android output backend and remains disabled until explicitly enabled. The project's own license is GPL-3.0-only. Retain the original licenses and notices for incorporated third-party code and assets.

Use FFmpeg demuxing and decoding as the broad compatibility foundation, with dedicated backends for requirements that need them. Preserve an encoded path for Dolby Atmos and other receiver-decoded formats. **Custom IEC mode defaults to off, requires explicit opt-in, and is never enabled automatically as a fallback.** The owner confirms Nexio's custom IEC implementation was tested and validated on-device; its repository also describes it as experimental. These are separate facts. This investigation did not rerun that device validation.

## Current source baseline

Inspected android-usbdac `dd878615b4a69d0c7348dc2e6fd55eca8b9d5a4b` (0.1.16), PixelPlayerOSS `1664e8e636b57655a4f47dc9f3325b081cb02fc9`, Nexio `96ed136841dde988b5b3d17d65759b628cea7756`, and Nexio's pinned `johnneerdael/media` submodule `098655475befda11a1811fc6c0f4502f4b18d5ac`.

| Area | What exists | What the requested player adds |
|---|---|---|
| Media3 | Optional `usbdac-media3` module, pinned to Media3 1.11.1; `UsbDacAudioSink`, `OutputSource`, `DacSessionOutputSource`, `DacVolumePlayer` | A supported configured player builder and reusable factories rather than assembly code living in the example |
| Sink | Raw signed16/24/32, unsigned8, float32; integer widening; encoder delay/padding; partial-write backpressure; format drain/reconfigure; position and typed recovery | Multichannel layouts, an explicit processing graph, encoded-output routing and DSD integration |
| Sink limits | `getFormatSupport` and `configure` accept only one or two channels; compressed input is rejected; speed and silence skipping remain at defaults; channel remapping is rejected | Layout-aware 5.1/7.1 and extensible speaker positions; truthful feature support |
| Reading and decoding | The example swaps the sink in `DefaultRenderersFactory`; Media3/platform facilities otherwise supply input and decoding | Packaged software decoders, missing demuxers, tags, chapters, companion files, backend selection and fallback |
| Output | `OutputSelector` can choose direct USB, Android bit-perfect requests, exclusive AAudio or standard Android output | TV route detail and encoded Android output, without forcing HDMI through the USB code |
| Conversion | Existing PCM resampling/precision conversion, DSD-to-PCM, native DSD and DoP wrappers; PCM conversion accepts up to eight channels but only unchanged channel counts or mono duplication | General channel reordering/downmix matrices, ReplayGain and EQ, plus player-level DSD routing |
| Route identity | HDMI currently falls into `OTHER`; digital line output is grouped under `WIRED` | Distinguish HDMI, ARC, eARC and S/PDIF while retaining actual Android device type and observed route |
| Diagnostics | Output decisions, conversions, USB stream statistics and fidelity states | One source-to-output report including decoder, processing, Atmos state, encoded carrier and negotiated/observed route |

Local evidence: [sink implementation](../../android/usbdac-media3/src/main/kotlin/dev/usbdac/media3/UsbDacAudioSink.kt), [output contract](../../android/usbdac-media3/src/main/kotlin/dev/usbdac/media3/OutputSource.kt), [module dependencies](../../android/usbdac-media3/build.gradle.kts), [example player assembly](../../android/media3-example/src/main/kotlin/dev/usbdac/sample/player/PlayerModule.kt), [selector](../../android/usbdac/src/main/kotlin/dev/usbdac/OutputSelector.kt), [DSD converter](../../android/usbdac/src/main/kotlin/dev/usbdac/DsdPcmOutput.kt), [conversion constraints](../../crates/usbdac-core/src/convert/plan.rs), [route classification](../../android/usbdac/src/main/kotlin/dev/usbdac/internal/Routes.kt).

Existing [sink test source](../../android/usbdac-media3/src/test/kotlin/dev/usbdac/media3/UsbDacAudioSinkTest.kt) covers byte preservation, trimming, backpressure, seeks, reconfiguration and failure handling. Those are not broad file-format acceptance tests, and were not rerun for this documentation-only investigation. No emulator, TV or DAC runtime was started.

## Reference players and reusable work

### PixelPlayerOSS

Its `DualPlayerEngine` assembles Media3 1.10.1, default extractors, platform decoder selection/fallback, Jellyfin's FFmpeg decoder, and optional MIDI support. It has useful examples of disabled-DSP bypass, output-mode selection and downmixing. Its USB mode uses Android's AudioTrack path with `DefaultAudioSink.setAudioOutputProvider`; that is different from this SDK's direct USB ownership.

The local [engine](/Users/jneerdael/Scripts/PixelPlayerOSS/app/src/main/java/com/lostf1sh/pixelplayeross/data/service/player/DualPlayerEngine.kt) uses `DefaultExtractorsFactory`. Adding a decoder does not add all FFmpeg demuxers. Its [notices](/Users/jneerdael/Scripts/PixelPlayerOSS/THIRD_PARTY_NOTICES.md) identify its Jellyfin FFmpeg binary as GPL-3.0. Our GPLv3 distribution can consider that artifact, but its Media3 version, build features, precision and matching source distribution must still satisfy this library's requirements.

Stock Media3's [FFmpeg decoder](https://raw.githubusercontent.com/androidx/media/release/libraries/decoder_ffmpeg/src/main/java/androidx/media3/decoder/ffmpeg/FfmpegAudioDecoder.java) selects PCM16 or float32 output. A float32 sample has 24 significant binary digits; it cannot represent every signed32 source sample. The proposed native bridge must expose integer decoder output without mandatory float conversion. The precision-preserving USB sink cannot recover bits discarded upstream.

### Nexio

Use Nexio's playback and capability architecture as the TV reference, including its custom IEC transport. Inspect the pinned media submodule as well as the app: much of the relevant implementation is outside the app repository.

| Source | Finding and design implication |
|---|---|
| [Player initialization](https://github.com/johnneerdael/nexio/blob/96ed136841dde988b5b3d17d65759b628cea7756/app/src/main/java/com/nexio/tv/ui/screens/player/PlayerRuntimeControllerInitialization.kt) | Explicit settings select `KodiTrueHdEntryAudioSink` with baseline and TrueHD implementations. Keep ordinary Media3 output available. Its current stable/safe fallback advertises PCM16 only; avoid inheriting that as the new library's general quality policy. |
| [AudioCapabilities](https://github.com/johnneerdael/media/blob/098655475befda11a1811fc6c0f4502f4b18d5ac/libraries/exoplayer/src/main/java/androidx/media3/exoplayer/audio/AudioCapabilities.java) | Uses API33 direct profiles, older TV direct-playback checks, HDMI plug data and platform settings; retains selected IEC profiles under Fire OS opt-in. E-AC-3 base-layer acceptance is explicitly distinct from JOC output. |
| [Snapshot provider](https://github.com/johnneerdael/nexio/blob/96ed136841dde988b5b3d17d65759b628cea7756/app/src/main/java/com/nexio/tv/data/repository/benchmark/DeviceCapabilitySnapshotProvider.kt) | Captures per-encoding/rate/mask direct-playback evidence. Its audio probes are API33+, use a finite 48 kHz matrix and movie attributes, and leave route fields empty. Expand this for music, older devices and live route changes. Do not treat this snapshot alone as complete negotiation. |
| [Native sink](https://github.com/johnneerdael/media/blob/098655475befda11a1811fc6c0f4502f4b18d5ac/libraries/exoplayer_kodi_cpp_audiosink/src/main/java/androidx/media3/exoplayer/audio/kodi/KodiNativeAudioSink.java) | Encoded format handling, native writes, retry windows and route-health reporting provide a reusable behavioral blueprint. Replace global switches with per-player configuration. |
| [TrueHD pipeline](https://github.com/johnneerdael/media/blob/098655475befda11a1811fc6c0f4502f4b18d5ac/libraries/exoplayer_kodi_cpp_audiosink/src/main/jni/src/KodiTrueHdIecPipeline.cpp) | Adapts access units, manages backlog and invokes `KodiTrueHdFfmpegMatPacker` before IEC packing. Preserve the dedicated TrueHD lifecycle. The pinned implementation is more specific than the prose description of a Kodi MAT packer. |
| [MAT packer](https://github.com/johnneerdael/media/blob/098655475befda11a1811fc6c0f4502f4b18d5ac/libraries/exoplayer_kodi_cpp_audiosink/src/main/jni/src/KodiTrueHdFfmpegMatPacker.cpp) | Real timing, marker, padding and frame assembly logic exists; this is substantially more than setting an AudioTrack encoding flag. |
| [IEC guide](https://github.com/johnneerdael/nexio/blob/96ed136841dde988b5b3d17d65759b628cea7756/docs-site/android/technical/iec.md) | Documents packer-input, packed-burst and AudioTrack-write comparisons, plus separate runtime stability evidence. Preserve that distinction when qualifying a reusable module. Owner reports on-device validation. |

## Architecture and alternatives

Three approaches were considered:

| Approach | Tradeoff |
|---|---|
| Add stock Media3 decoder extensions to the current example | Smallest change, but incomplete containers, precision, DSD and specialist coverage; insufficient for the requested end state |
| Replace playback orchestration with a native engine and wrap it as a Media3 Player | Broad control, but duplicates queues, timelines, sessions and lifecycle; much larger interoperability surface |
| **Keep Media3 orchestration and supply reading, decoding, processing and output components** | Recommended and endorsed in the conversation. Requires native adapters and careful clocks, while retaining the ecosystem developers already use |

```mermaid
flowchart TD
    App[Configured Media3 Player and MediaSession] --> Source[MediaSource and extractor registry]
    Source --> Packet[Encoded packets with timestamps and metadata]
    Packet --> Plan[Capability and policy planner]
    Plan --> Decoder[Platform or software decoder]
    Decoder --> PCM[Precision preserving PCM processing graph]
    PCM --> USB[Direct USB output]
    PCM --> Android[Android PCM output including HDMI]
    Plan --> Encoded[Android encoded passthrough]
    Plan --> IEC[Custom IEC output only after opt in]
    Plan --> DSD[DSD normalization and transport renderer]
    DSD --> USB
    DSD --> Convert[DSD to PCM]
    Convert --> PCM
```

The driver worker remains responsible for USB negotiation, timing, rings and transfers. File I/O, demuxing, decoders and DSP run above it. Developers can hand the playback library a file/URI or typed encoded source; developers with decoded audio can continue handing PCM or normalized DSD to the existing low-level SDK. Compressed MP3/AAC bytes never masquerade as raw PCM or become work performed in USB callbacks.

### Suggested module boundaries

Names are proposed API boundaries, not existing published artifacts.

| Module | Responsibility |
|---|---|
| Existing `usbdac` | USB transport, typed PCM/DSD writes, existing conversion and output primitives |
| Existing `usbdac-media3` | Preserve the lightweight integration for apps supplying their own source/decoder stack; extend sink layout support compatibly |
| `usbdac-player` | Standard complete integration: configured player builder, policies, factories, diagnostics, processing, route coordination and dependencies on every format group and output backend below |
| `usbdac-formats-essential` | Included by default: essential demuxers and software fallbacks, including AIFF/CAF/ASF coverage |
| `usbdac-formats-archive` | Included by default: archival formats, libwavpack, DSD files, SACD program/track model |
| `usbdac-formats-legacy` | Included by default: extended legacy/surround decoding and encoded-output integration |
| `usbdac-output-iec` | Included custom IEC/MAT implementation, disabled by default and usable only after explicit opt-in |
| Specialist engine modules | Included by default: OpenMPT, FluidSynth, GME, SID and vgmstream engines using the same renderer/output contracts |

The standard dependency must deliver every requested format group on the supported Android baseline, including all specialist engines, rather than asking each app developer to add decoders individually. Register the included backends automatically and retain them in release/R8 builds; initialize engines lazily when needed to bound idle memory and startup cost. Modular internals and the existing low-level SDK remain useful to developers deliberately assembling a smaller integration, but the standard integration is complete. **Use stock Media3 as the dependency baseline; Nexio's fork is a source reference, not a required dependency.** Pin one Media3 version across all modules, publish a tested compatibility range, and avoid shipping a second conflicting `androidx.media3` class tree. Adapt the selected Nexio behavior into library-owned components. Introduce a maintained fork only if a specific required behavior is proven impossible through the existing extension points.

### Which Nexio fork changes matter

The relevant audio code lives in the pinned media repository, but its presence there does not mean the entire fork is needed. A targeted comparison against stock Media3 1.11.1 shows:

| Component | Need for this library |
|---|---|
| Basic HDMI/direct-profile discovery, older-TV direct-playback checks and JOC/base-layer distinction | Already present in stock [AudioCapabilities](https://github.com/androidx/media/blob/1.11.1/libraries/exoplayer/src/main/java/androidx/media3/exoplayer/audio/AudioCapabilities.java). Reuse upstream behavior and add our route/policy evidence; these are not reasons to adopt Nexio's fork. |
| IEC profile retention and Fire OS compatibility rules | Relevant to the opt-in IEC backend. Stock 1.11.1 filters IEC61937-encapsulated profiles. Discover and negotiate those profiles in our own capability provider for our custom sink rather than depending on a patched stock capability class. |
| `KodiNativeAudioSink`, `KodiTrueHdNativeAudioSink`, JNI, IEC and MAT packers | Relevant implementation/reference material for extracting the custom backend, subject to the stated licensing choice. They need adaptation to the current sink API and per-player policy; copying the files unchanged is insufficient. |
| `RendererClockAwareAudioSink` and its renderer call | A real fork dependency of Nexio's sinks: the fork supplies renderer `positionUs` to native host-clock handling. The interface is absent from stock 1.11.1. Preserve this behavior through a library-owned renderer adapter; stock [MediaCodecAudioRenderer](https://github.com/androidx/media/blob/1.11.1/libraries/exoplayer/src/main/java/androidx/media3/exoplayer/audio/MediaCodecAudioRenderer.java) exposes protected `processOutputBuffer(positionUs, ...)`, which is a candidate hook to qualify. Do not simply delete the clock callback. |
| Global `AudioCapabilities`/`AmazonQuirks` switches and unrelated player changes | Replace the required audio policy with per-player configuration. Carry no unrelated fork behavior into the SDK by default. |

Stock `MediaCodecAudioRenderer` already consults the injected sink for encoded-format support and decoder bypass. This supports an external custom sink design without changing the core renderer solely to deliver encoded packets. The renderer-clock adapter and native startup/steady-state behavior still need build and on-device qualification after extraction; this comparison does not claim that port is already implemented or validated.

### Reading and decoding contracts

Reuse Media3 input for formats it handles correctly. Add a libavformat-backed MediaSource/MediaPeriod for missing containers, sharing Media3 DataSource access through bounded custom AVIO callbacks. Preserve application headers, byte ranges, cache and cancellation; support `content://` and SAF descriptors without assuming filesystem paths. Use seekability and known length as capabilities. A nonseekable source must not claim arbitrary seeking; bounded temporary spooling is a policy choice for formats requiring random access.

The demux boundary carries stable stream IDs, codec identifiers/extradata, timestamps/time bases, duration, seek points, channel layout, trim ownership, metadata, chapters and program IDs. Map recognized codecs into Media3 formats; use a registered custom renderer contract for unmapped codecs. Supply libavcodec, libwavpack and specialist decoder adapters through that registry. An encoded passthrough plan preserves compressed packets and their metadata, bypassing PCM decoding.

Choose decoders per codec/profile and required precision. Prefer a qualified platform decoder for efficient ordinary lossy playback; use software when platform decoding is missing, fails, or cannot meet precision/layout requirements. A codec initialization failure and mid-track data corruption are different failures. Retry from a known source position with a bounded candidate list; never loop indefinitely or retry corruption as a new decoder choice.

### Precision and processing

Use a typed frame descriptor: numeric kind, valid bits, slot bytes, endianness, planar/interleaved layout, sample rate, explicit channel identities and source timestamp. Retain decoded integer samples exactly when processing is bypassed. Convert planar to interleaved and endian/slot layouts without losing numeric precision.

Use float64 as the proposed working format when integer32 audio needs DSP, with a single final quantization/dither stage. Float64 represents all integer32 inputs exactly; processing still changes them. Preserve float sources on bypass, and define handling of non-finite float values when processing or quantizing. Never equate wider output slots with recovered source precision.

Processing order: normalize layout and trim once; apply track/album ReplayGain with preamp and peak policy; EQ; explicit channel mapping/downmix with headroom; resample to the negotiated output; quantize/dither once. Record codec-mandated gain, optional loudness normalization and any clipping separately. Existing converters can be reused where their constraints fit; general surround downmix is new work. Avoid double resampling by assigning each conversion to one plan stage.

Offer exact/bypass, lossless-conversion and processed modes. Report decoded-sample preservation separately from source losslessness and transport verification. A clear MP3 can play through USB with unchanged decoded PCM without becoming a lossless source. ReplayGain/EQ/resampling/downmix invalidate source sample identity. DSD native/DoP bypasses PCM processing; enabling PCM-only effects requires an explicit DSD-to-PCM policy decision.

## Output negotiation including TV and Atmos

Negotiate the entire source/decoder/processing/output chain before choosing a renderer. Build candidates from content, current route, exact encoding/rate/layout, platform version, decoder availability, downstream limits and caller policy. A USB DAC being connected must not force it ahead of an explicitly selected HDMI receiver.

| Route | Proposed behavior |
|---|---|
| Direct USB | Existing typed PCM, native DSD or DoP transport, constrained by actual DAC capabilities; multichannel needs explicit source-to-USB channel mapping |
| Android speaker/headphones/Bluetooth | Same decoder/processing pipeline, with route-appropriate PCM; report platform mixing/conversion and spatializer state |
| HDMI | PCM stereo/multichannel and supported encoded passthrough, including Atmos carriers when the complete route accepts them |
| HDMI ARC/eARC | Separate route profiles; never infer eARC capacity from ARC or an HDMI device label |
| S/PDIF optical/coax | Stereo PCM and receiver/platform-supported legacy encoded surround. Do not advertise TrueHD Atmos or general multichannel PCM on ordinary S/PDIF |
| Custom IEC | Explicitly enabled alternative Android transport with its own carrier/profile/quirks and diagnostics; never an implicit fallback |

Android exposes HDMI/ARC/eARC and digital-line device types and output capability arrays through [AudioDeviceInfo](https://developer.android.com/reference/android/media/AudioDeviceInfo). Dolby's [digital interface table](https://professional.dolby.com/globalassets/dolby-digital-plus/dolby-digital-plus-audio-coding-tech-paper.pdf) distinguishes S/PDIF from HDMI format capacity. These are candidate constraints; successful runtime routing and receiver behavior still need device qualification.

Use route-specific direct profiles and full-format queries on newer Android; older releases need Media3/platform HDMI capability discovery and narrowly scoped device quirks, following Nexio. Queries must use the same audio attributes as playback, including music content type. Preserve bitmask support flags rather than comparing a combined flag value to one constant. Encapsulation type, PCM/encoded encoding, sample rate and channel masks are jointly meaningful; do not merge unrelated profiles into impossible combinations.

Cache snapshots with a route-generation identifier, OS/build fingerprint and policy version. Invalidate on HDMI/device change, surround setting changes, firmware/app changes and failed opens. Nexio's persisted snapshot is useful precedent, but an indefinitely cached result cannot authorize a new AVR chain. Recheck the actual routed device after opening; a preference is not an observed route. Retain rejected candidates and their reasons.

### Dolby Atmos remains in scope

Support three explicit outcomes: Atmos-bearing encoded transport preserved for a receiver; Atmos-aware platform/licensed rendering; or a declared channel-based fallback. Detect E-AC-3 JOC and TrueHD Atmos separately. Preserve codec signaling and extension packets during demuxing and passthrough. TrueHD support alone does not establish that Atmos metadata was detected or rendered.

Ordinary encoded Android output remains eligible with custom IEC off. Custom IEC enables a separate opt-in route, including Nexio-style E-AC-3/JOC handling and TrueHD MAT/burst construction for devices needing it. Source channels, carrier channels and carrier rate are different quantities; encoded playback position must use access-unit durations and the transport clock, not a PCM-source frame formula.

Android documents [JOC, TrueHD and MAT encodings](https://developer.android.com/reference/android/media/AudioFormat). Its [Spatializer API](https://developer.android.com/media/grow/spatial-audio) reports route-dependent spatialization eligibility and state; that alone is not proof of Dolby Atmos object rendering. Expose both independently. Already rendered binaural PCM must be marked to avoid double spatialization.

An ordinary USB PCM endpoint cannot consume Atmos objects by being given more PCM channels. An Atmos-aware renderer can render to supported speakers/headphones before USB output, subject to its API/license and layout. FFmpeg channel-based decoding is a compatibility fallback, not the proposed Atmos renderer. With an Atmos-preservation policy, unavailable immersive output produces a structured failure or waits for route selection; a caller may separately permit a labeled PCM/core/stereo fallback. Apply the same distinction to DTS:X and DTS-HD extensions.

### Custom IEC policy and implementation

Proposed settings: `customIecEnabled = false`, separate per-codec enablement and a selected output route. Packaging the module, detecting Fire OS, seeing an Atmos track, or encountering platform-output failure must never set this flag to true. Fresh configurations and migrations without a recorded explicit opt-in stay off; a host may persist a user's explicit opt-in across restarts. Standard platform passthrough is independent of this setting.

Retain Nexio's separate TrueHD startup, backlog, MAT packing, partial-write and drain behavior, but adapt it to the pinned current Media3 sink API. Keep source packet timing alongside burst timing and bounded buffering. Provide pause/seek/reset/drain handling per codec, route-loss teardown and bounded initialization/write retries. No gain, EQ, channel conversion or float reinterpretation may touch encoded bursts. Never send IEC bursts to an ordinary PCM sink merely because its geometry fits.

Nexio's Java support path can advertise encoded handling once the custom mode is enabled. In the reusable library, opt-in authorizes consideration, not blanket support: require a codec/carrier/route plan and successful open. Keep quirk rules narrow and versioned; avoid global process switches that affect unrelated players. Preserve burst correctness and runtime stability as separate diagnostic results. The owner's device validation is a valuable starting point; retain model/firmware/receiver/connection evidence when qualifying the extracted module, without claiming universal Fire TV support.

## Format coverage plan

**Implementation-first sequencing.** Finish the planned file and stream inputs, codec and container handling, specialist engines, and output routes across all four groups and supported protocols before resuming any testing. The configured Player supports normal Android Media3 playback and decoded PCM in an eligible format through the production selector when a connected DAC is selected. Implement in parallel by shared backend and source ownership. After the implementation batch, run the existing File formats suite and named goals across codecs on the same build. Record codec, container, profile and output route per case so failures can be traced to the codec or a shared layer. Full profile, Kotlin and Rust parity, packaging and release gates remain required.

**Driver API continuity.** The file and stream Player remains opt-in. Developers who keep their own playback backend retain the existing Kotlin and Rust DAC-driver signatures, PCM submission and stream lifecycle. Driver-only dependencies and initialization remain independent of the new playback stack.

Every row is a requested acceptance target, not a claim that the current library or an unbuilt FFmpeg configuration already passes it. Backend names below are proposed candidates to qualify. **Every group and engine below is included in the standard player by default.** Both direct USB and Android PCM routes consume the same decoded result; physical output support can require a declared conversion. Bundled format support does not imply that every physical output can transport the decoded source unchanged.

Media3 documents [container and sample formats separately](https://developer.android.com/media/media3/exoplayer/supported-formats); its [FFmpeg extension](https://raw.githubusercontent.com/androidx/media/release/libraries/decoder_ffmpeg/README.md) requires a selected native decoder build. A codec list is insufficient without demuxer, profile, precision and seek qualification.

### Essential music included by default

| Family and files | Proposed reading/decoding | Required qualification |
|---|---|---|
| MP3 `.mp3` | Media3 or FFmpeg MP3 demux; platform/software MPEG audio | MPEG-1/2/2.5, CBR/VBR/ABR; Xing/VBRI/LAME duration/seek and gapless trim |
| AAC `.aac .m4a .mp4` | ADTS, MP4 and fragmented-MP4 readers; platform/FFmpeg AAC | LC and HE v1/v2 separately, SBR/PS output rate/layout, edit lists and delay/padding |
| FLAC `.flac .oga .ogg` | Native/Ogg readers; precision-preserving software decoder when needed | Integer precision through 32-bit, multichannel, tags, sample-exact seek |
| ALAC `.m4a .mp4 .caf` | MP4/CAF reader and integer-output decoder | Original supported integer precision, extradata and CAF packet tables |
| Vorbis `.ogg .oga` | Ogg reader and Vorbis decoder | Chained logical streams, channel/rate changes, granule boundaries and gapless continuity |
| Opus `.opus .ogg .webm .mka` | Ogg/Matroska reader and Opus decoder | Pre-skip, seek preroll, end trim, output gain exactly once, channel mapping |
| WAV `.wav .wave` | RIFF reader plus PCM/ADPCM adapters | Integer/float PCM, extensible valid bits and channel mask; initially IMA and Microsoft ADPCM as named common variants |
| AIFF/AIFF-C `.aif .aiff .aifc` | FFmpeg demux/codec adapters | PCM endian handling; initially `NONE`, `sowt`, float, A-law, mu-law and `ima4` as explicit candidate variants, each independently qualified |
| WMA `.wma .asf` | ASF reader and WMA codec adapters | Standard, Pro and Lossless independently; seeking, tags and unencrypted inputs |
| Matroska/WebM `.mka .mkv .webm` | Media3 where sufficient; FFmpeg-backed reader otherwise | Selected embedded codecs, multiple audio tracks, chapters, attachments/tags and seeking |

### Audiophile and archival included by default

| Family and files | Proposed backend | Required qualification |
|---|---|---|
| Monkey's Audio `.ape` | FFmpeg APE | Compression-level/version matrix, integer identity and seek tables |
| WavPack `.wv` plus `.wvc` | **libwavpack** with companion-stream callbacks | Lossless, lossy, hybrid with/without correction, float bit recovery and DSD; missing/mismatched correction cannot be reported lossless |
| TAK `.tak` | FFmpeg TAK | Lossless identity, seeking and tags |
| True Audio `.tta` | FFmpeg TTA | Lossless identity, seeking and tags |
| Shorten `.shn` | FFmpeg Shorten plus indexing if needed | Old archive variants; report sequential-only input until seek/index capability is established |
| Musepack `.mpc .mpp .mp+` | FFmpeg SV7/SV8 adapters | Both versions, seek and gapless behavior separately |
| DSF `.dsf` | DSF demux plus normalized DSD renderer | Per-channel deblocking, bit order, declared sample count, tags and channel layouts |
| DSDIFF `.dff` | DSDIFF demux plus raw DSD or DST expansion | Uncompressed and DST separately; padding/chunk handling; preserve decoded DSD for native/DoP |
| SACD `.iso` | SACD reader plus raw DSD/DST path | Signature detection, stereo/multichannel programs, per-program track boundaries and metadata, seeks and program changes |
| Large WAV/Wave64 `.wav .w64` | RF64/BW64/W64 readers | 64-bit lengths/seeks, BWF time reference/metadata, applicable BW64 metadata and channel layouts |
| CAF `.caf` | CAF reader plus PCM/ALAC | PCM endian/float/integer layouts, packet tables, tags and seeking |
| AU/SND `.au .snd` | AU reader and PCM/companding adapters | PCM, mu-law and A-law with correct lengths and seeking |

[WavPack's API](https://raw.githubusercontent.com/dbry/WavPack/master/include/wavpack.h) exposes correction-file and DSD handling; use the native backend to make these first-class rather than inferring them from ordinary `.wv` PCM. Its [documentation](https://www.wavpack.com/wavpack_doc.html) distinguishes hybrid and DSD modes. Resolve companion URIs through the application/SAF access contract, including caller-supplied associations where sibling access is unavailable.

Current [FFmpeg SACD source](https://raw.githubusercontent.com/FFmpeg/FFmpeg/master/libavformat/sacddec.c) models areas as programs but documents one chapter list from the first area. The library must qualify or extend per-program track mapping; simply exposing those chapters for both programs is insufficient. Pin a release containing the needed demuxer or carry a reviewed backport. Underlying DSD/DST packets must reach a DSD-preserving adapter when native/DoP output is requested, rather than always passing through a PCM-producing decoder.

Report DSD-to-PCM, DoP and native DSD as independent capabilities for every source/backend/output combination. Reuse current SDK DSD conversion where its rate/channel constraints fit; broader DSD rates remain separate qualification targets. File decoding does not establish that the chosen DAC supports that DSD rate or transport.

### Extended compatibility and surround included by default

| Family and files | Proposed backend | Required qualification |
|---|---|---|
| MPEG I/II `.mp1 .mp2 .mpa` | MPEG audio demux and FFmpeg/platform decoder | Layer/profile/rate and seek matrix |
| AC-3/E-AC-3 `.ac3 .eac3`, MP4/Matroska | FFmpeg/platform decode or Android encoded path | Multichannel PCM, encoded passthrough and Atmos/JOC preservation are distinct results |
| DTS `.dts .dtshd`, DTS-in-WAV/Matroska | DTS detection, decoder and encoded output | Detect DTS-in-WAV before ordinary PCM playback; core, DTS-HD extensions and DTS:X separately; explicit core fallback |
| TrueHD/MLP `.truehd .thd .mlp`, Matroska | FFmpeg/platform decode or encoded Android/opt-in IEC path | Lossless channel decode, major-sync/preroll, multichannel routing; TrueHD Atmos separately |
| ATRAC `.oma .aa3 .at3` | OMA/RIFF and selected ATRAC adapters | Explicit unencrypted ATRAC1/3/3plus/9 profile/container coverage rather than extension-wide promises |
| RealAudio `.ra .rm .rmvb` | RealMedia demux and selected codec adapters | Initially qualify named RA 14.4/28.8, Cook, ATRAC3, SIPR and RALF candidates; advertise only those passing fixtures |
| Speex `.spx .ogg` | Ogg demux and qualified Speex backend | Narrow/wide/ultrawide, headers and seek behavior |
| AMR `.amr .awb .3gp` | AMR/3GP readers and platform/software backends | NB and WB separately; duration and seek precision |
| xHE-AAC/USAC `.m4a .mp4`, streams | Qualified platform or recent software AAC backend | USAC profile/configuration, preroll, container signaling, streaming transitions and loudness behavior |

Current [FFmpeg USAC source](https://raw.githubusercontent.com/FFmpeg/FFmpeg/master/libavcodec/aac/aacdec_usac.c) exists; that is a backend candidate, not proof that an older bundled FFmpeg binary handles xHE-AAC. Compile-time codec presence, requested profile and runtime decoder capability must all agree.

### Specialist engines included by default

| Module and files | Engine | Integration contract |
|---|---|---|
| Trackers `.mod .xm .s3m .it .mptm .mtm .669 .stm .ult .med` | [libopenmpt](https://lib.openmpt.org/libopenmpt/faq/) | Render-rate policy, timing/seek behavior, repeat count and subsongs |
| MIDI `.mid .midi .kar .rmi` | [FluidSynth](https://www.fluidsynth.org/wiki/api/) | Bundle a redistributable baseline SoundFont and allow overrides; parse RMID/KAR wrappers/metadata, tempo map and seek-state reconstruction |
| Console `.nsf .nsfe .spc .gbs .hes .kss .ay .sap .vgm .vgz` | [Game_Music_Emu](https://github.com/libgme/game-music-emu) | Per-format/chip qualification, subsongs, timing/fade policy and compressed VGZ reading |
| C64 `.sid` | [libsidplayfp](https://github.com/libsidplayfp/libsidplayfp) | PSID/RSID, subsongs, model/ROM requirements and duration policy |
| Game streams `.adx .hca .brstm .bcstm .bfstm .wem .fsb` and more | [vgmstream](https://github.com/vgmstream/vgmstream/blob/master/README.md) | Companion files, selected codec dependencies, loops and subsongs; qualified format list from the actual build |

Expose subsongs/programs as stable library selections and optional MediaItems. Chapters are navigable positions, not automatically separate playlist items. Unknown-duration/infinite-loop content needs an explicit finite/infinite policy so EOS and queues behave predictably. Synthesized/emulated audio is labeled rendered output, with engine, SoundFont/ROM identity and settings, rather than source-bit-perfect PCM.

Default specialist support must be usable without asking developers to find a separate engine or SoundFont. Select and distribute the baseline SoundFont under its own compatible terms. For any qualified profile requiring ROM or companion assets, supply redistributable assets where permitted or expose an explicit caller-asset requirement before claiming that profile is ready to play. Include engine/asset attribution and identity in the distribution manifest.

## Developer API and continuity

Maintain feature parity across the public Kotlin and Rust APIs. Both standalone driver packages expose equivalent shared driver capabilities. Both opt-in playback packages expose equivalent source and decoder support, precision and layout, processing and route policies, playback lifecycle, capabilities, diagnostics and failures on supported targets. Kotlin adapts playback to Media3 Player and MediaSession. Rust exposes the same library operations through Rust types. Platform output capabilities and restrictions are reported for the actual target and route.

Keep dependency direction from playback to transport. Kotlin applications can depend on `usbdac` or the existing lightweight `usbdac-media3` adapter, and Rust applications can depend on `usbdac-core`, while retaining control of format handling, buffer submission and stream lifecycle. Driver-only consumers do not resolve, bundle or initialize the configured player, decoder engines or SoundFont.

Proposed usage, illustrative and not a compiling API commitment:

```kotlin
val playback = UsbDacPlayer.Builder(context)
    .setOutputPolicy(OutputPolicy.preferSelectedRoute())
    .setProcessingPolicy(ProcessingPolicy.preserveSource())
    .setImmersivePolicy(ImmersivePolicy.preserveWhenAvailable())
    .setCustomIecEnabled(false) // default; true only after explicit opt-in
    .build()

val player: androidx.media3.common.Player = playback.player
player.setMediaItem(MediaItem.fromUri(uri))
player.prepare()
player.play()
// playback.signalPath, capabilities and route decisions are observable.
```

Return a real configured ExoPlayer where possible, with a Media3 Player-compatible session facade only where needed for hardware volume. Preserve ordinary queues, repeat/shuffle, seek, track selection, MediaSession/controller integration, focus, ducking, becoming-noisy, playlist transitions and application-thread rules. Offer component factories for applications with existing player assembly. A host owns its foreground MediaSessionService, UI, permissions, library catalog and network credentials; the library supplies the playback internals and no surprise service startup.

Volume, mute and focus ducking are route capabilities. Use hardware or appropriate Android/receiver controls when available without modifying encoded or DoP/native DSD bytes. If the selected route cannot attenuate safely, report unsupported volume control and pause on a required duck/mute event; do not leave an unattenuated stream playing while reporting success. An application may explicitly permit a transition to decoded PCM or DSD-to-PCM for software attenuation, with a new fidelity/immersive decision. Ordinary `Player.setVolume` must never imply encoded-stream gain support or silently trigger that transition.

Resolve USB permission through a host callback. Off-device/non-DAC playback must work without USB permission or a connected DAC. Protected sources stay with an authorized platform DRM/output path when configured; never export decrypted protected samples into software/direct USB/custom IEC routes. Unsupported protected paths fail explicitly.

One playback coordinator owns renderer/output transitions. Input loading, demuxing, decoding and filter setup happen on bounded workers; callbacks never perform blocking network I/O or allocate per sample. Buffering has byte/time ceilings, cancellation, backpressure and separate compressed/decoded/output inventories. Codec probing has limits so malformed media cannot stall the playback thread indefinitely.

Carry source timestamps through trim, resampling/filter delay and output counters. Apply MP3/AAC delay, Opus pre-skip/end-trim and container edits once at a declared owner. Gapless equal-format tracks reuse an output; changed hardware rates may require a drain/reopen gap and must not be advertised as universally gapless. Ogg chains can change formats and metadata within a logical item.

On seek, increment a generation, discard old demux/decoder/processor work and pending sink buffers, flush/reset state and reanchor timestamps before accepting new data. Decode preroll but emit only the requested interval. On route loss, stop writes and retain intent/position; pause by default rather than unexpectedly playing through the TV/phone speakers. Reconnect only the permitted route identity. All automatic decoder/output fallbacks are bounded and policy-controlled; **none can enable custom IEC**. Release drains or cancels as appropriate, releases Android/USB resources and shuts down owned workers.

Expose capability queries separately for demux, decode, source precision, processing, PCM output, encoded output, DSD modes and immersive transport/rendering. Include status such as supported, needs conversion, needs asset, route unavailable or unqualified profile. A needs-module status is reserved for deliberately reduced custom integrations; a missing required backend in the standard distribution is a packaging failure. Extension/MIME recognition alone is not a support verdict.

## Diagnostics and library delivery gates

The signal-path report should include source container/codec/profile, original depth/rate/layout, selected track/program/subsong, decoder/version/ABI/output layout, trim/gain ownership, processing/conversion steps, clipping, requested and actual output route, transport format, IEC carrier/MAT state, USB loss/feedback or AudioTrack health, fallback reasons and fidelity limits. For Atmos, distinguish source metadata detection, payload preservation, platform eligibility, observed render state and receiver confirmation. Unknown stays unknown.

Library delivery covers the implementation, its integration contracts, and software verification. Milkbeat integration, physical-output qualification, and end-to-end Atmos qualification are separate work.

Suggested library delivery sequence:

1. **Player and precision foundation:** builder/factories, typed layouts, multichannel sink and channel-map support, one timeline, truthful capability/diagnostic model, essential backend integration and non-DAC output.
2. **Essential music coverage:** qualify every essential row, including ASF/WMA, CAF/AIFF, float/extensible WAV, FLAC32, Ogg chains and all named AAC variants. This is an implementation milestone; the standard integration remains incomplete until all format groups pass.
3. **TV and immersive output:** HDMI/ARC/eARC/S/PDIF profiles, standard encoded output, Atmos preservation and rendering integration, Nexio-derived custom IEC module with default-off policy. This is a core delivery track, not an excluded future feature.
4. **Archive and extended coverage:** libwavpack companions/DSD, DSF/DFF/DST/SACD programs and tracks, remaining archival and legacy rows with profile-specific claims.
5. **Specialist engines and complete distribution:** package every engine in both standard playback dependencies, with automatic registration, lazy initialization, loop/subsong/SoundFont contracts, actual build-format manifests and corresponding qualification. Verify all four groups in staged Maven and Cargo release consumers. Verify shared API behavior and dependency isolation with separate driver-only consumers before publishing either standard playback package.

Every advertised profile in all four format groups must play through the normal configured Media3 Player and MediaItem flow with Android output. Reuse Media3 extraction and platform decoding where they meet the profile requirements. Register bundled demuxers, decoders and render engines behind that same Player for other profiles, with ordinary preparation, track selection, seek and playback-state behavior.

The same profile must also deliver decoded or rendered PCM through the library to a connected USB DAC when the caller selects an eligible USB route. Negotiate sample rate, channel layout, sample format and valid bits against the actual DAC. Use the exact PCM representation when supported, apply an explicit conversion or downmix when caller policy permits it, and report the route as unavailable when policy or device limits prevent delivery. A format that also supports encoded passthrough or native DSD still needs its decoded PCM route. Encoded Atmos retains its separate route and custom IEC remains off by default.

Before claiming completion of a format row, verify both routes with provenance-tracked reference inputs covering its named variants. A platform decoder listing, compiled FFmpeg component, transport-only test, or isolated engine proof represents partial evidence. Lossless paths compare decoded integer, float or DSD data with trusted references. Lossy paths compare trimming, length, layout and a defined decoder/reference tolerance. Exercise seek, preroll, metadata, malformed or truncated input, EOF and repeated playback. Test decoder initialization failure and midstream errors separately. WavPack correction and DSD, SACD programs, and DTS-HD extensions each need their own acceptance evidence.

Close the WavPack EOF position regression at the public playback APIs. Seeking to or beyond the exact sample endpoint must acknowledge the file end and emit zero additional frames. Terminal playback must keep the visible position at the duration. When the public millisecond duration rounds down, that last reported millisecond may still address audio before the sample endpoint.

Add a file-format suite to the existing Android DAC Validator. Run a shared, versioned reference corpus through the same configured Media3 sources, decoders and playback code shipped to applications. Compare against independent expected samples and metadata at the production handoff boundary. Add codec-specific checks such as gapless sample counts, seek points, channel identity, and source bit depth. Keep the existing generated-signal USB transport suite available as a separate test mode.

With no DAC connected, the file-format suite runs software validation only. It writes to a validating in-memory target and marks USB handoff as not run. With a selected, authorized DAC, it also exercises production negotiation, conversion and USB writes using the same corpus. The report records the source, negotiated wire layout, conversion, accepted frames and transport evidence per case. A DAC that cannot carry a source format is a route limitation. Permission failures and disconnections are separate results. USB transport evidence and independently observed DAC decoding or analog output receive separate verdicts. The software-only test never plays through another output.

The library verifies channel mapping, route changes, encoded payload preservation, and volume, mute and focus policy in software. Custom IEC verification covers explicit opt-in, persistence, fresh defaults, migration, fallback, codec-specific burst vectors, startup, partial writes, seeks and drain. Milkbeat integration separately qualifies real routes, receiver lock and end-to-end Atmos.

Implement in coherent batches, build/static-check once per connected batch, then run a prepared bounded acceptance session with stop deadline. Stop owned runtimes between sessions. These are library software-verification gates.

## Packaging decisions and remaining engineering choices

The project's own code is GPL-3.0-only. The standard distribution includes all format groups and specialist engines under a GPLv3-compatible combination; native dependencies, incorporated source and assets retain their original license notices. Preserve Flick's original MIT notice alongside the GPL license for the combined project. Existing versions already distributed under MIT retain their original terms.

Build a pinned FFmpeg configuration covering the required demuxers/codecs. GPL components may be included when the resulting configuration is compatible with GPLv3; select the appropriate version-3 configuration where required. Do not enable nonfree combinations that prevent redistribution. Ship matching sources, configuration, modifications, build scripts and notices with the published binaries. See [FFmpeg licensing guidance](https://ffmpeg.org/legal.html). PixelPlayerOSS's GPL binary is a possible reference, not proof of current Media3 compatibility, profile coverage or source completeness.

Nexio's inspected native output/MAT adapters carry GPLv3-or-later headers and include third-party Kodi work. Reuse compatible code with attribution and corresponding source while retaining upstream notices; the project license change does not relicense third-party contributions. Include the SID and GME engines by default with a compatible build-specific license selection. FluidSynth retains its [LGPL](https://raw.githubusercontent.com/FluidSynth/fluidsynth/master/LICENSE), and SoundFonts/ROM assets retain their own redistribution terms. Platform/licensed Atmos integration still needs an interface and distribution arrangement compatible with the chosen build. These are integration and asset-selection requirements, not permission to silently omit a requested format group.

Pin native source revisions and build configurations, publish ABI/component manifests and source archives, support Android's required native page-size alignment, track dependency security updates, and measure binary size/startup/CPU on representative low-end TV and phone hardware. Decoder availability must reflect the shipped ABI/build rather than an upstream project's maximum feature list.

Before implementation planning, settle native release/backport versions, precise codec/profile fixture inventories, the compatible IEC code-reuse path, bundled specialist assets, platform/licensed Atmos-renderer interfaces for target devices, and the public compatibility contract. There is no evidence here that every requested variant is already achievable by a single stock dependency. The architecture supplies a place for each requirement, includes every format group in the standard integration, and sets acceptance criteria that prevent a PCM fallback from being mislabeled as lossless, native DSD or Atmos.
