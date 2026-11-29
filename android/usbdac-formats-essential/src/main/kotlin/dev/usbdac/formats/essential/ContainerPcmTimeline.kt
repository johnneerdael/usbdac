package dev.usbdac.formats.essential

import java.io.IOException
import java.math.BigInteger

internal data class ContainerFrameTiming(val numerator: BigInteger, val denominator: BigInteger, val rate: Int) {
    fun atOffset(frames: Int): Long = try {
        numerator.multiply(BigInteger.valueOf(rate.toLong())).add(BigInteger.valueOf(frames.toLong()).multiply(denominator))
            .multiply(BigInteger.valueOf(1000000)).divide(denominator.multiply(BigInteger.valueOf(rate.toLong()))).longValueExact()
    } catch (_: ArithmeticException) { throw IOException("Movie timeline overflow") }
}

/** Identity-presentation movie timeline. Frame timestamps are never inferred from packet order. */
internal class ContainerPcmTimeline(private val packets: IsoBmffPacketReader, identityTimeline: Boolean) {
    private val scale = BigInteger.valueOf(packets.timescale)
    private var packetIndex = 0
    private var submittedPackets = 0
    private var nextNumerator = BigInteger.ZERO
    private var nextDenominator = BigInteger.ONE

    init {
        if (!identityTimeline) throw NativeBackendFailure("movie_presentation_timeline_unqualified", false)
    }

    fun submitted(index: Int) {
        if (index != submittedPackets || index >= packets.packetCount) throw IOException("Movie packet submission order")
        submittedPackets++
    }

    /** Confirm the entire decoded frame against the packet interval and prior frame end. */
    fun accept(frame: NativeTypedFrame): ContainerFrameTiming {
        if (frame.pts == Long.MIN_VALUE || frame.discard || (frame.startSkip ?: 0L) != 0L || (frame.endDiscard ?: 0L) != 0L)
            throw NativeBackendFailure("movie_frame_trim_or_timestamp_unqualified", false)
        val numerator = BigInteger.valueOf(frame.pts).multiply(BigInteger.valueOf(frame.timeNumerator.toLong()))
        val denominator = BigInteger.valueOf(frame.timeDenominator.toLong())
        if (numerator.signum() < 0 || numerator.multiply(nextDenominator) != nextNumerator.multiply(denominator))
            throw IOException("Movie decoded timestamp discontinuity")
        while (packetIndex < submittedPackets) {
            val packet = packets.location(packetIndex)
            val end = Math.addExact(packet.pts, packet.duration)
            if (numerator.multiply(scale) < BigInteger.valueOf(end).multiply(denominator)) break
            packetIndex++
        }
        val packet = if (packetIndex < submittedPackets) packets.location(packetIndex) else throw IOException("Movie frame beyond submitted packet timeline")
        if (numerator.multiply(scale) < BigInteger.valueOf(packet.pts).multiply(denominator)) throw IOException("Movie frame before packet interval")
        val timing = ContainerFrameTiming(nextNumerator, nextDenominator, frame.sampleRate)
        val rate = BigInteger.valueOf(frame.sampleRate.toLong())
        nextNumerator = nextNumerator.multiply(rate).add(BigInteger.valueOf(frame.frameCount.toLong()).multiply(nextDenominator))
        nextDenominator = nextDenominator.multiply(rate)
        val divisor = nextNumerator.gcd(nextDenominator)
        nextNumerator = nextNumerator.divide(divisor); nextDenominator = nextDenominator.divide(divisor)
        val lastSubmitted = packets.location(submittedPackets - 1)
        val submittedEnd = BigInteger.valueOf(Math.addExact(lastSubmitted.pts, lastSubmitted.duration)).multiply(nextDenominator)
        if (nextNumerator.multiply(scale) > submittedEnd) throw IOException("Movie frame exceeds submitted packet timeline")
        return timing
    }

    fun positionUs(): Long = micros(nextNumerator, nextDenominator)
    fun finished(): Boolean {
        if (submittedPackets != packets.packetCount) return false
        val last = packets.location(packets.packetCount - 1)
        return nextNumerator.multiply(scale) == BigInteger.valueOf(Math.addExact(last.pts, last.duration)).multiply(nextDenominator)
    }
    private fun micros(numerator: BigInteger, denominator: BigInteger): Long = try {
        numerator.multiply(BigInteger.valueOf(1000000)).divide(denominator).longValueExact()
    } catch (_: ArithmeticException) { throw IOException("Movie timeline overflow") }
}
