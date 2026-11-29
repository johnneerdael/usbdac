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
import dev.usbdac.StreamRequest
import dev.usbdac.WriteFormat
import java.nio.ByteBuffer
import java.nio.ByteOrder
import kotlinx.coroutines.flow.MutableStateFlow
import org.junit.Assert.*
import org.junit.Test

@OptIn(UnstableApi::class)
class NativePcmHandoffTest {
    @Test fun partialOrGappedSourceCannotBeSealedAsComplete() {
        val source = Source(mutableListOf(32, 32)); val sink = sink(source)
        val occurrence = key().occurrence
        val first = buffer()
        sink.beginNativeInterval(NativePcmIntervalBlock(occurrence, 0, 8, 17, 0, 48000, NativePcmNumericKind.SIGNED_MSB_INT32), first)
        assertTrue(sink.handleBuffer(first, 0, 1)); sink.finishNativeIntervalBlock(first); sink.sealNativeInterval(occurrence)
        assertNull(sink.acceptedNativeInterval(occurrence))
        val gap = buffer()
        sink.beginNativeInterval(NativePcmIntervalBlock(occurrence, 9, 8, 17, 0, 48000, NativePcmNumericKind.SIGNED_MSB_INT32), gap)
        assertTrue(sink.handleBuffer(gap, 166, 1)); sink.finishNativeIntervalBlock(gap); sink.sealNativeInterval(occurrence)
        assertNull(sink.acceptedNativeInterval(occurrence)); sink.release()
    }
    @Test fun finiteIntervalsTrackActualPartialAcceptanceAndExcludeSuccessorTail() {
        var written = 0L; var played = 0L; var closes = 0
        val accepted = java.io.ByteArrayOutputStream()
        val target = object : OutputSource {
            override fun open(request: StreamRequest): OpenedOutput {
                val pcm = object : PcmOutput {
                    override val writableBytes get() = ((4800L - (written - played)).coerceAtLeast(0) * 8).toInt()
                    override fun write(buffer: ByteBuffer): Int {
                        val count = minOf(buffer.remaining(), writableBytes) / 8 * 8
                        val bytes = ByteArray(count); buffer.get(bytes); accepted.write(bytes); written += count / 8; return count
                    }
                    override fun play() = Unit; override fun pause() = Unit; override fun flush() { written = 0; played = 0 }
                    override fun drain() = Unit
                    override val isDrained get() = written == played
                    override val playedFrames get() = played
                    override val latencyFrames get() = written - played
                    override val bitPerfect = MutableStateFlow<BitPerfectState>(BitPerfectState.Unverifiable("test"))
                    override fun close() { closes++ }
                }
                return OpenedOutput(pcm, WriteFormat(request.sampleRate, request.channels, 4, 32, request.sampleRate, request.encoding), request)
            }
            override fun close(output: OpenedOutput) = output.output.close()
            override fun takeLookAgain() = false
            override fun setVolumeMultiplier(multiplier: Float) = Unit
        }
        val sink = UsbDacAudioSink(target)
        val format = Format.Builder().setSampleMimeType(MimeTypes.AUDIO_RAW).setSampleRate(48000).setChannelCount(2).setPcmEncoding(C.ENCODING_PCM_32BIT).build()
        sink.configure(AudioSink.AudioSinkConfig.Builder(format).build())
        fun occurrence(token: String, sequence: Long) = NativePcmOccurrence("run", token, "queue", MediaSource.MediaPeriodId("local", sequence), "audio", 0, 0)
        val first = occurrence("first", 8); val second = occurrence("second", 9)
        fun data(value: Byte) = ByteBuffer.allocateDirect(4096 * 8).put(ByteArray(4096 * 8) { value }).apply { flip() }
        val one = data(1); val two = data(2)
        sink.beginNativeInterval(NativePcmIntervalBlock(first, 0, 4096, 4096, 0, 48000, NativePcmNumericKind.SIGNED_MSB_INT32), one)
        assertTrue(sink.handleBuffer(one, 0, 1)); sink.finishNativeIntervalBlock(one); sink.sealNativeInterval(first)
        sink.beginNativeInterval(NativePcmIntervalBlock(second, 0, 4096, 4096, 85333, 48000, NativePcmNumericKind.SIGNED_MSB_INT32), two)
        assertFalse(sink.handleBuffer(two, 85333, 1))
        val old = sink.acceptedNativeInterval(first)!!; val initial = sink.nativeDrainOutput()!!
        assertEquals(0L, old.outputStart); assertEquals(4096L, old.outputEnd); assertEquals(4800L, old.acceptedThrough)
        assertEquals(4800L, initial.acceptedFrames); assertEquals(0L, initial.playedFrames); assertEquals(4800L, initial.latencyFrames)
        assertNull(sink.acceptedNativeInterval(second))
        played = 4096
        assertEquals(4096L, sink.nativeDrainOutput()!!.playedFrames) // successor tail cannot make the old interval unpresented
        assertTrue(sink.handleBuffer(two, 85333, 1)); sink.finishNativeIntervalBlock(two); sink.sealNativeInterval(second)
        val next = sink.acceptedNativeInterval(second)!!
        assertEquals(4096L, next.outputStart); assertEquals(8192L, next.outputEnd)
        played = 8192
        assertArrayEquals(ByteArray(4096 * 8) { 1 } + ByteArray(4096 * 8) { 2 }, accepted.toByteArray())
        sink.release(); assertEquals(1, closes)
    }
    private class Source(private val writes: MutableList<Int>) : OutputSource {
        var opens = 0; var closes = 0
        override fun open(request: StreamRequest): OpenedOutput {
            opens++
            val format = WriteFormat(request.sampleRate, request.channels, 4, 32, request.sampleRate, request.encoding)
            val output = object : PcmOutput {
                override val writableBytes get() = 32
                override fun write(buffer: ByteBuffer): Int {
                    val allowed = writes.removeAt(0)
                    if (allowed == -1) { buffer.position(buffer.position() + 4); throw dev.usbdac.DacException(dev.usbdac.DacErrorCode.TRANSFER, "synthetic partial failure") }
                    val bytes = minOf(buffer.remaining(), allowed)
                    buffer.position(buffer.position() + bytes); return bytes
                }
                override fun play() = Unit
                override fun pause() = Unit
                override fun flush() = Unit
                override fun drain() = Unit
                override val isDrained get() = true
                override val playedFrames get() = 0L
                override val latencyFrames get() = 0L
                override val bitPerfect = MutableStateFlow<BitPerfectState>(BitPerfectState.Unverifiable("test"))
                override fun close() { closes++ }
            }
            return OpenedOutput(output, format, request)
        }
        override fun close(output: OpenedOutput) = output.output.close()
        override fun takeLookAgain() = false
        override fun setVolumeMultiplier(multiplier: Float) = Unit
    }
    private fun key(seq: Long = 1) = NativePcmBlockKey(
        NativePcmOccurrence("run", "source", "queue", MediaSource.MediaPeriodId("period", 1), "audio:0", seq - 1, 0),
        seq, 100, 8, 32, 48000, 1, 100, 1, 48000)
    private fun buffer() = ByteBuffer.allocateDirect(32).order(ByteOrder.LITTLE_ENDIAN).apply { repeat(8) { putInt(it) }; flip() }
    private fun sink(source: Source): UsbDacAudioSink = UsbDacAudioSink(source).also {
        val format = Format.Builder().setSampleMimeType(MimeTypes.AUDIO_RAW).setSampleRate(48000).setChannelCount(1).setPcmEncoding(C.ENCODING_PCM_32BIT).build()
        it.configure(AudioSink.AudioSinkConfig.Builder(format).build())
    }
    @Test fun heldFramesRemainKeyedAcrossZeroAndPartialWrites() {
        val source = Source(mutableListOf(0, 12, 20)); val sink = sink(source)
        val channel = NativePcmObservationChannel("run").also { it.registerOccurrence(key().occurrence.copy(trackId = null)) }; val key = key(); val data = buffer()
        assertTrue(sink.beginNativePcmBlock(key, channel, data))
        assertFalse(sink.handleBuffer(data, 0, 1)); assertEquals(data.limit(), data.position())
        assertFalse(sink.handleBuffer(data, 0, 1)); assertTrue(sink.handleBuffer(data, 0, 1))
        val first = channel.poll() as NativePcmEvent.Accepted
        val second = channel.poll() as NativePcmEvent.Accepted
        val third = channel.poll() as NativePcmEvent.Accepted
        val retired = channel.poll() as NativePcmEvent.Retired
        assertEquals(listOf(0, 3, 5), listOf(first.acceptedFrames, second.acceptedFrames, third.acceptedFrames))
        assertEquals(listOf(100L, 100L, 103L), listOf(first.firstFrame, second.firstFrame, third.firstFrame))
        assertEquals(0, first.pcm.remaining())
        val secondBytes = second.pcm.duplicate().order(ByteOrder.LITTLE_ENDIAN)
        assertEquals(listOf(0, 1, 2), List(3) { secondBytes.int })
        val thirdBytes = third.pcm.duplicate().order(ByteOrder.LITTLE_ENDIAN)
        assertEquals(listOf(3, 4, 5, 6, 7), List(5) { thirdBytes.int })
        assertEquals(8, retired.stagedFrames); assertEquals(8, retired.acceptedFrames); assertEquals(0, retired.discardedFrames!!)
        for (event in listOf(first, second, third, retired)) channel.acknowledge(event)
        assertTrue(channel.isDrained()); sink.release(); assertEquals(1, source.closes)
    }
    @Test fun knownBadTaggedFormatIsRejectedBeforeOutputOpen() {
        val source = Source(mutableListOf()); val sink = UsbDacAudioSink(source)
        val format = Format.Builder().setSampleMimeType(MimeTypes.AUDIO_RAW).setSampleRate(48000).setChannelCount(1).setPcmEncoding(C.ENCODING_PCM_16BIT).build()
        sink.configure(AudioSink.AudioSinkConfig.Builder(format).build())
        val channel = NativePcmObservationChannel("run").also { it.registerOccurrence(key().occurrence.copy(trackId = null)) }
        val data = buffer()
        assertTrue(sink.beginNativePcmBlock(key(), channel, data))
        try { sink.handleBuffer(data, 0, 1); fail("wrong format must fail") } catch (_: AudioSink.ConfigurationException) { }
        assertEquals(0, source.opens)
    }
    @Test fun advancingThenThrowingMarksAcceptanceUncertain() {
        val source = Source(mutableListOf(-1)); val sink = sink(source)
        val channel = NativePcmObservationChannel("run").also { it.registerOccurrence(key().occurrence.copy(trackId = null)) }; val data = buffer()
        assertTrue(sink.beginNativePcmBlock(key(), channel, data))
        try { sink.handleBuffer(data, 0, 1); fail("expected target failure") } catch (_: AudioSink.WriteException) { }
        assertTrue(channel.failure()!!.contains("acceptance uncertain"))
        val retired = channel.poll() as NativePcmEvent.Retired
        assertFalse(retired.acceptanceCertain); assertNull(retired.discardedFrames)
        channel.acknowledge(retired); sink.release()
    }
    @Test fun seekRetiresAcceptedAndDiscardedSlicesUnderTheOldKey() {
        val source = Source(mutableListOf(12)); val sink = sink(source)
        val channel = NativePcmObservationChannel("run").also { it.registerOccurrence(key().occurrence.copy(trackId = null)) }; val old = key(); val data = buffer()
        assertTrue(sink.beginNativePcmBlock(old, channel, data)); assertFalse(sink.handleBuffer(data, 0, 1))
        sink.flush()
        val accepted = channel.poll() as NativePcmEvent.Accepted
        val retired = channel.poll() as NativePcmEvent.Retired
        assertEquals(old, accepted.key); assertEquals(3, accepted.acceptedFrames)
        assertEquals(old, retired.key); assertEquals(3, retired.acceptedFrames); assertEquals(5, retired.discardedFrames!!)
        channel.acknowledge(accepted); channel.acknowledge(retired)
        val next = key(2); assertTrue(sink.beginNativePcmBlock(next, channel, buffer()))
        sink.flush(); val nextRetired = channel.poll() as NativePcmEvent.Retired
        assertEquals(next, nextRetired.key); channel.acknowledge(nextRetired); sink.release()
    }
}
