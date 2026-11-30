package dev.usbdac.formats.essential

import java.io.IOException
import java.nio.ByteBuffer
import java.nio.ByteOrder
import org.junit.Assert.fail
import org.junit.Test

class AsfPacketGuardTest {
    private fun packet(): ByteArray = ByteBuffer.allocate(25).order(ByteOrder.LITTLE_ENDIAN)
        .put(0x82.toByte()).put(0).put(0).put(0).put(0x41).putInt(0).putShort(0)
        .put(1).put(8).putInt(4).putInt(0).putInt(0x12345678).array()
    @Test fun requiresBoundedCompleteObjectAndMatchingStream() {
        AsfPacketGuard.validate(packet(), 1)
        val wrongStream = packet().also { it[11] = 2 }
        try { AsfPacketGuard.validate(wrongStream, 1); fail("wrong stream") } catch (_: IOException) { }
        val oversized = packet().also { ByteBuffer.wrap(it).order(ByteOrder.LITTLE_ENDIAN).putInt(13, Int.MAX_VALUE) }
        try { AsfPacketGuard.validate(oversized, 1); fail("object extent") } catch (_: IOException) { }
        val fragment = packet().also { it[4] = 0x45 }
        try { AsfPacketGuard.validate(fragment, 1); fail("fragment") } catch (_: IOException) { }
    }
}
