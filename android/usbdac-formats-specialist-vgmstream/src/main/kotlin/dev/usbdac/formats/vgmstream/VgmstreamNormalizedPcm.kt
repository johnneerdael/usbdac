package dev.usbdac.formats.vgmstream

import java.nio.ByteBuffer
import java.nio.ByteOrder

/** Widen signed native S16 lanes to little-endian MSB-aligned S32 slots. */
internal object VgmstreamNormalizedPcm {
    fun widen(bytes: ByteArray, frames: Int, channels: Int, order: ByteOrder = ByteOrder.nativeOrder()): ByteArray {
        require(frames in 1..1024 && channels in 1..2 && bytes.size == frames * channels * 2)
        val input = ByteBuffer.wrap(bytes).order(order)
        val result = ByteBuffer.allocate(frames * channels * 4).order(ByteOrder.LITTLE_ENDIAN)
        repeat(frames * channels) { result.putInt(input.short.toInt() shl 16) }
        return result.array()
    }
}
