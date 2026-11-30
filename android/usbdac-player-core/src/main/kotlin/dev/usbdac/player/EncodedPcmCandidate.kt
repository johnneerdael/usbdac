package dev.usbdac.player

import androidx.media3.common.Format
import androidx.media3.common.util.UnstableApi
import androidx.media3.exoplayer.Renderer
import androidx.media3.exoplayer.audio.AudioSink
import androidx.media3.exoplayer.source.MediaSource
import androidx.media3.exoplayer.source.SampleStream

/** Format-level possibility. Stream admission supplies the actual protection and packet authority. */
@UnstableApi
data class EncodedPcmCandidate(val adapterId: String, val settingsIdentity: String) {
    init { require(adapterId.isNotBlank() && adapterId.length <= 128 && settingsIdentity.isNotBlank() && settingsIdentity.length <= 1024) }
}

/** A source owner issues this for one clear representation and its actual reset generation. */
@UnstableApi
interface EncodedSourceReceipt {
    val sourceKind: String
    val representationIdentity: String
    val generation: Long
    val clear: Boolean
    fun isCurrent(): Boolean
}

/** Source-owned proof for one selected stream and its initial or explicit restart point. */
@UnstableApi
interface EncodedSourceStreamAuthority {
    val receipt: EncodedSourceReceipt
    fun ownsStream(stream: SampleStream): Boolean
    fun ownsInitialPosition(stream: SampleStream): Boolean
    fun hasRequiredPreroll(format: Format): Boolean
}

/** Implemented by a source only when its selected stream has live provenance. */
@UnstableApi
interface EncodedPcmOwnedStream : SampleStream {
    val encodedAuthority: EncodedSourceStreamAuthority
}

/** Source occurrence available for encoded admission before PCM Format delivery. */
@UnstableApi
interface EncodedPcmOccurrenceStream {
    fun encodedPcmOccurrence(): dev.usbdac.media3.NativePcmOccurrence?
}

/** Created only by the player composition; revocation closes candidate planning. */
@UnstableApi
class EncodedPcmLifecycleOwner internal constructor() {
    @Volatile private var active = true
    fun isCurrent(): Boolean = active
    internal fun revoke() { active = false }
}

/** Source-issued evidence for one genuinely consumed complete USAC sample. */
@UnstableApi
enum class UsacTrimClock { NONE, SOURCE_INTERVAL }
@UnstableApi
enum class UsacProcessingRequirement { METADATA_FREE, REQUIRED_UNIDRC, UNSUPPORTED }
@UnstableApi
data class UsacEncodedAccessUnitProof(
    val ordinal: Long, val sourceGeneration: Long, val representationIdentity: String,
    val pts: Long, val dts: Long, val duration: Long, val timeScale: Int,
    val configurationRevision: Long, val complete: Boolean, val restartPoint: Boolean,
    val decoderPreroll: Boolean, val trimStartFrames: Long, val trimEndFrames: Long,
    val sampleSha256: ByteArray,
    /** SOURCE_INTERVAL keeps original PTS and advances by the leading trimmed frames. */
    val trimClock: UsacTrimClock = UsacTrimClock.NONE,
    /** Source guarantees this is the final AU when trailing trim is present. */
    val terminalAfterUnit: Boolean = false,
    /** Frame-clock origin applied after matching the original source timestamp. */
    val presentationOffsetFrames: Long = 0,
)

/** Source authority; ordinal starts at zero for each authorized restart generation. */
@UnstableApi
interface UsacEncodedStreamAuthority : EncodedSourceStreamAuthority {
    fun immutableAudioSpecificConfig(): ByteArray
    val configurationIdentity: String
    fun guaranteesBoundedConsumption(maxAudioBytes: Int): Boolean
    fun isWorkerEpochCurrent(generation: Long, representationIdentity: String, configurationIdentity: String): Boolean
    fun supportsUnprocessedPresentation(): Boolean
    fun processingRequirement(): UsacProcessingRequirement =
        if (supportsUnprocessedPresentation()) UsacProcessingRequirement.METADATA_FREE else UsacProcessingRequirement.UNSUPPORTED
    /** Called immediately after a real non-PEEK consume; never on a replay. */
    fun consumedUsacAccessUnit(stream: SampleStream): UsacEncodedAccessUnitProof?
}

@UnstableApi
sealed interface EncodedPcmAdmission {
    data class Accepted(val candidate: EncodedPcmCandidate, val source: EncodedSourceReceipt,
        val routeRevision: Long, val intentGeneration: Long) : EncodedPcmAdmission
    data class Unavailable(val reason: String) : EncodedPcmAdmission
}

@UnstableApi
sealed interface EncodedPcmOutputCapability {
    data object Available : EncodedPcmOutputCapability
    data object Waiting : EncodedPcmOutputCapability
    data class Unavailable(val reason: String) : EncodedPcmOutputCapability
}

/** Optional formats module supplies actual adapters; planning must not create decoders or outputs. */
@UnstableApi
interface EncodedPcmCandidateProvider {
    fun bindEncodedPcmLifecycle(owner: EncodedPcmLifecycleOwner): Boolean = false
    fun releaseEncodedPcmLifecycle(owner: EncodedPcmLifecycleOwner) {}
    fun queryEncodedPcm(format: Format, route: PlaybackRouteSnapshot): EncodedPcmCandidate?
    fun admitEncodedPcm(candidate: EncodedPcmCandidate, format: Format, stream: SampleStream,
        periodId: MediaSource.MediaPeriodId, route: PlaybackRouteSnapshot, epoch: Long): EncodedPcmAdmission
    /** Pure pre-commit output check. It must not open a device or mint a writable lease. */
    fun queryEncodedPcmOutput(admission: EncodedPcmAdmission.Accepted, sink: AudioSink): EncodedPcmOutputCapability =
        EncodedPcmOutputCapability.Available
    fun createEncodedPcmRenderer(admission: EncodedPcmAdmission.Accepted, sink: AudioSink,
        retirement: PlaybackRetirementRegistry?): Renderer
    /** Release a plan discarded before renderer creation; safe to call repeatedly. */
    fun discardEncodedPcmAdmission(admission: EncodedPcmAdmission.Accepted) {}
}
