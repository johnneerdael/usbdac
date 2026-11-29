package dev.usbdac.formats.essential

import java.nio.ByteBuffer
import java.nio.ByteOrder
import org.junit.Assert.*
import org.junit.Test
import androidx.annotation.OptIn
import androidx.media3.common.util.UnstableApi

@OptIn(UnstableApi::class)
class NativeLayoutDescriptorTest {
    @Test fun normalizedTypedLayoutHasIndependentVersionAndRejectsStaleBlockRevision() {
        val ordered = dev.usbdac.media3.PcmLayouts.back51.reversed().mapIndexed { index, position -> dev.usbdac.CaptureChannel(index, position) }
        val layout = dev.usbdac.media3.PcmLayoutDescriptor(ordered, dev.usbdac.media3.PcmLayoutEvidence.TRUSTED_CALLER, 4)
        val descriptor = NativeBackendDescriptor("test", "PCM", "audio/raw", 48000, 6, 32, 2,
            dev.usbdac.media3.NativePcmNumericKind.SIGNED_MSB_INT32, null, false, "exact", "explicit", 0, emptyList(), pcmLayout = layout)
        val wire = NormalizedDescriptorWire.encode(descriptor)
        assertEquals(0x4e504333, ByteBuffer.wrap(wire).order(ByteOrder.BIG_ENDIAN).int)
        assertEquals(layout, NormalizedDescriptorWire.decode(wire).pcmLayout)
        val occurrence = dev.usbdac.media3.NativePcmOccurrence("run", "period", "queue", androidx.media3.exoplayer.source.MediaSource.MediaPeriodId("uid", 1), "audio", 0, 0)
        val stream = NormalizedPcmSampleStream(descriptor, occurrence, BackendRetirementGate(Any()) {})
        val span = NativeSpanProof.VerifiedCodingGroup(0, 2)
        try { stream.offer(0, NativeNormalizedBlock(0, 0, 2, descriptor.numericKind, ByteArray(48), 6, span, 3)); fail("stale revision") } catch (_: NativeFormatException) { }
        assertTrue(stream.offer(0, NativeNormalizedBlock(0, 0, 2, descriptor.numericKind, ByteArray(48), 6, span, 4)))
    }
    @Test fun fourChannelDsfOrdersRemainDistinctAndCountAloneIsRejected() {
        val positions = listOf(
            listOf(dev.usbdac.CaptureChannelPosition.FRONT_LEFT, dev.usbdac.CaptureChannelPosition.FRONT_RIGHT, dev.usbdac.CaptureChannelPosition.BACK_LEFT, dev.usbdac.CaptureChannelPosition.BACK_RIGHT),
            listOf(dev.usbdac.CaptureChannelPosition.FRONT_LEFT, dev.usbdac.CaptureChannelPosition.FRONT_RIGHT, dev.usbdac.CaptureChannelPosition.FRONT_CENTER, dev.usbdac.CaptureChannelPosition.LOW_FREQUENCY))
        val layouts = positions.map { ordered -> dev.usbdac.media3.PcmLayoutDescriptor(ordered.mapIndexed { i, p -> dev.usbdac.CaptureChannel(i, p) }, dev.usbdac.media3.PcmLayoutEvidence.TRUSTED_CALLER, 5) }
        assertNotEquals(layouts[0], layouts[1])
        layouts.forEach { layout ->
            val descriptor = NativeBackendDescriptor("dsf", "DSF", "audio/dsf", 176400, 4, 32, 16,
                dev.usbdac.media3.NativePcmNumericKind.SIGNED_MSB_INT32, null, false, "exact", "dsf_layout", 0, emptyList(), pcmLayout = layout)
            assertEquals(layout, NormalizedDescriptorWire.decode(NormalizedDescriptorWire.encode(descriptor)).pcmLayout)
            NativeNormalizedBlock(0, 0, 1, descriptor.numericKind, ByteArray(16), 4, NativeSpanProof.RenderedEngineSpan(0, 1), 5)
        }
        try {
            NativeBackendDescriptor("dsf", "DSF", "audio/dsf", 176400, 4, 32, 16,
                dev.usbdac.media3.NativePcmNumericKind.SIGNED_MSB_INT32, null, false, "exact", "count_only", 0, listOf(1, 2, 3, 4))
            fail("count alone")
        } catch (_: IllegalArgumentException) { }
    }
    @Test fun dsfThreeAndFiveChannelsRequireNamedEvidence() {
        val fl = dev.usbdac.CaptureChannelPosition.FRONT_LEFT; val fr = dev.usbdac.CaptureChannelPosition.FRONT_RIGHT
        val fc = dev.usbdac.CaptureChannelPosition.FRONT_CENTER
        val layouts = listOf(listOf(fl, fr, fc), listOf(fl, fr, fc, dev.usbdac.CaptureChannelPosition.BACK_LEFT, dev.usbdac.CaptureChannelPosition.BACK_RIGHT))
        layouts.forEach { positions ->
            val layout = dev.usbdac.media3.PcmLayoutDescriptor(positions.mapIndexed { i, p -> dev.usbdac.CaptureChannel(i, p) }, dev.usbdac.media3.PcmLayoutEvidence.TRUSTED_CALLER, 6)
            val descriptor = NativeBackendDescriptor("dsf", "DSF", "audio/dsf", 176400, positions.size, 32, 16,
                dev.usbdac.media3.NativePcmNumericKind.SIGNED_MSB_INT32, null, false, "exact", "dsf_layout", 0, emptyList(), pcmLayout = layout)
            assertEquals(layout, NormalizedDescriptorWire.decode(NormalizedDescriptorWire.encode(descriptor)).pcmLayout)
            NativeNormalizedBlock(0, 0, 1, descriptor.numericKind, ByteArray(positions.size * 4), positions.size, NativeSpanProof.RenderedEngineSpan(0, 1), 6)
        }
    }
    @Test fun ufd5AndUfb2RequireTheSameExplicitLayoutAndRevision() {
        val descriptor = ByteBuffer.allocate(64 + 34).order(ByteOrder.LITTLE_ENDIAN).apply {
            put("UFD5".toByteArray()); putInt(1); putInt(1); putInt(48000); putInt(6); putInt(32); putInt(1); putInt(48000)
            putLong(147); putLong(-1); putInt(0); putInt(34); putInt(0x003f); putInt(0); put(ByteArray(34))
        }.array()
        val parsed = NativeDescriptor.parse(descriptor)
        assertEquals(0x003f, parsed.waveMask!!); assertEquals(0x00fc, dev.usbdac.media3.PcmLayouts.androidMask(parsed.layout!!)!!)
        fun decoded(mask: Int) = ByteBuffer.allocate(8 + 24 + 24).order(ByteOrder.LITTLE_ENDIAN).apply {
            put("UFB2".toByteArray()); putInt(1); putLong(0); putInt(1); putInt(24); putInt(mask); putInt(0); put(ByteArray(24))
        }.array()
        assertEquals(1, parseDecodedBlocks(decoded(0x003f), 6, 0x003f).size)
        try { parseDecodedBlocks(decoded(0x060f), 6, 0x003f); fail("layout changed") } catch (_: NativeFormatException) { }
        val stale = decoded(0x003f).also { ByteBuffer.wrap(it).order(ByteOrder.LITTLE_ENDIAN).putInt(28, 1) }
        try { parseDecodedBlocks(stale, 6, 0x003f); fail("layout revision changed") } catch (_: NativeFormatException) { }
        val side = descriptor.copyOf().also { ByteBuffer.wrap(it).order(ByteOrder.LITTLE_ENDIAN).putInt(56, 0x060f) }
        assertEquals(0x183c, dev.usbdac.media3.PcmLayouts.androidMask(NativeDescriptor.parse(side).layout!!)!!)
        val eight = descriptor.copyOf().also { ByteBuffer.wrap(it).order(ByteOrder.LITTLE_ENDIAN).putInt(16, 8).putInt(56, 0x063f) }
        assertEquals(0x18fc, dev.usbdac.media3.PcmLayouts.androidMask(NativeDescriptor.parse(eight).layout!!)!!)
    }
}
