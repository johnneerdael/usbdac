package dev.usbdac.formats.essential

import java.io.IOException
import org.junit.Assert.*
import org.junit.Test

class ReplayWindowTest {
    @Test fun rewindAndCommitPreserveTheUnreadPrefix() {
        val window = ReplayWindow(8)
        window.append(byteArrayOf(1, 2, 3, 4), 0, 4)
        window.rewind()
        val first = ByteArray(2)
        assertEquals(2, window.read(first, 0, 2)); assertArrayEquals(byteArrayOf(1, 2), first)
        window.commit()
        val rest = ByteArray(4)
        assertEquals(2, window.read(rest, 0, 4)); assertArrayEquals(byteArrayOf(3, 4, 0, 0), rest)
        assertFalse(window.hasReplay())
        try { window.rewind(); fail("committed selection must not rewind") } catch (_: IllegalStateException) { }
    }
    @Test fun prefixCannotExceedLimit() {
        val window = ReplayWindow(2)
        window.append(byteArrayOf(1, 2), 0, 2)
        try { window.append(byteArrayOf(3), 0, 1); fail("expected probe limit") } catch (_: IOException) { }
        window.rewind(); val result = ByteArray(2)
        assertEquals(2, window.read(result, 0, 2)); assertArrayEquals(byteArrayOf(1, 2), result)
    }
}
