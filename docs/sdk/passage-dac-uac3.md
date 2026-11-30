# UAC3, BADD and implicit feedback

Most Android USB audio code covers one shape of device: a UAC1 or UAC2 stereo
output with explicit feedback. That is enough for the common consumer dongle.
It is not the whole USB Audio Class.

Three classes of device break that shape. A USB-C headset can describe itself
with a Basic Audio Device Definition (BADD) and no detailed topology. A USB
audio interface can pace playback from its recording stream instead of a
feedback endpoint. A UAC3 device can move its controls into Cluster
Descriptors fetched with a High Capability request and put its units into
power domains. A driver that only walks the familiar descriptor chain does not
see these devices correctly, and often refuses them outright.

usbdac implements all three, and keeps them behind the same `Dac` API as a
plain stereo DAC. This page says what is implemented, what has been exercised,
and how to test a UAC3 path without owning a UAC3 device.

## What is implemented

### Implicit feedback

An asynchronous DAC normally reports its rate on a feedback endpoint. Some
devices, especially interfaces that also record, have no feedback endpoint:
the host is expected to derive playback pacing from the frame counts in the
device's IN stream. This is implicit feedback.

usbdac checks that an IN stream shares the playback clock, wire rate and
service interval before using it. It starts that stream first and turns the
completed packet frame counts into OUT packet sizes. The playback sample path
does not change: the bytes written by the app are still the bytes on the wire.
An otherwise valid asynchronous full-speed UAC1 PCM route can use nominal
pacing by default; broader eligible fallback needs
`allow_unsynchronized_async`. Either fallback is unverified.

The timing path has its own typed failures: `Removed`, `Geometry`,
`FifoOverrun`, `TimingBudgetExhausted`, `TimingUntrusted`, `TimingStale`,
`CadenceMismatch` and `Transport`. Timing that cannot be trusted clears the
bit-perfect verdict rather than being reported as a lock.

