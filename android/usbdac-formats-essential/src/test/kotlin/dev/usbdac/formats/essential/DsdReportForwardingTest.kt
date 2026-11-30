package dev.usbdac.formats.essential

import androidx.annotation.OptIn
import androidx.media3.common.util.UnstableApi
import androidx.media3.exoplayer.source.MediaSource
import dev.usbdac.CaptureChannelPosition
import dev.usbdac.media3.*
import org.junit.Assert.*
import org.junit.Test

@OptIn(UnstableApi::class)
class DsdReportForwardingTest {
    @Test fun reportRequiresCurrentAdmittedOccurrenceAndNeverReusesAStaleEpoch() {
        val occurrence = NativePcmOccurrence("run", "period", "queue", MediaSource.MediaPeriodId("uid", 1), "audio", 0, 0)
        val key = DsdOccurrenceKey(occurrence, "source", 1, 0)
        var calls = 0
        val provider = object : DsdReportSource {
            override fun dsdSourceBinding() = DsdSourceBinding("source", 1)
            override fun bindDsdOccurrence(key: DsdOccurrenceKey): Boolean { calls++; return true }
            override fun originalDsd(expected: DsdOccurrenceKey) = OriginalDsdReport(expected, 2822400,
                listOf(CaptureChannelPosition.FRONT_LEFT, CaptureChannelPosition.FRONT_RIGHT), 1024, 0, 128, 0, false)
        }
        val descriptor = NativeBackendDescriptor("dsf", "DSF", "audio/dsf", 176400, 2, 32, 64,
            NativePcmNumericKind.SIGNED_MSB_INT32, null, false, "exact", "dsf", 0, listOf(1, 2))
        val stream = NormalizedPcmSampleStream(descriptor, occurrence, BackendRetirementGate(Any()) {}, provider)
        assertNull(stream.dsdSourceBinding()); assertFalse(stream.bindDsdOccurrence(key)); assertNull(stream.originalDsd(key)); assertEquals(0, calls)
        assertTrue(stream.markBackendOccurrenceAdmitted(occurrence)); assertTrue(stream.bindDsdOccurrence(key))
        assertEquals(DsdSourceBinding("source", 1), stream.dsdSourceBinding()); assertEquals(key, stream.originalDsd(key)!!.key)
        stream.reset(); assertNull(stream.dsdSourceBinding()); assertFalse(stream.bindDsdOccurrence(key)); assertNull(stream.originalDsd(key)); assertEquals(1, calls)
    }
}
