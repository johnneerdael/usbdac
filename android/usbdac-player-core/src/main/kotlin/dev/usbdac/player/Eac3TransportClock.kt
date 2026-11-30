package dev.usbdac.player

import java.io.IOException
import java.math.BigInteger

/** Separate witnessed Ac3Reader timestamp behavior from independent-frame presentation time. */
internal class Eac3TransportClock {
    companion object {
        /** Unwrap only against a witnessed previous anchor; ties remain ambiguous. */
        fun unwrapPts33(raw: Long, previous: Long): Long {
            val wrap = 1L shl 33
            if (raw !in 0 until wrap) throw IOException("eac3_ts_pts_range")
            val target = BigInteger.valueOf(previous); val period = BigInteger.valueOf(wrap)
            val rawValue = BigInteger.valueOf(raw)
            val base = target.subtract(rawValue).divide(period)
            val candidates = (-1L..1L).map { rawValue.add(base.add(BigInteger.valueOf(it)).multiply(period)) }
            val ranked = candidates.sortedBy { it.subtract(target).abs() }
            if (ranked[0].subtract(target).abs() == ranked[1].subtract(target).abs()) throw IOException("eac3_ts_pts_unwrap_ambiguous")
            return try { ranked[0].longValueExact() } catch (_: ArithmeticException) { throw IOException("eac3_ts_clock_overflow") }
        }
        fun adjustedPtsUs(unwrapped: Long, timestampOffsetUs: Long): Long = try {
            BigInteger.valueOf(unwrapped).multiply(BigInteger.valueOf(1_000_000)).divide(BigInteger.valueOf(90_000))
                .add(BigInteger.valueOf(timestampOffsetUs)).longValueExact()
        } catch (_: ArithmeticException) { throw IOException("eac3_ts_clock_overflow") }
    }
    private var rate = 0
    private var originUs: Long? = null
    private var presentationFrames = 0L
    private var sliceStartUs: Long? = null
    private var sliceBlocks = 0
    private var transportUs: Long? = null
    data class Interval(val startUs: Long, val endUs: Long)
    private fun presentationAt(frame: Long): Long {
        val origin = originUs ?: throw IOException("eac3_ts_pts_anchor_missing")
        return try { BigInteger.valueOf(origin).add(BigInteger.valueOf(frame).multiply(BigInteger.valueOf(1_000_000))
            .divide(BigInteger.valueOf(rate.toLong()))).longValueExact() }
        catch (_: ArithmeticException) { throw IOException("eac3_ts_clock_overflow") }
    }
    /** [anchorUs] is an already witnessed, unwrapped and adjusted PES timestamp, when one takes effect here. */
    fun observe(frame: Eac3FrameSyntax.Frame, actualStockTimeUs: Long, anchorUs: Long?): Interval {
        if (frame.type !in 0..1 || frame.rate <= 0 || frame.blocks !in setOf(1, 2, 3, 6)) throw IOException("eac3_ts_clock_geometry")
        if (rate != 0 && frame.rate != rate) throw IOException("eac3_ts_clock_rate_changed")
        if (rate == 0) rate = frame.rate
        if (originUs == null) {
            if (frame.type != 0 || anchorUs == null) throw IOException("eac3_ts_pts_anchor_missing")
            originUs = anchorUs; transportUs = anchorUs
        } else if (anchorUs != null) {
            val expected = if (frame.type == 0) presentationAt(presentationFrames)
                else sliceStartUs ?: throw IOException("eac3_ts_dependent_without_independent")
            if (anchorUs != expected) throw IOException("eac3_ts_pts_discontinuity")
            transportUs = anchorUs
        }
        if (actualStockTimeUs != transportUs) throw IOException("eac3_ts_stock_clock_mismatch")
        if (frame.type == 1 && frame.blocks != sliceBlocks) throw IOException("eac3_ts_dependent_geometry")
        if (frame.type == 0) sliceBlocks = frame.blocks
        val sampleFrames = frame.blocks * 256
        val start = if (frame.type == 0) presentationAt(presentationFrames).also { sliceStartUs = it }
            else sliceStartUs ?: throw IOException("eac3_ts_dependent_without_independent")
        if (frame.type == 0) presentationFrames = try { Math.addExact(presentationFrames, sampleFrames.toLong()) }
            catch (_: ArithmeticException) { throw IOException("eac3_ts_clock_overflow") }
        val end = presentationAt(presentationFrames)
        transportUs = try { Math.addExact(checkNotNull(transportUs), sampleFrames.toLong() * 1_000_000 / rate) }
            catch (_: ArithmeticException) { throw IOException("eac3_ts_clock_overflow") }
        return Interval(start, end)
    }
}
