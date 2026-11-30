@file:androidx.annotation.OptIn(androidx.media3.common.util.UnstableApi::class)

package dev.usbdac.player

import dev.usbdac.PlayerPcmContinuation
import dev.usbdac.media3.PlayerPcmTrimSnapshot
import java.nio.ByteBuffer
import java.nio.ByteOrder

/** Single playback-worker owner of transferred trim lookbehind and source suffix. */
internal class PlayerPcmTrimContinuation(snapshot: PlayerPcmTrimSnapshot, private val transform: PlayerPcmContinuation) {
    private val frameBytes = snapshot.frameBytes
    private val snapshotLedgerEpoch = snapshot.transformLedgerEpoch
    private val occurrence = snapshot.sourceNumeric?.occurrence ?: snapshot.nativeBlock?.occurrence
    private var dsdSpan = snapshot.dsdBlock?.evidence?.key
    private fun hasProvenance(): Boolean = occurrence != null || dsdSpan != null
    private val dependencies = dev.usbdac.media3.PlayerPcmTransformDependencies(snapshot.transformLedgerEpoch, snapshot.dependencies, snapshot.summaries)
    private val inputSampleBytes = snapshot.inputSampleBytes
    private val outputSampleBytes = snapshot.outputSampleBytes
    private val channels = snapshot.channels
    private val wireToInput = snapshot.wireToInput
    private val outputFrameBytes = Math.multiplyExact(outputSampleBytes, channels)
    private val repack = inputSampleBytes != outputSampleBytes || wireToInput.indices.any { wireToInput[it] != it }
    private val mapped = if (repack) ByteBuffer.allocateDirect(65_536).order(ByteOrder.LITTLE_ENDIAN) else null
    private val paddingBytes = Math.multiplyExact(snapshot.configuredEndPaddingFrames, frameBytes)
    private val held: ByteBuffer
    private var startTrimFrames = snapshot.remainingStartTrimFrames
    var intentionallyTrimmedStartFrames: Long = snapshot.startTrimmedFrames
        private set
    var intentionallyTrimmedEndFrames: Long? = null
        private set
    private var ending = false
    private var paddingDiscarded = false
    init {
        require(frameBytes > 0 && frameBytes == inputSampleBytes * channels && outputFrameBytes in 1..65_536 &&
            wireToInput.size == channels && wireToInput.toSet() == (0 until channels).toSet() && paddingBytes in 0..8 * 1024 * 1024)
        held = snapshot.claimHeld().order(ByteOrder.LITTLE_ENDIAN)
        require(held.isDirect && held.capacity() >= Math.addExact(paddingBytes, 65_536) &&
            held.position() % frameBytes == 0)
    }

    fun dependencySnapshot(): List<dev.usbdac.media3.PlayerPcmTransformDependency> = dependencies.snapshot()
    fun dependencySummaries(): List<dev.usbdac.media3.PlayerPcmTransformSummary> = dependencies.summaries()

    private fun recordProgress(before: dev.usbdac.PlayerPcmProgress, after: dev.usbdac.PlayerPcmProgress,
        frontier: dev.usbdac.PlayerPcmTransformFrontier) {
        if (!hasProvenance()) return
        if (after.sourceFrames == before.sourceFrames && after.generatedFrames == before.generatedFrames &&
            after.globalAcceptedWireFrames == before.globalAcceptedWireFrames) dependencies.cancelReservation()
        else dependencies.commit(occurrence, null, dsdSpan, before, after, frontier = frontier)
    }
    private fun pumpTransform(): Boolean {
        val before = transform.progress()
        if (hasProvenance()) {
            dependencies.compact(before)
            if (!dependencies.reserve()) return false
        }
        try { transform.pump(1024) } finally {
            if (hasProvenance()) { val frontier = transform.frontier(); recordProgress(before, transform.progress(), frontier); dependencies.compactFrontier(frontier) }
        }
        return true
    }
    private fun processTransform(buffer: ByteBuffer): Boolean {
        if (!hasProvenance()) { transform.write(buffer); return true }
        val before = transform.progress()
        dependencies.compact(before)
        if (!dependencies.reserve()) return false
        val result = try { transform.process(buffer) } catch (failure: Throwable) {
            dependencies.cancelReservation(); throw failure
        }
        val receipt = result.receipt
        if (receipt == null) { dependencies.cancelReservation(); throw result.failure ?: IllegalStateException("transform receipt unavailable") }
        recordProgress(receipt.before, receipt.after, receipt.afterFrontier)
        dependencies.compactFrontier(receipt.afterFrontier)
        result.failure?.let { throw it }
        return true
    }

