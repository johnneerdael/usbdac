# SID isolated source closure for review

The build input is `upstream/libsidplayfp-3.1.2-no-mus.tar.gz` (SHA-256 `337232064cfc098309237008eb16f583276d741bfc32bdc4d4f09409a8b042ff`). It is an adaptation of upstream libsidplayfp 3.1.2 commit `b1e8f1deedf41d343123319237c0d008d72cbea7`; it does not contain MUS.cpp, MUS.h, the two Sidplayer assemblers/initializers, TestMUS.cpp, or exSID/USBSID source directories. The memory loader accepts PSID/RSID parsing only; the filename loader retains its PSID, P00 and PRG paths. The bridge does not use filename loading and rejects MUS flags. This archive retains the upstream PSID driver, parser, ROM-bank logic, SIDLite and hashlib. The no-ROM profile is experimental and caller-attested; it is not a standard-registry capability.

`player-source-manifest.json` partitions the publisher archive's members and records hashes, reasons, notice candidates, generated payloads, the adapted tree digest, normalized tar hash, and tool versions. `source-receipt.json` retains original-release provenance and identifies the product input. All raw inventory entries, including excluded-file hashes and names, are provenance only; they do not place excluded bytes into the product source. The source archive and retained notices need legal review and clean-consumer rebuilding before distribution. No claim of byte-for-byte reproducible binaries or completed per-file licensing audit is made.

The original project PSID driver's text initializer is 1,740 bytes, SHA-256 `e3e9c53867a2af69ad0654aafe50a2a006fb77a98470598e6b1142f2acc088c7`. Its decoded o65 payload is 290 bytes, SHA-256 `0bfdb609af2686bc63c4a8d9fed8ac198c0984524b81a637d4afb49c40fd0c24`. The retained upstream `.a65.bin` recipe uses `xa -R -G`, `od -v -An -tx1` and the conversion in Makefile.am. The precise assembler/converter toolchain and independent regeneration remain release gates.

The sanitizer uses the exact private publisher archive and verifies its SHA-256 before transformations. It requires Autoconf/autoreconf 2.73, Automake/aclocal 1.18.1 and GNU Libtoolize 2.6.2. It rejects duplicate/non-normalized/traversal paths and links, removes by recorded paths and hash-pinned line spans, regenerates Autotools source, and produces a path-sorted tar with fixed ownership, mode and time and a gzip header with fixed time. The distributable sanitized archive itself is the build input; an end user can build it without the raw publisher archive. To reproduce the sanitization where the private original is available:

```
python3 native/sid/tools/sanitize-player.py PRIVATE_RELEASE.tar.gz sanitized.tar.gz manifest.json
```

After source review, the planned Android checkpoint from `android/` is:

```
./gradlew :usbdac-formats-specialist-sid:testDebugUnitTest :usbdac-formats-specialist-sid:assembleRelease :usbdac-formats-specialist-sid:assembleDebugAndroidTest
```

The module must first be included by the director in settings. The native host goal targets require separately built static player and resid archives and matching staged headers, supplied as `USBDAC_SID_PLAYER_ARCHIVE`, `USBDAC_SID_RESID_ARCHIVE`, and `USBDAC_SID_INCLUDE_DIR` CMake cache entries. Configure with `USBDAC_SID_BUILD_GOAL_TESTS=ON`, build `sid_memory_case` and `sid_units_test`, and run the resulting CTest suite. This is a planned checkpoint, not a passing result.

The build script verifies both input archive hashes, clears inherited crypto variables and compiler/link flags, confines pkg-config to the staged resid metadata, requires reSIDfp, rejects configured hardware/crypto, records per-ABI config/build logs and archive symbols, and rejects named forbidden symbols/flags. The CMake wrapper requests a link map. Inspect all translation units and archive members, the resulting link map and ELF imports/exports/NEEDED/16 KiB alignment, and compare the privately retained excluded Sidplayer payloads and distinctive ranges against candidates before release. These are planned checks; they have not been run in this source-only batch.
