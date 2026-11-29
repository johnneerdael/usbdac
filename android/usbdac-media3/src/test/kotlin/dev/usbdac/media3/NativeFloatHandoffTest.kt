package dev.usbdac.media3

import androidx.annotation.OptIn
import androidx.media3.common.C
import androidx.media3.common.Format
import androidx.media3.common.MimeTypes
import androidx.media3.common.util.UnstableApi
import androidx.media3.exoplayer.audio.AudioSink
import androidx.media3.exoplayer.source.MediaSource
import dev.usbdac.BitPerfectState
import dev.usbdac.PcmOutput
import dev.usbdac.StreamEncoding
import dev.usbdac.StreamRequest
import dev.usbdac.WriteFormat
import java.nio.ByteBuffer
import java.nio.ByteOrder
import kotlinx.coroutines.flow.MutableStateFlow
import org.junit.Assert.*
import org.junit.Test

@OptIn(UnstableApi::class)
class NativeFloatHandoffTest {
    private class Source(private val negotiated: StreamEncoding? = null) : OutputSource {
        var opens = 0; var request: StreamRequest? = null
        override fun open(request: StreamRequest): OpenedOutput {
            opens++; this.request = request
            val format = WriteFormat(request.sampleRate, request.channels, 4, 32, request.sampleRate, negotiated ?: request.encoding)
            val output = object : PcmOutput {
                override val writableBytes get() = 32
                override fun write(buffer: ByteBuffer): Int { val n = buffer.remaining(); buffer.position(buffer.limit()); return n }
                override fun play() = Unit; override fun pause() = Unit; override fun flush() = Unit; override fun drain() = Unit
                override val isDrained get() = true; override val playedFrames get() = 0L; override val latencyFrames get() = 0L
                override val bitPerfect = MutableStateFlow<BitPerfectState>(BitPerfectState.Unverifiable("test"))
                override fun close() = Unit
            }
            return OpenedOutput(output, format, request)
        }
        override fun close(output: OpenedOutput) = output.output.close()
        override fun takeLookAgain() = false
        override fun setVolumeMultiplier(multiplier: Float) = Unit
    }
    private fun key() = NativePcmBlockKey(NativePcmOccurrence("run", "float", "queue", MediaSource.MediaPeriodId("period", 1), "audio:0", 0, 0),
        0, 0, 4, 32, 48000, 1, 0, 1, 48000, NativePcmNumericKind.IEEE_FLOAT32)
    private fun sink(source: Source, encoding: Int): UsbDacAudioSink = UsbDacAudioSink(source).also {
        val format = Format.Builder().setSampleMimeType(MimeTypes.AUDIO_RAW).setSampleRate(48000).setChannelCount(1).setPcmEncoding(encoding).build()
        it.configure(AudioSink.AudioSinkConfig.Builder(format).build())
    }
    @Test fun floatWordsAndEncodingReachAcceptedReceiptUnchanged() {
        val words = intArrayOf(0, Int.MIN_VALUE, 1, 0x7fc12345)
        val data = ByteBuffer.allocateDirect(16).order(ByteOrder.LITTLE_ENDIAN).apply { words.forEach { putInt(it) }; flip() }
        val source = Source(); val sink = sink(source, C.ENCODING_PCM_FLOAT); val key = key()
        val channel = NativePcmObservationChannel("run").also { it.registerOccurrence(key.occurrence.copy(trackId = null)) }
        assertTrue(sink.beginNativePcmBlock(key, channel, data)); assertTrue(sink.handleBuffer(data, 0, 1))
        assertEquals(StreamEncoding.PCM_FLOAT32, source.request!!.encoding)
        val accepted = channel.poll() as NativePcmEvent.Accepted
        val actual = accepted.pcm.duplicate().order(ByteOrder.LITTLE_ENDIAN)
        assertArrayEquals(words, IntArray(4) { actual.int })
        channel.acknowledge(accepted); channel.acknowledge(channel.poll() as NativePcmEvent.Retired); sink.release()
    }
    @Test fun wrongNumericKindFailsBeforeOutputAndWrongNegotiationBeforePayload() {
        val key = key(); val data = ByteBuffer.allocateDirect(16)
        val channel = NativePcmObservationChannel("run").also { it.registerOccurrence(key.occurrence.copy(trackId = null)) }
        val source = Source(); val mismatch = sink(source, C.ENCODING_PCM_32BIT)
        assertTrue(mismatch.beginNativePcmBlock(key, channel, data))
        try { mismatch.handleBuffer(data, 0, 1); fail("wrong producer encoding") } catch (_: AudioSink.ConfigurationException) { }
        assertEquals(0, source.opens); mismatch.flush()
        channel.acknowledge(channel.poll() as NativePcmEvent.Retired); mismatch.release()
        val converted = Source(StreamEncoding.PCM); val floatSink = sink(converted, C.ENCODING_PCM_FLOAT)
        val next = ByteBuffer.allocateDirect(16); assertTrue(floatSink.beginNativePcmBlock(key, channel, next))
        try { floatSink.handleBuffer(next, 0, 1); fail("wrong target encoding") } catch (_: AudioSink.InitializationException) { }
        floatSink.flush(); channel.acknowledge(channel.poll() as NativePcmEvent.Retired); floatSink.release()
    }
}
