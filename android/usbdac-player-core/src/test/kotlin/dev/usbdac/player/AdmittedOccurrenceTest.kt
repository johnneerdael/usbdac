package dev.usbdac.player

import androidx.annotation.OptIn
import androidx.media3.common.C
import androidx.media3.common.Format
import androidx.media3.common.util.UnstableApi
import androidx.media3.decoder.DecoderInputBuffer
import androidx.media3.exoplayer.FormatHolder
import androidx.media3.exoplayer.source.MediaSource
import androidx.media3.exoplayer.source.SampleStream
import dev.usbdac.media3.NativeOccurrenceStream
import dev.usbdac.media3.NativePcmOccurrence
import org.junit.Assert.*
import org.junit.Test

@OptIn(UnstableApi::class)
class AdmittedOccurrenceTest {
    @Test fun occurrenceCrossesTheSameWrapperOnlyAfterClearFormatAdmission() {
        val id = MediaSource.MediaPeriodId("period", 12)
        val occurrence = NativePcmOccurrence("run", "source-a", "queue-a", id, "native-stream:0", 4, 0)
        var protected = false
        val child = object : SampleStream, NativeOccurrenceStream {
            override fun nativeOccurrence() = occurrence
            override fun isReady() = true
            override fun maybeThrowError() = Unit
            override fun skipData(positionUs: Long) = 0
            override fun readData(holder: FormatHolder, buffer: DecoderInputBuffer, readFlags: Int): Int {
                holder.format = Format.Builder().setSampleMimeType("audio/x-usbdac-native-packet")
                    .setCryptoType(if (protected) C.CRYPTO_TYPE_FRAMEWORK else C.CRYPTO_TYPE_NONE).build()
                return C.RESULT_FORMAT_READ
            }
        }
        val admitted = AdmittedSampleStream(child)
        assertNull(admitted.nativeOccurrence())
        assertEquals(C.RESULT_FORMAT_READ, admitted.readData(FormatHolder(), DecoderInputBuffer(0), SampleStream.FLAG_PEEK))
        assertEquals(occurrence, admitted.nativeOccurrence())
        protected = true
        assertEquals(C.RESULT_NOTHING_READ, admitted.readData(FormatHolder(), DecoderInputBuffer(0), SampleStream.FLAG_OMIT_SAMPLE_DATA))
        assertNull(admitted.nativeOccurrence())
        try { admitted.maybeThrowError(); fail("expected protected-source failure") } catch (_: SourceProtectionException) { }
    }
}
