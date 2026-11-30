# Product Marketing Context

**Document version:** v3
**Last updated:** 2026-11-30

## Product Overview

**One-liner:** usbdac adds direct USB DAC playback to Android and Rust audio
apps, with a bit-perfect verdict or the reason it is not.

**What it does:** It sends decoded PCM, DoP or native DSD straight to a USB DAC,
bypassing Android's mixer, follows the DAC's own clock, drives its hardware
volume and reports whether the stream verified. One `OutputSelector` call also
covers Android-managed and AAudio exclusive routes, and says which one opened
and what it could verify. Under the same API it reads UAC3 functions, BADD
profiles and implicit-feedback timing that most Android USB stacks refuse.

**License:** GPL-3.0-only for project-owned code; dependencies retain their own notices.

**Product category:** A USB Audio Class driver and Android SDK for audio
players, not a music player. The shelf is "direct USB audio for Android apps"
and "Rust USB DAC driver". We could not find another public Android userspace
driver that pairs implicit feedback, UAC3 BADD, the UAC3 cluster/HC/power path
and a source-backed ALSA quirk table in one library.

**Product type:** Open-source library and validator tooling. MIT licensed.

**Business model:** No paid tier. Adoption comes from developers adding the
library and from device owners running the validator and contributing evidence.

## Target Audience

**Target companies/users:**
- Android music-player developers who need bit-perfect USB output, DSD or
  hardware volume.
- Rust audio-engine developers on Android or Linux who manage USB access
  themselves.
- Developers serving pro-audio devices, DJ controllers and USB audio interfaces
  that use implicit feedback, UAC3 or BADD.
- DAC owners and maintainers who need to know whether a device works before
  integrating it.
- Maintainers of open-source players comparing driver behavior.

**Decision-makers:** The app developer or audio-engine maintainer who owns the
playback path. For a small team it is the same person who writes the player.

**Primary use case:** Play a source file at its native rate and format through a
USB DAC, and know from the app whether the path is bit-perfect, converted or
blocked. For a UAC3 or implicit-feedback device, the same call should open the
device instead of refusing it.

**Jobs to be done:**
- "Add USB DAC output to my Android player without writing a driver."
- "Tell the listener whether the stream is actually bit-perfect, and why not."
- "Make this UAC3 dongle, BADD headset or recording interface work on Android."
- "Find out whether this DAC works before I ship support for it."
- "Prove the result with a report someone else can reproduce."

**Use cases:**
- A player opens direct USB, negotiates the source rate and writes samples
  without Android resampling.
- A player falls back to Android-managed or AAudio output and labels the
  guarantee honestly.
- A player serves a UAC3 device by reading its clusters, power domains and
  clock instead of bailing at protocol `0x30`.
- A player paces an interface that has no feedback endpoint from its IN stream.
- A player drives the Apple USB-C adapter's hardware volume to 0 dB instead of
  leaving it at Android's −20 dB default.
- A tester runs the validator on one DAC and shares the ZIP when something
  fails.
- A maintainer checks the compatibility matrix before adding a device rule.

## Personas

| Persona | Cares about | Challenge | Value we promise |
|---|---|---|---|
| Android player developer | Correct output, no mixer, low integration cost | USB drivers are large, device-specific and easy to get subtly wrong | One dependency and a small API; direct USB, managed and AAudio behind one interface |
| Rust audio developer | Control, portability, no JNI assumptions | Owning descriptors, clocks, feedback and loss accounting is a project by itself | A Rust core that takes an open descriptor and reports what it verified |
| DAC owner / tester | "Does my DAC work?" | Vendor claims and forum posts are not reproducible | A validator app and a structured report with device, formats and counters |
| Maintainer / reviewer | Honest evidence | Hardware claims are easy to overstate | Historical, virtual and pending results kept separate, with digests |

## Problems & Pain Points

**Core problem:** Android's normal audio path resamples and mixes, so a player
cannot promise bit-perfect USB output or native DSD. Writing a correct USB Audio
Class driver is a large, device-specific effort, and knowing whether a
particular DAC actually works is hard. The devices outside the UAC1/UAC2 happy
path — BADD headsets, UAC3 interfaces, implicit-feedback recording devices and
multi-configuration dongles — are where most userspace stacks stop.

**Why alternatives fall short:**
- Android `AudioTrack` and AAudio are convenient but cannot prove what the USB
  transport carried.
- Android never sets a USB DAC's hardware volume, so a device that powers up at
  −20 dB stays there. The Apple USB-C adapter is the best-known case.
