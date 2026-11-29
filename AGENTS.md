# AGENTS.md

Instructions for coding agents working in this repository.

## Direction: from usbdac to Passage Audio

This project started as a USB DAC driver and is growing into a complete audio
playback SDK for app developers: source access, decoding, processing, routing,
output, inspection and validation. The name "usbdac" no longer describes that,
and the project will be renamed **Passage Audio** (descriptor: "Audio playback
SDK for app developers"; tagline "From source to sound.").

The rename is not happening yet. Until the maintainer starts it:

- **New work uses Passage names.** Every new module, package, crate, public
  type, document and identifier follows the rules below. Each new `usbdac`
  name adds to the migration later.
- **Existing names stay.** Do not rename existing `usbdac` crates, Gradle
  modules, Kotlin packages (`dev.usbdac.*`), Maven coordinates
  (`dev.usbdac:usbdac`, `dev.usbdac:usbdac-media3`), `libusbdac.so`, JNI
  symbols, app IDs, the repository or the site. When you edit an existing file,
  keep its names.
- **Branding does not change.** Leave `branding/`, the site, the README header,
  logos, colours, fonts, app names and icons as they are. The Passage Audio
  brand kit is for the later rename, not for now.

## The component family

Passage Audio is one SDK made of logical components. A component is a
responsibility, not a package: one component can span several Gradle modules
or crates, and modules are split only when their dependencies or release
cycles require it.

Responsibility flow: Source -> Decoder -> Processor (when requested or needed)
-> Router -> Output (Passage DAC is one Output backend). Playback coordinates
the flow. Inspect describes it while it runs. Validator observes and tests it
and is not a pipeline stage.

| Component | Responsibility | Today (existing or in progress, old names) |
|---|---|---|
| **Passage Playback** | Orchestration: prebuffering, queue transitions, gapless playback, seeking, repeat, optional crossfade. Reports when a route cannot play a transition seamlessly. | In progress: `usbdac-player-core`, `usbdac-player`, `usbdac-player-android-runtime` (`dev.usbdac.player.*`) |
| **Passage Source** | Files, Android content URIs, HTTP streams, seeking, caching, cancellation; the extension point for NAS and service integrations. | In progress: `usbdac-source-io` (`dev.usbdac.sourceio`) |
| **Passage Decoder** | Decode supported formats into samples for the engine. | In progress: `usbdac-formats-essential`, `usbdac-formats-archive`, `usbdac-formats-specialist-*`, `usbdac-soundfont-musescore` (FluidSynth asset) |
| **Passage Processor** | Format conversion, resampling, channel mapping and optional DSP: parametric EQ, convolution, speaker processing, headroom, loudness normalisation, level-matched A/B. | `usbdac_core::convert`; the `usbdac-profiles` processing stages |
| **Passage Profiles** | Listening presets (headphones, EQ, output policy, volume behaviour) and device compatibility profiles; AutoEq import. | Shipped in 0.1.26: `usbdac-profiles` crate, Kotlin `dev.passage.profiles` |
| **Passage Router** | Choose the output and playback strategy from capabilities and policy, and explain the choice, a fallback or a refusal. | `OutputSelector`; route-policy parts of `usbdac-player-digital` |
| **Passage Output** | The shared output contract and its platform backends (system audio, AAudio exclusive, HDMI and S/PDIF where implemented). | `PcmOutput` and its Android outputs, `usbdac-media3`; in progress: `usbdac-player-digital`, `usbdac-output-iec` |
| **Passage DAC** | The direct USB audio driver, a backend within Passage Output. | `usbdac-core`, `usbdac-jni` |
| **Passage Inspect** | A live description of the signal path: source format, decoding, processing, route, output format and the verification evidence available. | `dev.passage.profiles.SignalPath`; the bit-perfect verdict and blocker |
| **Passage Analysis** | Background track analysis: loudness, true peak, ReplayGain, clipping, waveform. | Not started |
| **Passage Network** | Discovery of and playback to network endpoints, starting with UPnP/OpenHome. | Not started |
| **Passage Validator** | Diagnostic apps and compatibility testing: decoder reference, gapless boundary, DSP reference and format-transition tests, optional digital loopback. | `android/validator`, `macos/validator`, `usbdac-validator` crate |

Put new work under one of these components. If it does not fit, make it a
part of the closest component (for example `passage-decoder-<group>`) and ask
the maintainer before introducing a new top-level "Passage ..." name.

### Playback policies

Router, Processor and Output carry one of three policies, and Inspect explains
the result:

- **Native:** preserve the decoded samples and the native rate; when strict
  preservation is requested, refuse a change instead of making it.
- **Corrected:** apply the listener's chosen EQ, convolution or speaker
  processing.
- **Adaptive:** allow the documented conversions the selected output needs.

### Build order

1. Source, Playback and Inspect: a complete engine with dependable
   transitions and transparent reporting.
2. Processor, Profiles and Analysis: headphone correction, loudness handling
   and reusable listening configurations.
3. Convolution, advanced speaker processing and Network.

## Naming rules for new work

`<component>` is the lower-case component name (`playback`, `source`,
`decoder`, `processor`, `profiles`, `router`, `output`, `dac`, `inspect`,
`analysis`, `network`, `validator`); `<part>` names a sub-module within it.

| What | New name | Example |
|---|---|---|
| Prose, headings, first mention | "Passage <Component>", then "Passage" or the component name once the context is clear | "Passage Decoder decodes FLAC and ALAC." |
| Gradle module | `:passage-<component>[-<part>]` | `:passage-decoder-essential` |
| Kotlin package and Android namespace | `dev.passage.<component>[.<part>]` | `dev.passage.decoder.essential` |
| Kotlin entry-point types | `Passage<Name>` for a component's main entry point; plain descriptive names inside the package | `PassageProfiles`, `PassageProfile` |
| Rust crate (directory, package, lib) | `crates/passage-<component>[-<part>]`, `passage_<component>` | `crates/passage-inspect` |
| New native library | `libpassage_<component>.so` | `libpassage_decoder.so` |
| Environment variables, system properties, log tags | `PASSAGE_...`, `passage.<component>...`, `Passage<Component>` | `PASSAGE_RELEASE_MAVEN` |
| SDK guide page | `docs/sdk/passage-<component>.md` | `docs/sdk/passage-profiles.md` |
| Design document | `docs/design/passage-<component>-<topic>.md` | `docs/design/passage-profiles-lld.md` |

Other rules:

- Write **DAC** in capitals. Use **Processor**, never Transformer, and
  **Output** for the output module. API interface names such as `AudioSink`
  are fine; they are not brands.
- Code that only extends an existing `usbdac` API (a new method on `DacSession`,
  a new file in `dev.usbdac`) keeps the existing names. The rules above apply
  to new modules, packages, crates and public entry points.
- Passage code that calls into the existing JNI keeps using
  `dev.usbdac.internal.Native` and `libusbdac.so`, as `dev.passage.profiles`
  does today.
- Work under the old name that is not on `main` yet takes the Passage names
  before it merges, mapped as in the component table: for example
  `usbdac-formats-essential` becomes `passage-decoder-essential`
  (`dev.passage.decoder.essential`), and `usbdac-player-core` becomes
  `passage-playback-core` (`dev.passage.playback.core`).
- **Publishing:** a new Maven artifact or crates.io crate is the maintainer's
  decision. Until then, ship new code inside the existing artifacts or keep it
  unpublished. If one is approved, its coordinates are
  `dev.passage:passage-<component>[-<part>]`.
- **Release tooling:** a new workspace crate that inherits the workspace
  version needs its `Cargo.lock` entry covered by `LOCK_VERSION` and by the
  entry count in `version_files` in `.github/scripts/prepare_release.py`,
  then a re-pin with `python3 -I .github/scripts/pin_release_adapter.py`.
  `test_set_version_moves_every_workspace_crate_in_the_lockfiles` fails until
  you do.

## Writing about the engine

- Describe the actual path and result. Keep requested, negotiated and measured
  values separate, and give unknown values an explicit unknown state rather
  than a guess. "Not tested", "Not supported" and "Failed" are different
  states.
- Do not claim bit-perfect output while sample-altering processing is active,
  and say what a reported format does not prove.
- Avoid "works with every DAC", "all formats", "always bit-perfect", "the only
  driver" and "zero loss on every route". Match capability claims to the
  release and the measured evidence.
- Name the formats, source types and routes a release supports; HDMI and S/PDIF
  capabilities depend on the hardware and platform integration.
