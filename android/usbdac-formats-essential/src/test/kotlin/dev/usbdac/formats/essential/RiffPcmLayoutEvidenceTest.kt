package dev.usbdac.formats.essential

import java.nio.ByteBuffer
import java.nio.ByteOrder
import org.junit.Assert.*
import org.junit.Test
import androidx.annotation.OptIn
import androidx.media3.common.C
import androidx.media3.common.Format
import androidx.media3.common.util.UnstableApi
import androidx.media3.decoder.DecoderInputBuffer
import androidx.media3.exoplayer.FormatHolder
import androidx.media3.exoplayer.source.SampleStream

class RiffPcmLayoutEvidenceTest {
    private fun wave(channels: Int, waveMask: Int): ByteArray {
        val data = channels * 4 * 2
        return ByteBuffer.allocate(68 + data).order(ByteOrder.LITTLE_ENDIAN).apply {
            put("RIFF".toByteArray()); putInt(capacity() - 8); put("WAVEfmt ".toByteArray()); putInt(40)
            putShort(0xfffe.toShort()); putShort(channels.toShort()); putInt(48000); putInt(48000 * channels * 4)
            putShort((channels * 4).toShort()); putShort(32); putShort(22); putShort(32); putInt(waveMask)
            put(byteArrayOf(1, 0, 0, 0, 0, 0, 0x10, 0, 0x80.toByte(), 0, 0, 0xaa.toByte(), 0, 0x38, 0x9b.toByte(), 0x71))
            put("data".toByteArray()); putInt(data); repeat(data) { put(0) }
        }.array()
    }
    @Test fun mapsWaveMaskToAndroidMaskWithoutReadingPayload() {
        for ((channels, wave, android) in listOf(Triple(6, 0x003f, 0x00fc), Triple(6, 0x060f, 0x183c), Triple(8, 0x063f, 0x18fc))) {
            val bytes = wave(channels, wave); var payloadReads = 0
            val result = RiffPcmLayoutEvidence.inspect(bytes.size.toLong(), { at, dst, off, size ->
                if (at >= 68) payloadReads++
                bytes.copyInto(dst, off, at.toInt(), at.toInt() + size); size
            }, { false }) as RiffPcmLayoutEvidence.Result.Qualified
            assertEquals(wave, result.value.waveMask); assertEquals(android, result.value.androidMask); assertEquals(0, payloadReads)
        }
    }
    @Test fun malformedGeometryAndUnknownMaskAreNotQualified() {
        val bytes = wave(6, 0x003f); bytes[32] = 0
        assertTrue(RiffPcmLayoutEvidence.inspect(bytes.size.toLong(), { at, dst, off, size -> bytes.copyInto(dst, off, at.toInt(), at.toInt() + size); size }, { false }) is RiffPcmLayoutEvidence.Result.Corrupt)
        val unknown = wave(6, 0x0037)
        assertTrue(RiffPcmLayoutEvidence.inspect(unknown.size.toLong(), { at, dst, off, size -> unknown.copyInto(dst, off, at.toInt(), at.toInt() + size); size }, { false }) is RiffPcmLayoutEvidence.Result.Unqualified)
    }
    @Test fun qualifiedHeaderWithoutReachableDataIsIndeterminate() {
        val bytes = wave(6, 0x003f)
        val result = RiffPcmLayoutEvidence.inspect(bytes.size.toLong(), { at, dst, off, size ->
            if (at >= 60) -1 else { bytes.copyInto(dst, off, at.toInt(), at.toInt() + size); size }
        }, { false })
        assertTrue(result is RiffPcmLayoutEvidence.Result.Indeterminate)
    }
    @Test fun ordinaryStereoPcmIsIdentifiedForCarrierInspectionWithoutGrantingALayout() {
        val bytes = ByteBuffer.allocate(48).order(ByteOrder.LITTLE_ENDIAN).apply {
            put("RIFF".toByteArray()); putInt(40); put("WAVEfmt ".toByteArray()); putInt(16)
            putShort(1); putShort(2); putInt(48000); putInt(192000); putShort(4); putShort(16)
            put("data".toByteArray()); putInt(4); putInt(0)
        }.array()
        val result = RiffPcmLayoutEvidence.inspect(bytes.size.toLong(), { at, dst, off, size -> bytes.copyInto(dst, off, at.toInt(), at.toInt() + size); size }, { false })
        assertTrue(result is RiffPcmLayoutEvidence.Result.StereoCarrierCandidate)
    }
    @OptIn(UnstableApi::class)
    @Test fun omittedSampleDataStillConsumesAMatchingFormatButPeekDoesNot() {
        val bytes = wave(6, 0x003f)
        val clear = (RiffPcmLayoutEvidence.inspect(bytes.size.toLong(), { at, dst, off, size -> bytes.copyInto(dst, off, at.toInt(), at.toInt() + size); size }, { false }) as RiffPcmLayoutEvidence.Result.Qualified).value
        val child = object : SampleStream {
            override fun isReady() = true; override fun maybeThrowError() = Unit; override fun skipData(positionUs: Long) = 0
            override fun readData(holder: FormatHolder, buffer: DecoderInputBuffer, readFlags: Int): Int {
                holder.format = Format.Builder().setSampleMimeType("audio/raw").setSampleRate(48000).setChannelCount(6)
                    .setChannelMask(0x00fc).setPcmEncoding(C.ENCODING_PCM_32BIT).build()
                return C.RESULT_FORMAT_READ
            }
        }
        val stream = RiffLayoutSampleStream(child, clear)
        stream.readData(FormatHolder(), DecoderInputBuffer(0), SampleStream.FLAG_PEEK or SampleStream.FLAG_OMIT_SAMPLE_DATA)
        assertNull(stream.pcmSourceLayout())
        stream.readData(FormatHolder(), DecoderInputBuffer(0), SampleStream.FLAG_OMIT_SAMPLE_DATA)
        assertEquals(0x00fc, stream.pcmSourceLayout()!!.androidMask)
    }
    @OptIn(UnstableApi::class)
    @Test fun sourceEvidenceCannotReplaceAMismatchedStockMask() {
        val bytes = wave(6, 0x003f)
        val clear = (RiffPcmLayoutEvidence.inspect(bytes.size.toLong(), { at, dst, off, size -> bytes.copyInto(dst, off, at.toInt(), at.toInt() + size); size }, { false }) as RiffPcmLayoutEvidence.Result.Qualified).value
        val child = object : SampleStream {
            override fun isReady() = true; override fun maybeThrowError() = Unit; override fun skipData(positionUs: Long) = 0
            override fun readData(holder: FormatHolder, buffer: DecoderInputBuffer, readFlags: Int): Int {
                holder.format = Format.Builder().setSampleMimeType("audio/raw").setSampleRate(48000).setChannelCount(6)
                    .setChannelMask(0x183c).setPcmEncoding(C.ENCODING_PCM_32BIT).build()
                return C.RESULT_FORMAT_READ
            }
        }
        val stream = RiffLayoutSampleStream(child, clear)
        assertEquals(C.RESULT_NOTHING_READ, stream.readData(FormatHolder(), DecoderInputBuffer(0), 0))
        assertFalse(stream.isReady); assertNull(stream.pcmSourceLayout())
        try { stream.maybeThrowError(); fail("mismatched extractor mask") } catch (_: NativeFormatException) { }
    }
}
