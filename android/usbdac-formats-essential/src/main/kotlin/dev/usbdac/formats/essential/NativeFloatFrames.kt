package dev.usbdac.formats.essential

import java.io.IOException
import java.nio.ByteBuffer
import java.nio.ByteOrder

/** Owned binary32 frames; never reinterpret them as integer PCM. */
internal data class NativeFloatFrame(val pts: Long, val frames: Int, val bytes: ByteArray)
internal fun parseNativeFloatFrames(wire: ByteArray, channels: Int, allowNegativePts: Boolean = false): List<NativeFloatFrame> {
    if (channels !in 1..2 || wire.size !in 8..4 * 1024 * 1024) throw IOException("Float decoded envelope size")
    val data = ByteBuffer.wrap(wire).order(ByteOrder.LITTLE_ENDIAN)
    if (data.int != 0x33424655) throw IOException("Float decoded envelope version")
    val count = data.int; if (count !in 0..64) throw IOException("Float decoded frame count")
    val result = ArrayList<NativeFloatFrame>(count)
    repeat(count) {
        if (data.remaining() < 16) throw IOException("Float decoded frame header")
        val pts = data.long; val samples = data.int; val size = data.int
        if ((!allowNegativePts && pts < 0) || samples !in 1..8192 || size != samples * channels * 4 || size > data.remaining()) throw IOException("Float decoded geometry")
        val bytes = ByteArray(size).also(data::get)
        val values = ByteBuffer.wrap(bytes).order(ByteOrder.LITTLE_ENDIAN)
        while (values.hasRemaining()) if (values.int and 0x7f800000 == 0x7f800000) throw IOException("Nonfinite decoded float")
        result += NativeFloatFrame(pts, samples, bytes)
    }
    if (data.hasRemaining()) throw IOException("Float decoded envelope tail")
    return result
}
