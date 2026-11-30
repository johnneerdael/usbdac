package dev.usbdac.formats.essential

import java.io.IOException

/** Only complete, bounded, unfragmented objects are handed to FFmpeg's ASF reassembler. */
internal object AsfPacketGuard {
    fun validate(packet: ByteArray, expectedStream: Int) {
        if (packet.size < 12 || expectedStream !in 1..127) throw IOException("ASF packet geometry")
        var at = 0
        fun byte(): Int { if (at >= packet.size) throw IOException("ASF packet truncated"); return packet[at++].toInt() and 255 }
        fun field(kind: Int, default: Long): Long {
            val width = when (kind and 3) { 0 -> 0; 1 -> 1; 2 -> 2; else -> 4 }
            if (width == 0) return default
            var value = 0L; repeat(width) { value = value or (byte().toLong() shl (8 * it)) }; return value
        }
        if (byte() != 0x82 || byte() != 0 || byte() != 0) throw IOException("ASF unsupported error correction")
        val flags = byte(); val property = byte()
        if ((property ushr 6) and 3 != 1) throw IOException("ASF stream number width")
        val length = field(flags ushr 5, packet.size.toLong())
        field(flags ushr 1, 0) // sequence
        val padding = field(flags ushr 3, 0)
        if (length != packet.size.toLong() || padding >= length || length - padding < at + 6) throw IOException("ASF packet length")
        repeat(6) { byte() } // packet timestamp and duration
        val multi = flags and 1 != 0
        val segments = if (multi) byte() else 0x81
        val count = segments and 63
        if (count !in 1..63) throw IOException("ASF payload count")
        val payloadEnd = (length - padding).toInt()
        repeat(count) {
            val stream = byte() and 127
            if (stream != expectedStream) throw IOException("ASF stream identity changed")
            field(property ushr 4, 0) // media object sequence
            val fragmentOffset = field(property ushr 2, 0)
            val replicated = field(property, 0)
            if (fragmentOffset != 0L || replicated != 8L || at > payloadEnd - 8) throw IOException("ASF fragmented or extended object")
            var objectBytes = 0L; repeat(4) { objectBytes = objectBytes or (byte().toLong() shl (8 * it)) }
            repeat(4) { byte() } // object timestamp
            val payload = if (multi) field(segments ushr 6, 0) else (payloadEnd - at).toLong()
            if (objectBytes <= 0 || objectBytes > 1048576 || payload != objectBytes || payload > payloadEnd - at)
                throw IOException("ASF object extent")
            at += payload.toInt()
        }
        if (at != payloadEnd) throw IOException("ASF packet trailing bytes")
    }
}
