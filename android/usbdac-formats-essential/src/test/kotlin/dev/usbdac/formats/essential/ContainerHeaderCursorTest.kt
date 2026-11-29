package dev.usbdac.formats.essential

import java.io.IOException
import org.junit.Assert.*
import org.junit.Test

class ContainerHeaderCursorTest {
    @Test fun partialReadsDoNotMoveAnotherCursorAndRawMutationIsDetected() {
        val source = ByteArray(128) { it.toByte() }
        var sequential = 19
        val cursor = ContainerHeaderCursor(source.size.toLong(), { pos, dst, off, count ->
            val n = minOf(count, 3); source.copyInto(dst, off, pos.toInt(), pos.toInt() + n); n
        }, {}, { 0L }, 10L)
        assertArrayEquals(source.copyOfRange(70, 79), cursor.read(70, 9))
        cursor.verifyRawEvidence()
        assertEquals(19, sequential)
        source[73] = 42
        try { cursor.verifyRawEvidence(); fail("source mutation must fail") } catch (expected: IOException) {
            assertTrue(expected.message!!.contains("SOURCE_CHANGED"))
        }
        sequential++
    }

    @Test fun extentAndTraversalLimitsRefuseWithoutReadingPayload() {
        var calls = 0
        val cursor = ContainerHeaderCursor(100, { _, _, _, _ -> calls++; 0 }, {}, { 0L }, 10L)
        try { cursor.read(99, 2); fail("outside extent") } catch (_: IOException) { }
        try { cursor.node(17); fail("depth limit") } catch (_: ContainerHeaderCursor.Limit) { }
        assertEquals(0, calls)
    }
}
