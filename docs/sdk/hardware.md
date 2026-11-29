# Hardware validation

This page is the structured record of on-device playback tests. It answers three
questions without mixing them together: what was attached, what the validator
asked the device to play, and what the host could verify about the USB transfer.
[Evidence and status](evidence.md) keeps the narrative and the limits; the
[capability ledger](status.md) keeps the machine-checked rows.

**All 166 exact-format playback cases passed USB delivery bit-perfect.** The
eight DACs account for 164 cases on Android and two on macOS, with the A50 Pro
tested on both. The [DAC Validator](validator.md) verifies USB transport.

## The matrix {#hardware-matrix}

| Date | Host | DAC | VID:PID · bcdDevice | USB path | Exact cases | PCM | DoP carrier | Native DSD |
|---|---|---|---|---|---|---|---|---|
| 2026-11-27 | OnePlus 15 · Android 17 | iBasso DC04U | `0661:0883` · `0x0001` | UAC2, high speed, explicit feedback, 125 µs | 44 of 44 | 16/24/32-bit, 44.1–768 kHz | DSD64–DSD256 | DSD64–DSD512, both rate families |
| 2026-11-27 | OnePlus 15 · Android 17 | SMSL USB AUDIO | `152a:85dd` · `0x0315` | UAC2, high speed, explicit feedback, 125 µs | 34 of 34 | 24/32-bit, 44.1–768 kHz | DSD64–DSD256 | DSD64–DSD512, both rate families |
| 2026-11-27 | OnePlus 15 · Android 17 | Hidizs AP80 Pro-X | `c502:0072` · `0xffff` | UAC2, high speed, explicit feedback, 250 µs | 34 of 34 | 16/24/32-bit, 32–384 kHz | DSD64–DSD128 | DSD64–DSD256 |
| 2026-11-27 | OnePlus 15 · Android 17 | Schiit Unison Modius E | `30be:101a` · `0x0100` | UAC2, high speed, explicit feedback, 125 µs | 20 of 20 | 16/24/32-bit, 44.1–192 kHz | DSD64 | No native alternate admitted |
| 2026-11-28 | OnePlus 15 · Android 17 | Topping D10 Balanced | `152a:8750` · `0x0110` | UAC2, high speed, explicit feedback, 125 µs | 24 of 24 | 24/32-bit, 44.1–384 kHz | DSD64–DSD128 | No native alternate admitted |
| 2026-11-28 | OnePlus 15 · Android 17 | Soundcraft Notepad-8FX | `05fc:0031` · `0x0109` | UAC2, high speed, explicit feedback, 125 µs | 4 of 4 | 16/24-bit, 44.1 and 48 kHz | Not advertised | Not advertised |
| 2026-11-28 | OnePlus 15 · Android 17 | AYINO HD950 (C-Media USB Headphone Set) | `0d8c:000c` · `0x0100` | UAC1, full speed, adaptive, 1 ms | 2 of 2 | 16-bit, 44.1 and 48 kHz | Not advertised | Not advertised |
| 2026-11-28 | Apple Silicon · macOS 27.2.1 | SMSL A50 Pro | `8888:1719` · `0x0100` | UAC1, full speed, adaptive, 1 ms | 2 of 2 | 16-bit, 44.1 and 48 kHz | Not advertised | Not advertised |
| 2026-11-29 | OnePlus 15 · Android 17 | SMSL A50 Pro | `8888:1719` · `0x0100` | USB 2.0 hub, UAC1 full speed, adaptive, 1 ms | 2 of 2 | 16-bit, 44.1 and 48 kHz | Not advertised | Not advertised |

Counts add up as 121 PCM, 26 DoP carrier and 19 native DSD legs. DoP counts the
carrier only: no decoder lock was observed. Native DSD on the DC04U and SMSL USB
AUDIO used the source-backed `DSD_RAW` rule, which the default `VerifiedOnly`
policy does not apply.

