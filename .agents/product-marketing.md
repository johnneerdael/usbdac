# Product Marketing Context

**Document version:** v2
**Last updated:** 2026-11-28

## Product Overview

**One-liner:** usbdac adds direct USB DAC playback to Android and Rust audio
apps, with a bit-perfect verdict or the reason it is not.

**What it does:** It sends decoded PCM, DoP or native DSD straight to a USB DAC,
bypassing Android's mixer, follows the DAC's own clock, drives its hardware
volume and reports whether the stream verified. One `OutputSelector` call also
covers Android-managed and AAudio exclusive routes, and says which one opened
and what it could verify.

**License:** GPL-3.0-only for project-owned code; dependencies retain their own notices.

**Product category:** A USB Audio Class driver and Android SDK for audio
players, not a music player. The shelf is "direct USB audio for Android apps"
and "Rust USB DAC driver".

**Product type:** Open-source library and validator tooling. MIT licensed.

**Business model:** No paid tier. Adoption comes from developers adding the
library and from device owners running the validator and contributing evidence.

## Target Audience

**Target companies/users:**
- Android music-player developers who need bit-perfect USB output, DSD or
  hardware volume.
- Rust audio-engine developers on Android or Linux who manage USB access
  themselves.
- DAC owners and maintainers who need to know whether a device works before
  integrating it.
- Maintainers of open-source players comparing driver behavior.

**Decision-makers:** The app developer or audio-engine maintainer who owns the
playback path. For a small team it is the same person who writes the player.

**Primary use case:** Play a source file at its native rate and format through a
USB DAC, and know from the app whether the path is bit-perfect, converted or
blocked.

**Jobs to be done:**
- "Add USB DAC output to my Android player without writing a driver."
- "Tell the listener whether the stream is actually bit-perfect, and why not."
- "Find out whether this DAC works before I ship support for it."
- "Prove the result with a report someone else can reproduce."

**Use cases:**
- A player opens direct USB, negotiates the source rate and writes samples
  without Android resampling.
- A player falls back to Android-managed or AAudio output and labels the
  guarantee honestly.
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
particular DAC actually works is hard.

**Why alternatives fall short:**
- Android `AudioTrack` and AAudio are convenient but cannot prove what the USB
  transport carried.
- Flick, Mornye and BitChord each solved parts of the problem, but their drivers
  are tied to their apps and their hardware claims are uneven.
- Vendor compatibility lists rarely say which formats were actually exercised,
  on which host, with what result.
- A "works" report often stops at "it played"; it does not separate negotiation,
  clock verification, payload audit and loss.

**What it costs them:** Weeks of driver work, support tickets from listeners who
hear a resample or a dropout, and device rules based on guesswork.

**Emotional tension:** Fear of shipping a "bit-perfect" claim that is not true;
frustration when a DAC that works on a Mac is invisible on a phone; doubt about
whether a format was refused by the DAC or by the app.

## Competitive Landscape

**Direct:** Flick's USB driver, Mornye's USB audio module, BitChord's port, and
closed-source player USB paths. They solve the same job inside one player.
usbdac is the extracted, public library with a validator and a written evidence
record.

**Secondary:** Android `AudioTrack` bit-perfect mode, AAudio exclusive mode and
vendor "hi-res" output. They are easier to integrate but cannot report the USB
payload or clock with the same confidence.

**Indirect:** Buying a DAP with a built-in player, using a dongle with the
system player, or accepting resampling. These avoid the work but give up
control, DSD or a verifiable claim.

## Differentiation

**Key differentiators:**
- Bit-perfect verdict with a named blocker, not just a green icon.
- Clock and pacing reported; stale feedback clears the verdict.
- PCM, DoP and native DSD in one driver.
- Safe start-up volume with read-back and hand-back.
- Direct USB, Android-managed and AAudio exclusive behind one selector.
- A validator that produces a structured report anyone can rerun.
- A public matrix of 164 exact-format cases on eight DACs, with limits stated.

**How we do it differently:** The evidence is part of the product. Every claim
names the device, host, format and what was measured. Admission, exact playback,
converted fallback and decoder observation are separate results.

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
| "USB transport is not analog proof." | Correct, and the docs say so on every result. Analog output, DoP decoder lock and listening are listed as unmeasured. |
| "The validator is debug-signed." | The Android APK uses the project's pinned validator key, and the macOS app is Developer ID signed and notarized from 0.1.22. Earlier validator builds were ad hoc signed. The source and build steps are public. |
| "It is still 0.1." | The API and evidence are usable now, but the project does not claim mature-device coverage. Pending hardware rows remain pending. |
| "My DAC is not detected on Android." | The A50 Pro case shows how to separate an app filter from enumeration or cabling; the validator records the evidence needed to diagnose it. |

