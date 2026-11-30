package dev.usbdac.formats.vgmstream

import org.junit.Assert.assertEquals
import org.junit.Test

class VgmstreamPlanTest {
    @Test fun limitsAndFlags() {
        assertEquals(1, VgmstreamPlan().flags)
        assertEquals(6, VgmstreamPlan(ignoreLoop = false, ignoreFade = true, forever = true).flags)
        org.junit.Assert.assertThrows(IllegalArgumentException::class.java) { VgmstreamPlan(loops = Double.NaN) }
        org.junit.Assert.assertThrows(IllegalArgumentException::class.java) { VgmstreamPlan(fade = 61.0) }
    }
}
