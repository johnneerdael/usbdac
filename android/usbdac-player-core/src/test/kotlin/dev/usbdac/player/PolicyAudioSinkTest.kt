package dev.usbdac.player

import androidx.annotation.OptIn
import androidx.media3.common.Format
import androidx.media3.common.C
import androidx.media3.common.MimeTypes
import androidx.media3.common.util.UnstableApi
import androidx.media3.exoplayer.audio.AudioSink
import androidx.media3.exoplayer.audio.ForwardingAudioSink
import dev.usbdac.StreamRequest
import dev.usbdac.media3.OpenedOutput
import dev.usbdac.media3.OutputSource
import dev.usbdac.media3.UsbDacAudioSink
import org.junit.Assert.*
import org.junit.Test

@OptIn(UnstableApi::class)
class PolicyAudioSinkTest {
    @Test fun trackInitializationIsObservedAndForwarded() {
        val source = object : OutputSource {
            override fun open(request: StreamRequest): OpenedOutput = error("unexpected open")
            override fun close(output: OpenedOutput) = Unit
            override fun takeLookAgain() = false
            override fun setVolumeMultiplier(multiplier: Float) = Unit
        }
        lateinit var upstream: AudioSink.Listener
        val delegate = object : ForwardingAudioSink(UsbDacAudioSink(source)) {
            override fun setListener(listener: AudioSink.Listener) { upstream = listener }
        }
        val observed = mutableListOf<AudioSink.AudioTrackConfig>()
        val forwarded = mutableListOf<AudioSink.AudioTrackConfig>()
        val released = mutableListOf<AudioSink.AudioTrackConfig>()
        val advancing = mutableListOf<Long>()
        val errors = mutableListOf<Exception>()
        val sink = PolicyAudioSink(delegate, true, onAudioTrackInitialized = { observed.add(it) }) { }
        sink.setListener(object : AudioSink.Listener {
            override fun onPositionDiscontinuity() = Unit
            override fun onUnderrun(bufferSize: Int, bufferSizeMs: Long, elapsedSinceLastFeedMs: Long) = Unit
            override fun onSkipSilenceEnabledChanged(skipSilenceEnabled: Boolean) = Unit
            override fun onAudioTrackInitialized(audioTrackConfig: AudioSink.AudioTrackConfig) { forwarded.add(audioTrackConfig) }
            override fun onAudioTrackReleased(audioTrackConfig: AudioSink.AudioTrackConfig) { released.add(audioTrackConfig) }
            override fun onPositionAdvancing(playoutStartSystemTimeMs: Long) { advancing.add(playoutStartSystemTimeMs) }
            override fun onAudioSinkError(audioSinkError: Exception) { errors.add(audioSinkError) }
        })
        val config = AudioSink.AudioTrackConfig(C.ENCODING_PCM_16BIT, 48000, 12, false, false, 4096)
        val error = IllegalStateException("sink error")
        upstream.onAudioTrackInitialized(config)
        upstream.onAudioTrackReleased(config)
        upstream.onPositionAdvancing(42)
        upstream.onAudioSinkError(error)
        assertEquals(listOf(config), observed)
        assertEquals(listOf(config), forwarded)
        assertEquals(listOf(config), released)
        assertEquals(listOf(42L), advancing)
        assertEquals(listOf(error), errors)
    }

    @Test fun compressedFormatCannotSelectDirectBypassOrOpenOutput() {
        var opens = 0
        val source = object : OutputSource {
            override fun open(request: StreamRequest): OpenedOutput { opens++; error("unexpected open") }
            override fun close(output: OpenedOutput) = Unit
            override fun takeLookAgain() = false
            override fun setVolumeMultiplier(multiplier: Float) = Unit
        }
        val sink = PolicyAudioSink(UsbDacAudioSink(source), false, null) { }
        val compressed = Format.Builder().setSampleMimeType(MimeTypes.AUDIO_MPEG).setChannelCount(2).setSampleRate(48000).build()
        assertEquals(AudioSink.SINK_FORMAT_UNSUPPORTED, sink.getFormatSupport(compressed))
        assertFalse(sink.supportsFormat(compressed))
        assertEquals(0, opens)
    }
}
