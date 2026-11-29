package dev.usbdac.formats.essential

import androidx.annotation.OptIn
import androidx.media3.common.C
import androidx.media3.common.util.UnstableApi
import androidx.media3.decoder.DecoderInputBuffer
import androidx.media3.exoplayer.FormatHolder
import androidx.media3.exoplayer.source.MediaSource
import androidx.media3.exoplayer.source.SampleStream
import dev.usbdac.media3.NativePcmNumericKind
import dev.usbdac.media3.NativePcmOccurrence
import java.nio.ByteOrder
import org.junit.Assert.*
import org.junit.Test

@OptIn(UnstableApi::class)
class NormalizedOrderedFailureTest {
    private fun stream(): NormalizedPcmSampleStream {
        val key = NativePcmOccurrence("run", "period", "queue", MediaSource.MediaPeriodId("uid", 3), "audio:0", 0, 0)
        val d = NativeBackendDescriptor("backend", "WavPack", "audio/wavpack", 48000, 2, 32, 4096,
            NativePcmNumericKind.SIGNED_MSB_INT32, null, false, "hybrid_corrected", "wavpack_channel_identities", 7, listOf(1, 2))
        return NormalizedPcmSampleStream(d, key, BackendRetirementGate(Any()) {})
    }
    private fun block(start: Long) = NativeNormalizedBlock(0, start, 4, NativePcmNumericKind.SIGNED_MSB_INT32,
        ByteArray(32) { (it + start.toInt()).toByte() }, 2, start, 4)
    @Test fun prefetchedVerifiedBlocksPrecedeTheTypedFailureMarker() {
        val stream = stream(); assertTrue(stream.offer(0, block(0))); assertTrue(stream.offer(0, block(4)))
        stream.failAfterVerifiedPrefix(0, NativeBackendFailure("source_io", true))
        val holder = FormatHolder(); val buffer = DecoderInputBuffer(DecoderInputBuffer.BUFFER_REPLACEMENT_MODE_NORMAL)
        assertEquals(C.RESULT_FORMAT_READ, stream.readData(holder, buffer, 0)); stream.maybeThrowError()
        repeat(2) { index ->
            assertEquals(C.RESULT_BUFFER_READ, stream.readData(holder, buffer, 0)); buffer.flip()
            assertEquals(0x3250534e, buffer.data!!.order(ByteOrder.LITTLE_ENDIAN).int); buffer.clear(); stream.maybeThrowError()
        }
        assertEquals(C.RESULT_BUFFER_READ, stream.readData(holder, buffer, SampleStream.FLAG_PEEK)); stream.maybeThrowError(); buffer.clear()
        assertEquals(C.RESULT_BUFFER_READ, stream.readData(holder, buffer, 0)); buffer.flip()
        assertEquals(0x31455657, buffer.data!!.order(ByteOrder.LITTLE_ENDIAN).int); assertEquals(0L, buffer.data!!.long); assertEquals(1, buffer.data!!.int)
        try { stream.maybeThrowError(); fail("typed terminal error") } catch (e: NativeBackendFailure) { assertEquals("source_io", e.reason) }
    }
    @Test fun seekBeforeMarkerRevokesOldEpochAndSurfacesStickyFailure() {
        val stream = stream(); assertTrue(stream.offer(0, block(0)))
        stream.failAfterVerifiedPrefix(0, NativeBackendFailure("integrity_failure", true))
        assertEquals(1, stream.reset())
        assertEquals(2, stream.reset())
        try { stream.maybeThrowError(); fail("terminal failure must survive reset") }
        catch (e: NativeBackendFailure) { assertEquals("integrity_failure", e.reason) }
        assertEquals(C.RESULT_NOTHING_READ, stream.readData(FormatHolder(), DecoderInputBuffer(0), 0))
    }
}
