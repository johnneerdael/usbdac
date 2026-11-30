# Playback MVP freeze and restart handoff — 29 November 2026

Restart date: **2026-12-06**. Workspace: **/Users/jneerdael/Scripts/android-usbdac**. This handoff is documentation for the user-approved bounded MVP; the full playback goal remains **paused**. Do not resume feature implementation without the user's explicit resumption. Root owns final review and appending the bounded MVP build/artifact results below.

## Agreed MVP boundary

- ARM64 Android **developer preview**, assembled from the existing optional Standard aggregate with all four format groups packaged: essential, archive/audiophile, extended/legacy/surround and specialist. Packaging an engine/group is not a qualified profile or full-family claim.
- Standalone USB driver remains optional/independent; no required driver API/default change. Project-owned code is GPL-3.0-only; retain component-specific licenses, notices and corresponding/relink source obligations.
- IEC stays installed-but-default-off with empty implicit authorization. No fallback, missing setting or preview packaging may enable it.
- DRM is not blanket rejected. Use normal platform source/CDM/MediaCodec authority; actual readable decoded PCM may use the admitted selected output. Secure/unreadable/unavailable paths retain normal permitted Android playback and truthful failure reasons. The new configured design uses platform security by default; preview legacy API defaults remain unchanged, so choose the documented platform-security route explicitly when using the legacy DRM API. Forced USB remains distinct from preferred USB.
- Current Android runtime advertises through **1.5**. Configured **1.6 stays false/unadvertised** until its connected route/control/report/retirement gates pass. **1.7 source/resource/queue parity is unfinished and unadvertised**. Reserved code/constants are not a public capability.
- This preview does not claim all profiles, byte-perfect Android/HDMI, receiver Atmos rendering, four-ABI release readiness or broad Kotlin/Rust feature parity. No physical DAC/TV/receiver/Atmos qualification or Milkbeat integration is assigned here.


Legacy preview entry points reported by the PCM owner: `attach_standard`1.2 → `create_standard_android` → wait for BUILT → `set_typed_source`/prepare/play. `create_standard_selected_usb` is **forced** direct USB with already granted permission and has no automatic Android fallback. DRM1.5 uses `attach_platform_drm`/`create_standard_platform_drm`; ApplicationHost requires a fresh RustPlatformDrmHost binding. These current paths must not be described as the unadvertised configured FollowPcm/queue/resource1.6/1.7 feature set. Recover exact current source/capability restrictions before consumer documentation.

Older proposal/baseline statements about mono/stereo-only sinks, early three-profile GME support or blanket protected-direct rejection are historical. Preserve the complete family requirements but use the later approved ownership/FollowPcm/actual-readable-platform-PCM designs and current source for implementation decisions; never use a stale restriction to erase the user's retained goal.

## Preserve the exact work before restarting

At the MVP freeze, the checkout was a large, intentionally **uncommitted dirty worktree**, with modified tracked files and substantial untracked modules/native sources/designs. HEAD observed for this handoff: `dd878615b4a69d0c7348dc2e6fd55eca8b9d5a4b`; it is a baseline, not a commit containing the current Player work. **Do not reset, clean, discard, overwrite or silently rebuild from HEAD alone.** Preserve tracked diffs and all untracked source/assets/manifests together; a patch of tracked files alone is incomplete. Root's final capture/artifact receipt must identify the frozen source snapshot and hashes before anyone calls it reproducible.

Source-only LLD turns and pre-freeze full-feature work did not run a new full verification loop. Following today's explicit MVP freeze, root may run the bounded MVP build/checks already authorized and record them; this does not resume the paused full feature goal. Existing passing evidence can be reused only for its actual source/input/ABI and while unchanged. No hardware checks are authorized. Do not alter validation runners/fixtures/observers/frameworks without named approval; mandatory existing verification gates remain.

## SCM checkpoint after the MVP freeze

The preserved MVP source was committed as `27f477b77a2e3edee93dab376f13e37b2ef9198e` on `feature/standard-playback-mvp` and opened as draft PR37. The archive/source-tree receipt records that original precommit freeze and remains unchanged. Generated build/CMake/Cargo output and local preview binaries are excluded from Git.

The user subsequently authorized rebasing this feature branch onto release **0.2.2**, `ac99873cb971c70ea8387626c3b1d00650883051`, explicitly preserving its AutoEQ functionality. The rebase has resolved the earlier 43 conflict paths. Current source now includes the newer driver, profiles engine and release guards; it differs materially from the historical 0.1.16 preview archive. The old ZIP and its smoke results remain historical evidence only. See the rebase checkpoint below for current verification and limitations. The full feature goal remains paused.

## 0.2.2 rebase and AutoEQ checkpoint

The minimal approved composition design is `/Users/jneerdael/Scripts/android-usbdac/docs/design/media3-autoeq-rebase-integration-lld.md`. The upstream profiles crate/JNI and public manual `PassageProfiles.wrap` API are retained. Kotlin Player adds explicit `UsbDacPlayer.Builder.setPcmProfile(PlayerPcmProfileBinding(profile))` for its SDK-selected PCM chain. Absent or initially disabled profiles leave the output unwrapped; existing driver-only clients retain their backend and manual composition.

