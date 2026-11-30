package dev.usbdac.formats.essential

import java.nio.ByteBuffer
import java.nio.ByteOrder
import org.junit.Assert.*
import org.junit.Test

class NativeModelsTest {
    @Test fun cafDescriptorCarriesValidatedSourceFrameInterval() {
        fun wire(valid: Long, duration: Long, remainder: Int) = ByteBuffer.allocate(57).order(ByteOrder.LITTLE_ENDIAN)
            .put("UFD4".toByteArray()).putInt(2).putInt(3).putInt(48000).putInt(2).putInt(24)
            .putInt(1).putInt(48000).putLong(duration).putLong(valid).putInt(remainder).putInt(1).put(1).array()
        val descriptor = NativeDescriptor.parse(wire(896, 896, 3200))
        assertEquals(NativeCodec.ALAC, descriptor.codec); assertEquals(NativeContainer.CAF, descriptor.container)
        assertEquals(896L, descriptor.validFrames); assertEquals(3200, descriptor.remainder)
        try { NativeDescriptor.parse(wire(896, 895, 3200)); fail("duration mismatch") } catch (_: NativeFormatException) { }
    }
    @Test fun decodedFramesKeepIndependentTimestampsAndLowBits() {
        val bytes = ByteBuffer.allocate(8 + 2 * (16 + 8)).order(ByteOrder.LITTLE_ENDIAN)
        bytes.put("UFB1".toByteArray()).putInt(2)
        bytes.putLong(10).putInt(1).putInt(8).putInt(16777217).putInt(-1)
        bytes.putLong(11).putInt(1).putInt(8).putInt(16777218).putInt(Int.MIN_VALUE)
        val frames = parseDecodedBlocks(bytes.array(), 2)
        assertEquals(listOf(10L, 11L), frames.map { it.pts })
        assertEquals(16777217, frames[0].pcm.duplicate().order(ByteOrder.LITTLE_ENDIAN).int)
        assertEquals(16777218, frames[1].pcm.duplicate().order(ByteOrder.LITTLE_ENDIAN).int)
    }
    @Test fun inconsistentFrameGeometryIsRejected() {
        val bytes = ByteBuffer.allocate(24).order(ByteOrder.LITTLE_ENDIAN)
        bytes.put("UFB1".toByteArray()).putInt(1).putLong(0).putInt(Int.MAX_VALUE).putInt(0)
        try { parseDecodedBlocks(bytes.array(), 2); fail("expected format failure") } catch (_: NativeFormatException) { }
    }
}