**Anti-persona:** A team that only needs system playback and does not care
whether the stream is bit-perfect. A user who wants a finished music player
rather than a library.

## Switching Dynamics

**Push:** Resampling, mixer interference, no DSD, no hardware volume, and
device-specific bugs that are hard to diagnose.

**Pull:** One dependency, a verifiable bit-perfect claim, DSD and volume
support, and a report format that makes device support concrete.

**Habit:** An existing player already works through Android's audio stack, and
the team knows its quirks. Adding a USB driver feels like a new failure surface.

**Anxiety:** "Will it work on the DACs my listeners own?" "Will it take the DAC
away from other apps?" "Will the bit-perfect flag be true?" The selector's route
report, the hand-back behavior and the matrix are the answers.

## Customer Language

**How they describe the problem:**
- "Android is resampling my USB DAC."
- "It works on my Mac but Android does not even see it."
- "Is this actually bit-perfect, or is the app just saying so?"
- "Which formats does this DAC really support?"

**How they describe us:**
- "Direct USB audio with the reason when it is not bit-perfect."
- "A USB DAC driver and a validator."
- "The evidence is the point."

**Words to use:** direct USB, bit-perfect, verified clock, payload audit,
hardware volume, native DSD, DoP carrier, exact format, converted fallback,
historical pass, evidence, validator, matrix.

**Words to avoid:** "universal compatibility", "works with every DAC",
"audiophile-grade", "perfect sound", "bit-perfect" without the transport caveat,
"supported" when the ledger says historical or pending.

**Glossary:**

| Term | Meaning |
|---|---|
| Exact format | The requested rate, depth and encoding negotiated without conversion |
| Bit-perfect | Payload audit, clock verification and loss counters agree; not an analog claim |
| DoP carrier | PCM frames carrying DSD markers; decoder lock is separate |
| Native DSD | DSD packed in the device's native alternate, not DoP |
| Historical pass | A recorded hardware run whose source revision or build is incomplete |
| Converted fallback | A different admitted target after an exact refusal; not source bit-perfect |

## Brand Voice

| Attribute | Means | Doesn't mean | Example line |
|---|---|---|---|
| Evidence-first | Name the device, host, format and limit | Dumping raw logs without a conclusion | "164 exact-format cases on eight DACs, all USB transport." |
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

**Metrics:** 164 of 164 exact-format playback cases passed USB delivery
bit-perfect; 119 PCM, 26 DoP carrier, 19 native DSD; 8 DACs; 7 Android, 1 macOS;
768 kHz highest PCM; DSD512 highest native; zero underruns, lost frames, short
packets or transfer timeouts in the matrix.

**Customers:** Open-source player developers and DAC owners. No named enterprise
logos yet; do not invent them.

**Testimonials:** None recorded yet. Use measured results and the validator
report instead.

**Value themes:**

| Theme | Proof |
|---|---|
| Direct path with an honest verdict | `is_bit_perfect()` plus `bit_perfect_blocker()`; matrix rows all bit-perfect with zero loss |
| Device coverage you can inspect | [Hardware validation](../docs/sdk/hardware.md) matrix with VID:PID, bcdDevice, formats and limits |
| Reproducible testing | Android and macOS validators; report ZIP with device, plan, legs and logs |
| One integration, three routes | `OutputSelector` over direct USB, Android-managed and AAudio |
| Safe hardware volume | Start-up attenuation, read-back, hand-back |

## Goals

**Business goal:** Make usbdac the default direct-USB path for Android players
and the reference evidence source for USB DAC compatibility.

**Conversion action:** A developer adds `dev.usbdac:usbdac` and opens an
`OutputSelector`; a DAC owner downloads the validator and contributes a report.

**Current metrics:** 164 exact-format cases on 8 DACs; no download or adoption
numbers are recorded in this repository. Mark them MISSING rather than
estimating.

## Learnings

| Date | Learning | Evidence | Applies to | Status |
|---|---|---|---|---|
| 2026-11-28 | On-device evidence was too hard to find; the validator and matrix now need first-class navigation and a dedicated page. | User could not find validator details or structured device results on the Pages site. | Site, README, docs | active |
| 2026-11-28 | A device that passes on macOS can be invisible on Android before the app's filter runs. | A50 Pro macOS 2/2; Android no attach event; descriptor has a valid playback alternate. | Support, docs, discovery | active |
| 2026-11-28 | Transport evidence and analog evidence must stay separate in every summary. | All matrix rows are `passed_usb`; no analog or DoP decoder lock observed. | Copy, docs, sales | active |

## Changelog

- v2 (2026-11-28) — Expanded from a short positioning note into the shared
  context: added the 164-case/eight-DAC proof, validator positioning, audience,
  objections, switching forces, voice and learnings after the documentation and
  A50 Pro review.
- v1 (2026-11-26) — Initial context for Android and Rust developer documentation.
