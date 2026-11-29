package dev.usbdac.player

import androidx.annotation.OptIn
import androidx.media3.common.C
import androidx.media3.common.Format
import androidx.media3.common.util.UnstableApi
import androidx.media3.decoder.DecoderInputBuffer
import androidx.media3.exoplayer.FormatHolder
import androidx.media3.exoplayer.source.SampleStream
import org.junit.Assert.*
import org.junit.Test

@OptIn(UnstableApi::class)
class AdaptiveAdmissionTest {
    private class Source(private val mime: String) : SampleStream {
        var result = C.RESULT_FORMAT_READ
        var protected = false
        var encrypted = false
        var calls = 0
        override fun isReady() = true
        override fun maybeThrowError() = Unit
        override fun skipData(positionUs: Long) = 0
        override fun readData(holder: FormatHolder, buffer: DecoderInputBuffer, readFlags: Int): Int {
            calls++
            if (result == C.RESULT_FORMAT_READ) holder.format = Format.Builder().setSampleMimeType(mime)
                .setCryptoType(if (protected) C.CRYPTO_TYPE_FRAMEWORK else C.CRYPTO_TYPE_NONE).build()
            if (result == C.RESULT_BUFFER_READ && encrypted) buffer.setFlags(C.BUFFER_FLAG_ENCRYPTED)
            return result
        }
    }
    @Test fun adaptiveProtectedFormatIsWithheldAfterClearSamples() {
        val source = Source("audio/mp4a-latm"); val stream = AdmittedSampleStream(source)
        val holder = FormatHolder(); val buffer = DecoderInputBuffer(0)
        assertEquals(C.RESULT_FORMAT_READ, stream.readData(holder, buffer, 0))
        source.result = C.RESULT_BUFFER_READ
        assertEquals(C.RESULT_BUFFER_READ, stream.readData(holder, buffer, 0))
        source.result = C.RESULT_FORMAT_READ; source.protected = true
        assertEquals(C.RESULT_NOTHING_READ, stream.readData(holder, buffer, SampleStream.FLAG_PEEK))
        assertNull(holder.format); assertFalse(stream.isReady)
        val calls = source.calls
        assertEquals(C.RESULT_NOTHING_READ, stream.readData(holder, buffer, 0))
        assertEquals(calls, source.calls)
        try { stream.maybeThrowError(); fail("expected protected format error") } catch (_: SourceProtectionException) { }
    }
    @Test fun encryptedCompressedBypassIsWithheldEvenWhenSampleDataOmitted() {
        val source = Source("audio/mpeg"); val stream = AdmittedSampleStream(source)
        val holder = FormatHolder(); val buffer = DecoderInputBuffer(0)
        assertEquals(C.RESULT_FORMAT_READ, stream.readData(holder, buffer, 0))
        source.result = C.RESULT_BUFFER_READ; source.encrypted = true
        assertEquals(C.RESULT_NOTHING_READ, stream.readData(holder, buffer, SampleStream.FLAG_OMIT_SAMPLE_DATA))
        assertFalse(buffer.isEncrypted)
        assertEquals(0, buffer.cryptoInfo.numSubSamples)
        try { stream.maybeThrowError(); fail("expected encrypted sample error") } catch (_: SourceProtectionException) { }
    }
}
