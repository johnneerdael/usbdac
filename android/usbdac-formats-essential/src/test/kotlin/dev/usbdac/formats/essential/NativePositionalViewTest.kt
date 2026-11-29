package dev.usbdac.formats.essential

import java.io.IOException
import org.junit.Assert.*
import org.junit.Test

class NativePositionalViewTest {
    @Test fun cancellationAfterBlockingReadDoesNotPublishBytes() {
        var cancelled = false
        val view = NativePositionalView(4, { _, dst, offset, _ -> dst[offset] = 7; cancelled = true; 1 },
            emptyList(), listOf(0L..3L), null, {}, {}, {}, { cancelled }, { 0L }, 10L)
        try { view.read(ByteArray(4), 0, 4); fail("cancelled read") } catch (_: IOException) { }
        assertEquals(0L, view.position())
    }

    @Test fun commitAndSeekRefuseMutatedHeaders() {
        var changed = false
        val view = NativePositionalView(4, { _, _, _, _ -> 1 }, emptyList(), listOf(0L..3L), null,
            {}, { if (changed) throw SourceChangedException("header") }, { if (changed) throw SourceChangedException("header") },
            { false }, { 0L }, 10L)
        view.commit(); changed = true
        try { view.verifyBeforeSeek(); fail("mutation") } catch (_: SourceChangedException) { }
    }
    @Test fun headerStopsAtMediaAndCommitRetainsCursorAndOverlay() {
        val raw = ByteArray(32) { 0xff.toByte() }; var validations = 0
        val overlay = NativeHeaderOverlay.finalCafData(8, 32, ByteArray(8) { 0xff.toByte() }, "generation",
            LocalResourceReceipt("owner", 0, 32, "stable_handle_mutation_checked_seconds"), ByteArray(32), 24)
        fun create() = NativePositionalView(32, { pos, dst, off, count ->
            val n = minOf(count, 3); raw.copyInto(dst, off, pos.toInt(), pos.toInt() + n); n
        }, listOf(20L..31L), listOf(0L..19L), overlay, { validations++ }, { validations++ }, { validations++ }, { false }, { 0L }, 10L)
        val denied = create()
        val data = ByteArray(30)
        denied.seek(14)
        assertEquals(3, denied.read(data, 2, 20)); assertEquals(16, data[3].toInt())
        assertEquals(3, denied.read(data, 5, 20))
        try { denied.read(data, 0, 1); fail("payload during header") } catch (e: IOException) { assertEquals("header_requires_payload", e.message) }
        try { denied.commit(); fail("denial must be sticky") } catch (e: HeaderRequiresPayloadException) { }
        val view = create()
        view.seek(20)
        view.commit(); assertEquals(3, validations); assertEquals(20L, view.position())
        assertEquals(3, view.read(data, 0, 3)); assertEquals(23L, view.position())
        view.seek(20); assertEquals(6, validations)
        assertTrue(raw.all { it == 0xff.toByte() })
    }
}
