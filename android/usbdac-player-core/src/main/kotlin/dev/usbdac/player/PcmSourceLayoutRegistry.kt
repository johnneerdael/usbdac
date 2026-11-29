package dev.usbdac.player

import androidx.annotation.OptIn
import androidx.media3.common.Format
import androidx.media3.common.C
import androidx.media3.common.util.UnstableApi
import androidx.media3.exoplayer.source.MediaSource
import androidx.media3.exoplayer.source.SampleStream
import dev.usbdac.media3.PcmSourceLayoutEvidence
import dev.usbdac.media3.PcmSourceLayoutStream

/** Playback-thread bindings map admitted streams to Media3's actual outer period identities. */
@OptIn(UnstableApi::class)
internal class PcmSourceLayoutRegistry {
    private data class DecoderOutput(val id: MediaSource.MediaPeriodId, val stream: SampleStream, val lease: Long,
        val revision: Long, val name: String, val mime: String?, val mask: Int, val channels: Int, val rate: Int,
        val pcmEncoding: Int)
    private val bindings = LinkedHashMap<MediaSource.MediaPeriodId, SampleStream>()
    private var active: Triple<MediaSource.MediaPeriodId, SampleStream, Long>? = null
    private var staged: DecoderOutput? = null
    private var revision = 0L
    fun bind(id: MediaSource.MediaPeriodId, stream: SampleStream) {
        bindings.remove(id); bindings[id] = stream
        while (bindings.size > 8) bindings.remove(bindings.keys.first())
    }
    fun activate(id: MediaSource.MediaPeriodId, stream: SampleStream, lease: Long) {
        bind(id, stream); active = Triple(id, stream, lease); staged = null
    }
    fun clearDecoder() { staged = null }
    fun clear() { bindings.clear(); active = null; staged = null }
    fun stageDecoder(id: MediaSource.MediaPeriodId?, name: String?, input: Format, output: android.media.MediaFormat?) {
        staged = null
        val binding = active ?: return
        if (id != binding.first || name == null || output == null || input.sampleMimeType == androidx.media3.common.MimeTypes.AUDIO_RAW ||
            (binding.second as? AdmittedSampleStream)?.hasAdmittedClearFormat() != true ||
            !output.containsKey(android.media.MediaFormat.KEY_CHANNEL_MASK) || !output.containsKey(android.media.MediaFormat.KEY_CHANNEL_COUNT) ||
            !output.containsKey(android.media.MediaFormat.KEY_SAMPLE_RATE)) return
        val mask = output.getInteger(android.media.MediaFormat.KEY_CHANNEL_MASK)
        val channels = output.getInteger(android.media.MediaFormat.KEY_CHANNEL_COUNT)
        val rate = output.getInteger(android.media.MediaFormat.KEY_SAMPLE_RATE)
        if (Integer.bitCount(mask) != channels) return
        val pcmEncoding = if (output.containsKey(android.media.MediaFormat.KEY_PCM_ENCODING)) output.getInteger(android.media.MediaFormat.KEY_PCM_ENCODING)
            else if (output.containsKey("v-bits-per-sample")) androidx.media3.common.util.Util.getPcmEncoding(output.getInteger("v-bits-per-sample"))
            else C.ENCODING_PCM_16BIT
        staged = DecoderOutput(binding.first, binding.second, binding.third, ++revision, name, input.sampleMimeType, mask, channels, rate, pcmEncoding)
    }
    fun decoderEvidence(config: androidx.media3.exoplayer.audio.AudioSink.AudioSinkConfig): dev.usbdac.media3.PcmLayoutDescriptor? {
        val value = staged ?: return null
        val current = active ?: return null
        val format = config.format
        if (config.mediaPeriodId != value.id || current.first != value.id || current.second !== value.stream || current.third != value.lease ||
            format.channelMask != value.mask || format.channelCount != value.channels || format.sampleRate != value.rate || format.pcmEncoding != value.pcmEncoding ||
            (value.stream as? AdmittedSampleStream)?.hasAdmittedClearFormat() != true) return null
        val canonical = dev.usbdac.media3.PcmLayouts.fromAndroidMask(value.mask, dev.usbdac.media3.PcmLayoutEvidence.DECODER_CHANNEL_LAYOUT, value.revision) ?: return null
        val mapping = config.outputChannelMapping?.let { m -> List(m.length()) { m[it] } } ?: (0 until value.channels).toList()
        if (mapping.size != value.channels || mapping.toSet() != (0 until value.channels).toSet()) return null
        if (mapping.indices.any { mapping[it] != it }) {
            val quirk = value.name in setOf("OMX.google.vorbis.decoder", "c2.android.vorbis.decoder", "OMX.google.opus.decoder", "c2.android.opus.decoder") &&
                value.mime in setOf(androidx.media3.common.MimeTypes.AUDIO_VORBIS, androidx.media3.common.MimeTypes.AUDIO_OPUS)
            if (!quirk) return null
        }
        val raw = arrayOfNulls<dev.usbdac.CaptureChannel>(value.channels)
        mapping.forEachIndexed { out, input -> raw[input] = canonical.orderedChannels[out].copy(index = input) }
        return dev.usbdac.media3.PcmLayoutDescriptor(raw.map { checkNotNull(it) }, canonical.evidence, canonical.descriptorRevision)
    }
    fun evidence(id: MediaSource.MediaPeriodId?, format: Format): PcmSourceLayoutEvidence? {
        if (id == null || id.isAd) return null
        val stream = bindings[id] as? PcmSourceLayoutStream ?: return null
        val value = stream.pcmSourceLayout() ?: return null
        val bits = when (format.pcmEncoding) { C.ENCODING_PCM_16BIT -> 16; C.ENCODING_PCM_24BIT -> 24; C.ENCODING_PCM_32BIT -> 32; else -> 0 }
        if (format.channelMask != value.androidMask || format.channelCount != value.channels || format.sampleRate != value.sampleRate || bits != value.validBits) return null
        return value.takeIf { stream.authorizeExactPcm() }
    }
}
