package dev.usbdac.player.iec

import org.junit.Assert.assertFalse
import org.junit.Assert.assertTrue
import org.junit.Test

class IecRendererSeekTest {
    @Test fun prerollIsComparedInRendererTimeBeforeOffsetNormalization() {
        val streamOffsetUs=8_000_000L
        val targetRendererUs=streamOffsetUs+320_000L
        assertTrue(isIecPreTarget(streamOffsetUs+288_000L,targetRendererUs))
        assertFalse(isIecPreTarget(targetRendererUs,targetRendererUs))
        assertFalse(isIecPreTarget(streamOffsetUs+352_000L,targetRendererUs))
    }
}
