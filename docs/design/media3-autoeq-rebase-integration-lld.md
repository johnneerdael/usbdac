# AutoEQ preservation in the 0.2.2 Player rebase

Status: approved by the engineering director for the minimal AutoEQ integration required by this rebase. Preserve upstream public semantics and defaults; new Player hooks remain explicit and must not bypass processing for receipts. Base is upstream 0.2.2 `ac99873`; compare the saved source at `backup/standard-playback-mvp-pre-rebase-20261129` (old feature tip 27f477b). This document changes no implementation, runs no builds/tests/device sessions and performs no staging/rebase continuation. Full feature work remains paused except the user-authorized rebase/minimal AutoEQ preservation. Project-owned GPL-3.0 licensing remains as requested; preserve upstream component/catalog notices too.

## Actual upstream function, not catalogue-only preservation

The upstream Kotlin implementation is in `android/usbdac/src/main/kotlin/dev/passage/profiles/`, backed by `crates/usbdac-profiles` and profiles JNI. `PassageProfiles.wrap(target,format,profile,transport)` returns ProfileOutput; enabled profiles instantiate the native ProfileProcessor and really alter sample values. Disabling at initial wrap creates no processor and delegates target.write byte-for-byte. ProfileOutput changes samples without changing rate/channel/frame count; it owns a 64-KiB processed pending buffer, reports target.playedFrames and adds pending frames to latency.

Upstream0.2.2 does **not** automatically wrap OutputSelector, DacSessionOutputSource or the example/Player: git references to PassageProfiles.wrap are the API/docs/tests, not an automatic selector integration. Preserve that truthful explicit opt-in contract. The documented format is the format the app writes (`selected.format`), which can differ from negotiated USB wire format when a converter is present. Do not describe AutoEQ as automatically active just because the profiles crate/catalogue is packaged.

`ProfileOutput.updateProfile` builds a replacement off the writer, adopts it at the next write and calls the existing native crossfadeTo: 20-ms default fade with recent-input filter warmup, latest pending update replacing older pending updates. An enabled wrapper updated to a disabled profile becomes audio bypass but conservatively keeps NotVerified; initially disabled wrapper has no processor and cannot enable through updateProfile without rewrapping. Retain these semantics and existing processor/history/reset/clipping/invalid-sample/curve/stage settings; do not replace them with a new EQ engine or abrupt filter switch.

The pinned processor supports mono/stereo at 8..768 kHz, signed 8/16/24/32 with valid subslots, U8 and float32. It rejects larger channel counts. Preserve that actual capability; no silent downmix/EQ bypass or claim of multichannel profile support. The plain disabled path remains a pass-through without constructing a processor. PassageProfiles.formatJson rejects DoP/nativeDSD; encoded bursts are not PCM. DSD can receive EQ only at an explicitly selected decoded-PCM stage, never on original/DoP bytes.

## Minimal composition seam

Keep public upstream PassageProfiles/ProfileOutput/driver APIs and default behaviour. No global profile, automatic headphone lookup, settings UI, catalogue download or Rust Player parity project is needed for this rebase. Existing hosts may continue owning their backend/output and explicitly wrapping it with PassageProfiles.wrap.

Add one optional Player composition binding, absent/off by default: `PlayerPcmProfileBinding` holds an immutable canonical PassageProfile and its update generation, plus a callback/reference to the actual live ProfileOutput. A minimal explicit Builder/source installation hook may set this binding for the library-owned Player path; it must be clearly documented as opt-in and preserve existing Builder/driver method descriptors. Use an additive library-group hook or a new optional builder method, not an added required parameter on existing public constructors. No new advertised 1.6/1.7 wire capability follows from it. If no explicit binding is installed, create no profile wrapper or processor and preserve the existing route path exactly.

For the SDK-selected Player, realize the profile **inside** SelectedOutput's owned PCM chain under OutputSelector's Player-aware open transaction, not outside it with an unregistered wrapper and not by bypassing it through selected.stream. Keep the SelectedOutput identity the same outer write/close authority expected by PlayerOutputController/UsbDacAudioSink. Conceptual order is `sink trim/repack -> SelectedOutput gate -> ProfileOutput at selected.format -> existing conversion chain -> physical stream`. Report that actual order: a profile around the selector's producer contract processes at that rate/representation before a lower SRC. Do not silently call it an EQ at negotiated wire rate. The binding captures original source/transport/profile distinctions separately.

