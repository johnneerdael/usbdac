package dev.usbdac.formats.archive.dsd

import androidx.media3.common.util.UnstableApi
import dev.usbdac.media3.DsdOccurrenceKey
import java.math.BigInteger

enum class DsdConversionPhase { REPLAY_HISTORY, PRESENTATION, CONVERTER_DRAIN }
enum class DsdMappingExactness { UNAVAILABLE, TIMELINE_INTERVAL }

/** A timeline interval, not a claim that a filtered sample uniquely consumed these bits. */
internal data class DsdConversionSpan(val id: Long, val pcmStartFrame: Long, val pcmFrameCount: Int,
    val sourceValidBitStart: Long, val sourceValidBitEndExclusive: Long, val phase: DsdConversionPhase,
    val exactness: DsdMappingExactness, val startRemainder: Long, val endRemainder: Long)

@UnstableApi
internal class DsdConversionMap(val key: DsdOccurrenceKey, val settingsIdentity: String,
    val sourceBitRateHz: Int, val pcmRateHz: Int, val algorithmicDelayByteFrames: Int,
    val replayOriginBit: Long, val discardedPcmPrefix: Long, private val validBits: Long) {
    private var nextId = 0L
    private var nextFrame = discardedPcmPrefix
    private data class Tracked(val span: DsdConversionSpan, var accepted: Int = 0, var discarded: Int = 0, var accounted: Int = 0, var certain: Boolean = true, var retired: Boolean = false)
    private val inFlight = linkedMapOf<Long, Tracked>()
    private val retired = java.util.ArrayDeque<Tracked>()
    var retiredCount: Long = 0; private set
    var retiredPcmFrames: Long = 0; private set
    init {
        require(settingsIdentity.isNotBlank() && sourceBitRateHz > 0 && pcmRateHz > 0 && algorithmicDelayByteFrames >= 0)
        require(replayOriginBit >= 0 && replayOriginBit <= validBits && discardedPcmPrefix >= 0)
    }
    @Synchronized fun spans(): List<DsdConversionSpan> =
        java.util.Collections.unmodifiableList((retired.toList() + inFlight.values).map { it.span }.sortedBy { it.id })
    /** Retain a bounded diagnostic window; outstanding slices remain until explicitly retired. */
    @Synchronized fun hasInFlight(): Boolean = inFlight.isNotEmpty()
    @Synchronized fun find(id: Long): DsdConversionSpan? = (inFlight[id] ?: retired.firstOrNull { it.span.id == id })?.span
    @Synchronized fun progress(id: Long): Triple<Int?, Int?, Boolean>? {
        val tracked = inFlight[id] ?: retired.firstOrNull { it.span.id == id } ?: return null
        return Triple(if (tracked.certain) tracked.accepted else null,
            if (tracked.certain) tracked.discarded else null, tracked.retired)
    }
    private fun account(id: Long, first: Long, frames: Int, discard: Boolean) {
        val tracked = inFlight[id] ?: return
        if (!tracked.certain) return
        if (frames <= 0 || first != tracked.span.pcmStartFrame + tracked.accounted || frames > tracked.span.pcmFrameCount - tracked.accounted) {
            tracked.certain = false; return
        }
        tracked.accounted += frames
        if (discard) tracked.discarded += frames else tracked.accepted += frames
    }
    @Synchronized fun accepted(id: Long, first: Long, frames: Int) = account(id, first, frames, false)
    @Synchronized fun discarded(id: Long, first: Long, frames: Int) = account(id, first, frames, true)
    @Synchronized fun unavailable(id: Long) { inFlight[id]?.certain = false }
    @Synchronized fun retire(id: Long): Boolean {
        val tracked = inFlight.remove(id) ?: return false
        if (tracked.certain) tracked.discarded += tracked.span.pcmFrameCount - tracked.accounted
        tracked.retired = true
        val span = tracked.span
        retiredCount = Math.addExact(retiredCount, 1)
        retiredPcmFrames = Math.addExact(retiredPcmFrames, span.pcmFrameCount.toLong())
        retired.addLast(tracked)
        if (retired.size > 128) retired.removeFirst()
        return true
    }
    @Synchronized fun append(startFrame: Long, frameCount: Int, phase: DsdConversionPhase): DsdConversionSpan {
        require(startFrame == nextFrame && frameCount > 0 && inFlight.size < 4096)
        val end = Math.addExact(startFrame, frameCount.toLong())
        fun point(frame: Long): Pair<Long, Long> {
            val divided = BigInteger.valueOf(frame).multiply(BigInteger.valueOf(sourceBitRateHz.toLong()))
                .divideAndRemainder(BigInteger.valueOf(pcmRateHz.toLong()))
            val absolute = divided[0].add(BigInteger.valueOf(replayOriginBit))
            val clamped = absolute.min(BigInteger.valueOf(validBits)).longValueExact()
            return clamped to divided[1].longValueExact()
        }
        val (start, startPhase) = point(startFrame)
        val (finish, endPhase) = point(end)
        val span = DsdConversionSpan(nextId, startFrame, frameCount, start, finish, phase,
            DsdMappingExactness.UNAVAILABLE, startPhase, endPhase)
        nextId = Math.addExact(nextId, 1); nextFrame = end; inFlight[span.id] = Tracked(span)
        return span
    }
}
