package dev.usbdac.formats.essential

import java.nio.ByteBuffer
import java.nio.ByteOrder

/** Strict Shorten bit header and embedded canonical WAVE geometry, no decode. */
internal object ShortenHeader {
    data class Evidence(val rate: Int, val channels: Int, val bits: Int, val frames: Long)
    fun inspect(bytes: ByteArray): Evidence? {
        return try {
        if (bytes.size < 8 || !bytes.copyOfRange(0, 4).contentEquals("ajkg".toByteArray())) return null
        val version = bytes[4].toInt() and 255; if (version !in 0..3) return null
        var at = 40; var work = 0
        fun bit(): Int { if (at >= bytes.size * 8 || ++work > 1000000) throw IllegalArgumentException(); return (bytes[at / 8].toInt() ushr (7 - at++ % 8)) and 1 }
        fun rice(k: Int): Long {
            if (k !in 0..31) throw IllegalArgumentException()
            var zeros = 0; while (bit() == 0) { zeros++; if (zeros > 65535) throw IllegalArgumentException() }
            var remainder = 0L; repeat(k) { remainder = (remainder shl 1) or bit().toLong() }
            return (zeros.toLong() shl k) or remainder
        }
        fun uint(k: Int): Long = if (version == 0) rice(k) else rice(rice(2).toInt())
        val type = uint(4); val channels = uint(0).toInt()
        var block = 256L; var lpc = 0L; var mean = 0L
        if (version > 0) {
            block = uint(8); lpc = uint(2); mean = uint(0); val skip = uint(1)
            if (skip > 1024) return null
            repeat(skip.toInt()) { repeat(8) { bit() } }
        }
        if (channels !in 1..2 || block !in 1..65535 || lpc > 1024 || mean > 32768 ||
            (block + lpc + mean) * channels * 8 > 4L * 1024 * 1024) return null
        if (rice(2) != 9L) return null
        val headerSize = rice(5); if (headerSize !in 44..4096) return null
        val header = ByteArray(headerSize.toInt()) { rice(8).also { if (it > 255) throw IllegalArgumentException() }.toByte() }
        if (String(header, 0, 4, Charsets.US_ASCII) != "RIFF" || String(header, 8, 4, Charsets.US_ASCII) != "WAVE" ||
            String(header, 12, 4, Charsets.US_ASCII) != "fmt " || String(header, 36, 4, Charsets.US_ASCII) != "data") return null
        val wave = ByteBuffer.wrap(header).order(ByteOrder.LITTLE_ENDIAN)
        val formatSize = wave.getInt(16); val tag = wave.getShort(20).toInt() and 65535; val waveChannels = wave.getShort(22).toInt() and 65535
        val rate = wave.getInt(24); val align = wave.getShort(32).toInt() and 65535; val bits = wave.getShort(34).toInt() and 65535
        val dataSize = wave.getInt(40).toLong() and 0xffffffffL
        if (formatSize != 16 || tag != 1 || waveChannels != channels || rate !in 1..384000 || bits !in setOf(8, 16) ||
            align != channels * bits / 8 || dataSize == 0L || dataSize % align != 0L ||
            (bits == 8 && type != 2L) || (bits == 16 && type !in setOf(3L, 5L))) return null
        Evidence(rate, channels, bits, dataSize / align)
        } catch (_: IllegalArgumentException) { null }
    }
}
