package dev.usbdac.formats.essential

import org.junit.Assert.*
import org.junit.Test

class RawHeaderEvidenceTest {
    @Test fun changedPrefixInvalidatesOwnerBeforeFallback() {
        val raw = ByteArray(32) { it.toByte() }; val prefix = raw.copyOfRange(0, 12); var invalid = false
        val cursor = ContainerHeaderCursor(raw.size.toLong(), { p, dst, off, n -> raw.copyInto(dst, off, p.toInt(), p.toInt() + n); n }, {}, { 0 }, 100)
        cursor.read(12, 8); raw[2] = 99
        try { RawHeaderEvidence.verify(cursor, prefix, 100, {}, { invalid = true }); fail("changed source") }
        catch (_: SourceChangedException) { }
        assertTrue(invalid)
    }
}
