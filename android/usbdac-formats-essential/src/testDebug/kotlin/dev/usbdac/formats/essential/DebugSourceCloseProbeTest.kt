package dev.usbdac.formats.essential

import androidx.annotation.OptIn
import androidx.media3.common.util.UnstableApi
import androidx.media3.exoplayer.source.MediaSource
import dev.usbdac.media3.NativePcmOccurrence
import org.junit.Assert.assertEquals
import org.junit.Test

@OptIn(UnstableApi::class)
class DebugSourceCloseProbeTest {
    @Test fun onlyMatchingHostCloseIsCreditedAndBindingsAreIndependent() {
        val first = DebugSourceCloseProbe(); val second = DebugSourceCloseProbe()
        val a = NativePcmOccurrence("a", "one", "queue", MediaSource.MediaPeriodId("a", 1), null, 0, 0)
        val b = NativePcmOccurrence("b", "two", "queue", MediaSource.MediaPeriodId("b", 2), null, 0, 0)
        first.lifetime.registerPreparation(a); second.lifetime.registerPreparation(b)
        (first.lifetime as SourceCloseDiagnostics).sourceClose(b, "source_retired", "host input closed")
        assertEquals(1, first.snapshot().pending)
        (first.lifetime as SourceCloseDiagnostics).sourceClose(a, "source_retirement_failed", "close failed")
        (first.lifetime as SourceCloseDiagnostics).sourceClose(a, "source_retired", "host input closed")
        (second.lifetime as SourceCloseDiagnostics).sourceClose(b, "source_retired", "no host session created")
        assertEquals(1, first.snapshot().failed); assertEquals(0, first.snapshot().closed)
        assertEquals(1, second.snapshot().noSession); assertEquals(0, second.snapshot().closed)
        val success = DebugSourceCloseProbe()
        success.lifetime.registerPreparation(a)
        (success.lifetime as SourceCloseDiagnostics).sourceClose(a, "source_retired", "host input closed")
        assertEquals(1, success.snapshot().closed); assertEquals(0, success.snapshot().pending)
    }
}
