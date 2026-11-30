package dev.usbdac.formats.essential

import androidx.annotation.OptIn
import androidx.media3.common.C
import androidx.media3.common.util.UnstableApi
import androidx.media3.decoder.DecoderInputBuffer
import androidx.media3.exoplayer.FormatHolder
import androidx.media3.exoplayer.source.MediaSource
import dev.usbdac.media3.NativePcmNumericKind
import dev.usbdac.media3.NativePcmOccurrence
import java.nio.ByteBuffer
import java.nio.ByteOrder
import org.junit.Assert.*
import org.junit.Test

@OptIn(UnstableApi::class)
class NormalizedPcmStreamTest {
    @Test fun terminalMetadataIsGenerationScopedAndDoesNotUseRenderEstimate() {
        val key = NativePcmOccurrence("run", "period", "queue", MediaSource.MediaPeriodId("uid", 2), "audio:0", 0, 0)
        val d = NativeBackendDescriptor("openmpt", "MOD", "audio/x-mod", 48000, 2, 32, C.TIME_UNSET,
            NativePcmNumericKind.IEEE_FLOAT32, null, false, "rendered", "engine_stereo_fl_fr", 0, listOf(1, 2), null,
            NativeBackendLength.RenderBounded(1_440_000), "OPENMPT", null, "0.8.10", "settings", "RECREATE_REPLAY", true, 4, 2, "ordinary")
        val stream = NormalizedPcmSampleStream(d, key, BackendRetirementGate(Any()) {})
        assertNull(stream.nativeTerminalPosition()!!.endpoint)
        assertTrue(stream.commitSeek(0, 8_000_000, 384000, NativeSeekResult(0, 368640, true, "RECREATE_REPLAY")))
        assertEquals(368640L, stream.nativeTerminalPosition()!!.endpoint!!.frame)
        assertFalse(stream.nativeTerminalPosition()!!.sourceEnded)
        assertTrue(stream.finish(0, 368640)); assertTrue(stream.nativeTerminalPosition()!!.sourceEnded)
        assertEquals(1L, stream.reset())
        assertNull(stream.nativeTerminalPosition()!!.endpoint); assertNull(stream.nativeTerminalPosition()!!.seek)
        assertFalse(stream.commitSeek(0, 8_000_000, 384000, NativeSeekResult(0, 368640, true, "RECREATE_REPLAY")))
        assertFalse(stream.finish(0, 368640)); assertFalse(stream.nativeTerminalPosition()!!.sourceEnded)
    }
    @Test fun terminalAckAndEmptyEosDoNotIssueAnotherStreamReset() {
        val key = NativePcmOccurrence("run", "period", "queue", MediaSource.MediaPeriodId("uid", 2), "audio:0", 0, 0)
        val d = NativeBackendDescriptor("wavpack", "WavPack", "audio/wavpack", 48000, 2, 32, 4096,
            NativePcmNumericKind.SIGNED_MSB_INT32, null, false, "pure_lossless", "wavpack_channel_identities", 0, listOf(1, 2))
        val stream = NormalizedPcmSampleStream(d, key, BackendRetirementGate(Any()) {}); val gate = SeekRequestGate(Any())
        gate.request(85332, stream); gate.associate(7); val claim = gate.claim(stream)
        val result = NativeSeekResult(claim.generation, 4096, true, "NATIVE_GROUP")
        assertTrue(stream.commitSeek(claim.generation, claim.positionUs!!, 4096, result, claim.intentFence))
        assertTrue(stream.finish(claim.generation, 4096))
        assertEquals(1L, stream.generation()); assertFalse(gate.hasPending())
        assertEquals(7L, stream.nativeTerminalPosition()!!.seek!!.intentFence!!)
    }
    @Test fun renderedTrackerHasUnknownLengthAndNoWavPackGroupOrFloatExponent() {
        val descriptor = NativeBackendDescriptor("openmpt", "MOD", "audio/x-mod", 48000, 2, 32, C.TIME_UNSET,
            NativePcmNumericKind.IEEE_FLOAT32, null, false, "rendered", "engine_stereo_fl_fr", 0, listOf(1, 2), null,
            NativeBackendLength.RenderBounded(1_440_000), "OPENMPT", null, "0.8.10", "settings", "RECREATE_REPLAY", true, 4, 2, "ordinary")
        val decoded = NormalizedDescriptorWire.decode(NormalizedDescriptorWire.encode(descriptor))
        assertTrue(decoded.length is NativeBackendLength.RenderBounded); assertEquals(C.TIME_UNSET, decoded.totalFrames)
        assertEquals("OPENMPT", decoded.origin); assertNull(decoded.sourcePrecisionBits); assertNull(decoded.floatNormExp); assertTrue(decoded.requiresActivation)
        val block = NativeNormalizedBlock(0, 0, 4, NativePcmNumericKind.IEEE_FLOAT32, ByteArray(32), 2, NativeSpanProof.RenderedEngineSpan(0, 4))
        assertTrue(block.span is NativeSpanProof.RenderedEngineSpan)
    }
    @Test fun floatPayloadAndVerifiedGroupSurviveThePrivateQueueWithoutArithmetic() {
        val key = NativePcmOccurrence("run", "period", "queue", MediaSource.MediaPeriodId("uid", 2), "audio:0", 0, 0)
        val descriptor = NativeBackendDescriptor("libwavpack-5.9.0-pcm", "WavPack", "audio/wavpack", 48000, 2, 32, 2,
            NativePcmNumericKind.IEEE_FLOAT32, 127, false, "pure_lossless", "wavpack_channel_identities", 10, listOf(1, 2))
        val stream = NormalizedPcmSampleStream(descriptor, key, BackendRetirementGate(Any()) {})
        val words = intArrayOf(0, Int.MIN_VALUE, 1, 0x7fc12345)
        val bytes = ByteBuffer.allocate(16).order(ByteOrder.LITTLE_ENDIAN).apply { words.forEach { putInt(it) } }.array()
        assertTrue(stream.offer(0, NativeNormalizedBlock(0, 0, 2, descriptor.numericKind, bytes, 2, 0, 2)))
        bytes.fill(0) // caller cannot mutate the owned block
        val holder = FormatHolder(); val data = DecoderInputBuffer(DecoderInputBuffer.BUFFER_REPLACEMENT_MODE_NORMAL)
        assertEquals(C.RESULT_FORMAT_READ, stream.readData(holder, data, 0))
        val decoded = NormalizedDescriptorWire.decode(holder.format!!.initializationData.single())
        assertEquals(NativePcmNumericKind.IEEE_FLOAT32, decoded.numericKind); assertEquals(127, decoded.floatNormExp)
        assertFalse(decoded.normalizationApplied); assertEquals(listOf(1, 2), decoded.channelIdentities)
        assertEquals(C.RESULT_BUFFER_READ, stream.readData(holder, data, 0)); data.flip()
        val wire = data.data!!.order(ByteOrder.LITTLE_ENDIAN)
        assertEquals(0x3250534e, wire.int); assertEquals(0L, wire.long); assertEquals(0L, wire.long)
        assertEquals(2, wire.int); assertEquals(2, wire.int); assertEquals(1, wire.int)
        assertEquals(0L, wire.long); assertEquals(2, wire.int); assertEquals(16, wire.int)
        assertArrayEquals(words, IntArray(4) { wire.int })
    }
}
