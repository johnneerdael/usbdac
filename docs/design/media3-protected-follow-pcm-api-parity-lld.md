# Protected platform PCM follows the selected output: routing and API parity

Status: approved by the engineering director for connected implementation. Approval covers configured-only FollowPcm defaults, explicit preferred/required output intent, actual platform-readable PCM authority and the canonical reserved 1.6 mapping below. Legacy behaviour remains unchanged; implementation and grouped verification are outstanding.

The Standard Player's default DRM input policy follows its selected PCM output. Platform MediaCodec/CDM remains the decoder and security authority for protected media; readable authorized decoded PCM goes through the selected USB driver or selected digital PCM endpoint. Android system output is the continuation when that preferred path cannot safely run. Explicit Android remains an independent user choice. Neither protected lossless nor protected lossy audio is confined to the FLAC validation case.

## Current mismatch and intended semantics

`StandardInputSettings.drm` defaults to `ConfiguredDrmInput.PlatformDefault`. `StandardPlayback.configure` converts that default into `PlatformWidevinePcmPolicy(directAudioMimeTypes=emptySet())`; `PlatformDrmOutput.permitsDirectPcm` then rejects every MIME. A SelectedUsb caller therefore receives Android output even when the actual platform decoder supplied readable PCM. The explicit core policy constructor also currently defaults to PREFER_L3 and a FLAC-only MIME set. Neither is an appropriate implicit Standard default.

The reserved1.6 Rust model separately hard-codes SelectedUsb to the required/direct baseline through `ConfiguredIntentComparison`: Kotlin can use `OutputPolicy(force=null)`, but Rust's mode1 is compared to `force=DIRECT_USB`. DRM route0 also conflates omitted/default policy with explicit Android. Fix these distinctions before promoting minor1.6. Keep all minor0..5 command/report layouts and interpretations unchanged.

Add `ConfiguredDrmInput.FollowPcm` as the StandardInputSettings default. Retain the existing PlatformDefault source spelling as a documented/deprecated alias of FollowPcm for configured playback; freeze/canonicalize it before matching. Retain `ConfiguredDrmInput.Configured(...route=ANDROID...)` as explicit Android. Default security preference is PLATFORM_DEFAULT; never set Widevine securityLevel=L3 implicitly. PREFER_L3 remains an explicit per-attempt caller choice, never a prerequisite for using readable PCM or a proof that PCM is readable.

| Effective DRM intent | Selected PCM intent | Output behaviour |
|---|---|---|
| FollowPcm | Android(SystemDefault) | Normal platform decode and system Android output |
| FollowPcm | Android(SelectedDigital) | Normal platform decode; actual readable PCM uses that admitted guarded digital endpoint/full-width PCM adapter |
| FollowPcm | SelectedUsb with force=null | Prefer current selected USB driver for actual readable PCM; Android continuation on an actual eligibility/open/write/route failure |
| FollowPcm | SelectedUsb with force=DIRECT_USB | Require USB; refusal/failure surfaces the exact forced-route failure without opening an unrequested Android output |
| Explicit Android | Any PCM setting | Normal platform security/decoder and system Android output for this protected input |
| Explicit direct preference with platform security | Any compatible PCM setting | Platform default security, preferred selected USB attempt and Android continuation if permitted |
| Explicit PREFER_L3 direct preference | Any compatible PCM setting | Existing scoped Widevine attempt preference only; licensing/security/readability can still force normal platform fallback |

A selected digital endpoint is Android-managed physical output, but FollowPcm does not mean system-default output. Bind the actual ConfiguredOutputCoordinator PCM leg, configuration key, output profile and observed routed device. Do not substitute a system AudioTrack just because a protected binding exists. If that selected route cannot satisfy platform security/PCM/output requirements, follow its explicit fallback policy; otherwise report the actual refusal. Encoded/IEC candidates cannot acquire protected clear-native/packet-copy authority through FollowPcm.

## Actual platform-readable PCM authority

Replace the validation MIME allowlist as the default direct gate with `ProtectedPcmEligibility.ReadablePlatformAudio`; keep an optional explicit MIME restriction as an additional user filter, never as the proof itself. An unrestricted policy accepts a prospect for audio input only. It grants no direct-write permission until the real renderer output callback supplies its bound decoded PCM and the current checks below succeed. Preserve a legacy explicit empty-MIME-disabled policy where minor<=1.5 requires it; do not reinterpret those packets under1.6 semantics.

