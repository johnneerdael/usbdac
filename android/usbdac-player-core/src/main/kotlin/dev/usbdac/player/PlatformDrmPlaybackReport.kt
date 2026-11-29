package dev.usbdac.player

/** Observed platform DRM and PCM output state, without session or license material. */
data class PlatformDrmPlaybackReport(
    val occurrenceId: Long,
    val selectionRevision: Long,
    val scheme: String,
    val mimeType: String?,
    val trust: PlatformDrmTrust,
    val output: PlatformDrmOutputRoute,
    val acceptedDirectFrames: Long,
    val fallbackReason: String? = null,
    val decoderName: String? = null,
    val pcmEncoding: Int? = null,
    val pcmRate: Int? = null,
    val pcmChannels: Int? = null,
    val handBack: String? = null,
    val observedAndroidRoute: String? = null,
    val volumeContinuity: String? = null,
    val unplayedDirectFrames: Long? = null,
    /** Mapped only from an observed physical output generation. */
    val physicalLegRevision: Long? = null,
    val unplayedDirectLegRevision: Long? = null,
)

enum class PlatformDrmTrust { UNKNOWN, CLEAR_PCM, SECURE_DECODER_REQUIRED }
enum class PlatformDrmOutputRoute { PENDING, DIRECT_USB, ANDROID, HANDING_BACK }

/** Selected presentation generation for matching asynchronous DRM reports. */
data class PlatformDrmSelectedVisit(val occurrenceId: Long, val selectionRevision: Long)
