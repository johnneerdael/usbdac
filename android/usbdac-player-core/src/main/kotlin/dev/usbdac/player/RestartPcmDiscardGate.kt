package dev.usbdac.player

import java.nio.ByteBuffer

/** Source-owned exact decoded-frame span; PTS alone cannot construct this receipt. */
internal data class RestartDecodedFrameSpan(
    val firstSourceFrame: Long,
    val frameCount: Int,
    val sampleRate: Int,
    val channels: Int,
    val bytesPerSample: Int,
    val configurationIdentity: Any,
    val trimIdentity: Any,
    val decodeOnly: Boolean = false,
)

/** Drops only previously accepted whole PCM frames after a source-proven restart seek. */
internal class RestartPcmDiscardGate(
    private val firstUnacceptedFrame: Long,
    private val sampleRate: Int,
    private val channels: Int,
    private val bytesPerSample: Int,
    private val configurationIdentity: Any,
    private val trimIdentity: Any,
) {
    enum class Result { DISCARDED, READY, UNAVAILABLE }
    private var previousEnd: Long? = null
    private var reachedBoundary = false
    private var failed = false
    private data class Active(val identity: Any, val buffer: ByteBuffer, val span: RestartDecodedFrameSpan,
        val limit: Int, val firstPermittedPosition: Int, val result: Result)
    private var active: Active? = null
    private var completedIdentity: Any? = null
    init { require(firstUnacceptedFrame >= 0 && sampleRate > 0 && channels in 1..32 && bytesPerSample in 1..8) }

    /** outputIdentity is a fresh per-output-generation token, not a reusable codec buffer index. */
    fun accept(buffer: ByteBuffer, outputIdentity: Any, span: RestartDecodedFrameSpan): Result {
        val prior = active
        if (completedIdentity === outputIdentity) return fail()
        if (prior != null && prior.identity === outputIdentity) {
            if (prior.buffer !== buffer || prior.limit != buffer.limit() || prior.span != span ||
                prior.span.configurationIdentity !== span.configurationIdentity || prior.span.trimIdentity !== span.trimIdentity ||
                buffer.position() !in prior.firstPermittedPosition..prior.limit) return fail()
            return prior.result
        }
        if (prior != null && prior.result != Result.DISCARDED) return fail()
        if (failed || span.frameCount <= 0 || span.sampleRate != sampleRate || span.channels != channels ||
            span.bytesPerSample != bytesPerSample || span.configurationIdentity !== configurationIdentity || span.trimIdentity !== trimIdentity) return fail()
        val frameBytes = try { Math.multiplyExact(channels, bytesPerSample) } catch (_: ArithmeticException) { return fail() }
        val bytes = try { Math.multiplyExact(span.frameCount, frameBytes) } catch (_: ArithmeticException) { return fail() }
        if (buffer.remaining() != bytes) return fail()
        val end = try { Math.addExact(span.firstSourceFrame, span.frameCount.toLong()) } catch (_: ArithmeticException) { return fail() }
        if (previousEnd != null && previousEnd != span.firstSourceFrame) return fail()
        if (!reachedBoundary && span.firstSourceFrame > firstUnacceptedFrame) return fail()
        if (span.decodeOnly && end > firstUnacceptedFrame) return fail()
        val distance = if (reachedBoundary) 0L else try { Math.subtractExact(firstUnacceptedFrame, span.firstSourceFrame) } catch (_: ArithmeticException) { return fail() }
        val discardFrames = if (span.decodeOnly) span.frameCount.toLong() else if (reachedBoundary) 0L else minOf(span.frameCount.toLong(), distance.coerceAtLeast(0))
        val discardBytes = try { Math.toIntExact(Math.multiplyExact(discardFrames, frameBytes.toLong())) } catch (_: ArithmeticException) { return fail() }
        buffer.position(buffer.position() + discardBytes)
        previousEnd = end
        if (end <= firstUnacceptedFrame && !reachedBoundary) {
            active = Active(outputIdentity, buffer, span, buffer.limit(), buffer.position(), Result.DISCARDED)
            return Result.DISCARDED
        }
        reachedBoundary = true
        active = Active(outputIdentity, buffer, span, buffer.limit(), buffer.position(), Result.READY)
        return Result.READY
    }
    /** Call before MediaCodec may recycle a fully accepted READY buffer. */
    fun acknowledgeConsumed(outputIdentity: Any): Boolean {
        val prior = active ?: return false
        if (prior.identity !== outputIdentity || prior.result != Result.READY || prior.buffer.hasRemaining()) return false
        completedIdentity = outputIdentity; active = null; return true
    }
    private fun fail(): Result { failed = true; return Result.UNAVAILABLE }
}