Enabled profiles use the real upstream processor at `selected.format`, before the lower output conversion chain. Processed partial-write suffixes are retained and retried without filtering twice. Processing ingestion is separate from physical output acceptance. Profile updates retain the upstream warmup/crossfade semantics. Profiles do not process encoded, DoP or native DSD transport bytes. Existing mono/stereo profile limits still apply.

Advanced per-origin continuity across an enabled profile remains unavailable; it must not be advertised or bypassed to fabricate a physical acceptance receipt. The new Kotlin Player binding is not yet a Rust Player profile-control API, so full Kotlin/Rust parity remains backlog. No new global/default EQ, headphone auto-selection, UI, configured1.6/1.7 promotion or release publication is included.

Current rebase verification logs: `/Users/jneerdael/.codex/artifacts/android-usbdac/rebase-v022-20261129/`. The coordinated ARM64 Standard aggregate/runtime release builds and example debug assembly passed. SDK and Media3 unit suites passed, including profile partial-write/disabled-bypass cases and preserved standalone converter/sink behavior. The actual rebuilt host JNI library ran both `ProfilesHostJniTest` cases without skips, covering catalogue/processor calls, Equalizer APO import and crossfade handover. The historical emulator result above is not reused as acceptance for this newer source.

At source checkpoint `588dfdd5082793a0093d9b83a40a34fab8c481fd`, `cargo test --locked --workspace` passed, including profile DSP nonzero-signal EQ, clipping, crossfade and click tests. Rust formatting, release-script unit tests, four isolated release CLI help invocations and the release-adapter pin check passed. Android-target `cargo check --locked -p usbdac-player --target aarch64-linux-android` also passed. These are source/build checks, not device qualification.

`cargo clippy --workspace --all-targets --locked -- -D warnings` failed first on host-unused Android Player `wire` variables (`model.rs` lines171/280) and `kind` (line334). These exist in the pre-rebase MVP as well; the check stopped before classifying later warning debt. The strict gate remains red and was not disabled. Preserve `clippy.log` and resolve warning debt as part of resumed merge-readiness work.

The Player-core suite remains red on 15 source-admission/IEC/layout cases. Several older tests construct `AdmittedSampleStream` without the now-required `SourceStreamAdmissionIssuer`; four IEC tests also assume clear samples can always certify an encoded prefix. Media3 1.11 removed the old decode-only sample flag, and the current source conservatively withholds certification where the boundary cannot be proven. These tests and their failure logs are retained; neither source authority nor IEC assertions were relaxed to manufacture a pass. Repair the test bindings and implement/review the actual decode-only boundary proof in the resumed connected source batch. Actual platform DRM admission remains distinct; this is not a blanket protected-stream rejection.

Portable hosted Android builds still require durable provision of the verified specialist input stages currently supplied by local properties. Local ARM64 build success does not close that release/CI input task. Normal PR CI remains a merge gate; the PR stays draft while known Player checks and full closure are incomplete. No new device, emulator, DAC or receiver acceptance is included in this rebase.

## Scoped CI repair after the rebase

The user requested repair of failing PR37 CI. This authorizes the CI fixes below while the full feature goal remains paused. Rust target scoping and shared compilation of the existing Android contract test sources remove host lint failures without broad lint suppression; original assertions are retained. The CI-pinned Rust1.91.1 formatter, strict workspace Clippy, workspace tests, Android workspace cross-check and descriptor checks passed locally. The existing evidence generator refreshed only the source-annotation inventory in `/Users/jneerdael/Scripts/android-usbdac/docs/sdk/status.md`; capability claims and the results ledger are unchanged.

The Android job failed because the Standard sample required external specialist inputs that only the earlier local command supplied. Build-only provisioning now downloads the exact pinned FluidSynth/GCEM/GME/vgmstream source archives and publisher SF2, checks size/SHA-256, copies the unchanged committed product inventory/patch/notices and uses the existing vgmstream preparation/verifier. Gradle receives explicit build environment paths, with no application runtime downloads. All four format groups, four ABI defaults, canaries and existing CI gates remain. Driver-only historical selected sources do not require the Standard stage. The prerequisite checker also verifies WavPack/OpenMPT archives for Standard builds.

A fresh empty-cache acquisition downloaded all five pinned inputs over verified HTTPS and passed stage preparation plus the updated prerequisite checker; local logs are `/tmp/usbdac-ci-fresh-stage-20261129.log` and `/tmp/usbdac-ci-fresh-verifier-20261129.log`. Release-script tests passed from both required working directories, and the real upstream0.2.2 commit still matches its historical reviewed adapter. Hosted CI must verify the pushed head.

The new provisioner joins the release implementation hash pin. Historical pin layouts remain usable only for source commits proven to lack the helper, with the oldest layout still driver-only. This build stage does not satisfy or bypass the separate formal Standard release input/closure gates. No native source archive, font bytes, validation fixture or runner was replaced. The earlier Player-core source-admission/IEC failures remain retained backlog; their separate suite was not removed or changed to green the hosted build.

## Current merge and CI checkpoint — 30 November 2026

The feature branch now integrates `origin/main` **2fcba99bde5a6588d9a6fb08cdc3976497117540**, including release **0.2.5**, the newer device-health/recovery APIs and Validator Profiles checks. This supersedes the earlier source-version statements above; the historical MVP ZIP remains unchanged. The four conflict files were reconciled by retaining both constrained-layout and device-probe exports, all reviewed release-adapter histories, Player/Profiles lockfile coverage and the regenerated status inventory. All workspace/worker versions are aligned at0.2.5. Existing driver APIs and optional/default-off profile and IEC behavior remain.

