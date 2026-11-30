package dev.usbdac.media3

import androidx.annotation.RestrictTo
import dev.usbdac.PlayerTerminalBoundary

/** Private transport for a sink-issued drain witness and its subsequent detachment. */
@RestrictTo(RestrictTo.Scope.LIBRARY_GROUP)
interface PlayerRolloverSink {
    fun capturePlayerTerminalBoundary(revision: Long): PlayerTerminalBoundary?
    fun detachPlayerRetainedLeg(boundary: PlayerTerminalBoundary): OpenedOutput
    fun bindPlayerSuccessor(identity: Any?, revision: Long, sameSinkTransition: Boolean = false)
    /** Detach a failed plain PCM leg only when its accepted prefix and remaining input are known. */
    fun detachFailedClearOutput(buffer: java.nio.ByteBuffer, originalPosition: Int): PlayerClearPcmFailureReceipt? = null
    /** Candidate trim state; only a successful frozen detach seals and transfers its storage. */
    fun mayPumpRetainedOrigins(): Boolean = true
    fun hasRetainedOriginInput(buffer: java.nio.ByteBuffer): Boolean = false
    fun writeRetainedOrigin(buffer: java.nio.ByteBuffer, mapping: PlayerPcmFrameMapping, progress: () -> dev.usbdac.PlayerPcmProgress,
        process: (java.nio.ByteBuffer) -> dev.usbdac.PlayerPcmProcessResult): Boolean = false
    fun advanceRetainedOrigins(frontier: dev.usbdac.PlayerPcmTransformFrontier) = Unit
    fun cancelRetainedOrigins(reason: OriginCancellation) = Unit
    fun noteRetainedNativeInput(buffer: java.nio.ByteBuffer, completed: Boolean) = Unit
    fun retainedNativeBlock(): PlayerRetainedNativeBlock? = null
    fun retainedDsdBlock(): PlayerRetainedDsdBlock? = null
    fun retainedNativeSourceTerminal(occurrence: NativePcmOccurrence): NativeRetainedSourceTerminal? = null
    fun playerTransformDependencies(): List<PlayerPcmTransformDependency> = emptyList()
    fun playerTransformedNativeProgress(): NativeTransformedPcmProgress? = null
    fun playerTransformedNativeTerminal(occurrence: NativePcmOccurrence): NativeTransformedPcmTerminal? = null
    fun captureFailedPlayerTrim(buffer: java.nio.ByteBuffer): PlayerPcmTrimSnapshot? = null
    fun detachFrozenPlayerPcm(buffer: java.nio.ByteBuffer, snapshot: PlayerPcmTrimSnapshot): OpenedOutput? = null
}

@RestrictTo(RestrictTo.Scope.LIBRARY_GROUP)
data class PlayerRetainedDsdBlock(val evidence: DsdConversionSpanEvidence, val firstPcmFrame: Long, val initialPosition: Int)

@RestrictTo(RestrictTo.Scope.LIBRARY_GROUP)
data class PlayerRetainedNativeBlock(val key: NativePcmBlockKey, val initialPosition: Int)

@RestrictTo(RestrictTo.Scope.LIBRARY_GROUP)
class PlayerPcmTrimSnapshot internal constructor(
    private var held: java.nio.ByteBuffer?,
    private val heldPosition: Int,
    private val heldLimit: Int,
    val remainingStartTrimFrames: Long,
    val configuredEndPaddingFrames: Int,
    val sourceCapturedFrames: Long,
    val startTrimmedFrames: Long,
    val sourceFedFrames: Long,
    val physicalAcceptanceCertain: Boolean,
    val presentationAnchorUs: Long,
    val frameBytes: Int,
    val inputSampleBytes: Int,
    val outputSampleBytes: Int,
    val channels: Int,
    wireToInput: List<Int>,
    val processedLayout: PcmLayoutDescriptor?,
    val sourceNumeric: PcmNumericDescriptor?,
    val nativeBlock: NativePcmBlockKey?,
    val dsdBlock: PlayerRetainedDsdBlock?,
    val transformLedgerEpoch: Long,
    dependencies: List<PlayerPcmTransformDependency>,
    summaries: List<PlayerPcmTransformSummary>,
    val sampleRate: Int,
    val sourcePosition: Int,
    val sourceLimit: Int,
) {
    val wireToInput: List<Int> = java.util.Collections.unmodifiableList(wireToInput.toList())
    val dependencies: List<PlayerPcmTransformDependency> = java.util.Collections.unmodifiableList(dependencies.toList())
    val summaries: List<PlayerPcmTransformSummary> = java.util.Collections.unmodifiableList(summaries.toList())
    private var sealed = false
    internal fun seal(expected: java.nio.ByteBuffer): Boolean {
        if (sealed || held !== expected || expected.position() != heldPosition || expected.limit() != heldLimit) return false
        sealed = true
        return true
    }
    /** One-shot transfer of the sink's detached lookbehind allocation. */
    fun claimHeld(): java.nio.ByteBuffer {
        check(sealed)
        return checkNotNull(held).also { held = null }
    }
}

@RestrictTo(RestrictTo.Scope.LIBRARY_GROUP)
data class PlayerClearPcmFailureReceipt(val output: OpenedOutput, val buffer: java.nio.ByteBuffer,
    val inputStart: Int, val suffixPosition: Int, val acceptedPrefixFrames: Long, val sampleRate: Int)

/** Player-only nonblocking gate, consulted before an output can be opened for staged PCM. */
@RestrictTo(RestrictTo.Scope.LIBRARY_GROUP)
interface PlayerRolloverOutputSource {
    /** Playback-worker advancement of an adopted converter, bounded in physical frames. */
    fun pumpPlayerOutput(output: OpenedOutput, maxWireFrames: Int) = Unit
    fun playerOutputReady(request: dev.usbdac.StreamRequest, layout: PcmLayoutRequest?, identity: Any?, revision: Long): Boolean
    fun preparePlayerTransition(sink: PlayerRolloverSink, identity: Any, revision: Long): PlayerTransitionResult
    fun playerGainReady(output: OpenedOutput): Boolean
}

@RestrictTo(RestrictTo.Scope.LIBRARY_GROUP)
enum class PlayerTransitionResult { WAIT, RETAINED, UNAVAILABLE }
