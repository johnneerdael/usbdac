# Trusted source provenance composition

Approved for implementation, 29 November 2026. This supplements the late-protection addendum in `media3-platform-widevine-direct-pcm-lld.md` and carries forward its boundary drain, platform continuation and retirement requirements. The threat is untrusted media data. The host application and library composition code execute in one process. Kotlin visibility and `RestrictTo` provide no process isolation.

## Decision and current gap

Keep per-player `SourceStreamAdmissionIssuer` authority, but keep the issuer and its mint methods inside player-core. Do not automatically pass it to every extension implementing `SourceStreamAdmissionConsumer`. Replace that consumer with a narrowly scoped built-in composition adapter. Generic extension/default backend identifiers, MIME, URI, `isNativeFormat`, interface implementation and a non-null stock factory are never provenance.

The reviewed in-flight source has exact source/period/stream identity maps in `SourceStreamAdmission.kt`; `RoutingMediaSource` registers a committed child and its selected streams; archive wrappers forward the consumer. The outer `Admitted*` classes still use `trustedPeek: Boolean`, and `PlayerMediaSourceFactory` currently derives that boolean from `factory === platformChild`. That equality misses clear stock adaptive sources returned through `EssentialFormats` and does not connect the native receipts to their reader. Treat these as integration gaps, not verified runtime failures or decoder claims.

## Types and composition boundary

The following are proposed signatures, not new public caller requirements. Place the issuer, opaque lease implementations, identity registry and stock adapter in `android/usbdac-player-core/src/main/kotlin/dev/usbdac/player/SourceStreamAdmission.kt` and `BuiltinSourceAdmissionComposition.kt`:

```kotlin
internal class SourceStreamAdmissionIssuer {
    fun capture(stream: SampleStream): StreamLease?
    fun contract(stream: SampleStream, lease: StreamLease): ReadContract?
    // Mint/revoke methods remain internal to core and its composition adapter.
}
internal enum class ReadContract { OWNED_NATIVE, STOCK_METADATA_PEEK }
internal class StreamLease // exact player/source/committed child period/stream epochs

// Cross-module library-group protocol; never supplied by generic extension dispatch.
interface BuiltinSourceAdmissionAdapter {
    fun bindExact(extension: PlaybackExtension, scope: BuiltinSourceAdmissionScope): Boolean
}
interface BuiltinSourceAdmissionScope {
    fun routedSource(source: MediaSource): RoutedSourceAdmission?
}
interface RoutedSourceAdmission {
    fun commitOwnedPeriod(period: MediaPeriod): CommittedPeriodAdmission?
    fun commitStockPeriod(period: MediaPeriod, receipt: StockPeriodReceipt): CommittedPeriodAdmission?
    fun releaseRequested()
    fun retired()
}
interface CommittedPeriodAdmission {
    fun selected(stream: SampleStream, reset: Boolean)
    fun deselected(stream: SampleStream)
    fun releaseRequested()
    fun retired()
}
class StockPeriodReceipt // opaque, issued only by tracked core stock composition
```

Use a closed list of SDK adapters, one in essential and one in archive, loaded by their fixed library class names through a core-owned optional-module bridge. Resolve only these named adapters; do not scan application services, accept user adapter registration or select by class-name prefix. Essential's adapter accepts the exact final `EssentialFormats` implementation. Archive's adapter accepts its actual private `ArchiveBoundExtension` and `ArchiveDsdExtension` instances and delegates to their exact owned essential instance. It does not accept arbitrary delegates implementing the same interfaces. The optional-module bridge must tolerate an absent optional module and preserve existing packaging rules. This explicit adapter list is the composition allowlist; `RestrictTo` alone is not the allowlist.

`UsbDacPlayer.Builder` asks that closed bridge to bind the selected actual extension after `bindForPlayer`, once per player. The extension never receives the issuer. Its scope can register only sources constructed by that bound built-in router, and each returned source handle can commit periods only for that source. Return no capability to generic `PlaybackExtension`, `PlayerScopedPlaybackExtension` or caller-supplied factories. A host deliberately substituting SDK classes/bridge implementations is outside the stated threat model.

Ship a narrow consumer keep rule in each optional module for the exact adapter entry point. A missing optional module resolves to no adapter. An adapter that is present but fails to bind a recognized SDK composition must surface a typed configuration failure so a packaging defect cannot silently disable native formats.

Keep `EssentialFormats(additionalBackends=...)`, `ArchiveFormats.bindWithAdditionalBackends` and specialist selection APIs. An additional backend is application code adopted through the owned `RoutingMediaSource` → `NativeMediaSource` construction path; its registration receives no issuer, scope or contract selector. Its ID/descriptor cannot certify another source or a stock PEEK contract. Source admission establishes owned transport and lifecycle, not the correctness, safety or DRM capabilities of that decoder. Existing backend structural admission and failure rules continue to apply.

## Preserve the full built-in composition

