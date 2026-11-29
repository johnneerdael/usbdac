package dev.usbdac.formats.essential

import org.junit.Assert.*
import org.junit.Test

class DtsFrameHeaderTest {
    @Test fun nextFrameRequiresTheActualPackingSync() {
        val arbitrary = ByteArray(22)
        assertNull(DtsWaveCarrier.inspectFrame(arbitrary, DtsWaveCarrier.Packing.BE16))
        arbitrary[0] = 0x7f; arbitrary[1] = 0xfe.toByte(); arbitrary[2] = 0x80.toByte(); arbitrary[3] = 0x01
        assertNull(DtsWaveCarrier.inspectFrame(arbitrary, DtsWaveCarrier.Packing.LE16))
    }
}
