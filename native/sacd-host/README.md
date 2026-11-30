# SACD host backport draft

This directory is an unbuilt, unvalidated isolated host draft. The registration
and custom AVIO adapter are staged for a private FFmpeg build; nothing here is
available to Android. No audio, decoder, packet, or seek acceptance has run.

`upstream/sacddec.c` is the unmodified LGPL-2.1-or-later candidate from
FFmpeg commit `b34f7f33f3ff4f1794cdacc9edaecc7979a3ca16`, also identical
to introduction `7791b7562bf4f5fd6893300a65e027998ecb8207`. Both commits
are unsigned; the candidate SHA-256 is
`ee7bf6a60acf97206fe30d12063d6e77e599a66252bac9697f190bdd36538fdf`.
This file is retained separately for a future pristine registration baseline;
its fixed-offset failure has not been executed here.

`src/` contains bounded section, per-program track, access-list, source lease,
geometry and custom AVIO helpers. `backport/sacddec.c` is the separate adapted
candidate; `tools/register.py` registers exactly one version in a private tree.
`tests/generate_fixtures.py` generates authored controls and independent
chronological-bit reference bytes in external scratch. `tools/build_checkpoint.sh`
checks the signed FFmpeg 9.1 archive and candidate hashes, builds pristine and
adapted trees, runs CTest and emits a receipt even on failure. The retained
CC0 asset stays outside the repository. None of this has been run yet.
The Access List section is 32 sectors in the documented shape; the number of
used entry bytes is independently bounded. Header bytes 128–143 are reserved.
The TOC frame-format field is advisory, so future packet admission must reject
unsupported or contradictory coding rather than infer packet coding from it.

This is not a qualification of source bits, compressed DST, speaker placement,
physical media, Android, transport or any output route. The authored raw and
complete uncoded DST positives, short-frame refusal, indexed audio seek and
retained CC0 same-lineage checks remain pending execution. Even a passing CC0
hash comparison does not establish independent original compressed input bits.
