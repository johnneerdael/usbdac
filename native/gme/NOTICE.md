# Game_Music_Emu source and notices

This isolated build uses the Game_Music_Emu 0.6.5 release source,
commit `9e23d10f9fd2a6a2f33b10912dd8dc7153258995`, from the
[official release](https://github.com/libgme/game-music-emu/releases/tag/0.6.5).
The source archive is supplied externally and verified before staging. Its
three upstream media test files are excluded from the staged distribution.
One anchored private patch initializes four derived NSFE auth arrays before
partial auth parsing; `source-receipt.json` records both exact source hashes.
The other source and notice files are retained with a generated inventory.

The release includes LGPL-2.1-or-later material; see `LICENSE.libgme`. Its
Nuked OPN2 implementation is copyright 2017 Alexey Khokholov (Nuke.YKT),
LGPL-2.1-or-later. The bundled emu2413 code includes copyright 2001–2019
Mitsutaka Okazaki under the MIT terms in `LICENSE.emu2413`. The upstream
GPL-2.0 text is retained in `LICENSE.GPL-2.0`. The authoritative per-file
source headers and the complete staged inventory remain necessary for the
final distribution audit. Modified-library relinking and clean-consumer
repackaging have not yet been demonstrated.
