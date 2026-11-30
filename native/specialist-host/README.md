# FluidSynth SF2 host proof

This isolated work targets the unchanged MuseScore_General.sf2 publisher asset and pinned FluidSynth 2.6.3 plus GCEM 1.18. The SoundFont and source archives remain external to Git. The full publisher notices and upstream library licenses are retained in `notices/`; the exact archive and asset identities are checked before use. Generated analytical SMF0 controls are CC0-1.0. The FluidSynth and GCEM archives are GitHub-generated source archives; signature authenticity is not claimed.

The scoped macOS arm64 host checkpoint passed using preserved stock and private controls; its combined receipt and original asset are retained outside Git at `/Users/jneerdael/.codex/artifacts/android-usbdac/fluid-5a-host-20261128/`. The scoped opt-in patch removes FluidSynth's automatic pathname loader and pathname sample-cache stat only for the private host build. A stock-source build remains the negative control. The host retains a verified open FD and installs a single callback loader; the test-only Darwin interposer counts actual watched pathname calls. The host is a software render proof, not Android, a default installed bank, SF3, a physical device route, an independent timbre oracle, or LGPL relink acceptance.

The MIDI parser accepts bounded single-track PPQN SMF0 only. It computes exact rational deadlines, rounds upward to an integer source frame, then delivers at the next measured engine quantum. It reports that quantization, finite score/tail frames and capped versus natural release; it does not claim sample-exact audible timing at original score deadlines. Unsupported SMF1/2, SMPTE, SysEx and unsupported timing metadata are refused.

The checkpoint takes four explicit inputs: a fresh external scratch path, verified source-archive directory, the unchanged publisher SF2, and the notice directory. For the approved staged inputs:

```sh
bash native/specialist-host/tools/build_checkpoint.sh /tmp/usbdac-specialist-checkpoint-01 /private/tmp/usbdac-specialist-source-20261128 /private/tmp/usbdac-specialists-sf2-design-20261128/MuseScore_General.sf2 "$PWD/native/specialist-host/notices"
```

Do not install or download dependencies during this offline checkpoint. It builds only `specialist_case` and the named SMF parser probe, never FluidSynth's CLI or any device driver. Scratch logs and `source-receipt.json` record actual source/config/target/link and case identities. Complete Android integration, ordinary all-file MIDI support, compressed SF3, downstream routing, physical sound and modified-library relinking remain separate gates.
