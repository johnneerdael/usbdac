package dev.usbdac.media3

import androidx.media3.common.util.UnstableApi

/** Playback-thread-only evidence from the currently owned PCM output. */
@UnstableApi
data class NativeDrainOutput(val identity: Any, val acceptedFrames: Long, val latencyFrames: Long,
    val sampleRate: Int, val numericKind: NativePcmNumericKind, val playedFrames: Long = 0)

@UnstableApi
interface NativeDrainOutputSource { fun nativeDrainOutput(): NativeDrainOutput? }

@UnstableApi
enum class NativeDrainRole { NONE, VERIFIED_INTEGER_PREDECESSOR, DEFERRED_PLAIN_TRACKER }

/** Renderer evidence for a verified predecessor waiting on a format-changing deferred successor. */
@UnstableApi
data class NativeDrainHandoff(val predecessor: NativePcmOccurrence, val successor: NativePcmOccurrence, val sampleRate: Int)

@UnstableApi
interface NativeDrainHandoffSource { fun nativeDrainHandoff(): NativeDrainHandoff? }

/** Fully delivered producer interval; it does not assert presentation. */
@UnstableApi
data class NativeFiniteStartProof(val occurrence: NativePcmOccurrence, val endpoint: NativeFiniteEndpoint,
    val rendererOffsetUs: Long, val deliveredFrames: Long, val deliveredStartFrame: Long = 0) {
    init { require(deliveredStartFrame >= 0 && deliveredFrames >= 0 && deliveredStartFrame <= endpoint.frame &&
        deliveredFrames <= endpoint.frame - deliveredStartFrame) }
}

@UnstableApi
interface NativeFiniteStartSource {
    fun nativeFiniteStartProof(): NativeFiniteStartProof?
    /** True only for an exact normalized predecessor outside the legacy handoff. */
    fun nativeRequiresPresentationRetention(): Boolean = false
}

@UnstableApi
data class NativePreparationOwner(val occurrence: NativePcmOccurrence, val outerPeriodId: androidx.media3.exoplayer.source.MediaSource.MediaPeriodId?,
    val registrationOrder: Long = 0)

@UnstableApi
data class NativePreparationSnapshot(val scope: Any, val revision: Long, val capacity: Int,
    val opened: List<NativePreparationOwner>, val waiting: NativePreparationOwner?)

@UnstableApi
interface NativePreparationEvidenceSource {
    fun bindPreparationOwner(occurrence: NativePcmOccurrence, outerPeriodId: androidx.media3.exoplayer.source.MediaSource.MediaPeriodId)
    fun preparationSnapshot(): NativePreparationSnapshot?
}

@UnstableApi
data class NativePcmIntervalBlock(val occurrence: NativePcmOccurrence, val sourceStart: Long, val frames: Int,
    val sourceTotal: Long, val rendererOffsetUs: Long, val sampleRate: Int, val numericKind: NativePcmNumericKind,
    val retainUnstartedOutput: Boolean = false)

@UnstableApi
data class NativeAcceptedInterval(val occurrence: NativePcmOccurrence, val outputIdentity: Any, val outputStart: Long,
    val outputEnd: Long, val sourceTotal: Long, val acceptedThrough: Long, val rendererOffsetUs: Long,
    val sampleRate: Int, val numericKind: NativePcmNumericKind)

/** Exact native producer delivery, independent of transform and physical acceptance. */
@UnstableApi
data class NativeRetainedSourceTerminal(val occurrence: NativePcmOccurrence, val sourceFrames: Long,
    val sourceStartFrame: Long, val playableFrames: Long, val sourceRate: Int, val rendererOffsetUs: Long)

/** Actual transform output counters; source ingestion is not physical acceptance. */
@UnstableApi
data class NativeTransformedPcmProgress(val occurrence: NativePcmOccurrence, val outputIdentity: Any,
    val playableIngested: Long, val generatedWireFrames: Long, val acceptedWireFrames: Long,
    val playedWireFrames: Long, val wireRate: Int, val outputEpoch: Long)

/** Whole single-occurrence transform terminal; wire frames are never labelled source frames. */
@UnstableApi
data class NativeTransformedPcmTerminal(val occurrence: NativePcmOccurrence, val outputIdentity: Any,
    val sourceFrames: Long, val sourceRate: Int, val wireFrames: Long, val wireRate: Int,
    val acceptedWireFrames: Long, val playedWireFrames: Long, val outputEpoch: Long, val rendererOffsetUs: Long,
    val predecessorAcceptedWireFrames: Long = 0, val predecessorPlayedWireFrames: Long? = 0,
    val acceptedPresentationUnknown: Boolean = false, val sourceStartFrame: Long = 0,
    val sourceEndFrame: Long = sourceFrames, val playableFrames: Long = sourceFrames,
    val intentionalStartDiscardFrames: Long = 0, val intentionalEndDiscardFrames: Long = 0)

@UnstableApi
interface NativePcmIntervalSink {
    fun beginNativeInterval(block: NativePcmIntervalBlock, buffer: java.nio.ByteBuffer)
    fun finishNativeIntervalBlock(buffer: java.nio.ByteBuffer)
    fun sealNativeInterval(occurrence: NativePcmOccurrence)
    fun acceptedNativeInterval(occurrence: NativePcmOccurrence): NativeAcceptedInterval?
}