CI run137 (`46318308939`) passed every job except Android, where 32-bit ARM libxaac failed to link: Thumb C code calls `ixheaacd_cos_sin_mod`, whose ARM assembly label was `STT_NOTYPE`. The private patch now adds only `.type ixheaacd_cos_sin_mod, %function`, with exact pristine/postimage and patch SHA-256 entries retained in the existing receipt. Decoder instructions, source archives, SIMD groups and validation fixtures are unchanged. NDK28.2/CMake3.22.1 successfully linked the affected `armeabi-v7a` decoder/session/JNI target locally; `llvm-readelf` confirms ARM mapping and `FUNC GLOBAL`. Log: `/tmp/usbdac-xaac-armv7-link-20261130.log`. An initial broad Gradle dependency build was stopped before compilation; the focused standalone USAC target supplied the link evidence.

The merged Rust1.91.1 formatter, strict workspace Clippy, workspace tests, Android workspace check, capability/evidence and descriptor checks passed. Logs: `/Users/jneerdael/.codex/artifacts/android-usbdac/merge-v025-20261130/`. Release-script tests passed in both required working directories, the release pin matches, upstream0.2.5 still matches its historical reviewed pin, and guide snippet checks pass. Hosted all-ABI CI on the pushed merge remains the final acceptance gate for this repair. No physical-device qualification or unfinished Player feature work was added.

## Immediate restart order on 6 December

1. Read this handoff and root's final appended results, inspect current git status/source snapshot and confirm the full goal has been resumed before implementation. Preserve newer user changes and the exact preview artifacts.
2. Recover the latest coherent source batch and its actual build blockers; do not treat an old passing host check/package command as Android acceptance. Reuse the recorded MVP ARM64 build if its source/input hashes still match.
3. Close the shared ownership seams first: configured adaptive stage/cleanup and exact sink; protected copied-tail/session refs; initial Android SINK_FRONT; original-control finalization race; per-origin/trim/converter/physical retirement and seek/format boundaries. Coordinate existing PCM/configured/E-AC-3 owners before changing shared router/sink files.
4. Review/approve or revise the proposed HLS playlist-selection lifetime LLD, then connect/verify source-proof lifetime and streaming compaction before finishing TS/raw/MKV presentation coverage. No FIFO/time-based proof eviction or permanent 128-reload cutoff.
5. Complete source-options/catalog/resource/SoundFont and queue 1.7 through the same Kotlin owner and Rust runtime; preserve the approved 1.6 report/security/default boundaries. Then finish the remaining format/profile rows below without shrinking the full goal to defaults/essentials.
6. Finish one connected implementation batch before grouped static/unit/build verification. Only then use the planned software acceptance scope. Release/all-ABI closure remains library work. Physical hardware qualification and Milkbeat integration are outside this handoff's assigned library work; neither is an additional library implementation task here.

## Ownership/API backlog — all retained

