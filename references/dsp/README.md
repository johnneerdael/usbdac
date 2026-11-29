# DSP references for Passage Profiles

The sources the Passage Profiles EQ is checked against: how a parametric EQ
file is read, and how each filter is designed. The commits are in
[`pins.json`](pins.json); `python3 references/dsp/refresh.py` downloads the same
files again.

| Directory | What | Licence |
|---|---|---|
| `rbj/` | Robert Bristow-Johnson's Audio EQ Cookbook, the W3C copy | CC BY 4.0 (`rbj/LICENSE.md`) |
| `autoeq/` | AutoEq's `peq.py` (the equations every catalogue profile was fitted with), `constants.py` and `frequency_response.py` (how `ParametricEQ.txt` is written) | MIT (`autoeq/LICENSE`) |
| `equalizer-apo/` | Equalizer APO's configuration line loop, preamp and biquad filter factories and `BiQuad` | GPL-2.0 (`equalizer-apo/License.txt`) |
| `pipewire/` | PipeWire's `biquad.c` (from Chromium/WebKit's WebAudio), and `plugin_builtin.c` with the `param_eq` file loader | `biquad.c`: BSD-style, per its header; the rest MIT (`pipewire/COPYING`) |

None of this is compiled into usbdac. The test harness in
`crates/usbdac-profiles/scripts/reference/` compiles the Equalizer APO and
PipeWire files on a developer machine to produce
`crates/usbdac-profiles/tests/fixtures/reference_vectors.json`; the shipped
crates do not link them, and their licences do not change the MIT licence of the
crates.

## What each reference decides

| Question | Reference |
|---|---|
| Coefficient formulas | RBJ cookbook, as Equalizer APO's `BiQuad.cpp` implements them |
| How a `ParametricEQ.txt` line is read | Equalizer APO `BiQuadFilterFactory.cpp`, `PreampFilterFactory.cpp`, `FilterEngine.cpp` |
| `LS`/`HS` corner frequency | Equalizer APO `BiQuadFilter.cpp` `initialize` |
| Shelf and peak equations of the catalogue | AutoEq `peq.py` |
| Filters at or above Nyquist | PipeWire `biquad.c` |

## Citing

`references/dsp/equalizer-apo/filters/BiQuadFilterFactory.cpp:150` at the commit
in `pins.json`. Name the function too (`createFilter`), so the citation survives
a refresh.
