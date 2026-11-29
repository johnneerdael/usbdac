# Grounding references

The sources that ALSA parity, spec-conformance and Passage Profiles EQ reviews
cite. Reports name a file here and a line number, so a reader can check the
claim against the same bytes the review read.

| Directory | What | In git? |
|---|---|---|
| [`linux/`](linux/README.md) | Linux mainline `sound/usb` and the USB audio headers at a pinned commit | Yes (GPL-2.0, see `linux/COPYING`) |
| [`usb-if/`](usb-if/README.md) | USB-IF Audio Device Class 1.0, 2.0 and 3.0 (with BADD) specifications as text | Manifest and fetch script only |
| [`dsp/`](dsp/README.md) | RBJ Audio EQ Cookbook, AutoEq, Equalizer APO and PipeWire parametric-EQ sources at pinned commits, for Passage Profiles | Yes (each keeps its licence, see `dsp/README.md`) |

None of this is compiled into usbdac. The Linux and Equalizer APO files keep
their GPL-2.0 licence, and the other DSP sources their own; they are reference
material and do not change the MIT licence of the crates.

## Citing

- Linux: `references/linux/sound/usb/endpoint.c:1234` at the commit in
  [`linux/README.md`](linux/README.md). A function name next to the line keeps
  the citation useful after a refresh.
- USB-IF: `references/usb-if/text/uac2_audio20.txt:2345` plus the section
  number, for example "UAC 2.0 §5.2.5.1.1". Section numbers stay valid even
  if the text is regenerated with another `pdftotext`.

No RFCs apply to USB audio class devices; the normative sources are USB 2.0 and
the USB-IF audio class documents above.
