package dev.usbdac.media3

import dev.usbdac.CaptureChannel
import dev.usbdac.CaptureChannelPosition
import org.junit.Assert.*
import org.junit.Test

class PcmLayoutTest {
    @Test fun androidMasksAreNotWaveMasksAndBackIsNotSide() {
        val back = PcmLayouts.fromAndroidMask(0x00fc, PcmLayoutEvidence.WAVE_HEADER)!!
        val side = PcmLayouts.fromAndroidMask(0x183c, PcmLayoutEvidence.WAVE_HEADER)!!
        val eight = PcmLayouts.fromAndroidMask(0x18fc, PcmLayoutEvidence.WAVE_HEADER)!!
        assertNull(PcmLayouts.fromAndroidMask(0x003f, PcmLayoutEvidence.WAVE_HEADER))
        assertNotEquals(back.orderedChannels.map { it.position }.toSet(), side.orderedChannels.map { it.position }.toSet())
        assertEquals(8, eight.orderedChannels.size)
    }
    @Test fun callerOrderIsCopiedAndMustBeANamedUniqueVector() {
        try { (PcmLayouts.back51 as MutableList<CaptureChannelPosition>)[0] = CaptureChannelPosition.SIDE_LEFT; fail("canonical vector must be immutable") }
        catch (_: UnsupportedOperationException) { }
        val input = PcmLayouts.back51.reversed().mapIndexed { i, p -> CaptureChannel(i, p) }.toMutableList()
        val descriptor = PcmLayoutDescriptor(input, PcmLayoutEvidence.TRUSTED_CALLER, 7)
        input.clear(); assertEquals(6, descriptor.orderedChannels.size)
        try { PcmLayoutDescriptor(List(6) { CaptureChannel(it, CaptureChannelPosition.FRONT_LEFT) }, PcmLayoutEvidence.TRUSTED_CALLER, 0); fail("duplicates") }
        catch (_: IllegalArgumentException) { }
    }
}
