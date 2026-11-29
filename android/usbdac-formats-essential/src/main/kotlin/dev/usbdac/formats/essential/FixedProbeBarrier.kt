package dev.usbdac.formats.essential

import dev.usbdac.sourceio.OwnedLocalInputLease
import java.io.IOException
import java.nio.ByteBuffer
import java.nio.ByteOrder

/** Recognize a complete top-level movie envelope without reading its media extents. */
@androidx.annotation.OptIn(androidx.media3.common.util.UnstableApi::class)
internal object FixedProbeBarrier {
    fun establishedMovie(owner: OwnedLocalInputLease, cancelled: () -> Boolean, now: () -> Long, deadline: Long): Boolean {
        val length = owner.grantedLength(); val receipt = owner.resourceReceipt()
        var position = 0L; var count = 0; var ftyp = false; var movie = false; var media = false
        fun read(position: Long, size: Int): ByteArray {
            val bytes = ByteArray(size); var read = 0
            while (read < size) {
                if (cancelled() || owner.isCancelled() || now() > deadline) throw IOException("Container preflight cancelled")
                val n = owner.readAt(position + read, bytes, read, size - read)
                if (n <= 0 || n > size - read) throw IOException("Container preflight truncated")
                read += n
            }
            return bytes
        }
        owner.validateIdentity()
        while (position < length) {
            if (++count > 256 || length - position < 8) return false
            val header = read(position, 8); val box = ByteBuffer.wrap(header).order(ByteOrder.BIG_ENDIAN)
            val raw = box.int.toLong() and 0xffffffffL; val kind = String(header, 4, 4, Charsets.US_ASCII)
            val headerSize = if (raw == 1L) 16 else 8
            if (length - position < headerSize) return false
            val size = when (raw) {
                0L -> length - position
                1L -> ByteBuffer.wrap(read(position + 8, 8)).order(ByteOrder.BIG_ENDIAN).long
                else -> raw
            }
            if (size < headerSize || size > length - position) return false
            when (kind) {
                "ftyp" -> { if (position != 0L || ftyp || size < 16) return false; ftyp = true }
                "moov" -> { if (movie) return false; movie = true }
                "mdat" -> media = true
            }
            position += size
        }
        owner.validateIdentity()
        if (owner.resourceReceipt() != receipt) throw SourceChangedException("Container probe owner changed")
        return ftyp && movie && media
    }
}
