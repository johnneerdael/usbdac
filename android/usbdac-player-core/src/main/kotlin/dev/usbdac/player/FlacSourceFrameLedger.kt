package dev.usbdac.player

import java.math.BigInteger

/** Timing from one actually indexed source AU, not from encrypted sample payload. */
internal data class FlacIndexedAccessUnit(val ptsTicks: Long, val durationTicks: Long, val firstFrame: Long, val frameCount: Int)

/** Exact one-AU/one-output evidence; any merge, split, gap or changed epoch closes this ledger. */
internal class FlacSourceFrameLedger private constructor(
    private val sourceLease: SourceStreamAdmissionIssuer.Stream,
    private val source: AdmittedSampleStream,
    private val timeScale: Int,
    private val sampleRate: Int,
    private val expectedChannels: Int,
    private val streamOffsetUs: Long,
    private val configurationIdentity: Any,
    private val trimIdentity: Any,
    private val table: ProtectedFlacIsoTiming.Table,
    private val allowIndexedStart: Boolean,
    private val resourceCurrent: () -> Boolean,
) {
    internal data class ExactPresentationTime(val floorUs: Long, val remainder: BigInteger, val denominator: BigInteger)
    private var queued = 0
    private var emitted = 0
    private var failed = false
    private var expectedBytesPerSample: Int? = null
    private var lastOutputIdentity: Any? = null
    private var lastOutput: RestartDecodedFrameSpan? = null
    private var lastOutputTimeUs = 0L
    private val million = BigInteger.valueOf(1_000_000)
    private val scale = BigInteger.valueOf(timeScale.toLong())
    private val units get() = table.units
    private fun current() = !failed && source.isCurrentStockAdmission(sourceLease) && resourceCurrent()
    fun isCurrent(): Boolean = current()
    private fun timestampMatches(ticks: Long, timeUs: Long): Boolean {
        val numerator = BigInteger.valueOf(ticks).multiply(million)
        val division = numerator.divideAndRemainder(scale)
        var floor = division[0]
        if (numerator.signum() < 0 && division[1] != BigInteger.ZERO) floor = floor.subtract(BigInteger.ONE)
        val observed = BigInteger.valueOf(timeUs).subtract(BigInteger.valueOf(streamOffsetUs))
        return observed == floor || (division[1] != BigInteger.ZERO && observed == floor.add(BigInteger.ONE))
    }
    /** Called for the actual queued codec input, in decode order, before it can produce output. */
    fun queuedInput(timeUs: Long): Boolean {
        if (queued == 0 && emitted == 0 && allowIndexedStart) {
            val sourceTime = try { Math.subtractExact(timeUs, streamOffsetUs) } catch (_: ArithmeticException) { return fail() }
            val start = table.ordinal(sourceTime) ?: return fail()
            queued = start; emitted = start
        }
        if (!current() || queued >= units.size || !timestampMatches(units[queued].ptsTicks, timeUs)) return fail()
        queued++; return true
    }
    /** Bind only from the actual MediaCodec output format before its first output buffer. */
    fun bindOutputGeometry(rate: Int, channels: Int, bytesPerSample: Int): Boolean {
        if (!current() || rate != sampleRate || channels != expectedChannels || bytesPerSample !in 1..8 || lastOutputIdentity != null) return fail()
        val previous = expectedBytesPerSample
        if (previous != null && previous != bytesPerSample) return fail()
        expectedBytesPerSample = bytesPerSample
        return true
    }
    /** Exact source clock at an indexed frame; floorUs is the only intentional quantization. */
    fun presentationTime(frame: Long): ExactPresentationTime? {
        if (!current()) return null
        val first = units.first()
        val last = units.last()
        val end = try { Math.addExact(last.firstFrame, last.frameCount.toLong()) } catch (_: ArithmeticException) { return null }
        if (frame < first.firstFrame || frame > end) return null
        val rate = BigInteger.valueOf(sampleRate.toLong())
        val denominator = scale.multiply(rate)
        val frameDelta = BigInteger.valueOf(frame).subtract(BigInteger.valueOf(first.firstFrame))
        val numerator = BigInteger.valueOf(first.ptsTicks).multiply(million).multiply(rate)
            .add(frameDelta.multiply(million).multiply(scale))
        val parts = numerator.divideAndRemainder(denominator)
        var floor = parts[0]; var remainder = parts[1]
        if (remainder.signum() < 0) { floor = floor.subtract(BigInteger.ONE); remainder = remainder.add(denominator) }
        val withOffset = floor.add(BigInteger.valueOf(streamOffsetUs))
        return try { ExactPresentationTime(withOffset.longValueExact(), remainder, denominator) } catch (_: ArithmeticException) { null }
    }
    /** Caller supplies the real decoded PCM frame extent; split/merged output is refused. */
    fun output(outputIdentity: Any, timeUs: Long, frameCount: Int, channels: Int, bytesPerSample: Int,
        configuration: Any, trim: Any): RestartDecodedFrameSpan? {
        if (lastOutputIdentity === outputIdentity) {
            val previous = lastOutput
            if (!current() || previous == null || lastOutputTimeUs != timeUs || previous.frameCount != frameCount ||
                channels != expectedChannels || bytesPerSample != expectedBytesPerSample || configuration !== configurationIdentity || trim !== trimIdentity) { fail(); return null }
            return previous
        }
        if (!current() || emitted >= queued || expectedBytesPerSample == null || configuration !== configurationIdentity || trim !== trimIdentity) { fail(); return null }
        val unit = units[emitted]
        if (!timestampMatches(unit.ptsTicks, timeUs) || frameCount != unit.frameCount || channels != expectedChannels || bytesPerSample != expectedBytesPerSample) { fail(); return null }
        emitted++
        return RestartDecodedFrameSpan(unit.firstFrame, frameCount, sampleRate, channels, bytesPerSample, configurationIdentity, trimIdentity).also {
            lastOutputIdentity = outputIdentity; lastOutput = it; lastOutputTimeUs = timeUs
        }
    }
    private fun fail(): Boolean { failed = true; return false }
    companion object {
        /** Only a source-owned clear timing-table proof may supply these indexed entries. */
        fun create(source: AdmittedSampleStream, lease: SourceStreamAdmissionIssuer.Stream, table: ProtectedFlacIsoTiming.Table,
            streamOffsetUs: Long, configurationIdentity: Any, trimIdentity: Any, allowIndexedStart: Boolean, resourceCurrent: () -> Boolean): FlacSourceFrameLedger? {
            if (!source.isCurrentStockAdmission(lease) || table.units.isEmpty()) return null
            return FlacSourceFrameLedger(lease, source, table.timeScale, table.sampleRate, table.channels, streamOffsetUs, configurationIdentity, trimIdentity, table, allowIndexedStart, resourceCurrent)
        }
    }
}
