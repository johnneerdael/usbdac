package dev.usbdac.media3

import androidx.media3.common.util.UnstableApi

/** Worker-issued ID; it is not authority and cannot be compared across source epochs. */
@UnstableApi
data class DsdConversionSpanIdentity(val sourceEpoch: Long, val spanId: Long) {
    init { require(sourceEpoch > 0 && spanId >= 0) }
}

/** Identity paired with the admitted occurrence before normalized PCM publication. */
@UnstableApi
data class DsdConversionSpanKey(val occurrence: DsdOccurrenceKey, val identity: DsdConversionSpanIdentity) {
    init { require(identity.sourceEpoch == occurrence.sourceEpoch) }
}

@UnstableApi
enum class DsdConversionSpanPhase { REPLAY_HISTORY, PRESENTATION, CONVERTER_DRAIN }
@UnstableApi
enum class DsdConversionExactness { UNAVAILABLE, TIMELINE_INTERVAL }

/** A rational timeline interval, never a claim that filtered samples uniquely consumed those bits. */
@UnstableApi
data class DsdConversionSpanEvidence(val key: DsdConversionSpanKey, val settingsIdentity: String,
    val sourceBitRateHz: Int, val pcmRateHz: Int, val algorithmicDelayByteFrames: Int,
    val replayOriginBit: Long, val discardedPcmPrefix: Long, val pcmStartFrame: Long,
    val pcmFrameCount: Int, val sourceValidBitStart: Long, val sourceValidBitEndExclusive: Long,
    val startRemainder: Long, val endRemainder: Long, val phase: DsdConversionSpanPhase,
    val exactness: DsdConversionExactness) {
    init {
        require(settingsIdentity.isNotBlank() && settingsIdentity.length <= 1024 && sourceBitRateHz > 0 && pcmRateHz > 0 &&
            algorithmicDelayByteFrames >= 0 && replayOriginBit >= 0 && discardedPcmPrefix >= 0)
        require(startRemainder < pcmRateHz && endRemainder < pcmRateHz)
        require(pcmStartFrame >= 0 && pcmFrameCount > 0 && sourceValidBitStart >= 0 &&
            sourceValidBitEndExclusive >= sourceValidBitStart && startRemainder >= 0 && endRemainder >= 0)
    }
}

/** Null counters mean output acceptance became uncertain or was not observable. */
@UnstableApi
data class DsdConversionSpanProgress(val key: DsdConversionSpanKey, val acceptedProducerPcmFrames: Int?,
    val discardedPcmFrames: Int?, val retired: Boolean) {
    init { require(acceptedProducerPcmFrames == null || acceptedProducerPcmFrames >= 0); require(discardedPcmFrames == null || discardedPcmFrames >= 0) }
}

/** Optional nonblocking map lookup. Accepted slices retain the same key and their PCM offset/count. */
@UnstableApi
interface DsdConversionEvidenceSource : DsdPcmAcceptanceListener {
    fun dsdConversionSpan(expected: DsdConversionSpanKey): DsdConversionSpanEvidence?
    fun dsdConversionProgress(expected: DsdConversionSpanKey): DsdConversionSpanProgress?
    /** Call after all accepted/discarded slices for this block are accounted. */
    fun retireDsdConversionSpan(expected: DsdConversionSpanKey): Boolean
}

/** Receives producer-output acceptance only; this never claims USB presentation. */
@UnstableApi
interface DsdPcmAcceptanceListener {
    fun accepted(key: DsdConversionSpanKey, firstPcmFrame: Long, acceptedFrames: Int)
    fun discarded(key: DsdConversionSpanKey, firstPcmFrame: Long, discardedFrames: Int)
    fun unavailable(key: DsdConversionSpanKey)
}

/** Optional production sink tag. A false result means acceptance evidence is unavailable. */
@UnstableApi
interface DsdPcmProvenanceSink {
    fun beginDsdPcmBlock(evidence: DsdConversionSpanEvidence, buffer: java.nio.ByteBuffer,
        firstPcmFrame: Long, frameCount: Int, listener: DsdPcmAcceptanceListener): Boolean
    fun endDsdPcmBlock(key: DsdConversionSpanKey, discardedFrames: Int)
    /** Mark acceptance uncertain and release this tag; never claims zero discard. */
    fun abandonDsdPcmBlock(key: DsdConversionSpanKey)
}

/** Latest fully accounted producer block; not an original-bit presentation position. */
@UnstableApi
data class DsdConvertedPcmSnapshot(val original: OriginalDsdReport,
    val span: DsdConversionSpanEvidence, val progress: DsdConversionSpanProgress, val conversionEnded: Boolean = false) {
    init { require(original.key == span.key.occurrence && progress.key == span.key) }
}

@UnstableApi
interface DsdConvertedPcmEvidenceSource { fun dsdConvertedPcmSnapshot(): DsdConvertedPcmSnapshot? }
