package dev.usbdac.formats.essential

import androidx.annotation.OptIn
import androidx.media3.common.util.Clock
import androidx.media3.common.util.UnstableApi
import androidx.media3.exoplayer.RendererConfiguration
import androidx.media3.exoplayer.analytics.PlayerId
import androidx.media3.exoplayer.source.MediaSource
import dev.usbdac.BitPerfectState
import dev.usbdac.PcmOutput
import dev.usbdac.StreamRequest
import dev.usbdac.WriteFormat
import dev.usbdac.media3.NativePcmNumericKind
import dev.usbdac.media3.NativePcmOccurrence
import dev.usbdac.media3.OpenedOutput
import dev.usbdac.media3.OutputSource
import dev.usbdac.media3.UsbDacAudioSink
import java.nio.ByteBuffer
import kotlinx.coroutines.flow.MutableStateFlow
import org.junit.Assert.*
import org.junit.Test

@OptIn(UnstableApi::class)
class NormalizedRendererReselectionTest {
    @Test fun newClearEpochWaitsForClosingContextThenResumesWithoutStall() {
        val gate = BackendRetirementGate(Any()) {}
        val old = NativePcmOccurrence("run", "period", "queue", MediaSource.MediaPeriodId("uid", 3), "audio:0", 0, 0)
        val d = NativeBackendDescriptor("backend", "WavPack", "audio/wavpack", 48000, 2, 32, 8,
            NativePcmNumericKind.SIGNED_MSB_INT32, null, false, "pure_lossless", "wavpack_channel_identities", 2, listOf(1, 2))
        val stream = NormalizedPcmSampleStream(d, old, gate); assertTrue(stream.markBackendOccurrenceAdmitted(old))
        var accepted = 0
        val target = object : OutputSource {
            override fun open(request: StreamRequest): OpenedOutput {
                val format = WriteFormat(request.sampleRate, request.channels, 4, 32, request.sampleRate, request.encoding)
                val output = object : PcmOutput {
                    override val writableBytes get() = 64
                    override fun write(buffer: ByteBuffer): Int { val n = buffer.remaining(); buffer.position(buffer.limit()); accepted += n; return n }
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
        val renderer = NativeAudioRenderer(UsbDacAudioSink(target), { _, _, _ -> }, null, { true })
        renderer.init(0, PlayerId.UNSET, Clock.DEFAULT)
        renderer.enable(RendererConfiguration.DEFAULT, arrayOf(stream.trackFormat()), stream, 0, false, false, 0, 0, MediaSource.MediaPeriodId("p"))
        renderer.render(0, 0)
        assertTrue(stream.requestBackendRetirement(old)); assertEquals(old, gate.begin())
        stream.reset(); val next = old.copy(seekGeneration = 1); assertTrue(stream.markBackendOccurrenceAdmitted(next))
        renderer.resetPosition(0, false); renderer.render(0, 0); repeat(3) { renderer.render(0, 0) }
        gate.acknowledge(old); renderer.render(0, 0); assertTrue(gate.needsReprepare())
        gate.activated()
        assertTrue(stream.offer(1, NativeNormalizedBlock(1, 0, 4, d.numericKind, ByteArray(32), 2, 0, 4)))
        repeat(6) { renderer.render(0, 0) }
        assertEquals(32, accepted)
        renderer.disable(); renderer.reset()
    }
}
