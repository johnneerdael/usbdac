package dev.usbdac.player
import androidx.media3.common.C
import androidx.media3.common.Format
import androidx.media3.decoder.DecoderInputBuffer
import androidx.media3.exoplayer.FormatHolder
import androidx.media3.exoplayer.source.SampleStream
import org.junit.Assert.*
import org.junit.Test
@androidx.annotation.OptIn(androidx.media3.common.util.UnstableApi::class)
class AdmittedSampleStreamTest {
    private class Stream : SampleStream {
        var result = C.RESULT_FORMAT_READ
        var sampleFlags = 0
        var readFlags = -1
        override fun isReady() = true
        override fun maybeThrowError() = Unit
        override fun skipData(positionUs: Long) = 1
        override fun readData(holder: FormatHolder, buffer: DecoderInputBuffer, readFlags: Int): Int {
            this.readFlags = readFlags
            if (result == C.RESULT_FORMAT_READ) holder.format = Format.Builder().setSampleMimeType("audio/raw").build()
            if (result == C.RESULT_BUFFER_READ) buffer.setFlags(sampleFlags)
            return result
        }
    }
    @Test fun encryptedSampleIsWithheldAndFailureLatches() {
        val child = Stream(); val stream = AdmittedSampleStream(child)
        val holder = FormatHolder(); val buffer = DecoderInputBuffer(DecoderInputBuffer.BUFFER_REPLACEMENT_MODE_NORMAL)
        assertEquals(C.RESULT_FORMAT_READ, stream.readData(holder, buffer, 0))
        child.result = C.RESULT_BUFFER_READ; child.sampleFlags = C.BUFFER_FLAG_ENCRYPTED
        val flags = SampleStream.FLAG_PEEK or SampleStream.FLAG_OMIT_SAMPLE_DATA
        assertEquals(C.RESULT_NOTHING_READ, stream.readData(holder, buffer, flags))
        assertEquals(flags, child.readFlags)
        assertFalse(stream.isReady)
        assertEquals(0, stream.skipData(0))
        try { stream.maybeThrowError(); fail("expected protection error") } catch (_: SourceProtectionException) { }
    }
    @Test fun sampleBeforeFormatIsRejected() {
        val child = Stream().apply { result = C.RESULT_BUFFER_READ }
        val stream = AdmittedSampleStream(child)
        assertEquals(C.RESULT_NOTHING_READ, stream.readData(FormatHolder(), DecoderInputBuffer(0), 0))
        try { stream.maybeThrowError(); fail("expected protection error") } catch (_: SourceProtectionException) { }
    }
    @Test fun iecDefaultsDisabled() { assertFalse(EnginePolicy().customIec.enabled) }
    @Test fun iecPeekAndOmitDoNotCreateConsumableSourceEvidence() {
        val bytes=ByteArray(8) { it.toByte() }
        val source=IecAdmittedSource("content","a".repeat(64),Any(),1)
        val child=object : SampleStream {
            var format=true
            override fun isReady()=true
            override fun maybeThrowError()=Unit
            override fun skipData(positionUs: Long)=0
            override fun readData(holder: FormatHolder, buffer: DecoderInputBuffer, readFlags: Int): Int {
                if(format) { format=false; holder.format=Format.Builder().setSampleMimeType("audio/ac3").build(); return C.RESULT_FORMAT_READ }
                buffer.ensureSpaceForWrite(bytes.size); buffer.data!!.put(bytes); buffer.timeUs=32000
                return C.RESULT_BUFFER_READ
            }
        }
        val stream=AdmittedSampleStream(child,source)
        val buffer=DecoderInputBuffer(DecoderInputBuffer.BUFFER_REPLACEMENT_MODE_NORMAL)
        val digest=java.security.MessageDigest.getInstance("SHA-256").digest(bytes).joinToString("") { "%02x".format(it.toInt() and 255) }
        stream.readData(FormatHolder(),buffer,0)
        stream.readData(FormatHolder(),buffer,SampleStream.FLAG_PEEK); assertFalse(source.matches(digest,32000))
        buffer.clear(); stream.readData(FormatHolder(),buffer,SampleStream.FLAG_OMIT_SAMPLE_DATA); assertFalse(source.matches(digest,32000))
        buffer.clear(); stream.readData(FormatHolder(),buffer,0); assertTrue(source.matches(digest,32000))
        assertTrue(source.consume(digest,32000)); assertFalse(source.consume(digest,32000))
    }
}