The minimal SDK hook can be `openPlayer...(...existing args)` followed by a restricted atomic `SelectedOutput.installPlayerPcmStage(ownerToken,stageFactory)` before publication/first write, or the equivalent internal stage factory in existing openPlayer implementation. It verifies current selector/owner, PCM format, no prior writes and stage format equality, constructs the real upstream ProfileOutput around the already-owned processing chain, and transfers close ownership into SelectedOutput. PlayerOutputController.adopt and mapped/protected open paths must use the exact same chain; no app-visible SelectedOutput is published before stage construction succeeds. Stage failure closes partial resources through their actual receipt and leaves no orphan stream. Existing normal OutputSelector.open remains manual-wrap/default-off unless the host explicitly opts in.

For caller-owned DacSessionOutputSource, provide a small explicit source decorator/factory only if needed: wrap each returned PcmOutput with actual output.format and preserve the underlying OpenedOutput/session ownership in an identity map. Reconfigure must drain the wrapper's pending data, pass the **real original** output to the delegate's reconfigure, then rebuild a profile for the new actual format; its current `current is DacStream` check cannot be lied to by passing a ProfileOutput. Close the wrapper once and leave the caller-owned session open as before. Gain stays the existing volumeMultiplier host callback. A caller-supplied opaque source keeps its existing write/close behaviour and may lack advanced Player receipts; never substitute the SDK controller or unwrap around its chosen processing to fabricate them.

## Physical receipts across the profile stage

The critical difference is upstream enabled ProfileOutput.write's return value: it advances caller input when copied/processed into its own pending buffer, **before** target.write necessarily physically accepts all frames. Its writableBytes/isDrained can also pump pending data. That is processing ingestion, not a physical write receipt. New Player code currently relies on `playerOriginReceiptAvailable`, `playerPhysicalWrite`, `playerProcessPcm`, retained converter/frontiers and exact source/output epochs. Do not preserve those methods by secretly sending input directly to DacStream while an enabled profile is selected.

Add a narrow SDK-only, library-group profile-stage capability implemented by ProfileOutput (no SDK dependency on media3/core):

```kotlin
interface PlayerPcmProfileStage {
    fun processOwned(input: ByteBuffer): PlayerPcmProcessResult
    fun pumpOwned(maxFrames: Int): PlayerPcmPumpResult
    fun progress(): PlayerPcmProfileProgress
    fun cancelOwned(epoch: Long)
}
// Fields: epoch, operationSequence, ingestedFrames, generatedFrames,
// pendingFrames, physicallyAcceptedFrames?, processingGeneration, certainty.
```

Reuse existing process/write result types where they fit and a small explicit profile progress type where domain semantics differ. Frame-preserving profile processing has one generated frame per ingested frame at the same rate, but separate accepted/pending counters. processOwned copies/validates a bounded prefix, runs the **existing** processor.process on it exactly once, stores the immutable processed bytes and returns an exact ingestion receipt. pumpOwned offers only the retained processed suffix and records actual child physical receipts; partial retry must not filter/reseed/crossfade the input again. If the child is a converter/owned adapter, transfer dependency ownership through its existing process/accept chain rather than call its copied input physically accepted. Zero/known-prefix-on-error/uncertain outcomes retain their actual meaning.

Select this stage capability in SelectedOutput.playerProcessPcm/playerPhysicalWrite/origin capability discovery instead of inferring “no converter therefore direct stream.” The actual final stream/AudioOutput receipt remains leaf authority. ProfileOutput's public write/default getter pumping semantics remain upstream-compatible for standalone users; the Player-controlled mode pumps only through the existing serialized owner, with no side-effect pumping from its diagnostic getters after freeze/revocation. Reserve/charge its 64-KiB pending block to existing bounded processing budgets.

Origin ownership follows original input -> profile pending -> child converter/history/pending -> actual acceptance or explicit cancellation. A profile's causal in-place filters add no independently emitted drain tail; its derived IIR/warmup state belongs to the processing epoch, not an unbounded raw-AU history pin. Retire the corresponding frame-preserving input obligation only once its generated range has transferred through the child/physical fence; retain any actual child SRC dependencies. Rights/seek/format cancellation resets/retires old processing state before it may contribute to an unauthorized successor. Existing per-origin and protected session rules remain; the rebase does not broaden protected sample access or authorize a new native decoder.

If a continuity hook has not yet been implemented for the enabled profile chain, report that specific continuity capability unavailable and retain the functioning profiled audio route. Do not disable EQ, bypass it for receipt calls, infer acceptance from DSP ingestion or claim successful gapless/fallback proof. This is a narrow implementation limitation to fix in the connected rebase batch, not a new default that silently rejects all profiles.

## Lifecycle and live update preservation

One existing playback/output writer serializes process/pump/flush/drain/close. Profile update construction stays off that writer; native crossfade adoption occurs once at its next processing operation. Preserve the 20-ms sample-rate-based fade, warmup and latest-wins pending update ownership, including closing replaced/failed processors exactly once. Physical backpressure does not advance a fade twice: crossfade time advances only for newly processed frames, while pending retries forward frozen output.