- [ ] **Configured adaptive selected-digital PCM:** staged exact leg/token/ticket/query sink and renderer-factory split were edited, not qualified. Finish actual asynchronous abandonment/constructor/enable cleanup, exact future binding/active-slot commit, independent source/output deadlines and truthful PENDING/WAITING/RETIRING/UNRESOLVED reporting. Preserve stock-first E-AC-3/USAC source/replay and original prefix return exactly once. Nonempty cached clear prefix at a late protected boundary remains incomplete; never flush it into a synthetic success or substitute global Android/native sink.
- [ ] **Protected owned output:** connect actual DRM session/reference retention and rights/security authority for copied/held decoded tails through queue, trim, converter and source changes. Latest HTTP/session observations are not a replacement for the exact held binding. Revoke new writes on rights changes while retaining/cancelling old obligations under actual ownership; preserve live platform permission independently from source history eviction.
- [ ] **Android continuity entry:** initial Android and selected-digital SINK_FRONT integration remains incomplete. Use the same core-owned endpoint/provider/accepted receipts, not a second track or default float processor bottleneck. Preserve readable integer32/packed24/float/named layouts and original precision reporting.
- [ ] **Source options 1.7:** only an unconnected internal option-catalog primitive is present. Connect pair-keyed immutable records, atomic install/results/reclamation, duplicate URI/mediaId per-entry binding, exact SourceResourceHost JNI read/validate/cancel/close and WouldBlock/EOF semantics, actual grant/ref/tombstone cleanup, SID/WavPack/source sets and SoundFont override. Native `sf2_borrowed.c` still has its bundled-size seam; verified grant mode must not be a deleted guard. Preserve bundled default and fixed supported engine settings.
- [ ] **Queue parity 1.7:** Rust still lacks the complete applicable queue API. Wire set/insert/replace/remove/move/clear, indexed start/seek/default/next/previous, repeat/shuffle, snapshots/pages/results through the single Kotlin facade/restart ledger. Include legacy single-source and direct Kotlin/MediaSession changes. Transform each actual insertion once; internal restart reuses already-transformed entries. Distinguish source ID, options revision, queue-entry identity and playback occurrence.
- [ ] **Original hardware finalization race:** owner-scoped original capture, replacement restore/readback and host-retirement source are present, including legacy protected/DSD pre-open scopes. A known race remains when intent changes during native multi-control restoration: after-check detects it but cannot undo stale writes already issued. Fix the transaction/fence/cancellation semantics before claiming retained intent/original restoration complete. KEEP is KEPT/not requested, never falsely restored.
- [ ] **PCM lifecycle:** origin ownership, converter process/pump/frontier/dependency source exists; finish actual trim/padding attribution, finite seek interval, general gapless/end/seek terminal mapping, format transitions and source-to-output epochs. Frame acceptance and presentation remain distinct. No periodic drain-to-release pins, dropped unaccepted frames or resampled source-cut inference.
- [ ] **HLS authority:** incremental sample/load/open/fragment/init compaction and closed-load cleanup source exists, unvalidated. Playlist lifetime design is **proposed, not approved at this handoff**. Replace cumulative snapshot retention with actual owner-Looper selection obligations and promoted task receipts after review. Audit cached-peek/span compaction loops, current selected track/Format.id, same-resource subrange retries, LL-HLS publication/discontinuities, duplicate/silent tracks and per-profile gates. Ordinary completion/history eviction must not revoke already-owned immutable PCM.
- [ ] **E-AC-3 presentation:** shared private pinned FFmpeg multi-dependent owner/map-plan source exists; finish TS, RAW_IN_BAND and MKV_IN_BAND source ownership/timing/selection/preroll/trim/seek. No ordinary parser losing nonzero dependent IDs or final-dependent-only presentation. Preserve programme-wide/last-dependent metadata/settings and JOC payload provenance separately from object rendering. Close the patched FFmpeg archive/hash/license/source/build receipt, not only Kotlin parser counts.
- [ ] **Remaining shared Player/processing scope:** retain ordinary track selection, MediaSession/controller/focus/noisy/application-thread behaviour, component factories, metadata/tags/chapters, explicit processing/ReplayGain/EQ/downmix/render policy and truthful capability/diagnostic states from the full proposal. Audit actual implementation before advertising controls; encoded/DoP/native DSD must not receive PCM gain/EQ. Normalization, trim/edit ownership and binaural/spatializer/receiver observations remain distinct.
- [ ] **Other full routing/codecs:** Android TrueHD/MAT public frontend and actual source/clock/backlog/retirement; explicit core/downmix fallbacks; remaining USAC configs/preroll/framed DRC/loudness/container/adaptive profiles; processing/layout/metadata/profile inventory and all four groups below. Do not promote encoded Atmos payload acceptance into receiver rendering evidence.

## Full family inventory: source status, remaining scope and evidence

These are the **36 family rows in the approved proposal inventory**, not 36 completed features. “Source present” means implementation/stock adapter code is visible; it does not certify every listed profile or current integration. **Verification for every row is unknown for this frozen MVP unless root appends a specific current receipt below.** Prior source/host/native evidence must be recovered and rebound, not erased or promoted indiscriminately.