- Flick, Mornye and BitChord each solved parts of the problem, but their drivers
  are tied to their apps and their hardware claims are uneven. Mornye and
  BitChord refuse implicit feedback; Flick plays it at nominal rate.
- A stack that stops at `bInterfaceProtocol == 0x30` cannot open a BADD device,
  and one that selects the BADD configuration over full UAC3 loses clock
  control and rates.
- Vendor compatibility lists rarely say which formats were actually exercised,
  on which host, with what result.
- A "works" report often stops at "it played"; it does not separate negotiation,
  clock verification, payload audit and loss.

**What it costs them:** Weeks of driver work, support tickets from listeners who
hear a resample or a dropout, a dongle stuck at a tenth of its output, and
device rules based on guesswork.

**Emotional tension:** Fear of shipping a "bit-perfect" claim that is not true;
frustration when a DAC that works on a Mac is invisible on a phone; doubt about
whether a format was refused by the DAC or by the app; anger after buying a
well-reviewed dongle that is quiet only on Android.

## Competitive Landscape

**Direct:** Flick's USB driver, Mornye's USB audio module, BitChord's port, and
closed-source player USB paths (HibyMusic, FiiO Music, Eddict, Neutron,
Poweramp, USB Audio Player PRO). They solve the same job inside one player or
app. usbdac is the extracted, public library with a validator and a written
evidence record. The commercial players' USB drivers are not public; their
public descriptions are UAC1/UAC2-centric. USB Audio Player PRO is the one
commercial player we found that is known for full-duplex pro interfaces and
quirked hardware, but it is still built mainly around UAC1/UAC2 gear.

**Secondary:** Android `AudioTrack` bit-perfect mode, AAudio exclusive mode and
vendor "hi-res" output. They are easier to integrate but cannot report the USB
payload or clock with the same confidence, and they do not fix a DAC's hardware
volume default.

**Indirect:** Buying a DAP with a built-in player, using a dongle with the
system player, replacing the Apple dongle with a Samsung or Google one, or
accepting resampling. These avoid the work but give up control, DSD or a
verifiable claim.

## Differentiation

**Key differentiators:**
- **Implicit feedback.** Pacing from a compatible UAC2/UAC3 IN stream, with
  typed timing faults, where Mornye and BitChord refuse and Flick runs nominal.
- **UAC3 BADD.** Profile synthesis for 0x20–0x26 with inventory and direction
  checks, including BADD's fixed 48 kHz and duplex rules.
- **UAC3 beyond BADD.** Cluster Descriptors over High Capability requests,
  two-step header validation, 32-bit controls, terminals, clock selectors and
  multipliers, AS formats, and D0/D1/D2 power domains with wake and hand-back.
- **A source-backed quirk engine.** 222 exact ALSA `quirk_flags_table` rows
  pinned to a Linux commit, under `VerifiedOnly` or opt-in `SourceBacked`.
- **Hardware volume on devices Android leaves quiet.** The Apple USB-C adapter
  is the canonical case: usbdac can set its hardware volume to 0 dB instead of
  leaving it at the −20 dB default.
- Bit-perfect verdict with a named blocker, not just a green icon.
- Clock and pacing reported; stale feedback clears the verdict.
- PCM, DoP and native DSD in one driver.
- Safe start-up volume with read-back and hand-back.
- Direct USB, Android-managed and AAudio exclusive behind one selector.
- A validator that produces a structured report anyone can rerun.
- A public matrix of 166 exact-format cases on eight DACs, with limits stated.

**How we do it differently:** The evidence is part of the product. Every claim
names the device, host, format and what was measured. Admission, exact playback,
converted fallback and decoder observation are separate results. Implemented,
synthetically tested and physically measured are three different states, and
the docs say which one applies.

**Why that is better:** A developer can adopt the library without trusting a
marketing table, and a listener can see when the path is converted or blocked
instead of guessing.

**Why customers choose us:** They want the direct path and an honest answer, and
they do not want to maintain a USB driver or a device-compatibility spreadsheet
alone.

## Objections

| Objection | Response |
|---|---|
| "Only eight DACs are measured." | Correct. The matrix is a starting record, not a universal compatibility list. The validator exists so the next device can be added with the same fields. |
| "No physical UAC3 or implicit-feedback device is measured." | Correct. Those paths are implemented and covered by synthetic USB/IP fixtures and host tests. The docs mark them pending, not passed. The UAC3 fixture can be run on any Linux host; a physical result still needs a device. |
| "The Apple dongle is not in the matrix." | Correct. The code path for its full UAC3 configuration and hardware volume exists, but it is not a recorded hardware pass. The validator is how it becomes one. |
| "USB transport is not analog proof." | Correct, and the docs say so on every result. Analog output, DoP decoder lock and listening are listed as unmeasured. |
| "The validator is debug-signed." | The Android APK uses the project's pinned validator key, and the macOS app is Developer ID signed and notarized from 0.1.22. Earlier validator builds were ad hoc signed. The source and build steps are public. |
| "It is still 0.2." | The API and evidence are usable now, but the project does not claim mature-device coverage. Pending hardware rows remain pending. |
| "My DAC is not detected on Android." | The A50 Pro case shows how to separate an app filter from enumeration or cabling; the validator records the evidence needed to diagnose it. |

