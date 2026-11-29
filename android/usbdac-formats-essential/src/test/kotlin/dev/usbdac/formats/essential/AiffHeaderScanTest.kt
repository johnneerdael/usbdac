package dev.usbdac.formats.essential

import java.nio.ByteBuffer
import java.nio.ByteOrder
import org.junit.Assert.*
import org.junit.Test

@androidx.annotation.OptIn(androidx.media3.common.util.UnstableApi::class)
class AiffHeaderScanTest {
    private fun chunk(tag: String, bytes: ByteArray): ByteArray = ByteBuffer.allocate(8 + bytes.size + (bytes.size and 1))
        .order(ByteOrder.BIG_ENDIAN).put(tag.toByteArray()).putInt(bytes.size).put(bytes).array()
    @Test fun aiffHeaderProofDoesNotReadAudioAndRetainsFrameGeometry() {
        val comm = ByteBuffer.allocate(18).order(ByteOrder.BIG_ENDIAN).putShort(2).putInt(4).putShort(16)
            .put(byteArrayOf(0x40, 0x0e, 0xbb.toByte(), 0x80.toByte(), 0, 0, 0, 0, 0, 0)).array()
        val sound = ByteBuffer.allocate(8 + 16).order(ByteOrder.BIG_ENDIAN).putInt(0).putInt(0).put(ByteArray(16)).array()
        val body = "AIFF".toByteArray() + chunk("COMM", comm) + chunk("SSND", sound)
        val bytes = chunk("FORM", body); val reads = mutableListOf<LongRange>()
        val result = AiffHeaderScan.inspect(ContainerHeaderCursor(bytes.size.toLong(), { pos, dst, offset, count ->
            reads += pos until pos + count
            bytes.copyInto(dst, offset, pos.toInt(), pos.toInt() + count); count
        }, {}, { 0L }, 1000)) as AiffHeaderScan.Result.Qualified
        assertEquals(48000, result.evidence.sampleRate); assertEquals(4L, result.evidence.frames)
        assertEquals(16L, result.evidence.dataBytes)
        assertTrue(reads.none { it.last >= result.evidence.dataOffset })
    }
    @Test fun integerPcmPreservesHighAlignedSignedWordsAndSeek() {
        val bytes = byteArrayOf(0x80.toByte(), 0, 0x7f, 0xff.toByte(), 0, 1, 0xff.toByte(), 0xff.toByte())
        val owner = object : dev.usbdac.sourceio.OwnedLocalInputLease {
            override fun grantedLength() = bytes.size.toLong()
            override fun readAt(relative: Long, buffer: ByteArray, offset: Int, count: Int): Int {
                val n = minOf(count, bytes.size - relative.toInt()); if (n <= 0) return -1
                bytes.copyInto(buffer, offset, relative.toInt(), relative.toInt() + n); return n
            }
            override fun validateIdentity() = Unit
            override fun resourceReceipt() = dev.usbdac.sourceio.LocalResourceReceipt("owner", 0, bytes.size.toLong(), "test")
            override fun cancel() = Unit
            override fun isCancelled() = false
            override fun close() = Unit
        }
        val evidence = AiffHeaderScan.Evidence("NONE", 2, 16, 48000, 2, 0, 8, 0)
        val input = AiffPcmInput(owner, evidence, { false }, {})
        input.activate()
        val data = input.next()!!.bytes().order(ByteOrder.LITTLE_ENDIAN)
        assertEquals(Int.MIN_VALUE, data.int); assertEquals(0x7fff0000, data.int)
        assertEquals(0x00010000, data.int); assertEquals(-65536, data.int)
        assertEquals(1L, input.seek(1, 1).actualFrame)
        assertEquals(1L, input.next()!!.sourceFrameStart); assertNull(input.next()); input.close()
    }
}
