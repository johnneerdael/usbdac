package dev.usbdac.player

import androidx.annotation.OptIn
import androidx.media3.common.C
import androidx.media3.common.Format
import androidx.media3.common.util.UnstableApi
import androidx.media3.decoder.DecoderInputBuffer
import androidx.media3.exoplayer.FormatHolder
import androidx.media3.exoplayer.source.MediaSource
import androidx.media3.exoplayer.source.SampleStream
import dev.usbdac.media3.*
import org.junit.Assert.*
import org.junit.Test

@OptIn(UnstableApi::class)
class PcmSourceLayoutRegistryTest {
    @Test fun onlyConsumedClearMatchingPeriodAndExtractorMaskCanAuthorize() {
        val layout = PcmLayouts.fromAndroidMask(0x00fc, PcmLayoutEvidence.WAVE_HEADER)!!
        val evidence = PcmSourceLayoutEvidence(layout, 0x00fc, 48000, 6, 32)
        val format = Format.Builder().setSampleMimeType("audio/raw").setSampleRate(48000).setChannelCount(6).setChannelMask(0x00fc).setPcmEncoding(C.ENCODING_PCM_32BIT).build()
        val child = object : SampleStream, PcmSourceLayoutStream {
            override fun pcmSourceLayout() = evidence
            override fun authorizeExactPcm() = true
            override fun isReady() = true; override fun maybeThrowError() = Unit; override fun skipData(positionUs: Long) = 0
            override fun readData(holder: FormatHolder, buffer: DecoderInputBuffer, readFlags: Int): Int { holder.format = format; return C.RESULT_FORMAT_READ }
        }
        val stream = AdmittedSampleStream(child); val id = MediaSource.MediaPeriodId("outer", 7); val registry = PcmSourceLayoutRegistry()
        registry.bind(id, stream); assertNull(registry.evidence(id, format))
        stream.readData(FormatHolder(), DecoderInputBuffer(0), SampleStream.FLAG_PEEK); assertNull(registry.evidence(id, format))
        stream.readData(FormatHolder(), DecoderInputBuffer(0), SampleStream.FLAG_PEEK or SampleStream.FLAG_OMIT_SAMPLE_DATA); assertNull(registry.evidence(id, format))
        stream.readData(FormatHolder(), DecoderInputBuffer(0), SampleStream.FLAG_OMIT_SAMPLE_DATA); assertEquals(evidence, registry.evidence(id, format))
        assertNull(registry.evidence(id.copyWithWindowSequenceNumber(8), format))
        assertNull(registry.evidence(id, format.buildUpon().setChannelMask(0x183c).build()))
        assertNull(registry.evidence(id, format.buildUpon().setPcmEncoding(C.ENCODING_PCM_16BIT).build()))
    }
}
