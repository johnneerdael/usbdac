package dev.usbdac.formats.essential

import androidx.annotation.OptIn
import androidx.media3.common.C
import androidx.media3.common.Format
import androidx.media3.common.util.Clock
import androidx.media3.common.util.UnstableApi
import androidx.media3.decoder.DecoderInputBuffer
import androidx.media3.exoplayer.FormatHolder
import androidx.media3.exoplayer.RendererConfiguration
import androidx.media3.exoplayer.analytics.PlayerId
import androidx.media3.exoplayer.source.MediaSource
import androidx.media3.exoplayer.source.SampleStream
import dev.usbdac.StreamRequest
import dev.usbdac.media3.OpenedOutput
import dev.usbdac.media3.OutputSource
import dev.usbdac.media3.UsbDacAudioSink
import java.nio.ByteBuffer
import java.nio.ByteOrder
import org.junit.Assert.*
import org.junit.Test
import dev.usbdac.BitPerfectState
import dev.usbdac.PcmOutput
import dev.usbdac.WriteFormat
import dev.usbdac.media3.NativePcmNumericKind
import dev.usbdac.media3.NativePcmOccurrence
import kotlinx.coroutines.flow.MutableStateFlow

@OptIn(UnstableApi::class)
class NativeAudioRendererTest {
    @Test fun nonfinalOneShotEosIsRetainedUntilStreamIsFinal() {
        val id = NativePcmOccurrence("run", "one", "queue", MediaSource.MediaPeriodId("one", 1), "audio", 0, 0)
        val descriptor = NativeBackendDescriptor("render", "MOD", "audio/x-mod", 48000, 2, 32, C.TIME_UNSET,
            NativePcmNumericKind.IEEE_FLOAT32, null, false, "rendered", "engine_stereo_fl_fr", 0, listOf(1, 2), null,
            NativeBackendLength.RenderBounded(1_440_000), "OPENMPT", null, "0.8.10", "settings", "RECREATE_REPLAY", true, 4, 2, "ordinary")
        val gate = BackendRetirementGate(Any()) {}
        val original = NormalizedPcmSampleStream(descriptor, id, gate)
        assertTrue(original.markBackendOccurrenceAdmitted(id)); assertTrue(original.finish(0, 0))
        var eosReads = 0
        val oneShot = object : SampleStream by original, dev.usbdac.media3.NativeBackendRetirementStream by original {
            override fun readData(holder: FormatHolder, buffer: DecoderInputBuffer, readFlags: Int): Int {
                if (eosReads != 0) return C.RESULT_NOTHING_READ
                val result = original.readData(holder, buffer, readFlags)
                if (result == C.RESULT_BUFFER_READ && buffer.isEndOfStream) eosReads++
                return result
            }
        }
        val target = object : OutputSource {
            override fun open(request: StreamRequest): OpenedOutput = error("empty stream must not open output")
            override fun close(output: OpenedOutput) = Unit
            override fun takeLookAgain() = false
            override fun setVolumeMultiplier(multiplier: Float) = Unit
        }
        val renderer = NativeAudioRenderer(UsbDacAudioSink(target), { _, _, _ -> }, null, { true })
        renderer.init(0, PlayerId.UNSET, Clock.DEFAULT)
        renderer.enable(RendererConfiguration.DEFAULT, arrayOf(original.trackFormat()), oneShot, 0, false, false, 0, 0, id.periodId)
        repeat(5) { renderer.render(0, 0) }
        assertEquals(1, eosReads); assertTrue(renderer.hasReadStreamToEnd()); assertFalse(renderer.isEnded)
        renderer.setCurrentStreamFinal()
        repeat(5) { renderer.render(0, 0) }
        assertEquals(1, eosReads); assertTrue(renderer.isEnded)
        renderer.disable(); renderer.reset()
    }
    @Test fun ownedNativePcmIsLittleEndianWithoutChangingTheBytes() {
        val input = ByteBuffer.wrap(byteArrayOf(1, 2, 3, 4, 5, 6, 7, 8)).order(ByteOrder.BIG_ENDIAN)
        input.position(2)
        val owned = copyNativePcm(input)
        assertTrue(owned.isDirect); assertEquals(ByteOrder.LITTLE_ENDIAN, owned.order()); assertEquals(2, input.position())
        val actual = ByteArray(owned.remaining()); owned.get(actual)
        assertArrayEquals(byteArrayOf(3, 4, 5, 6, 7, 8), actual)
    }
    @Test fun pausedAcceptedPredecessorRequiresRealDrainBeforeDeferredFloatActivation() {
        runPausedHandoff(observed = false)
        runPausedHandoff(observed = true)
        runPausedHandoff(observed = false, immediatePlay = true)
    }
    private fun runPausedHandoff(observed: Boolean, immediatePlay: Boolean = false) {
        val oldId = NativePcmOccurrence("run", "old", "old-queue", MediaSource.MediaPeriodId("old", 1), "audio", 0, 0)
        val nextId = NativePcmOccurrence("run", "next", "next-queue", MediaSource.MediaPeriodId("next", 2), "audio", 0, 0)
        val oldDescriptor = NativeBackendDescriptor("integer", "WavPack", "audio/wavpack", 48000, 2, 32, 4096,
            NativePcmNumericKind.SIGNED_MSB_INT32, null, false, "pure_lossless", "wavpack_channel_identities", 0, listOf(1, 2),
            drainRole = dev.usbdac.media3.NativeDrainRole.VERIFIED_INTEGER_PREDECESSOR)
        val nextDescriptor = NativeBackendDescriptor("render", "MOD", "audio/x-mod", 48000, 2, 32, C.TIME_UNSET,
            NativePcmNumericKind.IEEE_FLOAT32, null, false, "rendered", "engine_stereo_fl_fr", 0, listOf(1, 2), null,
            NativeBackendLength.RenderBounded(1_440_000), "OPENMPT", null, "0.8.10", "settings", "RECREATE_REPLAY", true, 4, 2, "ordinary", dev.usbdac.media3.NativeDrainRole.DEFERRED_PLAIN_TRACKER)
        val oldGate = BackendRetirementGate(Any()) {}; val nextGate = BackendRetirementGate(Any()) {}
        val channel = if (observed) dev.usbdac.media3.NativePcmObservationChannel("run").also {
            it.registerOccurrence(oldId.copy(trackId = null)); it.registerOccurrence(nextId.copy(trackId = null))
        } else null
        var held: dev.usbdac.media3.NativePcmEvent? = null
        fun drainEvents(holdNormalized: Boolean = false) {
            while (true) {
                val event = channel?.poll() ?: break
                if (holdNormalized && held == null && event is dev.usbdac.media3.NativePcmEvent.Normalized) held = event
                else channel?.acknowledge(event)
            }
        }
        var activations = 0; var opens = 0; var accepted = 0L; var presented = 0L; var playing = true
        val old = NormalizedPcmSampleStream(oldDescriptor, oldId, oldGate)
        val next = NormalizedPcmSampleStream(nextDescriptor, nextId, nextGate) { activations++; true }
        assertTrue(old.markBackendOccurrenceAdmitted(oldId)); assertTrue(next.markBackendOccurrenceAdmitted(nextId))
        assertTrue(old.offer(0, NativeNormalizedBlock(0, 0, 4096, oldDescriptor.numericKind, ByteArray(4096 * 8), 2, 0, 4096)))
        old.end(0)
        val target = object : OutputSource {
            override fun open(request: StreamRequest): OpenedOutput {
                opens++
                val output = object : PcmOutput {
                    override val writableBytes get() = 32768
                    override fun write(buffer: ByteBuffer): Int { val n = buffer.remaining(); buffer.position(buffer.limit()); accepted += n / 8; if (playing) presented = accepted; return n }
                    override fun play() { playing = true; presented = accepted }
                    override fun pause() { playing = false }
                    override fun flush() = Unit
                    override fun drain() = Unit
                    override val isDrained get() = presented == accepted
                    override val playedFrames get() = presented
                    override val latencyFrames get() = accepted - presented
                    override val bitPerfect = MutableStateFlow<BitPerfectState>(BitPerfectState.Unverifiable("test"))
                    override fun close() = Unit
                }
                return OpenedOutput(output, WriteFormat(request.sampleRate, request.channels, 4, 32, request.sampleRate, request.encoding), request)
            }
            override fun close(output: OpenedOutput) = output.output.close()
            override fun takeLookAgain() = false
            override fun setVolumeMultiplier(multiplier: Float) = Unit
        }
        val sink = UsbDacAudioSink(target)
        val renderer = NativeAudioRenderer(sink, { _, _, _ -> }, channel, { true })
        renderer.init(0, PlayerId.UNSET, Clock.DEFAULT)
        renderer.enable(RendererConfiguration.DEFAULT, arrayOf(old.trackFormat()), old, 0, false, false, 0, 0, oldId.periodId)
        if (immediatePlay) renderer.start()
        repeat(30) { renderer.render(0, 0); drainEvents(holdNormalized = observed) }
        assertEquals(4096L, accepted)
        assertEquals(if (immediatePlay) 4096L else 0L, presented); assertEquals(immediatePlay, playing)
        if (observed) {
            assertNotNull(held); assertFalse(renderer.hasReadStreamToEnd())
            channel!!.acknowledge(held!!); held = null
            repeat(10) { renderer.render(0, 0); drainEvents() }
        }
        assertTrue("nonfinal predecessor must have reached source EOS", renderer.hasReadStreamToEnd())
        // BaseRenderer reports nonfinal EOS as not source-ready. Only the paused output's real
        // accepted tail keeps this renderer ready; the immediate-play tail is already drained.
        assertEquals(!immediatePlay, renderer.isReady)
        assertFalse("nonfinal source EOS is not renderer EOS", renderer.isEnded)
        renderer.replaceStream(arrayOf(next.trackFormat()), next, 85333, 85333, nextId.periodId)
        repeat(5) { renderer.render(0, 0); drainEvents() }
        assertNull(renderer.nativeDrainHandoff()); assertEquals(0, activations)
        assertNull(sink.acceptedNativeInterval(oldId)) // fully accepted is not yet retired
        val retiring = oldGate.begin(); assertEquals(oldId, retiring); oldGate.acknowledge(retiring!!)
        repeat(20) { renderer.render(0, 0); drainEvents(); oldGate.begin()?.let(oldGate::acknowledge) }
        if (!immediatePlay) assertEquals(4096L, sink.acceptedNativeInterval(oldId)!!.outputEnd)
        if (!immediatePlay) {
            assertEquals(0, activations); assertEquals(1, opens); assertTrue(sink.hasPendingData()); assertFalse(sink.isEnded)
            assertEquals(dev.usbdac.media3.NativeDrainHandoff(oldId, nextId, 48000), renderer.nativeDrainHandoff())
            renderer.start()
        }
        repeat(20) { renderer.render(85333, 0); drainEvents(); oldGate.begin()?.let(oldGate::acknowledge) }
        assertEquals(4096L, presented); assertEquals(1, activations); assertEquals(1, opens)
        assertNull(renderer.nativeDrainHandoff())
        renderer.stop(); renderer.disable(); renderer.reset(); drainEvents(); channel?.close()
    }
    @Test fun rendererReadsTheSameHolderThatReceivedTheFormat() {
        val wire = ByteBuffer.allocate(57).order(ByteOrder.LITTLE_ENDIAN).put("UFD4".toByteArray())
            .putInt(1).putInt(1).putInt(48000).putInt(2).putInt(32).putInt(1).putInt(48000).putLong(1152).putLong(-1).putInt(0).putInt(1).put(1).array()
        val format = Format.Builder().setSampleMimeType(NativeSampleStream.MIME).setSampleRate(48000).setChannelCount(2)
            .setInitializationData(listOf(wire)).build()
        val stream = object : SampleStream {
            override fun isReady() = true
            override fun maybeThrowError() = Unit
            override fun skipData(positionUs: Long) = 0
            override fun readData(holder: FormatHolder, buffer: DecoderInputBuffer, readFlags: Int): Int {
                holder.format = format
                return C.RESULT_FORMAT_READ
            }
        }
        val source = object : OutputSource {
            override fun open(request: StreamRequest): OpenedOutput = error("no audio output expected")
            override fun close(output: OpenedOutput) = Unit
            override fun takeLookAgain() = false
            override fun setVolumeMultiplier(multiplier: Float) = Unit
        }
        val backend = object : DecoderBackend {
            override fun decode(packet: ByteArray?) = byteArrayOf(85, 70, 66, 49, 0, 0, 0, 0)
            override fun flush() = Unit
            override fun close() = Unit
        }
        val renderer = NativeAudioRenderer(UsbDacAudioSink(source), { _, _, _ -> }, null, { true }, { backend })
        renderer.init(0, PlayerId.UNSET, Clock.DEFAULT)
        renderer.enable(RendererConfiguration.DEFAULT, arrayOf(format), stream, 0, false, false, 0, 0, MediaSource.MediaPeriodId("p"))
        renderer.render(0, 0)
        renderer.disable()
        renderer.reset()
    }
}