| Group/family | Implemented/source present | Source gaps or retained qualification work | Frozen-MVP verification |
|---|---|---|---|
| Essential — MP3 | Stock Media3 reading/decoding route; existing source/seek ownership | Software fallback/dispatch and MPEG-1/2/2.5 CBR/VBR/ABR, Xing/VBRI/LAME duration/seek/gapless matrix still require actual profile audit | Unknown |
| AAC | ADTS/MP4 source/admission/decoder adapters | LC/HEv1/v2, SBR/PS rate/layout, edits, delay/padding, fMP4/adaptive transitions and replay/profile coverage | Unknown |
| FLAC | Native/platform and Ogg/container paths | Integer through 32, multichannel roles, Ogg/profile/tag/sample-exact-seek and stock-to-selected-output integration | Unknown |
| ALAC | MP4/CAF/native codec source | Actual integer precision, extradata, CAF tables/trim/seek and destination mapping matrix | Unknown |
| Vorbis | Ogg/stock/software components | Chain/granule/rate/layout changes, tags and gapless continuity remain profile-specific | Unknown |
| Opus | Ogg/Matroska/stock/software components | Pre-skip/SeekPreRoll/end trim/header gain once and mapping families/container selections | Unknown |
| WAV | PCM/extensible/ADPCM source paths | Integer/float/valid bits/masks, named IMA/MS ADPCM variants, DTS-before-PCM and terminal transitions | Unknown |
| AIFF/AIFF-C | Header/PCM/IMA/stream adapters | NONE/sowt/float/A-law/mu-law/ima4 and endian/seek/metadata variants each qualified separately | Unknown |
| WMA/ASF | AsfWmaRegistration/header/native source | Standard/Pro/Lossless codecs, clear-only admission, seek/tag/geometry variants | Unknown |
| Matroska/WebM | Stock preservation and bounded native/demux groundwork | Actual selected tracks, lacing/CodecPrivate/ContentEncoding, tags/chapters/attachments, A/V preservation, embedded-codec matrix; E-AC-3 source addendum not finished | Unknown |
| Archive — Monkey's Audio | ApeRegistration/input source | Compression/version/precision/seek-table and integrity matrix | Unknown |
| WavPack | libwavpack PCM/float, companion/resolver and DSD source | Corrected/lossy/hybrid/multichannel/DSD profile matrix; trusted association, EOF and endpoint seek; configured resolver parity | Unknown |
| TAK | TakRegistration/header/frame clock source | Lossless precision/seek/tags, source-access and terminal accounting | Unknown |
| True Audio | TtaRegistration/input source | Identity/profile/seek/tag and source lifecycle matrix | Unknown |
| Shorten | Header/input/native source | Old variants and true sequential/replay/index/seek capabilities; no unjustified seek promise | Unknown |
| Musepack | SV7 reference and SV7/SV8 adapters | Both versions, exact duration/seek/gapless and build/source closure | Unknown |
| DSF | Parsed DSD source/PCM/original transport paths | Deblocking/bit order/valid tail/count/tags/layout and native/DoP/PCM policy independently | Unknown |
| DSDIFF | Raw DSD and DST source paths | DST/raw profiles, chunk/padding/bit count, native/DoP preservation and transitions | Unknown |
| SACD ISO | Area/track/DST/DSD source paths | Stereo/multichannel program order, track boundaries/metadata, seeks/program changes and selection/resource parity | Unknown |
| Large WAV/Wave64 | RF64/BW64/W64 readers | 64-bit lengths/seeks, BWF/BW64 metadata/layout, dynamic terminal/format profile gates | Unknown |
| CAF | PCM/header/ALAC source paths | Endian/integer/float/packet tables/tags/seek matrix | Unknown |
| AU/SND | AuPcmRegistration/header/stream source | PCM/companding, lengths/unknown-length streams/endian/seek matrix | Unknown |
| Extended — MPEG I/II | Mpeg12Registration/stream source | Layer/rate/profile/header/duration/seek matrix | Unknown |
| AC-3/E-AC-3 | Raw/ISO/adaptive/presentation and platform source | Full raw/MP4/MKV/HLS/TS dependent/programme metadata coverage and selected-output staging; encoded/JOC vs PCM distinct | Unknown |
| DTS family | Raw/DTS-in-WAV/ISO and encoded source | Core/HD/X profiles, explicit core fallback, destination policy, MAT/encoded clock distinctions where applicable | Unknown |
| TrueHD/MLP | Raw/ISO/FFmpeg/native and IEC/MAT groundwork | Major-sync/preroll/channel decode, Android frontend, core/downmix policy, Matroska selection and Atmos payload/receiver distinction | Unknown |
| ATRAC | OMA/RIFF/ATRAC source | Explicit ATRAC1/3/3plus/9 codec+container profiles, clear input only | Unknown |
| RealAudio | RealMedia/codec adapters | RA 14.4/28.8, Cook, ATRAC3, SIPR, RALF selected matrix; corruption/timing/seek | Unknown |
| Speex | Ogg/header/decoder source | NB/WB/UWB/header/seek/timeline profiles | Unknown |
| AMR | AMR/3GP source paths | NB/WB separately, duration/sample endpoint/seek and container cases | Unknown |
| xHE-AAC/USAC | libxaac/source/ISO/encoded fallback/framed DRC groundwork | Remaining configurations, preroll, DRC/loudness, adaptive transitions/profile/capability restrictions | Unknown |
| Specialist — trackers | OpenMPT module/backend | Actual supported extensions/subsongs/render-rate/repeat/seek profile list and options/facade reporting | Unknown |
| MIDI/RMID/KAR | FluidSynth/MidiCanonical/bundled SoundFont source | Verified font override, SMF format 2 selected patterns, metadata/tempo/seek state and configured/Rust options; fixed synth settings remain truthful | Unknown |
| Console/chiptune | GME has broader source paths than the old three-profile summary | Current code handles extended VGZ/VGM and SPC/GBS/HES/AY/KSS/SAP branches through borrowed-session metadata, plus NSF/NSFE; audit actual per-chip/format/dependency/firmware/program/duration/seek gates, do not repeat “only three supported” as current fact | Unknown |
| C64 SID | PSID/RSID backend, verified caller ROM grants/subsong/interval source | Real current settings/model/profile inventory, configured/Rust provider+identity/attestation, duration/seek and RSID ROM requirements | Unknown |
| Game streams | vgmstream backend/header/session and several qualified-format source paths | Actual codec-dependency/build inventory, loops/subsongs/source sets/companions/trusted stereo; don't equate extension detection to complete WEM/FSB/HCA/etc support | Unknown |

## Key absolute paths to recover the exact design/source

Authoritative proposal/full scope:

- /Users/jneerdael/Scripts/android-usbdac/docs/design/media3-playback-engine-proposal.md
- /Users/jneerdael/Scripts/android-usbdac/docs/design/media3-playback-engine-lld.md
- /Users/jneerdael/Scripts/android-usbdac/docs/design/media3-native-formats-lld.md
- /Users/jneerdael/Scripts/android-usbdac/docs/design/media3-rust-playback-parity-lld.md

Connected ownership/routing/API designs and source:

