package dev.usbdac.formats.essential

import java.nio.ByteBuffer
import java.nio.ByteOrder

/** Sun AU header and source-relative data extent. */
internal object AuHeaderScan {
    data class Evidence(val compression: String, val bits: Int, val rate: Int, val channels: Int,
        val dataOffset: Long, val dataBytes: Long?, val unknownDeclaredSize: Boolean) {
        val companded: Boolean get() = compression == "ulaw" || compression == "alaw"
        val frameBytes: Int get() = channels * if (companded) 1 else bits / 8
        val frames: Long? get() = dataBytes?.div(frameBytes)
    }
    fun inspect(cursor: ContainerHeaderCursor, unknownLength: Boolean = false): Evidence {
        val data = ByteBuffer.wrap(cursor.read(0, 24)).order(ByteOrder.BIG_ENDIAN)
        if (data.int != 0x2e736e64) throw NativeFormatException("Invalid AU signature")
        val offset = data.int.toLong() and 0xffffffffL; val declared = data.int.toLong() and 0xffffffffL
        val encoding = data.int; val rate = data.int; val channels = data.int
        if (offset !in 24..1048576 || offset > cursor.length || rate !in 1..384000 || channels !in 1..2)
            throw NativeFormatException("Invalid AU header")
        if (offset > 24) cursor.read(24, (offset - 24).toInt())
        val (compression, bits) = when (encoding) {
            2 -> "NONE" to 8; 3 -> "NONE" to 16; 4 -> "NONE" to 24; 5 -> "NONE" to 32
            6 -> "fl32" to 32; 1 -> "ulaw" to 16; 27 -> "alaw" to 16
            else -> throw NativeBackendFailure("profile_unqualified", false)
        }
        val unknown = declared == 0xffffffffL
        val bytes = if (unknown) { if (unknownLength) null else cursor.length - offset } else declared
        val frameBytes = channels * if (compression in setOf("ulaw", "alaw")) 1 else bits / 8
        if (bytes != null && (bytes > cursor.length - offset || bytes == 0L || bytes % frameBytes != 0L))
            throw NativeFormatException("Invalid AU sample extent")
        return Evidence(compression, bits, rate, channels, offset, bytes, unknown)
    }
}
