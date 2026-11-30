package dev.usbdac.player.digital

import android.media.AudioDeviceInfo
import android.media.AudioFormat
import androidx.media3.common.Format
import androidx.media3.common.MimeTypes
import androidx.media3.exoplayer.audio.AudioSink
import org.junit.Assert.*
import org.junit.Test
import java.lang.reflect.Proxy

class DigitalPolicyAudioSinkTest {
    private fun delegate(): AudioSink = Proxy.newProxyInstance(AudioSink::class.java.classLoader, arrayOf(AudioSink::class.java)) { _, method, _ ->
        when (method.name) { "getFormatSupport" -> AudioSink.SINK_FORMAT_SUPPORTED_DIRECTLY; "supportsFormat" -> true; else -> null }
    } as AudioSink
    private fun format(mime: String, rate: Int = 48000) = Format.Builder().setSampleMimeType(mime).setSampleRate(rate).setChannelCount(2).build()
    @Test fun encodedPlanOnlyAdmitsQualifiedExactCodecAndNeverJocOrRateSubstitution() {
        val device = DigitalDeviceIdentity(1, AudioDeviceInfo.TYPE_HDMI, "x")
        val profile = DigitalProfile(AudioFormat.ENCODING_E_AC3, setOf(48000), setOf(12), emptySet(), 0, "test")
        val route = DigitalRouteSnapshot(1, device, "x", 34, 0, listOf(profile), "test")
        val plan = DigitalPlaybackPlan(1, route, RouteConfirmation.STRICT_BEFORE_PAYLOAD, DigitalTransport.PLATFORM_ENCODED,
            AudioFormat.ENCODING_E_AC3, 48000, 12, MimeTypes.AUDIO_E_AC3, DirectSupport.Queried(1, true, AudioFormat.ENCODING_E_AC3, 48000, 12, 1, 2, 1))
        var unavailable = false
        val sink = DigitalPolicyAudioSink(delegate(), plan) { unavailable = true }
        assertEquals(AudioSink.SINK_FORMAT_SUPPORTED_DIRECTLY, sink.getFormatSupport(format(MimeTypes.AUDIO_E_AC3)))
        assertEquals(AudioSink.SINK_FORMAT_UNSUPPORTED, sink.getFormatSupport(format(MimeTypes.AUDIO_E_AC3_JOC)))
        assertEquals(AudioSink.SINK_FORMAT_UNSUPPORTED, sink.getFormatSupport(format(MimeTypes.AUDIO_E_AC3, 96000)))
        assertEquals(AudioSink.SINK_FORMAT_UNSUPPORTED, sink.getFormatSupport(format(MimeTypes.AUDIO_AC3)))
        sink.setVolume(.5f); assertTrue(unavailable)
        val blocked = java.nio.ByteBuffer.allocateDirect(4)
        assertFalse(sink.handleBuffer(blocked, 0, 1)); assertEquals(0, blocked.position())
    }
    @Test fun omittedProfileInformationCannotAuthorizeBitstream() {
        val device = DigitalDeviceIdentity(1, AudioDeviceInfo.TYPE_HDMI, "x")
        val profile = DigitalProfile(AudioFormat.ENCODING_AC3, emptySet(), setOf(12), emptySet(), 0, "unknown rate")
        val route = DigitalRouteSnapshot(1, device, "x", 34, 0, listOf(profile), "test")
        val plan = DigitalPlaybackPlan(1, route, RouteConfirmation.STRICT_BEFORE_PAYLOAD, DigitalTransport.PLATFORM_ENCODED,
            AudioFormat.ENCODING_AC3, 48000, 12, MimeTypes.AUDIO_AC3, DirectSupport.Queried(1, true, AudioFormat.ENCODING_AC3, 48000, 12, 1, 2, 1))
        assertEquals(AudioSink.SINK_FORMAT_UNSUPPORTED, DigitalPolicyAudioSink(delegate(), plan) {}.getFormatSupport(format(MimeTypes.AUDIO_AC3)))
    }
    @Test fun pcmPlanSupportsOnlyStereoPcm16() {
        val device = DigitalDeviceIdentity(1, AudioDeviceInfo.TYPE_HDMI, "x")
        val profile = DigitalProfile(AudioFormat.ENCODING_PCM_16BIT, setOf(48000), setOf(AudioFormat.CHANNEL_OUT_STEREO), emptySet(), 0, "test")
        val route = DigitalRouteSnapshot(1, device, "x", 34, 0, listOf(profile), "test")
        val plan = DigitalPlaybackPlan(1, route, RouteConfirmation.STRICT_BEFORE_PAYLOAD, DigitalTransport.PLATFORM_PCM,
            AudioFormat.ENCODING_PCM_16BIT, 48000, AudioFormat.CHANNEL_OUT_STEREO, MimeTypes.AUDIO_RAW)
        val sink = DigitalPolicyAudioSink(delegate(), plan) {}
        fun pcm(channels: Int) = Format.Builder().setSampleMimeType(MimeTypes.AUDIO_RAW).setSampleRate(48000)
            .setPcmEncoding(androidx.media3.common.C.ENCODING_PCM_16BIT).setChannelCount(channels).build()
        assertEquals(AudioSink.SINK_FORMAT_SUPPORTED_DIRECTLY, sink.getFormatSupport(pcm(2)))
        assertEquals(AudioSink.SINK_FORMAT_UNSUPPORTED, sink.getFormatSupport(pcm(1)))
        assertEquals(AudioSink.SINK_FORMAT_UNSUPPORTED, sink.getFormatSupport(pcm(6)))
        val wider = pcm(2).buildUpon().setPcmEncoding(androidx.media3.common.C.ENCODING_PCM_32BIT).build()
        assertEquals(AudioSink.SINK_FORMAT_UNSUPPORTED, sink.getFormatSupport(wider))
        val allowed = DigitalPolicyAudioSink(delegate(), plan.copy(allowPcm16Conversion = true)) {}
        assertEquals(AudioSink.SINK_FORMAT_SUPPORTED_DIRECTLY, allowed.getFormatSupport(wider))
    }
    @Test fun trueHdIsIndependentlyQualifiedAndNeverUsesAnEac3Plan() {
        val device = DigitalDeviceIdentity(1, AudioDeviceInfo.TYPE_HDMI, "x")
        val profile = DigitalProfile(AudioFormat.ENCODING_DOLBY_TRUEHD, setOf(48000), setOf(12), emptySet(), 0, "test")
        val route = DigitalRouteSnapshot(1, device, "x", 34, 0, listOf(profile), "test")
        val plan = DigitalPlaybackPlan(1, route, RouteConfirmation.STRICT_BEFORE_PAYLOAD, DigitalTransport.PLATFORM_ENCODED,
            AudioFormat.ENCODING_DOLBY_TRUEHD, 48000, 12, MimeTypes.AUDIO_TRUEHD,
            DirectSupport.Queried(1, true, AudioFormat.ENCODING_DOLBY_TRUEHD, 48000, 12, 1, 2, 1))
        val sink = DigitalPolicyAudioSink(delegate(), plan) {}
        assertEquals(AudioSink.SINK_FORMAT_SUPPORTED_DIRECTLY, sink.getFormatSupport(format(MimeTypes.AUDIO_TRUEHD)))
        assertEquals(AudioSink.SINK_FORMAT_UNSUPPORTED, sink.getFormatSupport(format(MimeTypes.AUDIO_E_AC3)))
        assertEquals(AudioSink.SINK_FORMAT_UNSUPPORTED, DigitalPolicyAudioSink(delegate(), plan.copy(route = route.copy(profiles = emptyList()))) {}.getFormatSupport(format(MimeTypes.AUDIO_TRUEHD)))
    }
    @Test fun digitalPcmRequiresActualProducerOrderAfterMapping() {
        val device = DigitalDeviceIdentity(1, AudioDeviceInfo.TYPE_HDMI, "x")
        val profile = DigitalProfile(AudioFormat.ENCODING_PCM_16BIT, setOf(48000), setOf(0xfc), emptySet(), 0, "test")
        val route = DigitalRouteSnapshot(1, device, "x", 34, 0, listOf(profile), "test")
        val plan = DigitalPlaybackPlan(1, route, RouteConfirmation.STRICT_BEFORE_PAYLOAD, DigitalTransport.PLATFORM_PCM,
            AudioFormat.ENCODING_PCM_16BIT, 48000, 0xfc, MimeTypes.AUDIO_RAW)
        val sink = DigitalPolicyAudioSink(delegate(), plan) {}
        val format = Format.Builder().setSampleMimeType(MimeTypes.AUDIO_RAW).setSampleRate(48000).setChannelCount(6)
            .setChannelMask(0xfc).setPcmEncoding(androidx.media3.common.C.ENCODING_PCM_16BIT).build()
        val normal = dev.usbdac.media3.PcmLayouts.fromAndroidMask(0xfc, dev.usbdac.media3.PcmLayoutEvidence.WAVE_HEADER)!!
        val reversed = dev.usbdac.media3.PcmLayoutDescriptor(normal.orderedChannels.reversed().mapIndexed { index, channel -> channel.copy(index = index) }, normal.evidence, 1)
        val plain = AudioSink.AudioSinkConfig.Builder(format).build()
        try { sink.configurePcmLayout(plain, reversed); fail("unordered producer was accepted") } catch (_: AudioSink.ConfigurationException) { }
        val mapping = com.google.common.primitives.ImmutableIntArray.copyOf(intArrayOf(5, 4, 3, 2, 1, 0))
        sink.configurePcmLayout(AudioSink.AudioSinkConfig.Builder(format).setOutputChannelMapping(mapping).build(), reversed)
    }
}
