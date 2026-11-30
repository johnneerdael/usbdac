package dev.usbdac.formats.essential

import java.nio.ByteBuffer
import java.nio.ByteOrder

/** Bounded incremental prefix for the committed host reader. */
internal object AiffAuStreamProbe {
    private const val LIMIT = 1024 * 1024
    fun u32(bytes: ByteArray, offset: Int): Long =
        ByteBuffer.wrap(bytes, offset, 4).order(ByteOrder.BIG_ENDIAN).int.toLong() and 0xffffffffL
    fun requiredAu(prefix: ByteArray): Int {
        if (prefix.size < 24) return 24
        val offset = u32(prefix, 4)
        if (offset !in 24..LIMIT.toLong()) throw NativeBackendFailure("profile_unqualified", false)
        return maxOf(prefix.size, offset.toInt())
    }
    fun requiredAiff(prefix: ByteArray): Int {
        if (prefix.size < 12) return 12
        val end = Math.addExact(8L, u32(prefix, 4))
        var offset = 12L
        repeat(256) {
            if (offset > LIMIT - 8) throw NativeBackendFailure("resource_limit", false)
            if (prefix.size.toLong() < offset + 8) return (offset + 8).toInt()
            val at = offset.toInt()
            val name = String(prefix, at, 4, Charsets.ISO_8859_1)
            val size = u32(prefix, at + 4)
            val body = Math.addExact(offset, 8)
            val next = Math.addExact(body, Math.addExact(size, size and 1))
            if (next > end) throw NativeFormatException("AIFF chunk extent")
            if (name == "SSND") {
                if (size < 8) throw NativeFormatException("AIFF SSND")
                if (prefix.size.toLong() < body + 8) return (body + 8).toInt()
                val soundOffset = u32(prefix, body.toInt())
                if (soundOffset > size - 8) throw NativeFormatException("AIFF SSND offset")
                val dataStart = Math.addExact(body + 8, soundOffset)
                if (dataStart > LIMIT) throw NativeBackendFailure("resource_limit", false)
                return maxOf(prefix.size, dataStart.toInt())
            }
            if (next > LIMIT) throw NativeBackendFailure("resource_limit", false)
            if (prefix.size.toLong() < next) return next.toInt()
            offset = next
        }
        throw NativeBackendFailure("resource_limit", false)
    }
}
