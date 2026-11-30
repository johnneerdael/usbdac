package dev.usbdac.formats.essential

import androidx.annotation.OptIn
import androidx.media3.common.util.UnstableApi
import androidx.media3.decoder.DecoderInputBuffer
import androidx.media3.exoplayer.FormatHolder
import androidx.media3.exoplayer.source.MediaSource
import dev.usbdac.CaptureChannelPosition
import dev.usbdac.media3.*
import java.nio.ByteOrder
import org.junit.Assert.*
import org.junit.Test

@OptIn(UnstableApi::class)
class DsdConversionWireTest {
    @Test fun convertedSpanIsBoundBeforeWireAndDiscardedByReset() {
        val occurrence = NativePcmOccurrence("run", "period", "queue", MediaSource.MediaPeriodId("uid", 1), "audio", 0, 0)
        val key = DsdOccurrenceKey(occurrence, "source", 1, 3); val spanKey = DsdConversionSpanKey(key, DsdConversionSpanIdentity(1, 9))
        var discarded = 0; var retired = false
        val provider = object : DsdReportSource, DsdConversionEvidenceSource {
            override fun dsdSourceBinding() = DsdSourceBinding("source", 1, 3)
            override fun bindDsdOccurrence(value: DsdOccurrenceKey) = value == key
            override fun originalDsd(expected: DsdOccurrenceKey) = OriginalDsdReport(expected, 2822400, listOf(CaptureChannelPosition.FRONT_LEFT), 128, 0, 0, 0, false)
            override fun dsdConversionSpan(expected: DsdConversionSpanKey) = DsdConversionSpanEvidence(expected, "plan", 2822400, 176400, 0, 0, 0, 0, 2, 0, 32, 0, 0, DsdConversionSpanPhase.PRESENTATION, DsdConversionExactness.UNAVAILABLE)
            override fun dsdConversionProgress(expected: DsdConversionSpanKey) = DsdConversionSpanProgress(expected, 0, discarded, retired)
            override fun accepted(key: DsdConversionSpanKey, firstPcmFrame: Long, acceptedFrames: Int) = Unit
            override fun discarded(key: DsdConversionSpanKey, firstPcmFrame: Long, discardedFrames: Int) { discarded += discardedFrames }
            override fun unavailable(key: DsdConversionSpanKey) = Unit
            override fun retireDsdConversionSpan(expected: DsdConversionSpanKey): Boolean { retired = true; return true }
        }
        val descriptor = NativeBackendDescriptor("dsd", "DSD", "audio/x-dsd", 176400, 1, 32, 2, NativePcmNumericKind.SIGNED_MSB_INT32,
            null, false, "converted", "source", 0, listOf(1), origin = "DSD_CONVERTED_PCM", sourcePrecisionBits = 1, requiresActivation = true)
        val stream = NormalizedPcmSampleStream(descriptor, occurrence, BackendRetirementGate(Any()) {}, provider, provider)
        assertTrue(stream.markBackendOccurrenceAdmitted(occurrence)); assertNotNull(stream.bindConversion(0))
        val block = NativeNormalizedBlock(0, 0, 2, descriptor.numericKind, ByteArray(8), 1, NativeSpanProof.RenderedEngineSpan(0, 2),
            dsdConversionSpan = spanKey.identity)
        assertTrue(stream.offer(0, block)); stream.reset(); assertEquals(2, discarded); assertTrue(retired)
    }
}
