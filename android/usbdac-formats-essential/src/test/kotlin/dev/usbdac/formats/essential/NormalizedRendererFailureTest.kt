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
import java.io.ByteArrayOutputStream
import java.nio.ByteBuffer
import kotlinx.coroutines.flow.MutableStateFlow
import org.junit.Assert.*
import org.junit.Test

@OptIn(UnstableApi::class)
class NormalizedRendererFailureTest {
    @Test fun delayedSinkAcceptancePrecedesPrefetchedLateError() {
        val key = NativePcmOccurrence("run", "period", "queue", MediaSource.MediaPeriodId("uid", 3), "audio:0", 0, 0)
        val descriptor = NativeBackendDescriptor("backend", "WavPack", "audio/wavpack", 48000, 2, 32, 8,
            NativePcmNumericKind.SIGNED_MSB_INT32, null, false, "hybrid_corrected", "wavpack_channel_identities", 7, listOf(1, 2))
        val stream = NormalizedPcmSampleStream(descriptor, key, BackendRetirementGate(Any()) {})
        assertTrue(stream.markBackendOccurrenceAdmitted(key))
        val expected = ByteArray(64) { it.toByte() }
        assertTrue(stream.offer(0, NativeNormalizedBlock(0, 0, 4, descriptor.numericKind, expected.copyOfRange(0, 32), 2, 0, 4)))
        assertTrue(stream.offer(0, NativeNormalizedBlock(0, 4, 4, descriptor.numericKind, expected.copyOfRange(32, 64), 2, 4, 4)))
        stream.failAfterVerifiedPrefix(0, NativeBackendFailure("source_io", true))
        val accepted = ByteArrayOutputStream(); var writes = 0
        val target = object : OutputSource {
            override fun open(request: StreamRequest): OpenedOutput {
                val format = WriteFormat(request.sampleRate, request.channels, 4, 32, request.sampleRate, request.encoding)
                val pcm = object : PcmOutput {
                    override val writableBytes get() = 64
                    override fun write(buffer: ByteBuffer): Int {
                        if (writes++ == 0) return 0
                        val bytes = ByteArray(buffer.remaining()); buffer.get(bytes); accepted.write(bytes); return bytes.size
                    }
                    override fun play() = Unit; override fun pause() = Unit; override fun flush() = Unit; override fun drain() = Unit
                    override val isDrained get() = true; override val playedFrames get() = 0L; override val latencyFrames get() = 0L
                    override val bitPerfect = MutableStateFlow<BitPerfectState>(BitPerfectState.Unverifiable("test"))
                    override fun close() = Unit
                }
                return OpenedOutput(pcm, format, request)
            }
            override fun close(output: OpenedOutput) = output.output.close()
            override fun takeLookAgain() = false
            override fun setVolumeMultiplier(multiplier: Float) = Unit
        }
        val renderer = NativeAudioRenderer(UsbDacAudioSink(target), { _, _, _ -> }, null, { true })
        renderer.init(0, PlayerId.UNSET, Clock.DEFAULT)
        renderer.enable(RendererConfiguration.DEFAULT, arrayOf(stream.trackFormat()), stream, 0, false, false, 0, 0, MediaSource.MediaPeriodId("p"))
        var terminal: Throwable? = null
        repeat(100) { if (terminal == null) try { renderer.render(0, 0) } catch (error: Throwable) { terminal = error } }
        assertNotNull(terminal); assertArrayEquals(expected, accepted.toByteArray()); assertTrue(writes >= 3)
        renderer.disable(); renderer.reset()
    }
}