- /Users/jneerdael/Scripts/android-usbdac/docs/design/media3-configured-adaptive-pcm-staging-lld.md
- /Users/jneerdael/Scripts/android-usbdac/docs/design/media3-pcm-fallback-ledger-lld.md
- /Users/jneerdael/Scripts/android-usbdac/docs/design/media3-pcm-origin-transfer-hls-streaming-addendum-lld.md
- /Users/jneerdael/Scripts/android-usbdac/docs/design/media3-selected-digital-full-width-pcm-lld.md
- /Users/jneerdael/Scripts/android-usbdac/docs/design/media3-dac-volume-track-rollover-lld.md
- /Users/jneerdael/Scripts/android-usbdac/docs/design/media3-protected-follow-pcm-api-parity-lld.md
- /Users/jneerdael/Scripts/android-usbdac/docs/design/media3-configured-signal-report-v1-lld.md
- /Users/jneerdael/Scripts/android-usbdac/docs/design/media3-source-options-queue-parity-lld.md
- /Users/jneerdael/Scripts/android-usbdac/android/usbdac-player-core/src/main/kotlin/dev/usbdac/player/AudioRendererRouter.kt
- /Users/jneerdael/Scripts/android-usbdac/android/usbdac-player-core/src/main/kotlin/dev/usbdac/player/PlatformDrmPcmRoutingSink.kt
- /Users/jneerdael/Scripts/android-usbdac/android/usbdac-player-core/src/main/kotlin/dev/usbdac/player/PcmContinuationEndpoint.kt
- /Users/jneerdael/Scripts/android-usbdac/android/usbdac-media3/src/main/kotlin/dev/usbdac/media3/PlayerPcmLedger.kt
- /Users/jneerdael/Scripts/android-usbdac/android/usbdac-media3/src/main/kotlin/dev/usbdac/media3/PlayerPcmTransformDependencies.kt
- /Users/jneerdael/Scripts/android-usbdac/android/usbdac/src/main/kotlin/dev/usbdac/ConvertingOutput.kt
- /Users/jneerdael/Scripts/android-usbdac/crates/usbdac-core/src/transport/volume_hw.rs

Adaptive/codec profiles and options:

- /Users/jneerdael/Scripts/android-usbdac/docs/design/media3-hls-playlist-selection-lifetime-lld.md — proposed, needs review before implementation
- /Users/jneerdael/Scripts/android-usbdac/docs/design/media3-eac3-multidependent-hls-addendum-lld.md
- /Users/jneerdael/Scripts/android-usbdac/docs/design/media3-eac3-raw-matroska-presentation-addendum-lld.md
- /Users/jneerdael/Scripts/android-usbdac/docs/design/media3-usac-drc-framing-lld.md
- /Users/jneerdael/Scripts/android-usbdac/docs/design/media3-surround-container-lld.md
- /Users/jneerdael/Scripts/android-usbdac/docs/design/media3-specialist-engines-lld.md
- /Users/jneerdael/Scripts/android-usbdac/docs/design/media3-archive-dsd-lld.md
- /Users/jneerdael/Scripts/android-usbdac/android/usbdac-player-core/src/main/kotlin/dev/usbdac/player/ObservedHlsPlaylistTracker.kt
- /Users/jneerdael/Scripts/android-usbdac/android/usbdac-player-core/src/main/kotlin/dev/usbdac/player/AdaptiveOwnedMediaSource.kt
- /Users/jneerdael/Scripts/android-usbdac/android/usbdac-player/src/main/kotlin/dev/usbdac/player/standard/StandardFormats.kt
- /Users/jneerdael/Scripts/android-usbdac/android/usbdac-player/src/main/kotlin/dev/usbdac/player/standard/StandardPlayback.kt
- /Users/jneerdael/Scripts/android-usbdac/android/usbdac-player-android-runtime/src/main/kotlin/dev/usbdac/player/runtime/PlaybackWireIds.kt
- /Users/jneerdael/Scripts/android-usbdac/crates/usbdac-player/src/android/jni.rs
- /Users/jneerdael/Scripts/android-usbdac/native/ffmpeg/manifest.json
- /Users/jneerdael/Scripts/android-usbdac/native/ffmpeg/patches/ffmpeg-9.1-eac3-presentation.patch
- /Users/jneerdael/Scripts/android-usbdac/native/fluidsynth-android/src/sf2_borrowed.c

## Validation and release backlog — separate from implementation

- [ ] Root seals today's exact frozen source/input identity and bounded ARM64 build/package outcome. A build success proves buildability for that snapshot, not profile playback, ABI closure or release readiness.
- [ ] Re-run only invalidated/failed mandatory checks after connected fixes. Preserve known passing evidence and failed logs. Current full source is unvalidated; do not invent a count of completed profile tests or claim “36 families passed.”
- [ ] Root verifies the current ARM64 preview actually contains all Standard module/native/asset dependencies and usable bundled SoundFont, without duplicate classes/SONAMEs. Preserve default-off IEC, actual runtime capability flags and truthful preview limitations.
- [ ] Finish **all four ABI** builds/packaging: arm64-v8a, armeabi-v7a, x86_64, x86. Verify ELF ABI/SONAME/DT_NEEDED/minSDK, page/ZIP alignment, JNI/R8, resources/assets and exact native membership. ARM64 preview success does not satisfy this release gate.
- [ ] Complete native source/archive/patch hashes, build/component receipts, source/relink material, source-file manifests, licenses/notices and SoundFont provenance/redistribution closure for every actual packaged engine. Reconcile GPL/LGPL/component obligations and excluded SID/vgmstream material; never include an unreviewed archive to get a build through.
- [ ] Produce/review final dependency verification metadata, resolved runtime/variant locks, Maven/Cargo artifact hashes and native release inventory from actual final closure. Preserve one pinned Media3 class tree/native library copy and standalone-driver dependency isolation. Existing release documentation may be stale about file presence; inspect the frozen selected source rather than assuming missing/present.
- [ ] Verify matching Maven standard aggregate + Android Rust runtime + Cargo package/source/input packs, including staged-consumer/offline build and exact internal lock identities. `cargo package --no-verify` alone is not a packaged build.
- [ ] Keep publishing separate: release-profile selection, normal CI/recovery/gates, durable authorized input source, signatures/checksums, hosted artifacts and public docs must all identify the actual selected source. No standard preview artifact implicitly authorizes a normal release or promotion of configured 1.6/1.7.

