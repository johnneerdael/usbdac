package dev.usbdac.formats.essential

import androidx.media3.common.C
import java.nio.ByteBuffer
import java.nio.ByteOrder

/** Read only bounded RIFF/WAVE chunk headers and PCM format metadata, never audio data. */
internal object RiffHeaderProbe {
    fun established(length: Long, readAt: (Long, ByteArray, Int, Int) -> Int, cancelled: () -> Boolean): Boolean {
        fun read(offset: Long, size: Int): ByteArray? {
            if (offset < 0 || size < 0 || offset > length || size.toLong() > length - offset) return null
            val result = ByteArray(size); var done = 0
            while (done < size) {
                if (cancelled()) return null
                val n = readAt(offset + done, result, done, size - done)
                if (n == C.RESULT_END_OF_INPUT || n <= 0 || n > size - done) return null
                done += n
            }
            return result
        }
        fun text(bytes: ByteArray, at: Int) = String(bytes, at, 4, Charsets.US_ASCII)
        fun u32(bytes: ByteArray, at: Int) = ByteBuffer.wrap(bytes, at, 4).order(ByteOrder.LITTLE_ENDIAN).int.toLong() and 0xffffffffL
        val header = read(0, 12) ?: return false
        if (text(header, 0) != "RIFF" || text(header, 8) != "WAVE" || u32(header, 4) + 8 != length) return false
        var at = 12L; var chunks = 0; var format = false; var data = false
        while (at < length) {
            if (++chunks > 128 || length - at < 8) return false
            val chunk = read(at, 8) ?: return false; val size = u32(chunk, 4); val payload = at + 8
            if (size > length - payload) return false
            when (text(chunk, 0)) {
                "fmt " -> {
                    if (format || size !in 16..4096) return false
                    val fmt = ByteBuffer.wrap(read(payload, 16) ?: return false).order(ByteOrder.LITTLE_ENDIAN)
                    val encoding = fmt.short.toInt() and 65535; val channels = fmt.short.toInt() and 65535; val rate = fmt.int
                    fmt.int; val block = fmt.short.toInt() and 65535; val bits = fmt.short.toInt() and 65535
                    if (encoding !in setOf(1, 3) || channels !in 1..32 || rate <= 0 || bits !in setOf(8, 16, 24, 32) || block != channels * (bits / 8)) return false
                    format = true
                }
                "data" -> { if (data) return false; data = true }
            }
            val padding = size and 1L
            if (padding > length - payload - size) return false
            at = payload + size + padding
        }
        return at == length && format && data
    }
}