Drain first completes profile pending and child converter/tail obligations, then uses actual child drain/presentation/retirement receipts. There is no synthetic extra EQ tail or implicit play to drain while paused. Seek/flush uses the existing processor.reset, clears/cancels pending ranges under a new epoch and resets child state once. Exact-compatible gapless reuse retains the current profile processor/history where current source/security scope allows it. Format/rate/storage replacement rebuilds a processor using the new true WriteFormat after the old leg settles; no stale coefficients/format are reused. A reset/security boundary may require state reset; do not promise universal clickless protected-to-clear or cross-format rollover.

A retained physical fallback must transfer the entire ProfileOutput pending/processor/update ownership and child converter chain under one token, or use a controlled boundary that settles/cancels the exact pending ranges. Never close a transferred processor while its successor still needs it, nor close the underlying session twice. Reopening/reconfiguring does not apply a safe-start level again merely because the profile wrapper changed. Logical volume/focus composition remains separate and must not be duplicated by profile preamp.

## Truthful signal path and rebase ownership

Preserve upstream ProfileOutput.bitPerfect, transportBitPerfect, stages/stats and PassageProfiles.describeSignalPath source×stages×conversion×gain semantics. Pass the raw transport StateFlow (e.g. selected.stream.bitPerfect) separately from ProfileOutput's NotVerified verdict and any conversion verdict. An enabled profile changes samples even when USB transport is verified. Lossy/unknown source is not lossless because the carrier is PCM32; profile enablement does not create original precision. Preserve conservative NotVerified after live disable; fully fresh initially disabled wrapper keeps target verdict. Native DSD/DoP/encoded bytes never enter processor.process.

Files owned by Android conflict/integration lane: ProfileOutput/PassageProfiles Kotlin, OutputSelector/SelectedOutput, DacSessionOutputSource, UsbDacAudioSink and PlayerOutputController stage/receipt composition. Native lane preserves upstream profiles processor/catalogue/JNI symbols/build dependencies and 20-ms DSP implementation. Root owns version 0.2.2/rebase/SCM/release/license/docs closure. Do not stage others' files or continue the rebase from this design task. Resolve conflicts by composing the latest upstream function with the saved Player ownership work, not by picking one entire side and erasing the other.

Key absolute references:

- /Users/jneerdael/Scripts/android-usbdac/android/usbdac/src/main/kotlin/dev/passage/profiles/ProfileOutput.kt
- /Users/jneerdael/Scripts/android-usbdac/android/usbdac/src/main/kotlin/dev/passage/profiles/PassageProfiles.kt
- /Users/jneerdael/Scripts/android-usbdac/android/usbdac/src/main/kotlin/dev/passage/profiles/SignalPath.kt
- /Users/jneerdael/Scripts/android-usbdac/crates/usbdac-profiles/src/processor.rs
- /Users/jneerdael/Scripts/android-usbdac/android/usbdac/src/main/kotlin/dev/usbdac/OutputSelector.kt
- /Users/jneerdael/Scripts/android-usbdac/android/usbdac-media3/src/main/kotlin/dev/usbdac/media3/DacSessionOutputSource.kt
- /Users/jneerdael/Scripts/android-usbdac/android/usbdac-media3/src/main/kotlin/dev/usbdac/media3/UsbDacAudioSink.kt
- /Users/jneerdael/Scripts/android-usbdac/android/usbdac-player-core/src/main/kotlin/dev/usbdac/player/PlayerOutputController.kt
- /Users/jneerdael/Scripts/android-usbdac/docs/sdk/passage-profiles.md

## Later verification required for usable AutoEQ

No checks are run by this document. After the connected rebase integration, reuse existing upstream `PassageProfilesTest`, `ProfilesHostJniTest`, `SignalPathTest` and `crates/usbdac-profiles/tests/{profiles,equalizer,clicks}.rs` plus relevant existing sink/converter/receipt tests. Their real unchanged evidence may be reused; new failures/source changes invalidate affected evidence. No new test framework, device validation or consumer UI is requested.

Required proof is functional: enabled correction actually changes appropriate PCM samples at the new Player/source seam; initially disabled bypass is byte-equal including integer32 low bits/float representation; live change retains the actual 20-ms crossfade/warmup; partial/zero target writes deliver each already-processed frame once without refiltering; DSP ingestion never increments physical acceptance; source-vs-personalized-vs-transport signal path stays truthful; flush/reconfigure/close release processor/pending/native/target resources correctly; DoP/nativeDSD/encoded reject EQ without mutating bytes. A packaged AutoEQ crate, search result, curve SVG or enabled flag alone is not this proof. Preserve all 0.2.2 defaults and actual DSP functionality while making only the minimal explicit integration needed for the optional Player.