Release source closure entry point: /Users/jneerdael/Scripts/android-usbdac/docs/release/standard-closure.md
Release inventory: /Users/jneerdael/Scripts/android-usbdac/native/release-closure.json
Release automation: /Users/jneerdael/Scripts/android-usbdac/.github/scripts/standard_release.py
Standalone/standard selection: /Users/jneerdael/Scripts/android-usbdac/.github/release-profile

## Sealed MVP evidence — 29 November 2026

The bounded MVP started at **20:50:28 UTC**; the full goal remains paused. Preview version: **0.1.16-mvp.20261129**, Android API26+, **arm64-v8a only**. No official Maven/Cargo/GitHub release was published.

- **Build passed:** Standard aggregate release AAR, Android Rust runtime release AAR, launchable debug example APK, and local Maven publication of all **16** inventory modules. Exact command/environment: `/Users/jneerdael/.codex/artifacts/android-usbdac/mvp-20261129-arm64/logs/android-usbdac-mvp-command-20261129.txt`. Successful combined log: same directory, `android-usbdac-mvp-staging-20261129.log`; final UI-only build: `android-usbdac-mvp-ui-rebuild-20261129.log`. Failed incremental logs are retained where captured; the initial missing-input attempt was overwritten before preservation, with its cause retained here.
- **Build repairs:** actual specialist input stages supplied; explicit stable Rust compiler/isolated Cargo target directory fixed Gradle's target mismatch; RealAudio decoder names corrected to pinned FFmpeg `ra_144`/`ra_288`; Musepack tentative tables use target-local `-fcommon`; libxaac accepts GNU patch2.8 as well as2.7.6 while preserving every source/patch/preimage/postimage identity and zero-fuzz check; IEC honors the ABI selection while retaining its four-ABI default. Kotlin/API/nullability/source-binding fixes and the missing FluidSynth SMF header were compiled. No codec family was intentionally removed to get the build through. Decode-only handling/receipt uncertainty changed where Media3 1.11 no longer exposes the old sample flag; unfinished configured/IEC proof paths remain a review item, not silently qualified transport.
- **Packaged inspection passed:** all16 published AARs have ARM64-only native membership and exclude debug probe libraries; APK has15 ARM64 native libraries including its debug-only FluidSynth probes. ELF LOAD alignment is at least16KiB; APK16KiB ZIP alignment and debug v2 signing verify. Local Maven POM/module file identities and256 published checksum sidecars verify. This is internal local publication closure, not an external/offline consumer or formal release closure.
- **Default font verified:** 215614036 bytes, SHA256 `ee51d2c4b1525e70f19a45909c4fd7a2e26d91d115fa89dbf5a6bc413d8b9bf3`. All four format groups remain packaged. This does not prove every profile plays.
- **Final APK SHA256:** `032ff54d41c93e2318c38d0839b0130756bcf44392b18bf0a79ee4bd3a3095ad`. Final APK native hashes match the successful full build; only the launcher UI changed afterward.
- **Rust:** Android ARM64 `cargo check -p usbdac-player --target aarch64-linux-android` passed, and current core/JNI linked in the Android build. `usbdac-player-0.1.16.crate` was packaged with `--allow-dirty --no-verify`; its runtime lock remains UNSTAGED. It is labelled a source preview, not a verified published Cargo/Maven pair. Use the captured workspace/path dependency with the matching local runtime.
- **Software smoke:** first session revealed the native ActionBar covering Open/Play; emulator was stopped before the action-bar/system-inset repair and APK-only rebuild. Second session used that final APK on isolated ARM64 `usbdac_mvp_20261129` / emulator-5556: picker opened; existing `native/wavpack/corpus/i16.wav` selected through Downloads; UI observed Paused/ready → Playing → Paused/ready → Idle using Play/Pause/Stop. No app FATAL EXCEPTION or UnsatisfiedLinkError was found in its captured log. **No audible output, position progression, PCM identity, USB DAC, DRM or other codec/profile qualification was established.** The task emulator was stopped and removed; existing emulator-5554 was untouched. No reusable baseline was saved/claimed. Evidence: bundle `smoke/` (failed first session retained) and `smoke/second/`.
- **Source freeze:** bundle `source/worktree-source.tar.gz`, `source/source-manifest.json`, and `source/tracked-worktree.patch` preserve current nongenerated tracked/untracked source against the recorded HEAD; no commit/reset/clean was performed. Compiled outputs, caches and `.git` are excluded from the source tar. Exact source/archive/artifact hashes are in bundle `SHA256SUMS` and `build-receipt.json`. Retained external specialist input locations remain in the exact command; a fully portable corresponding-source/relink/offline dependency pack is still release work.
- **Delivery:** `/Users/jneerdael/.codex/artifacts/android-usbdac/mvp-20261129-arm64/` and sibling `mvp-20261129-arm64.zip`. Local Maven repository is bundle `maven/`; APK is `apk/usbdac-playback-mvp-arm64.apk`; quickstart is `docs/playback-mvp-quickstart-2026-11-29.md`. Own LICENSE/NOTICE are included. Preview is local/debug-signed and unqualified for production.