`PlatformDrmOutput` continues to bind actual input Format/session/period to the actual MediaCodecAdapter.Configuration, MediaCrypto and initialized codec. Extend its current per-buffer permit with actual readable output evidence: current selected visit/renderer/seek generation, same live session with keys/no error, actual nonsecure/readable MediaCodec output buffer and actual decoded PCM rate/kind/channel layout. `requiresSecureDecoder(actualInputMime)` must not require a secure-only path for this attempt. Merely seeing keys, querying an unbound session, reading MIME or requesting L3 is insufficient. Recheck trust/session/output binding at every direct write and after format/session reuse; loss or ambiguity revokes new direct writes immediately.

Use actual admitted platform DRM schemes rather than a blanket `schemeUuid==WIDEVINE_UUID` direct rejection: other ordinary platform schemes may also supply authorized readable decoded PCM. Scheme-specific security preference stays scheme-specific; Widevine PREFER_L3 never alters another scheme or a caller-owned manager. If a scheme/provider cannot furnish the required live readable-output binding, report that fact and use the permitted normal Android route. Protected payload/CryptoInfo never reaches native FFmpeg, raw framing, replay caches or custom IEC. Existing stock source barriers and platform-only reset retain the original manager/license/offline/init data and its reference counts.

Native output eligibility depends on the actual PCM tuple and existing destination numeric/layout/conversion policy, not whether the encoded source was FLAC, AAC, MP3 or another audio codec. A lossy decoder carrier is not source precision: float32 has no integer validBits; PCM32 container width alone does not establish32-bit source precision. Preserve actual decoder ordered roles or unknown layout, permit only the existing positively mapped layouts, and apply conversion only when its effective policy allows it. No DRM key extraction, decryption bypass, secure-buffer read or license modification is introduced.

Secure-decoder-required, unreadable buffer, unknown/released session, unavailable selected USB/digital route, output contract refusal and physical write failure have distinct reasons. For preferred output, transition through the existing routing/continuation endpoint with pending accepted suffix, actual USB/AudioTrack retirement and latest logical gain/mute/focus. Normal Android fallback may require the existing one platform-only restart under the ordinary security manager; reuse its approved source-access/accepted-boundary rules and do not replay already accepted PCM. An actual license/decoder/platform failure is surfaced if normal Android also cannot play. No route status may call protected content generically unsupported while normal stock playback remains available.

The selected-output failure latch belongs to the logical visit and failed physical generation. Attach or repeated callbacks do not auto-retry it. Explicit safe-boundary return may requalify the same DAC/output as already designed. Preserve the original hardware snapshot/restoration obligation and current logical session across physical release; apply per-player gain once on the successor and report same-DAC association/readback limits. Forced USB is a separate no-fallback intent, not a hidden flag on the preferred path.

## Fixed implementation seams

In standard `StandardPlaybackConfiguration.kt`/`freeze`, canonicalize the new default and explicit Android independently; keep selected USB OutputPolicy.force when comparing/serializing. `StandardPlayback.configure` derives one effective protected output plan from FollowPcm and the current PCM destination, inheriting its conversion/widening/hardware-volume settings. It does not synthesize a forced-USB controller for FollowPcm or create a second selector. For explicit direct preference with no existing USB controller, create the scoped preferred controller with force=null; reject an inconsistent forced-policy override rather than silently weaken it.

Use `EffectiveConfiguredProtectedPcmPolicy.fromFrozenConfiguration` only in the configured Standard/minor6 installation path. That factory explicitly constructs FollowPcm with PLATFORM_DEFAULT security and READABLE_PLATFORM_AUDIO eligibility, or constructs explicit Android/MIME-restricted/direct-preference intent from its own canonical configuration. It does not change or reinterpret the public `PlatformWidevinePcmPolicy` constructor, the unconfigured Builder default/setter or any minor<=1.5 policy adapter. For configured FollowPcm, `PlatformDrmSessionManagerProvider.scoped` selects its ordinary manager; it prepares a preferred manager only for an explicitly requested PREFER_L3 setting bound to the actual eligible audio/session and current direct preference. Preserve custom manager delegation. Configured security preference and later real output-readability eligibility remain separate decisions.

