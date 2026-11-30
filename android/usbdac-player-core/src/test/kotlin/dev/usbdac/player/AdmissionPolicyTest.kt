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
class AdmissionPolicyTest {
    private class FormatStream(private val format: Format) : SampleStream {
        override fun isReady() = true
        override fun maybeThrowError() = Unit
        override fun skipData(positionUs: Long) = 1
        override fun readData(holder: FormatHolder, buffer: DecoderInputBuffer, readFlags: Int): Int {
            holder.format = format
            return C.RESULT_FORMAT_READ
        }
    }
    @Test fun protectedFormatDoesNotReachRenderer() {
        val source = FormatStream(Format.Builder().setSampleMimeType("audio/raw").setCryptoType(C.CRYPTO_TYPE_FRAMEWORK).build())
        val stream = AdmittedSampleStream(source)
        val holder = FormatHolder()
        assertEquals(C.RESULT_NOTHING_READ, stream.readData(holder, DecoderInputBuffer(0), SampleStream.FLAG_PEEK))
        assertNull(holder.format)
        assertFalse(stream.isReady)
        var first: SourceProtectionException? = null
        try { stream.maybeThrowError(); fail() } catch (e: SourceProtectionException) { first = e }
        try { stream.maybeThrowError(); fail() } catch (e: SourceProtectionException) { assertSame(first, e) }
    }
}
