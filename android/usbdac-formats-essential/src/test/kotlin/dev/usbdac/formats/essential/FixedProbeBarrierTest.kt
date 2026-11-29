package dev.usbdac.formats.essential

import androidx.annotation.OptIn
import androidx.media3.common.util.UnstableApi
import dev.usbdac.sourceio.LocalResourceReceipt
import dev.usbdac.sourceio.OwnedLocalInputLease
import java.nio.ByteBuffer
import org.junit.Assert.*
import org.junit.Test

@OptIn(UnstableApi::class)
class FixedProbeBarrierTest {
    @Test fun movieEnvelopeDoesNotReadMediaPayload() {
        fun box(type: String, size: Int) = ByteBuffer.allocate(size).putInt(size).put(type.toByteArray()).array()
        val bytes = box("ftyp", 16) + box("mdat", 1024) + box("moov", 8)
        val reads = mutableListOf<LongRange>()
        val owner = object : OwnedLocalInputLease {
            override fun grantedLength() = bytes.size.toLong()
            override fun readAt(relative: Long, buffer: ByteArray, offset: Int, count: Int): Int {
                reads += relative until relative + count
                bytes.copyInto(buffer, offset, relative.toInt(), relative.toInt() + count); return count
            }
            override fun validateIdentity() = Unit
            override fun resourceReceipt() = LocalResourceReceipt("same", 0, bytes.size.toLong(), "test")
            override fun cancel() = Unit
            override fun isCancelled() = false
            override fun close() = Unit
        }
        assertTrue(FixedProbeBarrier.establishedMovie(owner, { false }, { 0 }, 1000))
        assertTrue(reads.none { it.first < 1040 && it.last >= 24 })
    }
}