    /** True only once this exact caller-owned buffer has been copied or transformed. */
    fun consume(input: ByteBuffer, nativeBlock: dev.usbdac.media3.PlayerRetainedNativeBlock? = null,
        dsdBlock: dev.usbdac.media3.PlayerRetainedDsdBlock? = null): Boolean {
        check(!ending)
        require(input.remaining() % frameBytes == 0)
        val startPosition = input.position()
        val heldBeforeFrames = held.position() / frameBytes
        if (dsdBlock != null) dsdSpan = dsdBlock.evidence.key
        val hasBlock = nativeBlock != null || dsdBlock != null
        val before = if (hasBlock) transform.progress() else null
        if (hasBlock) {
            if (nativeBlock != null) require(nativeBlock.key.occurrence == occurrence && nativeBlock.initialPosition <= startPosition)
            if (dsdBlock != null) require(dsdBlock.initialPosition <= startPosition)
            dependencies.compact(checkNotNull(before))
            if (!dependencies.reserve()) return false
        }
        try {
            if (!pumpHeld(false)) return false
            if (startTrimFrames > 0) {
                val skipped = minOf(startTrimFrames, (input.remaining() / frameBytes).toLong()).toInt()
                input.position(Math.addExact(input.position(), Math.multiplyExact(skipped, frameBytes)))
                startTrimFrames -= skipped
                intentionallyTrimmedStartFrames = Math.addExact(intentionallyTrimmedStartFrames, skipped.toLong())
            }
            while (input.hasRemaining()) {
                val bytes = minOf(input.remaining(), held.remaining(), 65_536) / frameBytes * frameBytes
                if (bytes == 0) return false
                val view = input.duplicate().apply { limit(position() + bytes) }
                held.put(view)
                input.position(Math.addExact(input.position(), bytes))
                if (!pumpHeld(false)) return false
            }
            return true
        } finally {
            if (hasBlock) {
                val after = transform.progress()
                val consumed = input.position() - startPosition
                if (consumed == 0) dependencies.cancelReservation() else {
                    val start = if (nativeBlock != null)
                        Math.addExact(nativeBlock.key.sourceFrameStart, ((startPosition - nativeBlock.initialPosition) / frameBytes).toLong())
                    else Math.addExact(checkNotNull(dsdBlock).firstPcmFrame, ((startPosition - dsdBlock.initialPosition) / frameBytes).toLong())
                    val end = Math.addExact(start, (consumed / frameBytes).toLong())
                    // Held and copied frames are an upper bound even when start/end trim
                    // later discards some of them. Never retire the source record before
                    // the converter has passed every frame it could have received.
                    val futureEnd = Math.addExact(checkNotNull(before).sourceFrames,
                        Math.addExact(heldBeforeFrames.toLong(), (consumed / frameBytes).toLong()))
                    dependencies.commit(occurrence, nativeBlock?.key, dsdBlock?.evidence?.key, checkNotNull(before), after, originalSource =
                        dev.usbdac.media3.PcmFrameRange(start, end, dev.usbdac.media3.PcmFrameDomain.SOURCE, snapshotLedgerEpoch),
                        frontier = transform.frontier(), capturedFutureInputEnd = futureEnd)
                }
            }
        }
    }

    private fun pumpHeld(final: Boolean): Boolean {
        if (!pumpTransform()) return false
        held.flip()
        val all = held.limit()
        val playable = if (final) held.remaining() else (held.remaining() - paddingBytes).coerceAtLeast(0)
        held.limit(held.position() + playable)
        return try {
            if (held.hasRemaining()) {
                if (!repack) { if (!processTransform(held)) return false } else {
                    val stage = checkNotNull(mapped)
                    val count = minOf(held.remaining() / frameBytes, stage.capacity() / outputFrameBytes)
                    stage.clear()
                    val base = held.position()
                    repeat(count) { frame ->
                        for (lane in wireToInput) {
                            repeat((outputSampleBytes - inputSampleBytes).coerceAtLeast(0)) { stage.put(0) }
                            val source = base + frame * frameBytes + lane * inputSampleBytes +
                                (inputSampleBytes - outputSampleBytes).coerceAtLeast(0)
                            repeat(minOf(inputSampleBytes, outputSampleBytes)) { stage.put(held.get(source + it)) }
                        }
                    }
                    stage.flip()
                    try { if (!processTransform(stage)) return false } finally {
                        check(stage.position() % outputFrameBytes == 0)
                        held.position(Math.addExact(held.position(), Math.multiplyExact(stage.position() / outputFrameBytes, frameBytes)))
                    }
                }
            }
            !held.hasRemaining()
        } finally {
            held.limit(all)
            held.compact()
        }
    }

    /** Finite EOS discards only the configured final lookbehind, then finishes the converter. */
    fun finish(): Boolean {
        ending = true
        if (!paddingDiscarded) {
            if (!pumpHeld(false)) return false
            intentionallyTrimmedEndFrames = (held.position() / frameBytes).toLong()
            held.clear()
            paddingDiscarded = true
            transform.drain()
        }
        if (!pumpTransform()) return false
        return transform.isDrained()
    }
    fun progress(): dev.usbdac.PlayerPcmProgress = transform.progress()
    fun frontier(): dev.usbdac.PlayerPcmTransformFrontier = transform.frontier()
    fun pumpOwned(): Boolean = pumpTransform()
    fun processOwned(buffer: ByteBuffer): dev.usbdac.PlayerPcmProcessResult = transform.process(buffer)
    fun play() = transform.play()
    fun pause() = transform.pause()
    fun close() { dependencies.cancel(); transform.close() }
}