The 27 November rows were produced by validator app 0.1.10 on a OnePlus 15
(CPH2747, Android 17, SDK 37). The 28 November Android rows used validator app
0.1.22 (Topping) and 0.1.23 (Notepad-8FX and AYINO). Both A50 Pro runs used
0.1.23.
The exact source commit of each run was not recorded, so the ledger marks the
rows `historical-pass`, not `passed`. The raw ZIPs are not committed because
they contain debug logs. The derived summaries are in
[`docs/evidence/history`](https://github.com/johnneerdael/usbdac/tree/main/docs/evidence/history).

## 28 November 2026 runs {#validator-2026-11-28}

### Topping D10 Balanced

The D10 Balanced (`152a:8750`, bcdDevice `0x0110`) ran 24 exact legs: 16 PCM and
8 DoP. It advertised UAC2 high-speed alternates for 32-bit and for 24-bit in a
four-byte subslot, across 44.1, 48, 88.2, 96, 176.4, 192, 352.8 and 384 kHz. It
uses asynchronous explicit feedback on endpoint `0x81` at a 125 µs service
interval. Every leg was bit-perfect, with a verified clock and payload, and
closed cleanly. No leg had an underrun, lost frame, short packet or transfer
timeout.

DoP worked at 176.4 and 192 kHz (DSD64) and at 352.8 and 384 kHz (DSD128), for
both 24- and 32-bit carriers. That proves the carrier; decoder lock was not
observed. The device did not offer a native DSD alternate.

### Soundcraft Notepad-8FX

The Notepad-8FX (`05fc:0031`, bcdDevice `0x0109`) is a UAC2 audio interface with
playback and capture. It advertised 16- and 24-bit stereo PCM at 44.1 and
48 kHz, on playback interface 1, with asynchronous explicit feedback on endpoint
`0x81` at 125 µs. All four exact PCM legs passed bit-perfect, with zero
underruns, lost frames, short packets or transfer timeouts. It did not advertise
DoP or native DSD. Capture was not exercised by this run.

### AYINO HD950

Android reported this device as **C-Media USB Headphone Set** (`0d8c:000c`,
bcdDevice `0x0100`). It is a UAC1 full-speed device with adaptive pacing, a 1 ms
service interval and 16-bit stereo PCM at 44.1 and 48 kHz. Both exact legs
passed bit-perfect, with zero underruns, lost frames, short packets or transfer
timeouts. It did not advertise DoP or native DSD.

### SMSL A50 Pro on macOS

The A50 Pro (`8888:1719`, bcdDevice `0x0100`) is a UAC1 full-speed device with
adaptive pacing and 16-bit stereo PCM at 44.1 and 48 kHz. The macOS validator
used its administrator-authorized libusb worker and detected playback interface
1. Both exact legs passed bit-perfect, with zero underruns, lost frames, short
packets or transfer timeouts. The run also recorded three host-timing stalls
during converted-fallback probes; none affected the two exact legs.

This is the first macOS hardware run in the checked ledger. The validator design
notes also describe a 27 November macOS run on an iBasso DC04 Ultra; its archive
is not in the ledger, so it is not counted here.

## SMSL A50 Pro attachment and playback {#a50-pro}

On the OnePlus 15, the initial connection produced a VBUS rise in the kernel
log while Android reported `data_role=no-data`. The framework had no active
device entry for `8888:1719`. With the A50 Pro downstream of a USB 2.0 hub, the
phone entered host mode and enumerated the amp. The hub path also worked on the
Mac. The Android capture did not identify what triggered the switch to host mode.

In a later direct Mac check, the Type-C configuration channel (CC) was active
while the USB data transport was inactive. The state persisted with the amp
unpowered. Restoring the amp's power and selecting USB input with the same
cable still connected brought up USB2 and enumerated `8888:1719` at 12 Mb/s.
The operator then powered on the amp while it was connected directly to the
OnePlus. Android's log and current host inventory confirmed a new attachment
at the root USB port. These checks establish that the power-on sequence can
restore detection. The captures do not identify the electrical cause.

A March 2026 owner report also describes direct USB-C connectivity failing
and returning through a monitor's USB port. The report gives no host-role
trace or power-on sequence for that event. [A50 Pro owner report](https://reefaquarium.jp/?p=713)

During the hub run, the Android validator read the same 250-byte active
configuration as the Mac, byte for byte. The device reports USB 1.10. The
configuration contains five interfaces and seven interface descriptors
including alternates.

| Interface | Alternate | Class | Entity | Endpoint |
|---|---|---|---|---|
| 0 | 0 | AudioControl | control topology, one collection with interfaces 1 and 2 | none |
| 1 | 0 | AudioStreaming | playback, no endpoints | none |
| 1 | 1 | AudioStreaming | playback | isochronous OUT `0x05`, 192-byte max packet, adaptive, 1 ms |
| 2 | 0 | AudioStreaming | capture, no endpoints | none |
| 2 | 1 | AudioStreaming | capture | isochronous IN `0x84`, 192-byte max packet, adaptive, 1 ms |
| 3 | 0 | HID | consumer control | interrupt IN `0x81` |
| 4 | 0 | HID | consumer control | none |

On Android, the validator received permission and claimed playback interfaces
0 and 1 after duplex admission reported no supported PCM capture alternate.
Both exact 16-bit stereo legs at 44.1 and 48 kHz passed bit-perfect with verified
clock and payload, zero underruns, lost frames, short packets or transfer
timeouts, and clean close. All 236 additional exact requests were rejected as
expected. Their converted PCM fallbacks all passed USB verification. The report
classified six conversions as lossless and 230 as lossy.

For an A50 Pro that fails to appear, leave USB connected, cycle the amp's
external power, and select USB input. The USB 2.0 hub path is another tested
option. On Android, check that the phone reports `data_role=host` and lists
the amp as a current host device. The direct checks verified discovery. The
playback runs in the matrix used the hub path.
See the [validator's attach checklist](validator.md#not-detected) to capture
the failing state.

## What a pass means {#what-a-pass-means}

For every leg in the matrix, the validator wrote a known PCM, DoP or DSD
stimulus through the production direct-USB driver and checked:

| Field | Meaning |
|---|---|
| `passed_usb` | The exact request negotiated and the driver delivered the stream. |
| `bit_perfect` | The wire payload matched the written bytes, the clock was verified, and no loss counter invalidated the verdict. |
| `clock_verified` | The driver selected and read back a clock for the requested rate. |
| `payload_verified` | The payload audit matched the submitted bytes. |
| `underruns`, `lost_frames`, `short_packets`, `urb_timeouts` | All zero on every leg in the matrix. |
| `close` | The stream and session closed cleanly. |

The report also keeps the negotiated interface, alternate setting, subslot,
valid bits, endpoint, pacing, service interval, frame counts and the payload
SHA-256. Those are what make a row reproducible rather than a claim.

## What it does not mean {#what-it-does-not-mean}

- **No analog output was observed.** The evidence stops at the USB transport as
  the host sees it. A bit-perfect transfer can still meet a muted amplifier, a
  broken output stage or a DAC that ignores the stream.
- **No DoP decoder lock was observed.** A DoP row proves the carrier bytes, not
  that the DAC decoded DSD.
- **No acoustic or listening test was made.** Latency, clicks, pause and seek
  behaviour at the analog output were not judged.
- **Native DSD under the default policy is not covered by the DC04U and SMSL
  rows.** Those two used the opt-in `SOURCE_BACKED` rule.
- **The device revisions are not exhaustive.** A different firmware revision of
  the same VID:PID can behave differently.

## Coverage gaps {#coverage-gaps}

| Area | Status | Where it stands |
|---|---|---|
| PCM exact playback | **Measured** | 119 legs across eight DACs, 44.1–768 kHz, 16/24/32-bit |
| Native DSD exact playback | **Measured on three DACs** | DC04U, SMSL USB AUDIO and AP80 Pro-X; Topping, Notepad-8FX, AYINO and A50 Pro advertised no native alternate |
| DoP carrier | **Measured on four DACs** | DC04U, SMSL USB AUDIO, AP80 Pro-X and Topping D10 Balanced |
| DoP decoder lock | **Not measured** | Needs a DAC display or an independent digital capture |
| Analog output / listening | **Not measured** | No loopback or acoustic measurement in these runs |
| UAC3 / BADD streaming | **Not measured** | No physical UAC3 device in the matrix |
| Implicit feedback | **Not measured** | Every matrix device used explicit feedback or UAC1 adaptive pacing |
| PCM capture and duplex | **Not measured** | Not exercised by these exact playback runs |
| Standard routing controls | **Not measured** | No physical routing transaction in the matrix |
| Android-managed and AAudio outputs | **Not measured** | The matrix uses direct USB only |
| macOS beyond the A50 Pro | **Two exact legs** | One UAC1 device; no high-rate, DSD or UAC2 macOS result |
| Long duration, pause, seek, hot-unplug | **Not measured here** | Separate checks would be needed |

## Reproduce a run {#reproduce}

Download the [Android or macOS validator](validator.md), start a capture with the
amplifier muted, attach one DAC, and save the ZIP. The app runs the exact-format
matrix, the admission probes and the converted-fallback probes, and records the
device, plan, legs, counters and logs. The report format and the acceptance
criteria are in the [validator design](https://github.com/johnneerdael/usbdac/blob/main/docs/design/dac-validator.md).

If a result differs from this page, keep the ZIP and open an issue with the DAC,
phone or Mac, OS version, app version and the leg that failed. A failed or
unrecognized device is useful evidence; a passing run on a new device is what
extends the matrix.