**Anti-persona:** A team that only needs system playback and does not care
whether the stream is bit-perfect. A user who wants a finished music player
rather than a library.

## Switching Dynamics

**Push:** Resampling, mixer interference, no DSD, no hardware volume, a dongle
stuck at a quarter of its output, and device-specific bugs that are hard to
diagnose.

**Pull:** One dependency, a verifiable bit-perfect claim, DSD and volume
support, UAC3/BADD/implicit-feedback coverage, and a report format that makes
device support concrete.

**Habit:** An existing player already works through Android's audio stack, and
the team knows its quirks. Adding a USB driver feels like a new failure surface,
and telling users to replace their dongle is easier than fixing the driver.

**Anxiety:** "Will it work on the DACs my listeners own?" "Will it take the DAC
away from other apps?" "Will the bit-perfect flag be true?" "Will it break the
devices that already work?" The selector's route report, the hand-back behavior
and the matrix are the answers.

## Customer Language

**How they describe the problem:**
- "Android is resampling my USB DAC."
- "It works on my Mac but Android does not even see it."
- "Is this actually bit-perfect, or is the app just saying so?"
- "Which formats does this DAC really support?"
- "The Apple dongle is quiet on Android."
- "Stop recommending the Apple dongle to Android."
- "My USB-C headset enumerates but there is no sound."
- "My interface records, but playback drifts and drops out."
- "Why is the volume stuck at half?"

**How they describe us:**
- "Direct USB audio with the reason when it is not bit-perfect."
- "A USB DAC driver and a validator."
- "The evidence is the point."

**Words to use:** direct USB, bit-perfect, verified clock, payload audit,
hardware volume, native DSD, DoP carrier, exact format, converted fallback,
historical pass, evidence, validator, matrix, UAC3, BADD, implicit feedback,
Cluster Descriptor, High Capability, power domain, hardware volume default.

**Words to avoid:** "universal compatibility", "works with every DAC",
"audiophile-grade", "perfect sound", "bit-perfect" without the transport caveat,
"supported" when the ledger says historical or pending, "the only driver",
"fixes every UAC3 device".

**Glossary:**

| Term | Meaning |
|---|---|
| Exact format | The requested rate, depth and encoding negotiated without conversion |
| Bit-perfect | Payload audit, clock verification and loss counters agree; not an analog claim |
| DoP carrier | PCM frames carrying DSD markers; decoder lock is separate |
| Native DSD | DSD packed in the device's native alternate, not DoP |
| Historical pass | A recorded hardware run whose source revision or build is incomplete |
| Converted fallback | A different admitted target after an exact refusal; not source bit-perfect |
| BADD | Basic Audio Device Definition; a UAC3 function that infers topology from a profile (`0x20`–`0x26`) |
| Implicit feedback | Pacing derived from frame counts in a shared-clock IN stream instead of a feedback endpoint |
| Cluster Descriptor | A UAC3 descriptor fetched by High Capability request, not present in the configuration blob |
| Power domain | A UAC3 D0/D1/D2 group with recovery timing that must be awake before controls or streaming |

## Brand Voice

| Attribute | Means | Doesn't mean | Example line |
|---|---|---|---|
| Evidence-first | Name the device, host, format and limit | Dumping raw logs without a conclusion | "166 exact-format cases on eight DACs, all USB transport." |
| Precise | Separate negotiation, transport, decoder and analog | Hedging every sentence | "The DoP rows prove the carrier only." |
| Plain | Explain the mechanism in ordinary words | Marketing abstraction | "A DAC that works on a Mac can still be invisible on a phone." |
| Calm | State failures and gaps without drama | Over-apologizing | "The A50 Pro was not detected on Android; the descriptor rules out the app filter." |
| Useful | End with the next command or page | Leaving the reader at a dead end | "Run `adb shell dumpsys usb` and check for the VID:PID." |

**Tone by context:**
- Support: patient, specific, one diagnostic step at a time.
- Launch: concrete capability and proof, no superlatives.
- Errors: what failed, what it means, what to try next.
- Sales: adoption cost and evidence, not a promise of universal support.
- Social: one measured result or one useful distinction per post.

