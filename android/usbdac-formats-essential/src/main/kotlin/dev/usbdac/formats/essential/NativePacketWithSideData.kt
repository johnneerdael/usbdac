package dev.usbdac.formats.essential

import java.io.IOException
import java.nio.ByteBuffer
import java.nio.ByteOrder

/** Binds packet timing and approved side data to the same owned demux packet. */
internal class NativePacketWithSideData private constructor(
    val pts: Long,
    val dts: Long,
    val duration: Long,
    val flags: Int,
    private val payload: ByteArray,
    val newExtradata: ByteArray?,
    val skipSamples: ByteArray?,
) {
    /** The caller must account for skip data before omitting it from decoder submission. */
    fun decoderPacket(includeSkipSamples: Boolean): ByteArray {
        val sides = listOfNotNull(newExtradata?.let { 1 to it }, if (includeSkipSamples) skipSamples?.let { 2 to it } else null)
        val size = 40L + payload.size + sides.sumOf { 8L + it.second.size }
        if (size > 9L * 1024 * 1024 + 40) throw IOException("Typed packet size")
        val data = ByteBuffer.allocate(size.toInt()).order(ByteOrder.LITTLE_ENDIAN)
        data.put("UFP2".toByteArray()).putLong(pts).putLong(dts).putLong(duration).putInt(payload.size).putInt(sides.size).putInt(flags).put(payload)
        sides.forEach { (type, bytes) -> data.putInt(type).putInt(bytes.size).put(bytes) }
        return data.array()
    }

    companion object {
        fun create(pts: Long, dts: Long, duration: Long, flags: Int, payload: ByteArray,
            newExtradata: ByteArray? = null, skipSamples: ByteArray? = null): NativePacketWithSideData {
            if (duration < 0 || flags and 3 != flags || payload.size !in 1..8 * 1024 * 1024 ||
                (newExtradata != null && newExtradata.size !in 1..1024 * 1024) ||
                (skipSamples != null && skipSamples.size != 10) ||
                (newExtradata?.size ?: 0).toLong() + (skipSamples?.size ?: 0) +
                    (if (newExtradata != null) 8 else 0) + (if (skipSamples != null) 8 else 0) > 1024 * 1024)
                throw IOException("Typed packet geometry")
            return NativePacketWithSideData(pts, dts, duration, flags, payload.copyOf(), newExtradata?.copyOf(), skipSamples?.copyOf())
        }
        fun parse(wire: ByteArray): NativePacketWithSideData {
            if (wire.size !in 41..9 * 1024 * 1024 + 40) throw IOException("Typed packet size")
            val data = ByteBuffer.wrap(wire).order(ByteOrder.LITTLE_ENDIAN)
            if (data.int != 0x32504655) throw IOException("Typed packet version")
            val pts = data.long
            val dts = data.long
            val duration = data.long
            val size = data.int
            val count = data.int
            val flags = data.int
            if (duration < 0 || size !in 1..8 * 1024 * 1024 || size > data.remaining() || count !in 0..2 || flags and 3 != flags)
                throw IOException("Typed packet geometry")
            val payload = ByteArray(size).also(data::get)
            var extra: ByteArray? = null
            var skip: ByteArray? = null
            repeat(count) {
                if (data.remaining() < 8) throw IOException("Typed packet side header")
                val type = data.int
                val length = data.int
                if (length !in 1..1024 * 1024 || length > data.remaining()) throw IOException("Typed packet side size")
                val value = ByteArray(length).also(data::get)
                when (type) {
                    1 -> if (extra == null) extra = value else throw IOException("Duplicate codec extradata")
                    2 -> if (skip == null && length == 10) skip = value else throw IOException("Invalid sample trim data")
                    else -> throw IOException("Unsupported packet side data")
                }
            }
            if (data.hasRemaining()) throw IOException("Typed packet tail")
            return NativePacketWithSideData(pts, dts, duration, flags, payload, extra, skip)
        }
    }
}
