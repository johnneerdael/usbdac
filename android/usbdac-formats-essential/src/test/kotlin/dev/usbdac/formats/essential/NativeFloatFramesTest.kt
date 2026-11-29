package dev.usbdac.formats.essential

import java.io.IOException
import java.nio.ByteBuffer
import java.nio.ByteOrder
import org.junit.Assert.*
import org.junit.Test

class NativeFloatFramesTest {
    @Test fun floatWordsRemainDistinctAndNonfiniteDataIsRejected() {
        fun wire(word: Int) = ByteBuffer.allocate(28).order(ByteOrder.LITTLE_ENDIAN)
            .put("UFB3".toByteArray()).putInt(1).putLong(11).putInt(1).putInt(4).putInt(word).array()
        val negativeZero = parseNativeFloatFrames(wire(Int.MIN_VALUE), 1).single()
        assertEquals(11L, negativeZero.pts)
        assertEquals(Int.MIN_VALUE, ByteBuffer.wrap(negativeZero.bytes).order(ByteOrder.LITTLE_ENDIAN).int)
        try { parseNativeFloatFrames(wire(0x7f800001), 1); fail("nonfinite") } catch (_: IOException) { }
    }
}
