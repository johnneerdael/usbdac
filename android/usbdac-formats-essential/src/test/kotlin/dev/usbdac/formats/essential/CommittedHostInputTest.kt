package dev.usbdac.formats.essential

import java.io.IOException
import org.junit.Assert.*
import org.junit.Test

class CommittedHostInputTest {
    @Test fun sequentialSourceIsUnreadUntilCommitAndNeverAdvertisesReopen() {
        var reads = 0; var position = 0L
        val source = object : NativeHostIo {
            override fun read(bytes: ByteArray, offset: Int, count: Int): Int { reads++; bytes[offset] = 42; position++; return 1 }
            override fun seek(relative: Long) { fail("sequential seek") }
            override fun size() = -1L
            override fun position() = position
            override fun isSeekable() = false
            override fun isCancelled() = false
        }
        val input = CommittedHostInput(source, false)
        assertEquals(NativeHostAccess.SEQUENTIAL_ONLY, input.access())
        try { input.read(ByteArray(1), 0, 1); fail("precommit read") } catch (_: IOException) { }
        assertEquals(0, reads)
        input.commit(); val bytes = ByteArray(1)
        assertEquals(1, input.read(bytes, 0, 1)); assertEquals(42, bytes[0].toInt())
        try { input.seek(0); fail("sequential seek") } catch (_: IOException) { }
        try { input.commit(); fail("second commit") } catch (_: IllegalStateException) { }
    }
}