In `EssentialFormats.kt`, retain the full existing built-in registration list, container admissions, `NativeMediaSource`, normalized PCM and `FrameAddressedWaveSource`. In `RoutingMediaSource.kt`, obtain one source handle for the actual router; commit owned admission only after the actual native/frame-addressed child prepares and source preflight commits. Publish its exact selected outward streams, including `RiffLayoutSampleStream` wrappers, through that period handle.

In `ArchiveFormats.kt`, both archive wrappers preserve the scoped binding, resolver lifetime, preparation order and DSD authority. Preserve WavPack PCM, configured DSD-to-PCM and original DSD modes. In `StandardFormats.kt`, preserve the existing archive binding with OpenMPT, FluidSynth, GME, SID and vgmstream registrations and all caller selections/ROM inputs. It returns the archive's real bound extension, so the archive adapter covers it without a second issuer or special blanket trust bit. No format/backend is removed to simplify provenance.

For stock children, `TrackedStockFactory` must register its own actual created source, periods and selected streams and issue opaque period receipts. Carry these through its known SDK wrappers. `RoutingMediaSource.commitStockPeriod` checks exact stock child receipt identity and committed ownership; the presence of `stockSourceFactory` is insufficient. Register both `actualStockFactory` and the routed replay-backed stock factory, retaining retirement DataSources, download executor, DRM provider and loader policy. The clear HLS/DASH/video branch returning `stock.createMediaSource` receives the same source/period/stream receipts without native inspection. This also covers the no-extension and declared-protected branches. Unrecognized caller source/extractor wrappers do not inherit the stock contract merely by enclosing a stock source.

## Reader and lifetime contract

Replace `trustedPeek` parameters in `AdmittedMediaSource.kt`, `AdmittedMediaPeriod.kt` and `AdmittedSampleStream.kt` with access to the issuer's read-only capture/validation view. On `selectTracks`, capture a lease for each exact returned child stream after the committed child has published it. Preserve an existing wrapper only when the child identity, lease and reset epoch are unchanged. `streamResetFlags`, deselection, seek/reset, discontinuity that changes the source generation, release request and owner replacement revoke old read eligibility before another clear read. Rebind any retained stream to a fresh epoch when the same object survives a seek/reset. Never refresh a stale reader's captured lease implicitly. Keep retirement receipts separately alive until actual cleanup completes; a revoked read lease is not a quiescence receipt.

The router carries both its outer period alias and the committed child period identity. Bind the admission lease to the corresponding visit/selected-stream record; one player's or future period's receipt cannot authorize another reader. The source registry validates every parent and exact object identity at use. Bound registry entries; exhaustion returns a typed provenance/resource failure or safe platform binding, never permissive trust.

A seek can keep the same renderer and stream wrapper without another `selectTracks` call. Handle that case in the owning period and renderer reset transaction by explicitly replacing the lease on the current binding after the child commits its new generation. Keep predecessor aliases and pending handoff markers fenced to their original generation.

An owned-native lease permits the existing owned native/PCM/DSD reader contract. A stock lease enables the approved metadata PEEK gate. Neither exempts protected Format/DrmSession, encrypted sample or waiting-for-keys checks. A missing/revoked lease chooses the platform endpoint before native/replay/IEC selection; an opaque custom source with no usable platform representation reports its actual limitation. Preserve explicit caller-supplied PCM APIs and low-level caller-fed driver writes; they are not reclassified as encoded-source admission.

`LatePlatformHandoffGate` must implement the child's complete Format acknowledgement contract, not just return a saved PEEK holder. Some owned streams commit `formatSent` only on a non-PEEK Format read, while stock queue Format observation may already change downstream session state. Track whether the pending Format still requires child acknowledgement, perform the corresponding non-payload acknowledgement exactly once under the child's real contract, and reconcile any changed Format/session before delivery. Outward PEEK, OMIT and REQUIRE_FORMAT must preserve the caller's semantics without repeating a native Format forever or dropping the stock-held session reference. Do not assume one acknowledgement recipe fits both contracts.

Use the approved bounded pending Format, balanced session references, metadata preflight, splice transit slot and platform endpoint. Clear skip advances only a proven prefix; generic skip cannot bypass unseen protection. Revoke replay/native/IEC authority at protection observation and retain the real platform metadata/sample. Private native late protection requests the approved platform-only reset when the original source permits it. This design does not claim every native decoder can finalize a clear prefix, every source can restart, or every codec can switch losslessly.

## Later implementation and acceptance boundary

Implement the closed adapter/issuer wiring, both stock factory branches, routing commits, wrapper leases and reset/release revocation as one connected batch. Preserve all native/archive/specialist registrations and existing public caller APIs. Later acceptance must distinguish native Format acknowledgement from stock pending Format/session behavior; cover standard specialist compositions, direct stock adaptive sources, generic extension defaults, reused stream resets, cross-player/future-period receipts, source retirement and late protected handoff. Reuse existing infrastructure. No implementation, builds, tests or device sessions were performed for this document; the reviewed source and approved addendum are its evidence.
