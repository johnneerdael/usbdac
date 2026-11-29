package dev.usbdac.formats.gme

import org.junit.Assert.*
import org.junit.Test

class GmePlanTest {
    @Test fun finiteIntervalRequiresExactBoundedFramePlan() {
        assertEquals(96000L, GmePlan(96000).intervalFrames)
        assertTrue(runCatching { GmePlan(0) }.isFailure)
        assertTrue(runCatching { GmePlan(Int.MAX_VALUE.toLong()) }.isFailure)
        assertTrue(runCatching { GmePlan(96000, 44100) }.isFailure)
    }
}
