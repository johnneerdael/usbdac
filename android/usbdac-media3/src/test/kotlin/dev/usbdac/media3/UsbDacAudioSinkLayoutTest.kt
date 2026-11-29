package dev.usbdac.media3

import androidx.annotation.OptIn
import androidx.media3.common.C
import androidx.media3.common.Format
import androidx.media3.common.util.UnstableApi
import androidx.media3.exoplayer.audio.AudioSink
import com.google.common.primitives.ImmutableIntArray
import dev.usbdac.*
import java.nio.ByteBuffer
import java.nio.ByteOrder
import kotlinx.coroutines.flow.MutableStateFlow
import org.junit.Assert.*
import org.junit.Test

@OptIn(UnstableApi::class)
class UsbDacAudioSinkLayoutTest {
    @Test fun mappedCloseFailureCannotOpenTheNextLayout() {
        var opens = 0; var closes = 0
        val target = object : LayoutAwareOutputSource {
            override fun layoutSupport(request: PcmLayoutRequest) = PcmLayoutSupport.EXACT_PENDING_NEGOTIATION
            override fun openLayout(request: PcmLayoutRequest): LayoutOpenedOutput {
                opens++
                val pcm = object : PcmOutput {
                    override val writableBytes get() = 24
                    override fun write(buffer: ByteBuffer): Int { val n = buffer.remaining(); buffer.position(buffer.limit()); return n }
                    override fun play() = Unit; override fun pause() = Unit; override fun flush() = Unit; override fun drain() = Unit
                    override val isDrained get() = true; override val playedFrames get() = 0L; override val latencyFrames get() = 0L
                    override val bitPerfect = MutableStateFlow<BitPerfectState>(BitPerfectState.Unverifiable("test"))
                    override fun close() { closes++; throw java.io.IOException("close failed") }
                }
                val r = request.request
                return LayoutOpenedOutput(OpenedOutput(pcm, WriteFormat(r.sampleRate, r.channels, 4, 32, r.sampleRate, r.encoding), r),
                    PcmLayoutDescriptor(request.layout.orderedChannels, PcmLayoutEvidence.SUPPLIED_OUTPUT, request.layout.descriptorRevision), (0 until 6).toList())
            }
            override fun open(request: StreamRequest): OpenedOutput = error("legacy")
            override fun close(output: OpenedOutput) = output.output.close()
            override fun takeLookAgain() = false
            override fun setVolumeMultiplier(multiplier: Float) = Unit
        }
        val sink = UsbDacAudioSink(target)
        val format = Format.Builder().setSampleMimeType("audio/raw").setSampleRate(48000).setChannelCount(6).setPcmEncoding(C.ENCODING_PCM_32BIT).build()
        val config = AudioSink.AudioSinkConfig.Builder(format).build()
        sink.configurePcmLayout(config, PcmLayouts.fromAndroidMask(0xfc, PcmLayoutEvidence.TRUSTED_CALLER)!!)
        assertTrue(sink.handleBuffer(ByteBuffer.allocateDirect(24), 0, 1))
        sink.configurePcmLayout(config, PcmLayouts.fromAndroidMask(0x183c, PcmLayoutEvidence.TRUSTED_CALLER)!!)
        try { sink.handleBuffer(ByteBuffer.allocateDirect(24), 0, 1); fail("close failure") } catch (_: java.io.IOException) { }
        try { sink.handleBuffer(ByteBuffer.allocateDirect(24), 0, 1); fail("unresolved close") } catch (_: AudioSink.InitializationException) { }
        assertEquals(1, opens); assertEquals(1, closes)
    }
    @Test fun wrongWireMapClosesTheOneOpenedOutputBeforeAnyWrite() {
        var writes = 0; var closes = 0
        val target = object : LayoutAwareOutputSource {
            override fun layoutSupport(request: PcmLayoutRequest) = PcmLayoutSupport.EXACT_PENDING_NEGOTIATION
            override fun openLayout(request: PcmLayoutRequest): LayoutOpenedOutput {
                val output = object : PcmOutput {
                    override val writableBytes get() = 24
                    override fun write(buffer: ByteBuffer): Int { writes++; return 0 }
                    override fun play() = Unit; override fun pause() = Unit; override fun flush() = Unit; override fun drain() = Unit
                    override val isDrained get() = true; override val playedFrames get() = 0L; override val latencyFrames get() = 0L
                    override val bitPerfect = MutableStateFlow<BitPerfectState>(BitPerfectState.Unverifiable("test"))
                    override fun close() { closes++ }
                }
                val r = request.request
                return LayoutOpenedOutput(OpenedOutput(output, WriteFormat(r.sampleRate, r.channels, 4, 32, r.sampleRate, r.encoding), r),
                    PcmLayouts.fromAndroidMask(0x183c, PcmLayoutEvidence.SUPPLIED_OUTPUT)!!, (0 until 6).toList())
            }
            override fun open(request: StreamRequest): OpenedOutput = error("legacy")
            override fun close(output: OpenedOutput) = output.output.close()
            override fun takeLookAgain() = false
            override fun setVolumeMultiplier(multiplier: Float) = Unit
        }
        val sink = UsbDacAudioSink(target)
        val format = Format.Builder().setSampleMimeType("audio/raw").setSampleRate(48000).setChannelCount(6).setPcmEncoding(C.ENCODING_PCM_32BIT).build()
        sink.configurePcmLayout(AudioSink.AudioSinkConfig.Builder(format).build(), PcmLayouts.fromAndroidMask(0xfc, PcmLayoutEvidence.TRUSTED_CALLER)!!)
        try { sink.handleBuffer(ByteBuffer.allocateDirect(24), 0, 1); fail("wrong map") } catch (_: AudioSink.InitializationException) { }
        assertEquals(0, writes); assertEquals(1, closes)
    }
    @Test fun packed24AddsOnlyZeroLowPaddingInFourByteWireSlots() {
        val bytes = java.io.ByteArrayOutputStream()
        val target = object : LayoutAwareOutputSource {
            override fun layoutSupport(request: PcmLayoutRequest) = PcmLayoutSupport.EXACT_PENDING_NEGOTIATION
            override fun openLayout(request: PcmLayoutRequest): LayoutOpenedOutput {
                val output = object : PcmOutput {
                    override val writableBytes get() = 24
                    override fun write(buffer: ByteBuffer): Int { val n = buffer.remaining(); val out = ByteArray(n); buffer.get(out); bytes.write(out); return n }
                    override fun play() = Unit; override fun pause() = Unit; override fun flush() = Unit; override fun drain() = Unit
                    override val isDrained get() = true; override val playedFrames get() = 0L; override val latencyFrames get() = 0L
                    override val bitPerfect = MutableStateFlow<BitPerfectState>(BitPerfectState.Unverifiable("test"))
                    override fun close() = Unit
                }
                val r = request.request
                return LayoutOpenedOutput(OpenedOutput(output, WriteFormat(r.sampleRate, r.channels, 4, 24, r.sampleRate, r.encoding), r),
                    PcmLayoutDescriptor(request.layout.orderedChannels, PcmLayoutEvidence.SUPPLIED_OUTPUT, 0), (0 until r.channels).toList())
            }
            override fun open(request: StreamRequest): OpenedOutput = error("legacy")
            override fun close(output: OpenedOutput) = output.output.close()
            override fun takeLookAgain() = false
            override fun setVolumeMultiplier(multiplier: Float) = Unit
        }
        val format = Format.Builder().setSampleMimeType("audio/raw").setSampleRate(48000).setChannelCount(6).setPcmEncoding(C.ENCODING_PCM_24BIT).build()
        val sink = UsbDacAudioSink(target)
        sink.configurePcmLayout(AudioSink.AudioSinkConfig.Builder(format).build(), PcmLayouts.fromAndroidMask(0xfc, PcmLayoutEvidence.TRUSTED_CALLER)!!)
        val input = ByteBuffer.allocateDirect(18).apply { repeat(18) { put((it + 1).toByte()) }; flip() }
        assertTrue(sink.handleBuffer(input, 0, 1))
        val expected = ByteArray(24) { index -> if (index % 4 == 0) 0 else (index - index / 4).toByte() }
        assertArrayEquals(expected, bytes.toByteArray()); sink.release()
    }
    @Test fun sourceMappingAndWirePermutationAreAppliedOnceAcrossPartialWrites() {
        val actual = java.io.ByteArrayOutputStream(); var calls = 0; var closes = 0; var invalidAcceptance = false
        val target = object : LayoutAwareOutputSource {
            override fun layoutSupport(request: PcmLayoutRequest) = if (request.layout.orderedChannels.first().position == CaptureChannelPosition.FRONT_RIGHT)
                PcmLayoutSupport.EXACT_PENDING_NEGOTIATION else PcmLayoutSupport.UNSUPPORTED
            override fun openLayout(request: PcmLayoutRequest): LayoutOpenedOutput {
                val order = listOf(5, 4, 3, 2, 1, 0)
                val channels = order.mapIndexed { index, source -> request.layout.orderedChannels[source].copy(index = index) }
                val pcm = object : PcmOutput {
                    override val writableBytes get() = 48
                    override fun write(buffer: ByteBuffer): Int {
                        if (invalidAcceptance) { buffer.position(buffer.position() + 1); return 1 }
                        val bytes = if (calls++ == 0) 0 else minOf(buffer.remaining(), 24)
                        val out = ByteArray(bytes); buffer.get(out); actual.write(out); return bytes
                    }
                    override fun play() = Unit; override fun pause() = Unit; override fun flush() = Unit; override fun drain() = Unit
                    override val isDrained get() = true; override val playedFrames get() = 0L; override val latencyFrames get() = 0L
                    override val bitPerfect = MutableStateFlow<BitPerfectState>(BitPerfectState.Unverifiable("test"))
                    override fun close() { closes++ }
                }
                val r = request.request
                return LayoutOpenedOutput(OpenedOutput(pcm, WriteFormat(r.sampleRate, r.channels, 4, 32, r.sampleRate, r.encoding), r),
                    PcmLayoutDescriptor(channels, PcmLayoutEvidence.SUPPLIED_OUTPUT, request.layout.descriptorRevision), order)
            }
            override fun open(request: StreamRequest): OpenedOutput = error("legacy open")
            override fun close(output: OpenedOutput) = output.output.close()
            override fun takeLookAgain() = false
            override fun setVolumeMultiplier(multiplier: Float) = Unit
        }
        val source = PcmLayouts.fromAndroidMask(0x00fc, PcmLayoutEvidence.TRUSTED_CALLER)!!
        val format = Format.Builder().setSampleMimeType("audio/raw").setSampleRate(48000).setChannelCount(6).setPcmEncoding(C.ENCODING_PCM_32BIT).build()
        val mapping = ImmutableIntArray.copyOf(intArrayOf(1, 0, 2, 3, 4, 5))
        val sink = UsbDacAudioSink(target)
        sink.configurePcmLayout(AudioSink.AudioSinkConfig.Builder(format).setOutputChannelMapping(mapping).build(), source)
        val input = ByteBuffer.allocateDirect(48).order(ByteOrder.LITTLE_ENDIAN).apply { repeat(12) { putInt(0x01000000 + it) }; flip() }
        while (!sink.handleBuffer(input, 0, 1)) { }
        val reference = ByteBuffer.allocate(48).order(ByteOrder.LITTLE_ENDIAN)
        for (frame in 0..1) for (lane in listOf(5, 4, 3, 2, 0, 1)) reference.putInt(0x01000000 + frame * 6 + lane)
        assertArrayEquals(reference.array(), actual.toByteArray())
        sink.release(); assertEquals(1, closes)
        invalidAcceptance = true
        val invalid = UsbDacAudioSink(target)
        invalid.configurePcmLayout(AudioSink.AudioSinkConfig.Builder(format).setOutputChannelMapping(mapping).build(), source)
        try { invalid.handleBuffer(ByteBuffer.allocateDirect(24), 0, 1); fail("partial frame acceptance") }
        catch (_: AudioSink.WriteException) { }
        invalid.release(); assertEquals(2, closes)
    }
    @Test fun legacySourceCannotOpenMultichannel() {
        var opens = 0
        val source = object : OutputSource {
            override fun open(request: StreamRequest): OpenedOutput { opens++; error("must not open") }
            override fun close(output: OpenedOutput) = Unit
            override fun takeLookAgain() = false
            override fun setVolumeMultiplier(multiplier: Float) = Unit
        }
        val sink = UsbDacAudioSink(source)
        val format = Format.Builder().setSampleMimeType("audio/raw").setSampleRate(48000).setChannelCount(6).setPcmEncoding(C.ENCODING_PCM_32BIT).build()
        val layout = PcmLayouts.fromAndroidMask(0x00fc, PcmLayoutEvidence.TRUSTED_CALLER)!!
        assertFalse(sink.supportsPcmLayout(format, layout))
        try { sink.configurePcmLayout(AudioSink.AudioSinkConfig.Builder(format).build(), layout); fail("must refuse") } catch (_: AudioSink.ConfigurationException) { }
        assertEquals(0, opens)
    }
}
