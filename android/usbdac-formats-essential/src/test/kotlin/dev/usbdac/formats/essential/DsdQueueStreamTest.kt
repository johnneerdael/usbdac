package dev.usbdac.formats.essential

import androidx.annotation.OptIn
import androidx.media3.common.util.UnstableApi
import androidx.media3.exoplayer.source.MediaSource
import dev.usbdac.CaptureChannelPosition
import dev.usbdac.media3.*
import org.junit.Assert.*
import org.junit.Test

@OptIn(UnstableApi::class)
class DsdQueueStreamTest {
    @Test fun onlyAdmittedCurrentOccurrenceCanPollAndEndRequiresAllValidBits() {
        val key = NativePcmOccurrence("run", "period", "queue", MediaSource.MediaPeriodId("id", 1), "dsd", 0, 0)
        val descriptor = DsdStreamDescriptor("source", 2822400, listOf(CaptureChannelPosition.FRONT_LEFT), 11, "DSF")
        val stream = DsdQueueStream(descriptor, key, BackendRetirementGate(Any()) {}) { true }
        val block = DsdStreamBlock(1, 0, 8, 0, byteArrayOf(0x55), 1)
        assertTrue(stream.offer(0, block)); assertTrue(stream.pollDsdBlock(key) is DsdBlockRead.Failure)
        assertTrue(stream.markBackendOccurrenceAdmitted(key)); assertTrue(stream.pollDsdBlock(key) is DsdBlockRead.Block)
        assertTrue(stream.offer(0, DsdStreamBlock(1, 8, 3, 0, byteArrayOf(0x40), 1)))
        val holder = androidx.media3.exoplayer.FormatHolder(); val buffer = androidx.media3.decoder.DecoderInputBuffer(androidx.media3.decoder.DecoderInputBuffer.BUFFER_REPLACEMENT_MODE_NORMAL)
        assertEquals(androidx.media3.common.C.RESULT_FORMAT_READ, stream.readData(holder, buffer, 0))
        stream.end(0); assertEquals(androidx.media3.common.C.RESULT_NOTHING_READ, stream.readData(holder, buffer, 0))
        assertTrue(stream.pollDsdBlock(key) is DsdBlockRead.Block); assertTrue(stream.pollDsdBlock(key) is DsdBlockRead.End)
        assertEquals(androidx.media3.common.C.RESULT_BUFFER_READ, stream.readData(holder, buffer, androidx.media3.exoplayer.source.SampleStream.FLAG_PEEK)); assertTrue(buffer.isEndOfStream)
        assertEquals(androidx.media3.common.C.RESULT_BUFFER_READ, stream.readData(holder, buffer, 0)); assertTrue(buffer.isEndOfStream)
        val next = stream.reset(); assertEquals(1L, next); assertTrue(stream.pollDsdBlock(key) is DsdBlockRead.Failure)
        val fresh = key.copy(seekGeneration = 1); assertTrue(stream.markBackendOccurrenceAdmitted(fresh))
        try { stream.offer(1, block); fail("stale epoch") } catch (_: java.io.IOException) { }
    }
}
