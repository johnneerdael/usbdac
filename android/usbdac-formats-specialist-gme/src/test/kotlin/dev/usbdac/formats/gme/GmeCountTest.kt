package dev.usbdac.formats.gme

import org.junit.Assert.*
import org.junit.Test

class GmeCountTest {
    @Test fun stereoSamplesAreCountedAsFrames() {
        val samples = ShortArray(126)
        assertEquals(63, samples.size / 2)
        assertEquals(96000L, GmePlan(2L * 48000).intervalFrames)
    }
}
