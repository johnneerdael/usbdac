# Standard playback release inputs

The source-bound `.github/release-profile` selects `driver` or `standard`. It is
recorded in the reservation and propagated through gates, recovery and
publication. The checked-in value is `driver`, preserving the schema 1
standalone payload. Selecting `standard` requires an explicit source change and
a schema 2 payload. A driver receipt cannot satisfy that gate.

Before building the standard package, review and commit
`native/release-closure.json` in the selected release source. Supply the exact
listed bytes in the directory named by `USBDAC_RELEASE_INPUTS`. Paths in that
inventory are relative to this directory. The inventory contains `schema: 1`,
`members`, `external_maven`, `native_libraries`, `qualification`, and `gate_evidence`. Each member has exactly
`pack`, `path`, `sha256`, `size`, `component`, and `role`. Pack is `source` or
`inputs`; paths are unique within each pack. Each member is checked by size and
SHA-256 before inclusion, and the resulting ZIP is checked again member by
member. Unlisted input files are never included. The source pack must include
reviewed corresponding source and license members for every native component,
including FluidSynth relink material, the Musepack r475 archive, and their
patches, recipes, licenses and four-ABI native outputs. The libxaac build uses
its pinned upstream archive and the source pack carries its decoder and common
files individually under `usac/decoder/` and `usac/common/`. The committed
`native/usac/source-files.json` must match both those members and the pinned
archive. Include its license, notice and wrapper recipe. Do not include the excluded SID material
or an unreviewed vgmstream archive.

The standard build stages the following exact inventory members into a fresh
runner-owned directory and supplies it through `usbdac.specialistInputs`.
The FluidSynth and GCEM archives and the patch are carried by the source pack.
The SoundFont, its inventory and notices are carried by the inputs pack.

| Inventory path | Pack, component and role |
| --- | --- |
| `specialist/inputs/fluidsynth-cd8b576.tar.gz` | `source`, `fluidsynth`, `source` |
| `specialist/inputs/gcem-012ae73.zip` | `source`, `gcem`, `source` |
| `specialist/patches/0001-private-scoped-loader.patch` | `source`, `fluidsynth`, `patch` |
| `specialist/inputs/MuseScore_General.sf2` | `inputs`, `sf2`, `asset` |
| `specialist/inventory.json` | `inputs`, `sf2`, `evidence` |
| `specialist/notices/MuseScore_General_License.md`, `specialist/notices/MuseScore_General_Readme.md`, `specialist/notices/MuseScore_General_Changelog.md`, `specialist/notices/MuseScore_General_Sample_Sources.csv`, `specialist/notices/VERSION` | `inputs`, `sf2`, `notice` |

The libxaac source pack also carries the exact selected-commit files
`usac/CMakeLists.txt`, `usac/source-files.json`, `usac/source-receipt.json`,
`usac/exports.map`, `usac/include/usac_session.h`, `usac/src/usac_session.c`,
`usac/src/usac_drc.c`, `usac/src/usac_drc.h`, `usac/src/usac_jni.c`,
`usac/src/usac_drc_frame.c`, `usac/src/usac_drc_frame.h`,
`usac/src/usac_drc_slice.c`, `usac/src/usac_drc_slice.h`,
`usac/patches/framed-drc-v1.patch`, `usac/framed-drc-receipt.json`,
`usac/LICENSE` and `usac/NOTICE`. The following offline compilation example
uses the source pack's root, Android NDK 28.2.13676358 and Android SDK CMake
3.22.1. Set `ANDROID_NDK_HOME` and `USBDAC_CMAKE` to those installations.
Repeat with the remaining Android ABI values. This command is specified for
the release build and has not yet been run against the extracted source pack.

```sh
"$USBDAC_CMAKE" -S usac -B build-usac-arm64 -DCMAKE_TOOLCHAIN_FILE="$ANDROID_NDK_HOME/build/cmake/android.toolchain.cmake" -DANDROID_ABI=arm64-v8a -DANDROID_PLATFORM=android-26 -DANDROID_STL=c++_shared -DCMAKE_BUILD_TYPE=Release -DUSBDAC_XAAC_SOURCE_ROOT="$PWD/usac"
"$USBDAC_CMAKE" --build build-usac-arm64 --target usbdac_usac
```