All full-scope implementation, profile verification, parity, four-ABI and standard release tasks above remain open unless this appendix specifically proves their narrower MVP result. Configured1.6 stays false/unadvertised,1.7 unfinished; IEC remains default off. No physical qualification or Milkbeat task was added. Stop here until the user explicitly resumes the retained work.

## Approved bounded MVP launcher spec — implemented and smoke checked

Director approval: retain the existing service/backend. Use a generic document picker so specialist/archive files remain selectable; actual library admission decides support.

Source inspection found no launcher in the actual main manifest. The debug manifest declares probe Activities without MAIN/LAUNCHER filters; they are not a normal consumer entry point. Add only a minimal native `android.app.Activity` at /Users/jneerdael/Scripts/android-usbdac/android/media3-example/src/main/kotlin/dev/usbdac/sample/player/MainActivity.kt and its declaration in /Users/jneerdael/Scripts/android-usbdac/android/media3-example/src/main/AndroidManifest.xml. Keep minSdk 26/Java 17 and existing Media3 session dependency. No new UI/dependency/framework/settings layer, decoder, source factory, router, MediaSession, playback instance or output is added.

- Build a simple programmatic vertical LinearLayout with Open audio, Play, Pause, Stop and a status TextView. Controls use the existing service's Player through a MediaController only; never call PlayerModule.player from the Activity. No consumer polish/queue editor/USB settings or output choices are in this patch.
- Register `dev.usbdac.sample.player.MainActivity` with exported=true and MAIN/LAUNCHER intent filter. Preserve existing PlaybackService declaration/foreground mediaPlayback permissions. Do not change probe manifests, Gradle or core files in this Activity/Manifest assignment.
- OnStart create `SessionToken(this,ComponentName(this,PlaybackService::class.java))` and `MediaController.Builder(this,token).buildAsync()`. Use a main-Looper Handler-backed Executor (works on API 26 without adding ContextCompat). Keep the ListenableFuture and a monotonically changing Activity connection generation. Enable controls only after that exact current future connects, install one Player.Listener and immediately render actual state. Connection failure/disconnection shows a concise status and leaves controls disabled; do not construct a fallback Player.
- OnStop increment/invalidate the connection generation, remove the listener from any connected controller, clear the Activity reference and call `MediaController.releaseFuture` exactly once for its owned future. A late completion from an older generation must not attach listeners or update views; releaseFuture owns disposal even when completion happens later. Do not double-release the late controller. Disconnecting the UI does not stop service playback. Service remains the existing media/session/foreground lifetime owner.
- Open audio launches ACTION_OPEN_DOCUMENT with CATEGORY_OPENABLE, type `*/*`, FLAG_GRANT_READ_URI_PERMISSION and FLAG_GRANT_PERSISTABLE_URI_PERMISSION. A plain Activity may use startActivityForResult/onActivityResult to avoid adding an Activity-result dependency. On RESULT_OK validate returned content URI, returned READ grant and persistable capability, and call takePersistableUriPermission with **only the returned/requested READ bit**. No storage-wide permission, guessed file path or native URL open. If persistent grant is refused, show the actual grant error and do not claim a retained/playable selection; cancel leaves the current selection/playback unchanged.
- Retain the successfully persisted URI in savedInstanceState and an Activity-owned pending-selection field if controller connection is not ready. Deliver each actual picker choice once to the current controller: setMediaItem(MediaItem.fromUri(uri)), prepare, then wait for explicit Play. Rotation/reconnection must reconnect to the service's existing queue/state rather than setMediaItem again or restart a track. A saved URI is for recovering an undelivered choice/status; replay it only if never delivered and the service has no conflicting current selection. Do not release the retained URI permission while its service/source may still use it.
- Play uses controller.play (prepare only if the actual Player state is IDLE with a selected item); Pause uses pause; Stop uses stop without fabricating EOS/clear/releasing the service's Player. Honour actual available Player commands and current media-item presence when enabling each button. All controller calls and view updates run on the main thread. No automatic playback/USB permission prompt occurs merely because the Activity connects.
- Status displays actual connection, selected/idle/buffering/ready/playing/paused/ended state and sanitized Player error. Read controller state in Player.Listener.onEvents/onPlayerError; do not invent a second clock or copy source credentials/URI query into logs. The existing default output policy/fallback and source limitations remain unchanged.

Acceptance is the bounded existing MVP APK build/manifest inspection plus any already-authorized software check root chooses after this two-file implementation. No new test tooling or physical DAC/TV/Atmos qualification is introduced. This launcher repairs standalone APK usability only; it does not complete or resume any paused full-goal feature.
