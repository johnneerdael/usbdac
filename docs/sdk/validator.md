# DAC Validator

The usbdac Validator is a standalone app for Android and Apple Silicon macOS. It
runs the direct USB playback matrix on one attached DAC and saves a local ZIP
with the device, the test plan, every leg, the counters and the debug log. It is
the app behind the [hardware validation](hardware.md) results.

Use it when you want to know whether a DAC works with usbdac before integrating
the library, when you are reporting a playback problem, or when you are adding a
device to the compatibility record. It is not a player and it does not measure
analog output.

## Download and versions {#download}

Each release from 0.1.11 includes both validators, built from the same commit as
the library:

- **Android APK**: Android 8.0+ with USB host. Signed with the project's
  pinned validator key; releases after 0.1.20 install over each other. An APK
  from 0.1.20 or earlier must be uninstalled once.
- **macOS app**: Apple Silicon, macOS 12+. From 0.1.22 it ships as a DMG signed
  with a Developer ID and notarized by Apple. Earlier releases shipped an ad hoc
  signed ZIP.

Get them from the [latest release](https://github.com/johnneerdael/usbdac/releases/latest).
The APK and DMG (or earlier ZIP) are also listed in `SHA256SUMS.txt`. The
validator does not disable system security or install a persistent helper.

The Android app in the workspace reports 0.1.22–0.1.23 in the 28 November runs.
The library and guide in this checkout are at 0.1.23; use the validator from the
release that matches the library you are testing when that matters.

## Before you start {#safety}

**Remove headphones and mute or disconnect the downstream amplifier.** The
validator sends real audio, including DoP marker patterns that a DAC without a
DoP decoder can turn into loud noise. Keep the amplifier muted or disconnected
for the whole run.

Connect one DAC only. A second audio device makes the selection ambiguous. If
the DAC was already connected before capture, the Android app offers **Use an
already connected DAC**; the macOS app expects you to attach it after the
baseline.

## Run a capture {#run}

1. Start the app and choose **Start capture**. On macOS, approve the
   administrator request for the one-shot USB worker. The GUI itself stays
   unprivileged.
2. Attach the DAC when the app asks. On Android, approve the system USB
   permission dialog if it appears.
3. Let the exact-format matrix finish. The app then runs the Passage Profiles
   checks on the formats that passed, the admission probes, and the
   converted-fallback probes where an exact request is refused.
4. Choose **Save diagnostics** (macOS) or **Save** (Android) and keep the ZIP.
   The app can save a partial report after a cancellation, a device loss or a
   handled error.

On Android, the source-backed compatibility option is on by default. It lets the
validator exercise device-specific modes that the library's default
`VerifiedOnly` policy would not apply. Clear it to reproduce the strict policy.
The chosen policy is recorded in the ZIP.

The macOS app uses an ordinary libusb interface claim first. If macOS already
owns the DAC, the worker can capture the whole device from the system driver
after an ownership or access failure. That is why the administrator approval is
needed. The archive records the claim, capture and hand-back results. If the
system audio route does not return after a captured run, unplug and reconnect
the DAC.

## What the matrix tests {#matrix}

| Mode | What is requested | What the report proves |
|---|---|---|
| PCM | Every advertised signed PCM rate, significant depth and channel combination, with a low-level channel-identifiable tone | Exact negotiation, chosen alternate, clock, frames, payload digest and transfer accounting |
| DoP | The PCM carrier rates the driver can negotiate, with modulated DSD in the carried bytes | The carrier and payload only; decoder lock needs an independent observation |
| Native DSD | Advertised native rates and layouts, with a low-level delta-sigma tone | The packed transport and payload; no analog result |
| Admission probes | Standard exact requests outside the advertised set | A typed rejection or, if unexpectedly admitted, a recorded discrepancy and a direct test |
| Converted fallback | Production-driver conversion to an admitted target after a typed refusal | The target transport separately from the source fidelity; a converted leg is not source bit-perfect |
| Passage Profiles | The EQ, live profile changes and bypass on PCM formats that already passed; see below | What the host sent and USB delivered with the EQ in the loop; no analog or acoustic result |

The validator keeps admission results, exact playback verdicts and converted
fallbacks separate on purpose. A rejected exact request is not a failed DAC. A
converted leg that plays is not a bit-perfect source result. An exact leg that
plays without an error but does not prove bit-perfect delivery is
`unverified`; its message names the driver's reason (for example
`driver: feedback_unlocked`), and says when the DAC's clock feedback was lost
during the leg. The driver keeps such a stream playing at the last valid rate,
so the leg's frame counts still show whether the audio got through. The detailed
acceptance rules are in the [validator design](https://github.com/johnneerdael/usbdac/blob/main/docs/design/dac-validator.md).

## Passage Profiles checks {#profiles}

Right after the exact matrix, before the admission and fallback phases, the
validator runs [Passage Profiles](passage-profiles.md) on the device: on the PCM formats the matrix verified at 32 kHz or more (mono or stereo, 8, 16, 24
or 32 bits; headphone correction needs 32 kHz), with the processor where `ProfileOutput` puts it, in front of the
stream. The driver's transport checks then cover exactly the processed bytes.
The signal stays at the validator's -40 dBFS, and nothing needs listening.

| Case | Runs on | Passes when |
|---|---|---|
| `eq_apply` | Each verified rate, deepest format | A catalogue headphone correction plus an imported Room EQ Wizard file play with clean USB delivery, the test tone's measured gain matches the designed response on this host (within 0.02 dB, 0.1 dB at 16 bits; at 8 bits the tone spans about one quantisation step, so the gain check is recorded as not applicable), and nothing clips |
| `live_change` | The highest verified rate | Two 32-band EQs swapped every 250 ms, each built on another thread, play with clean USB delivery; every hand-over is made; around each one, the signal above 2 kHz stays within 6 dB of settled playback (no click) |
| `bypass` | The lowest verified rate | An EQ switched off during playback: after the 20 ms crossfade, the bytes sent equal the input bit for bit |

Each case records the DSP load (processing time against audio time), the
slowest chunk and, for `live_change`, the time of each hand-over chunk, so a
host that is too slow for a profile at a high rate shows up as a number before
it shows up as an underrun. A failed case makes the run "completed with
findings"; it does not hide the matrix results. These checks prove what the
host sent and what USB delivered, not what the DAC's analogue output did.

## If the DAC stops responding {#recovery}

Some DACs stop answering USB after a stream ends. The HiBy-based Hidizs AP80
Pro-X, for one, sometimes leaves the request that ends a stream
(SET_INTERFACE) unanswered; the driver then cannot retire the stream, and
every later case would fail until the DAC is replugged. The validator does not
let that end the run or fail the rest of the matrix:

1. After a case whose stream did not close, or after any failed case where the
   DAC does not answer, it waits up to 30 seconds for the driver to retire the
   stream and asks the DAC directly whether it answers, a few times.
2. If the DAC answers, the case is retried once and the run carries on.
3. If it does not, the macOS app asks you to **unplug the DAC and plug it back
   in**. It waits up to five minutes for the same device (same VID:PID),
   opens it again, retries the case and continues where it stopped. The
   Android app cannot reopen a device by itself, so there the run ends as
   `device_unresponsive`; replug the DAC and start again.

A case is retried once at most; its first attempt stays in the report. Every
recovery is listed under **Device recoveries** with what was stuck, how long
retirement took, the device probes and the outcome (`recovered_in_place`,
`reconnected` or `device_unresponsive`). A run that needed a recovery is never
a clean pass: the DAC stopping is a finding even when the retry passed. After
six recoveries the run stops.

## What is in the ZIP {#report}

The archive is written locally. A typical report contains:

| Part | Contents |
|---|---|
| Run header | UTC start, monotonic elapsed time, app and driver version, host OS and architecture, quirk policy, start-up volume setting |
| Device | VID:PID, product and manufacturer, firmware revision where available, link speed, active configuration, descriptors, permission and claim outcomes |
| Plan | Ordered exact, admission and fallback cases, including cases not reached |
| Passage Profiles | Each profile case: format, stages, measured and designed gain, hand-overs, click windows, DSP load, checks and transport counters |
| Failure probes | After a failed case (up to eight per run): whether the DAC still answers USB (GET_STATUS, device descriptor) and its clock's current rate and validity, each timed, with the format that was playing |
| Settle times | For every stream, the milliseconds since the previous one closed |
| Device recoveries | Each time the DAC stopped responding: the case, whether its stream closed and retired, the probes, the outcome and, for a retried case, its first attempt ([recovery](#recovery)) |
| macOS host files | `attachments/macos-ioreg-start.txt` and `-end.txt` (the USB IORegistry when the DAC attached and after the run, which shows a re-enumeration) and `attachments/macos-usb-log.txt` (the kernel's USB host log, and coreaudiod's USB messages, for the run window: resets, timeouts, transaction errors, disconnects). Android does not let an app read the kernel log, so Android reports have the probes and settle times but not these files |
| Legs | Request, negotiated format, interface and alternate, subslot, valid bits, endpoint, pacing, service interval, frames, counters, payload SHA-256, close outcome |
| Diagnostics | Driver log, feedback trace, host timing samples, conversion evidence and any bounded truncation |
| Status | `passed_usb`, expected rejection, unsupported, no fallback, inconclusive, cancelled or device loss |

A pass is a USB transport result. It does not establish analog output, acoustic
quality, DoP decoder lock or long-duration behaviour. The [hardware page](hardware.md#what-it-does-not-mean)
lists the limits; the [evidence page](evidence.md#validator-2026-11-27) keeps the
run narratives and the ledger digests.

### Report privacy

The ZIP contains device identifiers and debug logs. Do not commit a raw ZIP or
paste it into a public issue without checking it. The repository keeps only
derived summaries under `docs/evidence/history/`, with the raw ZIP left out.
When you report a problem, the useful parts are the device row, the failed leg,
the error code and the relevant log lines.

## If the DAC is not detected {#not-detected}

The Android app lists a device only when Android's `UsbManager` exposes it and
its descriptors contain an AudioStreaming interface with an isochronous OUT
endpoint. It does not filter by vendor, product or device class. If a DAC is
missing:

1. **Check the USB host state.** Connect to Android with wireless ADB, then run
   `adb shell dumpsys usb` while the DAC is connected. Check `data_role` and
   look for the vendor and product IDs in the current host device list.
   Connection history can include devices that have already detached.
2. **Check discovery.** If the current host list shows the DAC but the validator
   does not, save the validator ZIP and the USB dump. An
   `unrecognized_usb_attach` event indicates an attach reached the validator
   without producing a playback candidate. Compare the reported interfaces
   and endpoints.
3. **Compare the connection.** With a separately powered DAC, try powering
   it on while USB remains connected. Change one connection variable at a
   time, such as the cable, hub, or host, and capture the new USB state.

For the [SMSL A50 Pro](hardware.md#a50-pro), direct USB-C recovery after
power-on was observed on Android and macOS. Both validator playback runs used
a USB 2.0 hub.

## Build from source {#build}

From the repository root:

```sh
# Android validator APK
(cd android && ./gradlew :validator:assembleDebug)

# Apple Silicon macOS validator
macos/validator/build.sh
```

The macOS build needs Xcode command-line tools, Rust, a C compiler and the
`aarch64-apple-darwin` target. The Android build needs the NDK and the usual
Android SDK. The validators link the same driver and run the same suite, so a
report from either platform uses the same leg vocabulary.

## Related pages

- [Hardware validation](hardware.md): the structured results, the A50 Pro case,
  and what a pass does not mean.
- [Evidence and status](evidence.md): the narrative record and the run limits.
- [Capability and result ledger](status.md): the generated, digest-checked rows.
- [Collect a USB playback support report](support-diagnostics.md): the in-app
  support flow for a player, which is separate from the validator.
