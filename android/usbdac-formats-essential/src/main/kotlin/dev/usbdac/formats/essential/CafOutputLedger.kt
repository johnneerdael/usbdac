package dev.usbdac.formats.essential

/** Source-domain valid-frame interval for zero-priming CAF; decoder padding is intersected once. */
internal class CafOutputLedger(private val validFrames: Long, remainder: Int, startFrame: Long, private val channels: Int) {
    private var next = startFrame
    private var previousRawEnd: Long? = null
    private val nominalEnd = try { Math.addExact(validFrames, remainder.toLong()) } catch (_: ArithmeticException) { throw NativeFormatException("CAF nominal interval overflow") }
    init { require(validFrames > 0 && remainder >= 0 && startFrame in 0..validFrames && channels in 1..2) }
    fun clip(frame: DecodedFrame): DecodedFrame? {
        if (frame.pts < 0) throw NativeFormatException("CAF frame has invalid timestamp")
        val end = try { Math.addExact(frame.pts, frame.frames.toLong()) } catch (_: ArithmeticException) { throw NativeFormatException("CAF frame interval overflow") }
        if (end > nominalEnd) throw NativeFormatException("CAF decoded output exceeds nominal interval")
        previousRawEnd?.let { if (frame.pts != it) throw NativeFormatException("CAF decoded frame discontinuity") }
        previousRawEnd = end
        if (end <= next || next >= validFrames) return null
        if (frame.pts > next) throw NativeFormatException("CAF decoded frame gap")
        val stop = minOf(end, validFrames)
        if (stop <= next) return null
        val skip = next - frame.pts
        val count = stop - next
        val offset = try { Math.toIntExact(Math.multiplyExact(skip, channels.toLong() * 4)) } catch (_: ArithmeticException) { throw NativeFormatException("CAF PCM offset overflow") }
        val length = try { Math.toIntExact(Math.multiplyExact(count, channels.toLong() * 4)) } catch (_: ArithmeticException) { throw NativeFormatException("CAF PCM length overflow") }
        val data = frame.pcm.duplicate()
        if (offset < 0 || length < 0 || offset > data.remaining() - length) throw NativeFormatException("CAF PCM interval outside block")
        data.position(data.position() + offset); data.limit(data.position() + length)
        val first = next; next = stop
        return DecodedFrame(first, count.toInt(), data.slice().asReadOnlyBuffer())
    }
    fun finish() { if (next != validFrames) throw NativeFormatException("CAF decoded output underflow: expected $validFrames, reached $next") }
}