In `LayoutMediaCodecAudioRenderer`/`PlatformDrmOutput`, bind the actual output buffer and decoded format to the existing per-call protected permit. `PlayerRenderersFactory` installs `PlatformDrmPcmRoutingSink`/the core PcmContinuationEndpointFactory for FollowPcm even when the selected output is digital; configured `makeConfigured` receives the actual leg-bound provider capability. Readable PCM goes to that one endpoint, while secure/unavailable output uses the approved ordinary platform lane when policy permits. Do not let configured digital PCM bypass the protected permit by treating all AUDIO_RAW as clear/native.

`PlayerOutputController` keeps preferred/required intent distinct through admission, temporary hand-back and safe return. Publish requested route, effective security preference, actual session trust, decoded numeric/layout tuple, selected target, fallback reason and continuity separately in Kotlin/Rust snapshots. Requested USB is not actual USB, selected digital preference is not observed route, and unknown precision/trust stays unknown.


### Concrete legacy/configured version boundary

Do not change public `PlatformWidevinePcmPolicy()` defaults (currently PREFER_L3, FLAC-only and allowFloatTo24=true), or reinterpret its explicit empty MIME set. The existing unconfigured `UsbDacPlayer.Builder` default `widevinePcmPolicy=PlatformWidevinePcmPolicy()` and `setPlatformWidevinePcmPolicy` retain their old source semantics. Likewise, `RustPlaybackHandle`'s CREATE_PLATFORM_DRM12/minor5 path must keep its existing explicit flag-to-policy mapping; CREATE/CREATE_SELECTED/CREATE_STANDARD/CREATE_DSD_STANDARD minors0..5 continue through the legacy adapters. Do not let those calls flow through a new zero-field configured default. Legacy event bytes and fallback/security decisions remain unchanged.

Add a configured-only `EffectiveConfiguredProtectedPcmPolicy` factory invoked by `StandardPlayback.configure` after `StandardPlaybackConfiguration.freeze` and by the configured minor6 host binding after canonical match. It carries explicit output intent, security preference, eligibility (READABLE_PLATFORM_AUDIO, MIME_RESTRICTED or ANDROID_ONLY), inherited/explicit PCM conversion policy and source binding. FollowPcm is constructed with explicit PLATFORM_DEFAULT and READABLE_PLATFORM_AUDIO; explicit Android is constructed ANDROID_ONLY with explicit PLATFORM_DEFAULT; legacy policy adapters preserve their actual old security/MIME values. Never encode readable-audio eligibility as a special MIME string or treat the old empty-set value as its spelling.

Pass this effective policy into PlayerRenderersFactory/PlatformDrmOutput/PlatformDrmPcmRoutingSink through an additive library-group-only configured installation capability, separate from existing public `installConfiguredPlayback` arguments and ordinary Builder defaults. StandardPlayback installs it only after the same configured-install exclusivity check. A new additive restricted method/capability is acceptable; do not change an existing JVM method descriptor merely by appending an optional parameter. Unconfigured construction passes no configured capability and keeps the legacy PlatformWidevinePcmPolicy adapter. The normal manager/provider remains the one associated with that exact build path.

`DefaultRustConfiguredBinding` constructs StandardInputSettings(FollowPcm) only for CREATE_CONFIGURED13/minor6. `ConfiguredIntentComparison` distinguishes its canonical DRM route0 from explicit Android3 before build; older routes are not translated through this matcher. `RustPlaybackRuntime`'s configured alias/minor gate and `PlaybackWire.allowsCreate` enforce this boundary, and the legacy runtime minor remains5 until configured promotion. This preserves existing <=1.5 caller behaviour byte-for-byte and semantically while new Standard configured defaults follow PCM with platform security. Standalone driver APIs/defaults remain untouched.

## Canonical reserved1.6 wire

Retain CREATE_CONFIGURED command13 and its big-endian envelope `u8 kind + u64 positiveCommandId`, existing host binding token and existing bounded command size. Revise only its reserved/unpromoted1.6 values; do not change minor<=1.5, CREATE_PLATFORM_DRM12 or standalone driver APIs. Negotiate configured minor6 only after the complete implementation and capability closure; leave the global legacy MINOR5 behaviour operational.

Use the existing field order; offsets below are relative to the CREATE_CONFIGURED body after its9-byte envelope:

