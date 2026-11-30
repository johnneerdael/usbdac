package dev.usbdac.formats.essential

import org.junit.Assert.*
import org.junit.Test

class NativeHeaderOverlayTest {
    private val resource = LocalResourceReceipt("owner", 100, 32, "stable_handle_mutation_checked_nanoseconds")
    private val digest = ByteArray(32) { it.toByte() }
    private fun overlay(field: Long = 8, length: Long = 32, raw: ByteArray = ByteArray(8) { 0xff.toByte() }) =
        NativeHeaderOverlay.finalCafData(field, length, raw, "generation", resource, digest, 24)
    @Test fun appliesEveryPartialIntersectionWithoutMutatingRawData() {
        val raw = ByteArray(32) { 0xff.toByte() }
        val overlay = overlay()
        for (start in 0..20) for (count in 0..(32 - start)) {
            val native = raw.copyOfRange(start, start + count)
            overlay.apply(start.toLong(), native, 0, count)
            val expected = raw.copyOf().also { for (i in 8..14) it[i] = 0; it[15] = 16 }
            assertArrayEquals(expected.copyOfRange(start, start + count), native)
            val destination = ByteArray(count + 6) { 0x55 }
            raw.copyInto(destination, 3, start, start + count)
            overlay.apply(start.toLong(), destination, 3, count)
            assertArrayEquals(expected.copyOfRange(start, start + count), destination.copyOfRange(3, 3 + count))
            assertTrue(destination.take(3).all { it == 0x55.toByte() })
            assertTrue(destination.takeLast(3).all { it == 0x55.toByte() })
        }
        assertTrue(raw.all { it == 0xff.toByte() })
    }

    @Test fun rejectsUnqualifiedSizesAndOverflow() {
        fun rejects(block: () -> Unit) { try { block(); fail("expected rejection") } catch (_: IllegalArgumentException) {} catch (_: ArithmeticException) {} }
        rejects { overlay(length = 19) }
        rejects { overlay(raw = ByteArray(8)) }
        rejects { NativeHeaderOverlay.finalCafData(Long.MAX_VALUE - 3, Long.MAX_VALUE, ByteArray(8) { 0xff.toByte() }, "generation", resource.copy(grantLength = Long.MAX_VALUE), digest, 24) }
        val overlay = overlay()
        rejects { overlay.apply(Long.MAX_VALUE, ByteArray(2), 0, 2) }
    }

    @Test fun receiptRejectsChangedGenerationGrantOrRawEvidenceAndDoesNotLeakArrays() {
        val overlay = overlay(); overlay.verifyBinding("generation", resource, digest.copyOf())
        fun stale(block: () -> Unit) { try { block(); fail("stale binding") } catch (_: SourceChangedException) { } }
        stale { overlay.verifyBinding("other", resource, digest) }
        stale { overlay.verifyBinding("generation", resource.copy(grantOffset = 101), digest) }
        stale { overlay.verifyBinding("generation", resource.copy(token = "replacement"), digest) }
        stale { overlay.verifyBinding("generation", resource, digest.copyOf().also { it[0]++ }) }
        overlay.receipt.rawSize()[0] = 0
        overlay.receipt.rawHeaderDigest()[0] = 99
        overlay.verifyBinding("generation", resource, digest)
        assertEquals(0xff.toByte(), overlay.receipt.rawSize()[0])
    }
}