Both entry points require GNU patch 2.7.6 (`gpatch` is accepted on macOS).
The checkout build uses the pinned upstream archive. Both entry points verify
the pristine selected files, copy them to a fresh build-local tree, apply the
receipted patch without fuzz, and verify the patched files and private shim
before compiling with the receipt's private build definitions. Both entry points check
the decoder/common file set and hashes against `source-files.json` before
configuration. The standalone source build needs the Android NDK and does not
establish installed APK or runtime behavior.

`external_maven` lists `coordinate`, `artifact`, `path`, `sha256`, and `kind` for each
external object. The path must be the canonical `maven/group/path/name/version/filename`
inside the inputs pack and correspond to a declared `external` / `binary` member.
Every artifact checksum must appear in the selected source's committed
`android/gradle/verification-metadata.xml`. Its component coordinates must equal
the committed resolved runtime set in `android/gradle/release-runtime.lockfile`.
Both files must be generated and reviewed with the actual final runtime closure;
they are not present yet. Every coordinate requires the exact `name-version.pom` metadata, and `kind`
identifies metadata or a selected artifact. `resolved_variants` lists the exact
project, configuration, coordinate, artifact filename, hash and variant
attributes selected for the release compile and runtime classpaths. Gradle emits
this report during staging; it must equal the reviewed list, and its selected
artifact identities must equal the artifact entries in the input inventory.
The standard build resolves project dependencies exclusively from the verified
local pack repository with strict dependency verification and reruns the build.
The report is sealed into the release payload. Plugin tool dependencies have
separate Gradle plugin-management provenance and are not covered by this runtime
artifact report.

Each `native_libraries` entry declares `owner` (a published Maven module),
`soname`, `sha256` and `needed` maps keyed by all four Android ABIs,
`build_flags`, `min_sdk`, and `page_alignment`. Staging and payload verification
inspect every `jni/` object in every staged AAR with `llvm-readelf` or `readelf`.
They require exact library membership and SHA-256, unique installed names,
matching ELF architecture, SONAME and `DT_NEEDED`, LOAD offset-to-address
congruence, and LOAD alignment. `page_alignment` is a four-ABI map, with at
least 16 KiB for arm64 and x86_64 and at least 4 KiB for armeabi-v7a and x86.
The GNU_RELRO region must end on the required page boundary and fit inside the
same writable LOAD file and memory mapping. The minimum SDK and build flags are
recorded declarations; source build receipts must substantiate them. The final
APK's ZIP/native alignment is a separate mandatory evidence category, as are
merged resources and JNI registrations. This packer does not run final APK
alignment verification.

Qualification is keyed by component and each record has status `qualified` and
an `evidence` list naming corresponding declared evidence members. The precise
component and role vocabulary and pinned SoundFont identities are defined in
`.github/scripts/standard_release.py`. The SoundFont inventory and five notice
and version files are mandatory. `gate_evidence` must name declared evidence
members for each required gate; the packer verifies the identities of these
evidence files, not the technical conclusions within them. A member hash does
not establish source clearance or a passing playback gate.

The build stages Maven first, then assembles packs and creates the runtime lock
from the staged hashes. The Rust player crate is made in a private clean Git
snapshot with that lock embedded. The lock contains no crate or outer manifest
hash. Standard staging and verification compare the embedded lock, exact outer
payload files, pack hashes and every pack member. The offline inputs and their
reviewed inventory remain unavailable in the hosted workflow until a durable,
authorized source for them is configured; a private local stage is not copied
wholesale or implicitly published.

The selected-source sample and Android validator remain required for driver as
well as standard releases. Their current sources require the FFmpeg and libxaac
archives and Musepack decoder source; the validator also requires the WavPack and OpenMPT
archives and its source-bound corpora. The workflow installs pinned CMake 3.22.1
and checks these prerequisites; it does not substitute an older validator or
skip its receipt. Missing selected-source files block the relevant job.
