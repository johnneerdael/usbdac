package dev.usbdac.formats.essential

import java.math.BigInteger

/** Public correction is relative to the user's request, before backend-specific clamping. */
internal object NativeSeekClock {
    fun validate(epoch: Long, requested: Long, length: NativeBackendLength, method: String, result: NativeSeekResult) {
        if (result.epoch != epoch || result.method != method || result.actualFrame > requested) throw NativeFormatException("Invalid native seek acknowledgment")
        when (length) {
            is NativeBackendLength.ExactKnown -> if (result.actualFrame != requested || result.atEnd != (requested == length.frames))
                throw NativeFormatException("Invalid exact native seek acknowledgment")
            is NativeBackendLength.RenderBounded -> if (result.actualFrame > length.maxFrames || (result.actualFrame < requested && !result.atEnd))
                throw NativeFormatException("Invalid rendered native seek acknowledgment")
        }
    }
    fun discontinuityUs(requestedFrame: Long, result: NativeSeekResult, sampleRate: Int, rawTargetUs: Long? = null): Long? {
        require(requestedFrame >= 0 && sampleRate > 0)
        val actualUs = try { BigInteger.valueOf(result.actualFrame).multiply(BigInteger.valueOf(1_000_000)).divide(BigInteger.valueOf(sampleRate.toLong())).longValueExact() }
        catch (_: ArithmeticException) { throw NativeFormatException("Native seek discontinuity overflow") }
        return if (result.actualFrame != requestedFrame || (result.atEnd && rawTargetUs != null && rawTargetUs != actualUs)) actualUs else null
    }
}
