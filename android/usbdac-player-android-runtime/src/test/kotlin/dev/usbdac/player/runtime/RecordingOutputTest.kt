package dev.usbdac.player.runtime

import dev.usbdac.StreamRequest
import java.nio.ByteBuffer
import org.junit.Assert.assertArrayEquals
import org.junit.Assert.assertEquals
import org.junit.Assert.assertFalse
import org.junit.Assert.assertTrue
import org.junit.Test

class RecordingOutputTest {
    @Test fun preservesSigned32BytesAndDisposesOnlyAfterCloseAndRead() {
        val source = RecordingOutput()
        val opened = source.open(StreamRequest.pcm(48_000, 2, 32))
        val expected = byteArrayOf(1, 0, 0, -128, -1, -1, -1, 127)
        assertEquals(expected.size, opened.output.write(ByteBuffer.wrap(expected)))
        opened.output.flush()
        assertFalse(source.canDispose())
        source.close(opened)
        assertFalse(source.canDispose())
        assertArrayEquals(expected, source.read(64))
        assertTrue(source.canDispose())
    }
}