**Terms we own:** "bit-perfect, or the reason"; "the direct path"; "exact-format
matrix"; "historical pass"; "hardware validation".

**Never use (and why):** "audiophile" (tribal and vague), "perfect sound"
(overclaim), "universal" (the matrix is not universal), "works everywhere"
(false), "certified" (no certification program).

## Proof Points

**Metrics:** 166 of 166 exact-format playback cases passed USB delivery
bit-perfect; 121 PCM, 26 DoP carrier, 19 native DSD; 8 DACs; 7 Android, 1 macOS;
768 kHz highest PCM; DSD512 highest native; zero underruns, lost frames, short
packets or transfer timeouts in the matrix. On the software side: 222 exact
ALSA quirk rows; a synthetic USB/IP fixture with BADD, powered full-UAC3,
UAC3 clock faults, capture, duplex and unreadable-original modes; implicit
feedback covered by host tests.

**Customers:** Open-source player developers, pro-audio/DJ users and DAC
owners. No named enterprise logos yet; do not invent them.

**Testimonials:** None recorded yet. Use measured results, the public Android
and Linux bug reports for the Apple adapter, and the validator report instead.

**Value themes:**

| Theme | Proof |
|---|---|
| Direct path with an honest verdict | `is_bit_perfect()` plus `bit_perfect_blocker()`; matrix rows all bit-perfect with zero loss |
| Device coverage you can inspect | [Hardware validation](../docs/sdk/hardware.md) matrix with VID:PID, bcdDevice, formats and limits |
| The hard USB audio paths | [UAC3, BADD and implicit feedback](../docs/sdk/passage-dac-uac3.md): implementation table, synthetic fixture modes, Apple adapter case |
| Reproducible testing | Android and macOS validators; report ZIP with device, plan, legs and logs; USB/IP fixture for UAC3 |
| One integration, three routes | `OutputSelector` over direct USB, Android-managed and AAudio |
| Safe hardware volume | Start-up attenuation, read-back, hand-back, full-range control where Android leaves a device at −20 dB |

## Goals

**Business goal:** Make usbdac the default direct-USB path for Android players
and the reference evidence source for USB DAC compatibility, including the
UAC3/BADD/implicit-feedback devices other stacks skip.

**Conversion action:** A developer adds `dev.usbdac:usbdac` and opens an
`OutputSelector`; a DAC owner downloads the validator and contributes a report.

**Current metrics:** 166 exact-format cases on 8 DACs; no download or adoption
numbers are recorded in this repository. Mark them MISSING rather than
estimating.

## Learnings

| Date | Learning | Evidence | Applies to | Status |
|---|---|---|---|---|
| 2026-11-30 | The strongest concrete proof of the "category of one" claim is the Apple USB-C adapter: cheap, well measuring, UAC3, and stuck at −20 dB on Android. Lead with that device, not with protocol names. | Reddit "Stop recommending the Apple dongle to Android"; Android issue 242221770; Linux bug 217501. | README, site, social, sales, docs | active |
| 2026-11-30 | "Category of one" is credible only when the claim names what is implemented and what is still pending. Pair every uniqueness claim with the synthetic/physical distinction. | No physical UAC3/BADD/implicit-feedback run recorded; synthetic fixture passes. | Copy, docs, sales | active |
| 2026-11-28 | On-device evidence was too hard to find; the validator and matrix now need first-class navigation and a dedicated page. | User could not find validator details or structured device results on the Pages site. | Site, README, docs | active |
| 2026-11-28 | A device that passes on macOS can be invisible on Android before the app's filter runs. | A50 Pro macOS 2/2; Android no attach event; descriptor has a valid playback alternate. | Support, docs, discovery | active |
| 2026-11-28 | Transport evidence and analog evidence must stay separate in every summary. | All matrix rows are `passed_usb`; no analog or DoP decoder lock observed. | Copy, docs, sales | active |

## Changelog

- v3 (2026-11-30) — Repositioned around the UAC3/BADD/implicit-feedback
  combination and the Apple USB-C adapter's low-volume case; added 222 ALSA
  quirk rows and the synthetic UAC3 fixture to proof points; corrected the
  license to MIT and the matrix count to 166; added objections, customer
  language, learnings and a new docs page.
- v2 (2026-11-28) — Expanded from a short positioning note into the shared
  context: added the 164-case/eight-DAC proof, validator positioning, audience,
  objections, switching forces, voice and learnings after the documentation and
  A50 Pro review.
- v1 (2026-11-26) — Initial context for Android and Rust developer documentation.
