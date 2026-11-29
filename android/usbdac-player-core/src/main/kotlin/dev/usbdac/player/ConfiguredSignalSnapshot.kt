package dev.usbdac.player

/** Report-safe, immutable configured Player facts; identifiers convey no authority. */
data class ConfiguredSignalSnapshot(
    val revision: Long, val active: Boolean, val terminal: Boolean,
    val binding: ConfiguredSignalBinding? = null, val routing: ConfiguredSignalRouting? = null,
    val decoded: ConfiguredSignalDecoded? = null, val target: ConfiguredSignalTarget? = null,
    val progress: ConfiguredSignalProgress? = null, val volume: ConfiguredSignalVolume? = null,
    val codec: ConfiguredSignalCodec? = null, val limitations: ConfiguredSignalLimitations? = null,
) { init { require(revision > 0); require(active || (!terminal && binding == null && routing == null && decoded == null && target == null && progress == null && volume == null && codec == null && limitations == null)); require(!active || binding != null && routing != null && limitations != null) } }

data class ConfiguredSignalBinding(val visit: Long, val selectionRevision: Long, val configurationRevision: Long?,
    val ledgerEpoch: Long?, val outputEpoch: Long?, val volumeGeneration: Long?)
enum class ConfiguredRequestedPcm { ANDROID_SYSTEM, SELECTED_DIGITAL, USB_PREFERRED, USB_REQUIRED }
enum class ConfiguredRequestedDrm { FOLLOW_PCM, ANDROID, USB_PLATFORM_SECURITY, USB_PREFER_L3 }
enum class ConfiguredSecurity { PLATFORM_DEFAULT, PREFER_L3 }
enum class ConfiguredDrmTarget { ANDROID, SELECTED_DIGITAL, USB_PREFERRED, USB_REQUIRED }
enum class ConfiguredSessionTrust { UNKNOWN, READABLE_PCM, SECURE_DECODER_REQUIRED }
enum class ConfiguredActualOutput { DIRECT_USB, ANDROID_SYSTEM, SELECTED_DIGITAL }
enum class ConfiguredSignalPhase { PENDING, ACTIVE, DRAINING, RETIRING, WAITING, ENDED, FAILED, UNRESOLVED }
data class ConfiguredSignalRouting(val requestedPcm: ConfiguredRequestedPcm, val requestedDrm: ConfiguredRequestedDrm,
    val requestedSecurity: ConfiguredSecurity, val effectivePcm: ConfiguredRequestedPcm?, val effectiveDrmTarget: ConfiguredDrmTarget?,
    val effectiveSecurity: ConfiguredSecurity?, val sessionTrust: ConfiguredSessionTrust?, val actualOutput: ConfiguredActualOutput?, val phase: ConfiguredSignalPhase)
enum class ConfiguredPcmKind { SIGNED_INTEGER, IEEE_FLOAT }
enum class ConfiguredLayoutEvidence { SOURCE_HEADER, DECODER_LAYOUT, TRUSTED_CALLER, UNKNOWN }
data class ConfiguredSignalDecoded(val kind: ConfiguredPcmKind, val containerBits: Int, val validBits: Int?, val sourceValidBits: Int?,
    val rateHz: Int, val channels: Int, val layout: List<String>?, val layoutEvidence: ConfiguredLayoutEvidence?)
enum class ConfiguredTargetEncoding { PCM_SIGNED, PCM_UNSIGNED8, PCM_FLOAT32, DOP, NATIVE_DSD, PLATFORM_ENCODED }
enum class ConfiguredRouteEvidence { DIRECT_ATTACHMENT, OBSERVED_AUDIO_TRACK, REQUEST_ONLY, UNKNOWN }
data class ConfiguredSignalTarget(val encoding: ConfiguredTargetEncoding, val rateHz: Int?, val counterRateHz: Int?,
    val channels: Int, val slotBytes: Int?, val validBits: Int?, val layout: List<String>?, val observedRoute: String?, val routeEvidence: ConfiguredRouteEvidence?)
enum class ConfiguredFrameDomain { SOURCE, PLAYABLE, TRANSFORM, WIRE, ANDROID }
data class ConfiguredSignalRange(val domain: ConfiguredFrameDomain, val epoch: Long, val start: Long, val endExclusive: Long)
enum class ConfiguredProgressCertainty { EXACT_ACCEPTANCE, ACCEPTANCE_UNKNOWN, PRESENTATION_ESTIMATE, PRESENTATION_UNKNOWN, UNAVAILABLE }
data class ConfiguredDependencySummary(val source: ConfiguredSignalRange?, val playable: ConfiguredSignalRange?, val generated: ConfiguredSignalRange?,
    val accepted: ConfiguredSignalRange?, val sharedDependencies: Boolean, val terminal: Boolean)
data class ConfiguredSignalProgress(val source: ConfiguredSignalRange?, val playable: ConfiguredSignalRange?, val generated: ConfiguredSignalRange?,
    val accepted: ConfiguredSignalRange?, val presented: ConfiguredSignalRange?, val pendingFrames: Long?, val certainty: ConfiguredProgressCertainty,
    val summaries: List<ConfiguredDependencySummary>)
enum class ConfiguredVolumeContinuity { RETAINED_HARDWARE, LIMITED_HARDWARE_GAIN, BEST_EFFORT_OTHER_ROUTE }
enum class ConfiguredRestoration { NOT_REQUESTED, KEPT, OWNED_SESSION, DEFERRED, COMPLETE, UNAVAILABLE, UNRESOLVED }
data class ConfiguredSignalVolume(val playerGain: Double?, val deviceLevel: Double?, val muted: Boolean?, val duck: Double?,
    val desiredDb: Double?, val observedDb: Double?, val continuity: ConfiguredVolumeContinuity?, val restoration: ConfiguredRestoration?)
enum class ConfiguredProcessing { NONE, BIT_EXACT_REPACK, LOSSLESS_CONVERSION, LOSSY_CONVERSION, UNKNOWN }
enum class ConfiguredPayload { DECODED_CHANNEL_PCM, PLATFORM_ENCODED_ORIGINAL, CUSTOM_IEC }
data class ConfiguredSignalCodec(val inputMime: String?, val decoder: String?, val engineVersion: String?, val settings: String?,
    val processing: ConfiguredProcessing?, val payload: ConfiguredPayload?, val jocMetadataPresent: Boolean?, val receiverAtmos: Boolean? = null)
enum class ConfiguredSourceRangeMapping { FRAME_PRESERVING, COOBSERVED_SHARED_DEPENDENCIES, UNAVAILABLE }
data class ConfiguredSignalLimitations(val codes: List<String>, val omittedSummaryCount: Long,
    val acceptedPresentationUnknown: Boolean?, val sourceRangeMapping: ConfiguredSourceRangeMapping?)
