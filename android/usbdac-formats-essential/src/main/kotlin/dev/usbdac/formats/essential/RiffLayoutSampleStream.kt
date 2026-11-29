package dev.usbdac.formats.essential

import androidx.annotation.OptIn
import androidx.media3.common.C
import androidx.media3.common.MimeTypes
import androidx.media3.common.util.UnstableApi
import androidx.media3.decoder.DecoderInputBuffer
import androidx.media3.exoplayer.FormatHolder
import androidx.media3.exoplayer.source.SampleStream
import dev.usbdac.media3.PcmSourceLayoutEvidence
import dev.usbdac.media3.PcmSourceLayoutStream
import java.io.IOException

/** Checks the actual selected child format against source-owned RIFF evidence. */
@OptIn(UnstableApi::class)
internal class RiffLayoutSampleStream(internal val child: SampleStream, private val evidence: RiffPcmLayoutEvidence.Clear,
    private val leaseEvidence: RiffLayoutLeaseEvidence? = null) : SampleStream, PcmSourceLayoutStream {
    private var failure: IOException? = null
    private var admitted = false
    override fun pcmSourceLayout(): PcmSourceLayoutEvidence? = if (failure == null && admitted && leaseEvidence?.isValid() != false)
        PcmSourceLayoutEvidence(evidence.layout, evidence.androidMask, evidence.sampleRate, evidence.channels, evidence.bits) else null
    override fun authorizeExactPcm(): Boolean = failure == null && admitted && leaseEvidence?.authorize() == true
    override fun isReady() = failure == null && leaseEvidence?.canRead() != false && child.isReady
    override fun maybeThrowError() { failure?.let { throw it }; leaseEvidence?.maybeThrowError(); child.maybeThrowError() }
    override fun skipData(positionUs: Long) = if (failure == null && leaseEvidence?.canRead() != false) child.skipData(positionUs) else 0
    override fun getFlags() = child.flags
    override fun readData(holder: FormatHolder, buffer: DecoderInputBuffer, readFlags: Int): Int {
        if (failure != null || leaseEvidence?.canRead() == false) return C.RESULT_NOTHING_READ
        val result = child.readData(holder, buffer, readFlags)
        if (result == C.RESULT_FORMAT_READ) {
            val f = holder.format
            val bits = when (f?.pcmEncoding) { C.ENCODING_PCM_16BIT -> 16; C.ENCODING_PCM_24BIT -> 24; C.ENCODING_PCM_32BIT -> 32; else -> 0 }
            if (f == null || f.sampleMimeType != MimeTypes.AUDIO_RAW || f.channelMask != evidence.androidMask ||
                f.channelCount != evidence.channels || f.sampleRate != evidence.sampleRate || bits != evidence.bits) {
                failure = NativeFormatException("Stock WAVE format disagrees with source layout")
                admitted = false; holder.clear(); buffer.clear(); return C.RESULT_NOTHING_READ
            }
            if (readFlags and SampleStream.FLAG_PEEK == 0) admitted = true
        }
        return result
    }
}