| Offset/type | Field and canonical values |
|---|---|
| 0/u8 | pcmMode:0 system Android;1 required selected USB;2 selected digital PCM;3 preferred selected USB |
| 1/u8 | pcmFlags: USB modes1/3 bits0 conversion,1 widening,2 requireHardwareVolume; mode0 must0; mode2 bit0 explicit PCM16 conversion only |
| 2/u8 | digitalMode: existing0 disabled/1 Android encoded |
| 3/u8 | confirmation: existing0 strict/1 observational |
| 4/u8 | preservation: existing0 require original/1 listed fallback |
| 5/u8 | fallbackMask: existing bits0 decodedPCM,1 core,2 downmix,3 explicit PCM16 conversion |
| 6/u8 | custom IEC enabled0/1 |
| 7/u32 | Existing authorized IEC codec mask |
| 11/u8 | Existing IEC selection0..3 |
| 12/u32 | Existing selected IEC codec mask |
| 16/u8 | Existing DSD intent0..4 |
| 17/u8 | drmRoute:0 FollowPcm/platform security;1 explicit preferred USB/platform security;2 explicit preferred USB/L3;3 explicit Android/platform security |
| 18/u8 | drmBinding:0 Media3 normal provider;1 application host binding |
| 19/u8 | drmPcmFlags: bits0 conversion,1 widening,2 hardware volume,3 float-to24;0 for FollowPcm (inherit PCM policy) or explicit Android |
| 20/u8 | MIME restriction count0..32;0 means unrestricted actual readable audio for routes0/1/2, no filter for explicit Android |
| 21/variable | count entries of u16 length1..128 followed by sorted unique lowercase ASCII audio MIME bytes |
| end/u64 | Positive host token, exact existing scoped configured-binding authority |

For FollowPcm and explicit Android require MIME count0 and drmPcmFlags0. FollowPcm inherits only current PCM output policy; explicit routes1/2 may use a nonempty user restriction, or count0 for actual-readable-audio eligibility. Explicit Android rejects an unused MIME restriction/security preference. Application host binding remains valid for any route, including FollowPcm/Android: its real provider/configureMediaItem ownership is separate from routing. No ignored trailing bytes, duplicate/case-variant MIME entries, reserved flag bits or unknown modes are accepted. Existing constraints for digital preservation/IEC authorization and matching host objects remain mandatory.

Kotlin canonical mapping is SelectedUsb(force=DIRECT_USB)->mode1, SelectedUsb(force=null with allowDirectUsb)->mode3, Android endpoint->mode0/2; other force values/incompatible policies cannot be silently squeezed into these modes. The existing host binding retains full non-wire OutputPolicy/attachment authority; matching must compare every wire-visible supported field and reject unsupported policy differences. Do not silently default an omitted route field while matching a host object. Preserve current safety/startup/hand-back policy through that exact host object, not a newly reconstructed default that loses its original state.

Rust adds a configured-only `PreferredUsb(SelectedUsbPolicy)` variant; retain existing configured `SelectedUsb` as the explicitly required variant to avoid silently changing its existing mode1 meaning. Add a configured DRM route type/default with FollowPcm distinct from Android; leave the legacy PlatformDrmRoute used by minor<=1.5 untouched or adapt through an explicit versioned conversion. ConfiguredInputSettings defaults to FollowPcm with normal platform security and no restriction. Rust mode3 must compare to Kotlin force=null, mode1 to forced DIRECT_USB. Both serializers and Kotlin ConfiguredIntentComparison implement the table literally, with strict roundtrip canonicalization. Do not rely on enum ordinal values.

Update `model.rs`, Android `commands.rs`/wire/decode/capability checks, runtime PlaybackWire/ConfiguredIntentComparison/RustPlaybackHandle, DefaultRustConfiguredBinding and Standard freeze/configure together. Binding validation must reject mismatched preferred/required or FollowPcm/Android intent before constructing a Player. Existing legacy create modes continue to decode and run their previous policies. Versioned reports preserve their existing layouts; configured reports additionally distinguish requested/effective route and actual fallback/security state using their negotiated additive fields.

## Connected delivery

Implement default/effective policy, actual readable platform-output eligibility, endpoint/controller routing and the complete configured1.6 canonical wire as one connected phase, including associated tests. Then run the existing grouped static/unit/build gates and later one planned bounded acceptance session. Required later evidence includes protected lossy and lossless readable PCM to preferred USB and selected digital, secure-only and route-failure Android fallback with unchanged logical level, explicit Android, forced USB refusal, no implicit L3, stale session/partial-write invalidation and Kotlin/Rust mode0/1/2/3 and DRM0/1/2/3 roundtrips. No validation tools/fixtures/runners are changed by this design task and no release is requested.
