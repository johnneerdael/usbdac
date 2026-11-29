package dev.usbdac.formats.essential

import androidx.annotation.OptIn
import androidx.media3.common.util.UnstableApi
import dev.usbdac.sourceio.LocalResourceReceipt
import dev.usbdac.sourceio.OwnedLocalInputLease
import java.nio.ByteBuffer
import java.nio.ByteOrder
import org.junit.Assert.*
import org.junit.Test

@OptIn(UnstableApi::class)
class TtaAdmissionTest {
    private fun source(format: Int): ByteArray {
        val header = ByteBuffer.allocate(22).order(ByteOrder.LITTLE_ENDIAN).put("TTA1".toByteArray()).putShort(format.toShort())
            .putShort(2).putShort(24).putInt(48000).putInt(1024).putInt(0).array()
        ByteBuffer.wrap(header).order(ByteOrder.LITTLE_ENDIAN).putInt(18, TtaRegistration.crc(header, 0, 18).toInt())
        val table = ByteBuffer.allocate(8).order(ByteOrder.LITTLE_ENDIAN).putInt(8).putInt(0).array()
        ByteBuffer.wrap(table).order(ByteOrder.LITTLE_ENDIAN).putInt(4, TtaRegistration.crc(table, 0, 4).toInt())
        return header + table + ByteArray(8)
    }
    private fun request(bytes: ByteArray): NativeBackendRequest {
        val owner = object : OwnedLocalInputLease {
            override fun readAt(relative: Long, buffer: ByteArray, offset: Int, count: Int): Int {
                val n = minOf(count, bytes.size - relative.toInt()); if (n <= 0) return -1
                bytes.copyInto(buffer, offset, relative.toInt(), relative.toInt() + n); return n
            }
            override fun grantedLength() = bytes.size.toLong()
            override fun validateIdentity() = Unit
            override fun resourceReceipt() = LocalResourceReceipt("one", 0, bytes.size.toLong(), "test")
            override fun cancel() = Unit; override fun isCancelled() = false; override fun close() = Unit
        }
        return NativeBackendRequest(null, "attempt", owner) { false }
    }
    @Test fun clearHeaderCarriesExactDurationAndEncryptedInputFailsBeforeDecoder() {
        val prepared = TtaRegistration().prepare(request(source(1)))
        assertEquals(1024L, prepared.descriptor.totalFrames); assertEquals(24, prepared.descriptor.validBits); prepared.close()
        try { TtaRegistration().prepare(request(source(2))); fail("encrypted TTA") } catch (_: dev.usbdac.player.SourceProtectionException) { }
        val corrupted = source(1); corrupted[23] = (corrupted[23].toInt() xor 1).toByte()
        try { TtaRegistration().prepare(request(corrupted)); fail("table CRC") } catch (_: NativeFormatException) { }
    }
    @Test fun sequentialPreparationUsesOnlyRetainedPrefix() {
        val bytes = source(1); var reads = 0
        val host = object : NativeHostInput {
            override fun read(destination: ByteArray, offset: Int, count: Int): Int { reads++; throw AssertionError("precommit read") }
            override fun position() = 0L
            override fun size() = bytes.size.toLong()
            override fun access() = NativeHostAccess.SEQUENTIAL_ONLY
            override fun seek(position: Long) = throw AssertionError("sequential seek")
            override fun isCancelled() = false
        }
        val prepared = TtaRegistration().prepareHost(NativeHostBackendRequest(null, "attempt", bytes, host))
        assertEquals(1024L, prepared.descriptor.totalFrames); assertEquals(0, reads); prepared.close()
    }
}
