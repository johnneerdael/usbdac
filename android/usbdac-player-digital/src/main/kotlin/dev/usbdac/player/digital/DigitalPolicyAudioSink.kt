package dev.usbdac.player.digital

import android.media.AudioFormat
import androidx.media3.common.C
import androidx.media3.common.Format
import androidx.media3.common.PlaybackParameters
import androidx.media3.common.AuxEffectInfo
import androidx.media3.common.MimeTypes
import androidx.media3.common.util.UnstableApi
import androidx.media3.exoplayer.audio.AudioOffloadSupport
import androidx.media3.exoplayer.audio.AudioOutputProvider
import androidx.media3.exoplayer.audio.AudioSink
import androidx.media3.exoplayer.audio.ForwardingAudioSink
import java.nio.ByteBuffer

/** A frozen plan admits only its declared transport. It never enables IEC, offload or fallback. */
@UnstableApi
class DigitalPolicyAudioSink(delegate: AudioSink, private val plan: DigitalPlaybackPlan,
    private val onTerminalFailure: (DigitalFailure) -> Unit = {}, private val admissionCurrent: () -> Boolean = { true },
    private val onAttenuationUnavailable: () -> Unit) : ForwardingAudioSink(delegate), dev.usbdac.media3.PcmLayoutSink {
    constructor(delegate: AudioSink, plan: DigitalPlaybackPlan, onTerminalFailure: (DigitalFailure) -> Unit,
        onAttenuationUnavailable: () -> Unit) : this(delegate, plan, onTerminalFailure, { true }, onAttenuationUnavailable)
    @Volatile private var attenuationBlocked = false
    private fun permitted(format: Format): Boolean {
        if (!admissionCurrent() || format.sampleRate != plan.sampleRate) return false
        return when (plan.transport) {
            DigitalTransport.PLATFORM_PCM -> format.sampleMimeType == MimeTypes.AUDIO_RAW &&
                format.pcmEncoding in setOf(C.ENCODING_PCM_16BIT, C.ENCODING_PCM_24BIT, C.ENCODING_PCM_32BIT, C.ENCODING_PCM_FLOAT) &&
                (format.pcmEncoding == C.ENCODING_PCM_16BIT || plan.allowPcm16Conversion) &&
                format.channelCount == Integer.bitCount(plan.channelMask) && plan.encoding == AudioFormat.ENCODING_PCM_16BIT &&
                plan.route.profiles.any { it.encapsulationType == 0 && it.proves(plan.encoding, plan.sampleRate, plan.channelMask) }
            DigitalTransport.PLATFORM_ENCODED -> format.sampleMimeType == plan.sourceMime &&
                digitalEncoding(format.sampleMimeType) == plan.encoding &&
                plan.route.profiles.any { it.encapsulationType == 0 && it.proves(plan.encoding, plan.sampleRate, plan.channelMask) } &&
                (plan.directSupport as? DirectSupport.Queried)?.proves(plan) == true
            DigitalTransport.CUSTOM_IEC -> false
        }
    }
    override fun supportsFormat(format: Format) = getFormatSupport(format) != AudioSink.SINK_FORMAT_UNSUPPORTED
    override fun getFormatSupport(format: Format): Int {
        if (!permitted(format)) return AudioSink.SINK_FORMAT_UNSUPPORTED
        val support = super.getFormatSupport(format)
        return if (plan.transport == DigitalTransport.PLATFORM_ENCODED && support != AudioSink.SINK_FORMAT_SUPPORTED_DIRECTLY)
            AudioSink.SINK_FORMAT_UNSUPPORTED else support
    }
    override fun getFormatOffloadSupport(format: Format): AudioOffloadSupport = AudioOffloadSupport.DEFAULT_UNSUPPORTED
    override fun configure(config: AudioSink.AudioSinkConfig) {
        if (!permitted(config.format)) throw AudioSink.ConfigurationException("Format not authorized by frozen digital plan", config.format)
        if (plan.transport == DigitalTransport.PLATFORM_PCM && config.format.channelCount > 2)
            throw AudioSink.ConfigurationException("Digital multichannel PCM requires layout evidence", config.format)
        super.configure(config)
    }
    override fun supportsPcmLayout(format: Format, layout: dev.usbdac.media3.PcmLayoutDescriptor): Boolean =
        permitted(format) && layout.orderedChannels.size == format.channelCount &&
            (dev.usbdac.media3.PcmLayouts.androidMask(layout) == plan.channelMask ||
                (plan.channelMask == AudioFormat.CHANNEL_OUT_STEREO && layout.orderedChannels.map { it.position }.toSet() ==
                    setOf(dev.usbdac.CaptureChannelPosition.FRONT_LEFT, dev.usbdac.CaptureChannelPosition.FRONT_RIGHT))) && super.supportsFormat(format)
    override fun configurePcmLayout(config: AudioSink.AudioSinkConfig, layout: dev.usbdac.media3.PcmLayoutDescriptor) {
        if (!supportsPcmLayout(config.format, layout)) throw AudioSink.ConfigurationException("Digital PCM layout is not authorized", config.format)
        val mapping = config.outputChannelMapping?.let { value -> List(value.length()) { value[it] } }
        if (mapping != null && (mapping.size != layout.orderedChannels.size || mapping.toSet() != layout.orderedChannels.indices.toSet()))
            throw AudioSink.ConfigurationException("Digital PCM mapping is not bijective", config.format)
        val canonical = dev.usbdac.media3.PcmLayouts.fromAndroidMask(plan.channelMask, dev.usbdac.media3.PcmLayoutEvidence.DECODER_CHANNEL_LAYOUT)
            ?: if (plan.channelMask == AudioFormat.CHANNEL_OUT_STEREO) dev.usbdac.media3.PcmLayoutDescriptor(
                listOf(dev.usbdac.CaptureChannel(0, dev.usbdac.CaptureChannelPosition.FRONT_LEFT),
                    dev.usbdac.CaptureChannel(1, dev.usbdac.CaptureChannelPosition.FRONT_RIGHT)),
                dev.usbdac.media3.PcmLayoutEvidence.DECODER_CHANNEL_LAYOUT, 0)
            else throw AudioSink.ConfigurationException("Digital PCM output layout unsupported", config.format)
        val producer = (mapping ?: layout.orderedChannels.indices.toList()).map { layout.orderedChannels[it].position }
        if (producer != canonical.orderedChannels.map { it.position })
            throw AudioSink.ConfigurationException("Digital PCM mapping does not produce selected output order", config.format)
        super.configure(config)
    }
    override fun setPreferredDevice(device: android.media.AudioDeviceInfo?) {
        if (device == null || DigitalDeviceIdentity.from(device) != plan.route.requested)
            throw UnsupportedOperationException("Digital route is frozen")
        super.setPreferredDevice(device)
    }
    override fun setVirtualDeviceId(virtualDeviceId: Int) {
        if (virtualDeviceId != C.INDEX_UNSET) throw UnsupportedOperationException("Digital virtual device is not qualified")
        super.setVirtualDeviceId(virtualDeviceId)
    }
    override fun setAudioOutputProvider(provider: AudioOutputProvider) { throw UnsupportedOperationException("Digital provider is frozen") }
    override fun enableTunnelingV21() { throw UnsupportedOperationException("Digital tunneling is not qualified") }
    override fun setOffloadMode(offloadMode: Int) { if (offloadMode != 0) throw UnsupportedOperationException("Digital offload is not qualified") }
    override fun setPlaybackParameters(playbackParameters: PlaybackParameters) {
        if (plan.transport == DigitalTransport.PLATFORM_ENCODED && (playbackParameters.speed != 1f || playbackParameters.pitch != 1f))
            throw UnsupportedOperationException("Encoded speed and pitch changes are not supported")
        super.setPlaybackParameters(playbackParameters)
    }
    override fun setSkipSilenceEnabled(skipSilenceEnabled: Boolean) {
        if (plan.transport == DigitalTransport.PLATFORM_ENCODED && skipSilenceEnabled)
            throw UnsupportedOperationException("Encoded silence skipping is not supported")
        super.setSkipSilenceEnabled(skipSilenceEnabled)
    }
    override fun setAuxEffectInfo(auxEffectInfo: AuxEffectInfo) {
        if (plan.transport == DigitalTransport.PLATFORM_ENCODED && auxEffectInfo.effectId != 0)
            throw UnsupportedOperationException("Encoded effects are not supported")
        super.setAuxEffectInfo(auxEffectInfo)
    }
    @Synchronized override fun handleBuffer(buffer: ByteBuffer, presentationTimeUs: Long, encodedAccessUnitCount: Int): Boolean {
        if (!admissionCurrent()) { onTerminalFailure(DigitalFailure.POLICY_CHANGED); return false }
        if (attenuationBlocked) return false
        return super.handleBuffer(buffer, presentationTimeUs, encodedAccessUnitCount)
    }
    @Synchronized override fun setVolume(volume: Float) {
        if (plan.transport == DigitalTransport.PLATFORM_ENCODED && volume < 1f) {
            attenuationBlocked = true
            onTerminalFailure(DigitalFailure.ATTENUATION_UNAVAILABLE)
            super.setVolume(volume)
            onAttenuationUnavailable()
        } else if (!attenuationBlocked) super.setVolume(volume)
    }
}
