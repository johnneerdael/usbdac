package dev.usbdac.formats.essential

import java.io.IOException
import java.nio.ByteBuffer
import java.nio.ByteOrder

internal class FlacLayoutMissing : IOException("FLAC multichannel mask absent")

/** Original FLAC metadata, before the demuxer consumes/deletes channel-mask comments. */
internal object FlacLayoutEvidence {
    fun inspect(input: NativeHostIo, expectedChannels: Int, interrupted: () -> Boolean = { false }): Int {
        var bytesRead = 0; var blocks = 0; var found: Int? = null
        fun exact(size: Int): ByteArray {
            if (size < 0 || size > 262144 - bytesRead || input.isCancelled() || interrupted()) throw NativeFormatException("FLAC metadata limit or cancellation")
            val out = ByteArray(size); var done = 0
            while (done < size) { if (input.isCancelled() || interrupted()) throw IOException("FLAC metadata cancelled"); val n = input.read(out, done, size - done); if (n <= 0 || n > size - done) throw IOException("Truncated FLAC metadata"); done += n }
            bytesRead += size; return out
        }
        if (!exact(4).contentEquals("fLaC".toByteArray())) throw NativeFormatException("FLAC signature")
        var last = false
        while (!last) {
            if (++blocks > 64) throw NativeFormatException("FLAC metadata blocks")
            val h = exact(4); last = h[0].toInt() and 0x80 != 0
            val type = h[0].toInt() and 0x7f; val size = ((h[1].toInt() and 255) shl 16) or ((h[2].toInt() and 255) shl 8) or (h[3].toInt() and 255)
            if (type > 6) throw NativeFormatException("Unsupported FLAC metadata block")
            val block = exact(size)
            if (blocks == 1 && (type != 0 || size != 34)) throw NativeFormatException("FLAC STREAMINFO")
            if (blocks == 1 && (((ByteBuffer.wrap(block, 10, 8).order(ByteOrder.BIG_ENDIAN).long ushr 41) and 7) + 1).toInt() != expectedChannels)
                throw NativeFormatException("FLAC channel count changed")
            if (blocks > 1 && type == 0) throw NativeFormatException("Duplicate FLAC STREAMINFO")
            if (type == 4) {
                val b = ByteBuffer.wrap(block).order(ByteOrder.LITTLE_ENDIAN)
                fun sized(): ByteArray {
                    if (b.remaining() < 4) throw NativeFormatException("FLAC comment length")
                    val n = b.int.toLong() and 0xffffffffL
                    if (n > 65536 || n > b.remaining()) throw NativeFormatException("FLAC comment bounds")
                    return ByteArray(n.toInt()).also(b::get)
                }
                sized()
                if (b.remaining() < 4) throw NativeFormatException("FLAC comment count")
                val count = b.int.toLong() and 0xffffffffL
                if (count > 4096) throw NativeFormatException("FLAC comment count")
                repeat(count.toInt()) {
                    if (interrupted() || input.isCancelled()) throw IOException("FLAC metadata cancelled")
                    val comment = sized(); val equals = comment.indexOf('='.code.toByte())
                    if (equals <= 0 || (0 until equals).any { (comment[it].toInt() and 255) !in 0x20..0x7d }) throw NativeFormatException("FLAC comment field")
                    val name = String(comment, 0, equals, Charsets.US_ASCII)
                    if (name.equals("WAVEFORMATEXTENSIBLE_CHANNEL_MASK", ignoreCase = true)) {
                        if (found != null) throw NativeFormatException("Duplicate FLAC channel mask")
                        val value = comment.copyOfRange(equals + 1, comment.size)
                        if (value.size < 3 || value[0] != '0'.code.toByte() || value[1] !in byteArrayOf('x'.code.toByte(), 'X'.code.toByte())) throw NativeFormatException("Invalid FLAC channel mask")
                        var mask = 0L
                        for (i in 2 until value.size) {
                            if ((i and 255) == 0 && (interrupted() || input.isCancelled())) throw IOException("FLAC metadata cancelled")
                            val ch = value[i].toInt() and 255
                            val digit = when (ch) { in 48..57 -> ch - 48; in 65..70 -> ch - 55; in 97..102 -> ch - 87; else -> throw NativeFormatException("Invalid FLAC channel mask") }
                            if (mask > (0xffffffffL - digit) / 16) throw NativeFormatException("FLAC channel mask overflow")
                            mask = mask * 16 + digit
                        }
                        found = mask.toInt()
                    }
                }
                if (b.hasRemaining()) throw NativeFormatException("Trailing FLAC comment bytes")
            }
        }
        val mask = found ?: throw FlacLayoutMissing()
        if (mask !in setOf(0x003f, 0x060f, 0x063f) || Integer.bitCount(mask) != expectedChannels)
            throw NativeFormatException("FLAC multichannel mask unsupported")
        return mask
    }
}
