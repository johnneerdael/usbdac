package dev.usbdac.formats.vgmstream

import org.junit.Assert.assertEquals
import org.junit.Test

class VgmstreamCountTest {
    @Test fun blockKeepsByteAndFrameUnitsSeparate() {
        val block = VgmstreamBlock(ByteArray(24), 3, false, 7)
        assertEquals(24, block.bytes.size)
        assertEquals(3, block.frames)
        assertEquals(7L, block.epoch)
    }
}
