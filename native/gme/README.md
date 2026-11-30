# Isolated GME session

This is a standalone, JNI-neutral proof for the approved 5B first profile. It
accepts a bounded caller-owned positional source and copies it into memory. The
admission covers the explicitly checked VGM 1.50 SN76489 command subset,
optionally in one CRC-checked gzip member, plus bounded unbanked NTSC APU
NSF1 and NSFE profiles. An NSFE embedded playlist is exposed as logical choices
with an immutable mapping to physical programs; duplicate physical mappings
remain separate logical choices. Compressed NSF/NSFE is not admitted. Other
GME families are built but remain unqualified. Source presence is not an
acceptance, Player, hardware or release claim.

The engine emits interleaved signed 16-bit stereo at 48 kHz. The caller chooses
an explicit finite frame interval; end is `policy_interval_end`, not verified
natural end. A borrowed render view remains owned by the session until consumed
or invalidated. Zero and partial consume preserve the pending block. Seek
recreates the same engine and discards ordinary rendered frames under a bounded
deadline; it does not use GME's approximate skip API. One worker serializes all
operations except atomic cancellation, and close follows worker retirement.

The source and decoded image are each limited to 64 MiB; the wrapper can hold
both while inflating, plus GME's own source copy and engine allocations. Those
caps do not bound all third-party allocations or a single GME call. Neither a
single-call preemption guarantee nor measured target memory/latency is claimed.
Metadata strings are copied with 16 KiB individual limits. The current VGM
profile rejects GD3 metadata; the NSF/NSFE profile retains bounded source
metadata and does not accept external playlists or ROMs. Engine metadata for
each logical program is checked against the source map before publication.
The wrapper reads back the equalizer and autoload-limit settings. Accuracy,
tempo, stereo depth, echo and silence policy are explicit requested settings;
their void setters do not by themselves prove a measurable effect. The named
probe checks actual nonzero activity, panning and an independent frequency
window, not a complete effect or chip-fidelity qualification.

The [official 0.6.5 release](https://github.com/libgme/game-music-emu/releases/tag/0.6.5)
archive must be provided externally using `USBDAC_GME_ARCHIVE` or
`-Pusbdac.gmeArchive`. Its SHA-256 is checked before staging. The source
inventory records an anchored private NSFE auth-initialization patch with the
original and patched file hashes. Android uses a patch-revision-specific build
directory and retains the stable install output. CMake configuration and the
selected source list are written into the owned build directory. See `NOTICE.md` for licenses and outstanding relinking
and distribution work. No source archive, external media or generated fixture
is committed in this directory.

Host source checkpoint after review, using a fresh owned directory:

```sh
cmake -S native/gme -B /tmp/usbdac-gme-host -DUSBDAC_GME_ARCHIVE=/absolute/path/libgme-0.6.5-src.tar.gz -DUSBDAC_GME_BUILD_GOAL_TESTS=ON -DCMAKE_BUILD_TYPE=Release
cmake --build /tmp/usbdac-gme-host --target gme_memory_case gme_units_test
ctest --test-dir /tmp/usbdac-gme-host --output-on-failure
```

Android builds use the SDK CMake 3.22.1, NDK 28.2.13676358, API 26 and the
four default ABIs through the isolated module. A successful build or these
in-memory probes do not establish the remaining engine-family, chip, relinking,
Player, Validator, physical-output or final distribution gates.
