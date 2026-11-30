package dev.usbdac.formats.essential

import java.math.BigInteger
import java.nio.ByteBuffer

internal data class TrimmedPcm(val ptsUs: Long, val data: ByteBuffer)

/** Compare the exact native timestamp and target in one rational sample domain. */
internal fun trimPreroll(frame: DecodedFrame, timeBaseNumerator: Int, timeBaseDenominator: Int,
    offsetUs: Long, targetUs: Long, rate: Int, channels: Int): TrimmedPcm? {
    require(timeBaseNumerator > 0 && timeBaseDenominator > 0 && rate > 0 && (channels in 1..2 || channels in setOf(6, 8)))
    val million = BigInteger.valueOf(1_000_000)
    val den = BigInteger.valueOf(timeBaseDenominator.toLong())
    val sampleRate = BigInteger.valueOf(rate.toLong())
    val ticks = BigInteger.valueOf(frame.pts).multiply(BigInteger.valueOf(timeBaseNumerator.toLong()))
    val sampleDenominator = den.multiply(million)
    val relativeTarget = BigInteger.valueOf(targetUs).subtract(BigInteger.valueOf(offsetUs))
    val deltaSamplesNumerator = relativeTarget.multiply(den).subtract(ticks.multiply(million)).multiply(sampleRate)
    if (targetUs != Long.MIN_VALUE && deltaSamplesNumerator < sampleDenominator.negate())
        throw NativeFormatException("Seek landed after requested sample")
    val skipped = if (targetUs == Long.MIN_VALUE || deltaSamplesNumerator.signum() <= 0) BigInteger.ZERO
        else deltaSamplesNumerator.add(sampleDenominator).subtract(BigInteger.ONE).divide(sampleDenominator)
    if (skipped >= BigInteger.valueOf(frame.frames.toLong())) return null
    val skip = try { skipped.longValueExact() } catch (_: ArithmeticException) { throw NativeFormatException("Preroll sample overflow") }
    val exactNumerator = ticks.multiply(sampleRate).add(skipped.multiply(den)).multiply(million)
    val exactDenominator = den.multiply(sampleRate)
    val parts = exactNumerator.divideAndRemainder(exactDenominator)
    val relativeUs = if (parts[1].signum() < 0) parts[0].subtract(BigInteger.ONE) else parts[0]
    val timestamp = try { relativeUs.add(BigInteger.valueOf(offsetUs)).longValueExact() }
        catch (_: ArithmeticException) { throw NativeFormatException("Preroll timestamp overflow") }
    val data = frame.pcm.duplicate()
    val byteSkip = try { Math.toIntExact(Math.multiplyExact(skip, channels.toLong() * 4)) }
        catch (_: ArithmeticException) { throw NativeFormatException("Preroll byte overflow") }
    data.position(Math.addExact(data.position(), byteSkip))
    return TrimmedPcm(timestamp, data)
}
