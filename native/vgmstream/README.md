# vgmstream 5D: source inventory only

`session.c` and `host_io.c` implement a private, narrow source-set control
with retained host capabilities and independently held stream leases. The
authored probes cover BRSTM, FSB2, BCSTM PCM16LE, BFSTM PCM16 in both byte
orders, WEM RIFF/RIFX PCM16 and clear ADX encoding 2/3. The expanded source
batch and its expectations have not yet been built or executed. A zero-frame
nonterminal decoder result is checked by an inline state oracle rather than
induced by the streams. Engine calls are serialized; cancellation uses a
separately retained source-set handle, and the caller must synchronize output
commit with the session generation. This directory neither registers a
decoder nor defines a distributable closure.

The direct sibling lease control is not a decoder test for a format requiring
a companion. HCA remains unqualified: upstream `src/coding/libs/clhca.c`
records decompilation and re-research origins and delay/padding TODOs; source
lineage, licensing and arithmetic validation remain open. External codecs,
Nintendo Opus binding, DSP region precision, FSB5 PCM24/32, genuine required
companions, Android and negotiated USB PCM remain on the full 5D ledger.

`inventory.py` inventories the director-pinned archive without extracting it.
It verifies the archive SHA-256 before examining members, rejects unsafe and
duplicate names and non-regular members, and records a sorted per-file hash
and provisional category. Categories are not approvals. Windows binaries and
out-of-scope assets are excluded, and the distributable closure stays empty.
Run it only against the retained private archive; keep its generated output
outside the repository until reviewed.

`prepare_source.py` creates a private source tree and applies two local build
patches: a fatal offline dependency stub and a deterministic version header.
The CMake wrapper checks that tree against a freshly prepared copy of the
hash-pinned archive at configure time. All optional codecs and product targets
are forced off. The wrapper and prepared sources are for private host controls
only; neither establishes feature support or redistribution approval.

The upstream static target globs broad parser and codec directories. Review
every actual compiled source and its notices, including in-tree codecs, before
defining a retained distributable closure. The upstream API and build sources
also require review for embedded key paths and filesystem access. A pinned
archive hash establishes byte identity, not independent signature verification,
licence clearance or security approval. The private receipt reports GitHub's
commit verification but no independent signature verification.

The eventual complete 5D scope remains the full approved matrix in
`docs/design/media3-specialist-engines-lld.md`, including companions, loops,
subsongs, both output routes and default distribution. The Nintendo BFSTM Opus
binding, approximate DSP region starts and FSB5 PCM24/32 remain open findings.
The core-only control cannot establish those features or the external codec
closure. Encrypted streams and game keys remain out of scope.
