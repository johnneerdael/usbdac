package dev.usbdac.formats.vgmstream

import org.junit.Assert.*
import org.junit.Test
import java.nio.ByteBuffer
import java.nio.ByteOrder

class VgmstreamNormalizedBlockTest {
    @Test fun signedS16LanesWidenWithoutAddingPrecision() {
        for(order in listOf(ByteOrder.LITTLE_ENDIAN,ByteOrder.BIG_ENDIAN)) {
            val input=ByteBuffer.allocate(8).order(order).putShort(Short.MIN_VALUE).putShort((-1).toShort()).putShort(0).putShort(Short.MAX_VALUE).array()
            val out=ByteBuffer.wrap(VgmstreamNormalizedPcm.widen(input,2,2,order)).order(ByteOrder.LITTLE_ENDIAN)
            assertArrayEquals(intArrayOf(Int.MIN_VALUE,-65536,0,0x7fff0000),IntArray(4){out.int})
        }
        assertThrows(IllegalArgumentException::class.java) { VgmstreamNormalizedPcm.widen(ByteArray(3),1,2) }
    }
}