This is host-tested. No physical implicit-feedback DAC has been recorded yet.
See [clock and pacing](decisions-clock.md#implicit-feedback).

### UAC3 BADD

A BADD device declares an Audio 3.0 function with interface protocol `0x30`
and a profile in the Interface Association Descriptor, then omits most of the
AudioControl topology to save firmware and enumeration time. The host has to
synthesize the function from the profile.

usbdac reads the profile from `bFunctionSubClass` and validates the interface
inventory before using it:

| Profile | `bFunctionSubClass` | Interfaces expected |
|---|---|---|
| Generic I/O | `0x20` | 2 or 3 |
| Headphone | `0x21` | 2, playback only |
| Speaker | `0x22` | 2, playback only |
| Microphone | `0x23` | 2, capture only |
| Headset | `0x24` | 3, playback and capture |
| Headset Adapter | `0x25` | 3, playback and capture |
| Speakerphone | `0x26` | 3, playback and capture |

It rejects a duplicate streaming direction, a direction that conflicts with
the profile, a non-ADC3 streaming interface, or an interface count that does
not match. BADD's fixed 48 kHz clock has no Clock Source to read, so it keeps
its descriptor proof instead of pretending to have a read-back. Capture and
duplex follow the same profile rules.

The synthetic USB/IP fixture covers BADD playback at 44.1 and 48 kHz, a
profile-derived topology, and D0/D1/D2 power states. A physical BADD device
has not been recorded yet.

### UAC3 beyond BADD

UAC3 is not UAC2 with wider fields. The parts usbdac reads and acts on:

- **Cluster Descriptors.** A Cluster is not in the configuration blob. The
  host asks for it with a High Capability request (`bRequest 6`, recipient
  interface, `wValue` = cluster ID). usbdac validates the six-byte header
  before allocating the body, checks the declared length against a 16 KiB
  ceiling, asks again for the body, and validates it against the same header.
  That two-step check keeps a malformed length from becoming an allocation or
  a short read.
- **32-bit controls.** UAC3 controls are two bits per selector in a 32-bit
  word, not the UAC2 byte layout. The parser keeps the full width and
  distinguishes absent, read-only, read-write and reserved.
- **Topology.** AudioControl header, input and output terminals (including
  clock and connector references), clock source, selector and multiplier,
  feature units, AS interface headers and valid-frequency ranges.
- **Power Domains.** UAC3 puts units into D0, D1 and D2 domains with recovery
  times. usbdac parses the member entities and the D1/D2 recovery times,
  wakes a domain to D0 before a High Capability or clock read, holds a lease
  while the route is in use, verifies the D0 state, and restores what it
  changed. A failed wake or a changed power state is an error, not a guess.
- **Standard UAC3 native DSD.** Eight-byte DSD words in the standard layout,
  alongside the legacy profiles for devices that predate it.
- **BADD and full UAC3 in one engine.** The same session, volume, routing and
  reporting code serves both, so a BADD headset and a full UAC3 interface are
  not separate products.

The synthetic lifecycle fixture covers a powered full-UAC3 route, clock
failure and opt-out cases, capture, duplex and an unreadable original rate.
Those are virtual USB/IP runs, not a physical device.

### The source-backed quirk engine

USB audio devices lie in specific, repeatable ways. Linux keeps a table of
per-device quirks for exactly this. usbdac carries the flags and exact
VID:PID rows from the pinned ALSA table (`sound/usb/quirks.c`, commit
`7cd8495c`, 222 rows), maps the implemented flags onto its own transport, and
keeps the rest as reference.

Two policies decide what applies:

- `VerifiedOnly` (default): only flags that cannot make a working device fail.
  Delays and a skipped UAC1 rate read-back qualify; the stream admitted by the
  latter stays rate-unverified.
- `SourceBacked`: the remaining implemented flags from exact rows, and other
  source-backed rules. This is compatibility work, not hardware verification.

A host can add its own `Quirk` entries through `DacConfig::quirks`. The
built-in table is small and hardware-driven; the ALSA rows are opt-in. See
[source-backed compatibility](source-backed-quirks.md) and
[controls](controls.md#quirks).

## Why the combination is rare

Consumer Android players mostly implement the happy path: UAC1 or UAC2
stereo output, explicit feedback or adaptive pacing, and a fix for one or two
popular dongles. That is a reasonable product decision. It leaves three
failure modes:

1. **A BADD device enumerates and then looks broken.** The descriptors do not
   contain the units a UAC2-style walk expects. A driver that stops at
   `bInterfaceProtocol == 0x30` has nothing to open.
2. **An interface with no feedback endpoint drifts.** Nominal pacing plays,
   but the phone and the device clocks separate. A 200 ppm difference uses up
   a 16 ms cushion in about 80 seconds.
3. **A UAC3 device's controls are invisible.** Clusters and High Capability
   requests are not in the configuration descriptor, and power domains have
   to be awake before the clock can be read.

The usual workaround is to support the devices that customers already own and
refuse the rest. usbdac's bet is that the same engine can serve a DJ
controller, a studio interface, a guitar DSP, a USB-C headset and an
audiophile dongle, and that the evidence can say which of them actually
worked.

## The Apple dongle: cheap, good, and quiet on Android {#apple-dongle}

The Apple USB-C to 3.5 mm Headphone Jack Adapter (`05ac:110a`) is the clearest
example of why this matters. It is inexpensive, it measures well, and it is
widely recommended as a cheap DAC. It is also a UAC3 device with three
configurations:

1. a UAC2 compatibility configuration,
2. a UAC3 BADD configuration, and
3. a full UAC3 configuration.

Two different problems come from that shape.

**Low volume.** The adapter's hardware volume defaults to −20 dB in a range
that reaches 0 dB (a raw range of −15360 to 0 in 1/256 dB units, default
−5120). Windows, macOS, Linux and iOS either raise it or control it directly.
Android's USB audio path does not set the hardware volume of a USB DAC; it uses
whatever level the device reports and applies software volume on top. On the
Apple adapter that leaves roughly a tenth of its maximum output: about 85 mV
from the 1 V US model and about 42 mV from the 0.5 V EU model. This is a
documented Android behavior, not a fault in the adapter, and it is why the
headphone community now tells Android users to stop buying it.

usbdac drives the DAC's own volume control. It lowers the level to at most
−40 dB when the device opens, never raises a channel by accident, reads the
result back, and then exposes the full range to the app. An app can set the
Apple adapter to 0 dB, which is the level other operating systems use, and the
phone's volume keys can be routed to that control. The same control is what
makes the start-up and hand-back behavior safe: the driver knows the level it
found and puts it back on close.

**The wrong UAC3 configuration.** Linux had a bug where it selected the
adapter's BADD configuration even though the full UAC3 configuration was
present. BADD fixes the rate at 48 kHz and has no Clock Source to read, so the
adapter could not play 44.1 kHz. The fix was to prefer the full UAC3
configuration. A driver that treats the first UAC3 configuration as the only
one inherits this class of problem.

usbdac parses the adapter's UAC3 function rather than bailing at protocol
`0x30`, and its Android SDK exposes the advertised configurations so an app
can open the full UAC3 one explicitly before claiming interfaces. The active
configuration is recorded and restored after close. The adapter is not yet in
the measured matrix; the driver has the code path, and the validator is how
that becomes a recorded result.

The frustration is easy to find in public:
[r/headphones: "Stop recommending the Apple dongle to Android"](https://www.reddit.com/r/headphones/comments/1iqllam/stop_recommending_the_apple_dongle_to_android/),
the [Android issue tracker entry for USB DAC hardware volume](https://issuetracker.google.com/issues/242221770),
and the [Linux UAC3 configuration bug](https://bugzilla.kernel.org/show_bug.cgi?id=217501).
The adapter is a good DAC with a bad default on Android. Driving its hardware
volume and reading its full UAC3 function is the fix.

As of 30 November 2026 we could not find another public Android userspace USB
audio driver that implements implicit feedback, BADD profile synthesis, the
UAC3 cluster/HC/power path and a source-backed ALSA quirk table in one
library. Commercial players ship parts of this; their USB paths are not
public, and the public descriptions we found are UAC1/UAC2-centric. That is a
statement about what we could find, not a proof of absence. If you know of a
driver that does more, open an issue and we will correct this page.

## What a pass does and does not prove

| Claim | Status on 30 November 2026 |
|---|---|
| Implicit feedback timing, typed faults and fallback | Implemented; host tests; no physical DAC record |
| BADD profile synthesis and validation | Implemented; synthetic USB/IP fixture; no physical BADD device record |
| UAC3 clusters, HC header validation, 32-bit controls | Implemented; synthetic full-UAC3 fixture |
| UAC3 power domains D0/D1/D2 wake and restore | Implemented; synthetic full-UAC3 fixture |
| UAC3 clock failure and opt-out behavior | Implemented; synthetic full-UAC3 fixture |
| Apple USB-C adapter: full UAC3 configuration and 0 dB hardware volume | Implemented path; not yet in the measured matrix |
| ALSA quirk rows and policies | Implemented; 222 pinned rows; exact-row tests; not a hardware pass |
| PCM/DoP/native DSD delivery on eight DACs | 166 exact-format cases passed USB delivery bit-perfect on physical hardware |

A synthetic fixture proves that the driver submits the right control requests,
parses the replies and handles the state machine. It does not prove that a
particular retail device follows the specification, that Android grants the
interface claim, or that the analog output is correct. Those remain separate
results in the [evidence ledger](evidence.md#hardware-status).

## Test a UAC3 path without a UAC3 device

Physical UAC3 hardware is scarce. Two paths let you exercise the code without
hunting for a USB-C headset.

### The repository's USB/IP fixture

This is the shortest path, and it is what CI runs. It serves a synthetic USB
device over TCP loopback inside a disposable Linux guest and presents it to
the production driver through `vhci_hcd` and usbfs. The guest needs no network
interface and no USB passthrough.

```sh
# Build the guest image, fixture and production probe.
.github/usb-lifecycle/run.sh build

# BADD playback and profile-derived topology.
.github/usb-lifecycle/run.sh run badd

# Powered full-UAC3 routing.
.github/usb-lifecycle/run.sh run full-uac3

# UAC3 clock faults, then the opt-out variants.
.github/usb-lifecycle/run.sh run clock-faults
.github/usb-lifecycle/run.sh run clock-optouts

# Full-UAC3 capture, duplex and an unreadable original rate.
.github/usb-lifecycle/run.sh run capture-uac3
```

The fixture records what reaches the virtual device, so a failure names the
control request or packet rather than only an error code. Read
[the fixture guide](https://github.com/johnneerdael/android-usbdac/blob/main/.github/usb-lifecycle/README.md)
for the kernel requirements and the full mode list.

### A real Linux gadget

A Linux SBC with a USB device controller can present a real UAC3 device to an
Android host. The kernel's `f_uac2` function covers UAC2. UAC3 gadget support
varies by kernel and vendor tree; where `f_uac3` or an equivalent function is
available, ConfigFS can select a BADD profile or a full UAC3 topology. A
Zephyr or Synopsys UAC3 device build is the other route.

Use the gadget to test enumeration, the interface claim, clock selection and
power-domain wake on a real bus. Keep the result separate from a retail-device
result: a gadget you built is still a synthetic device, even when the cable is
real.

## Where to go next

- [Clock and pacing](decisions-clock.md#feedback): explicit and implicit
  feedback in detail, with the failure rules.
- [Source-backed compatibility](source-backed-quirks.md): the ALSA rows and
  what each policy enables.
- [Hardware validation](hardware.md): the physical matrix and its limits.
- [Controls and configuration](controls.md#quirks): `Quirk`, `DacConfig` and
  the policy names.
- [Capability and result ledger](status.md): the generated list of shipped
  boundaries and pending physical prerequisites.
