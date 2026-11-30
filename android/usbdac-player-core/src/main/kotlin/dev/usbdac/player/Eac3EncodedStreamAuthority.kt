package dev.usbdac.player

import androidx.media3.common.util.UnstableApi
import androidx.media3.exoplayer.source.SampleStream

/** Revocable source-owned proof for the exact selected resource occurrence. */
@UnstableApi
class Eac3SourceBinding internal constructor(val protocol: String, val sourceEpoch: Long,
    val loadTaskId: Long, val trackId: Long, val extractorTrackId: Int, val sampleDescriptionIndex: Int,
    val dataSourceOwner: Long, val openSession: Long, val playlist: android.net.Uri,
    val snapshotRevision: Long, val mediaSequence: Long, val partIndex: Int?, val discontinuity: Long,
    val initUri: android.net.Uri, val initOffset: Long, val initLength: Long,
    val extractorGeneration: Long, val effectiveUri: android.net.Uri, val sampleOffset: Long, val sampleSize: Int,
    val extractorTimeUs: Long, val timestampOffsetUs: Long,
    internal val periodIdentity: Any, private val live: () -> Boolean,
    private val retain: () -> Boolean, private val release: () -> Unit) {
    fun isCurrent(): Boolean = live()
    fun retainForOutput(): Boolean = retain()
    fun releaseOutput() = release()
}

/** Exact source-issued fragment sample evidence; the decoder must validate the complete group. */
@UnstableApi
class Eac3EncodedAccessUnitProof internal constructor(
    val sourceGeneration: Long, val representationIdentity: String,
    val sampleTimeUs: Long, val mediaTime: Long, val duration: Long, val timeScale: Int,
    val sampleRate: Int, val channelsMode: Int, val lfe: Boolean,
    val dependentFieldRaw: Int, val locations: Int, val joc: Boolean,
    val trackId: Long, val sampleDescriptionIndex: Int, initializationDigest: ByteArray,
    configuration: ByteArray, digest: ByteArray, val sourceBinding: Eac3SourceBinding? = null,
) {
    private val initializationDigest = initializationDigest.copyOf()
    private val configuration = configuration.copyOf()
    private val digest = digest.copyOf()
    fun initializationDigest(): ByteArray = initializationDigest.copyOf()
    fun dec3(): ByteArray = configuration.copyOf()
    fun sampleSha256(): ByteArray = digest.copyOf()
    fun isCurrent(): Boolean = sourceBinding?.isCurrent() != false
}

@UnstableApi
class Eac3FirstSample internal constructor(payload: ByteArray, val proof: Eac3EncodedAccessUnitProof) {
    private val payload = payload.copyOf()
    fun bytes(): ByteArray = payload.copyOf()
}

/** Captured by the selected source before the first preparation or renderer read. */
@UnstableApi
class Eac3RestartCheckpoint internal constructor(
    val sourceEpoch: Long, val seekRevision: Long, val requestedStartUs: Long,
    internal val periodIdentity: Any, internal val sourceReceipt: EncodedSourceReceipt,
    private val live: () -> Boolean,
) {
    fun isCurrent(): Boolean = sourceReceipt.isCurrent() && live()
}

@UnstableApi
enum class Eac3WaitingReason { SOURCE_OBSERVATION, FIRST_COMPLETE_GROUP }

@UnstableApi
sealed interface Eac3SourceReadiness {
    data class Ready(val checkpoint: Eac3RestartCheckpoint) : Eac3SourceReadiness
    data class Waiting(val sourceEpoch: Long, val reason: Eac3WaitingReason, val deadlineNs: Long) : Eac3SourceReadiness
    data class Unavailable(val sourceEpoch: Long, val reason: String) : Eac3SourceReadiness
}

@UnstableApi
interface Eac3EncodedStreamAuthority : EncodedSourceStreamAuthority {
    /** Captures a pre-read zero-consumption checkpoint; never advances the stream. */
    fun captureInitialCheckpoint(stream: SampleStream): Eac3RestartCheckpoint? = null
    /** Side-effect-free proof query; no stream read or DRM session mutation. */
    fun eac3Readiness(stream: SampleStream): Eac3SourceReadiness =
        Eac3SourceReadiness.Unavailable(receipt.generation, "eac3_source_readiness_unavailable")
    /** Retained first original sample proof, available only at an exact replay restart. */
    fun firstEac3AccessUnit(stream: SampleStream): Eac3FirstSample? = null
    /** Explicit preparation-only resolution of a previously consumed pending observation. */
    fun resolvePendingEac3AccessUnit(stream: SampleStream): Eac3EncodedAccessUnitProof? = null
    /** Transfer a previously captured owned original sample to the decoder, if replay owns one. */
    fun consumedEac3Origin(stream: SampleStream): Eac3OwnedOrigin? = null
    /** Returns the proof for the most recent original non-peek read exactly once. */
    fun consumedEac3AccessUnit(stream: SampleStream): Eac3EncodedAccessUnitProof?
}
