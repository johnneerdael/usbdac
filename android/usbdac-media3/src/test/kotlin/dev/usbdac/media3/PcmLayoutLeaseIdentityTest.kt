package dev.usbdac.media3

import androidx.annotation.OptIn
import androidx.media3.common.util.UnstableApi
import org.junit.Assert.*
import org.junit.Test

@OptIn(UnstableApi::class)
class PcmLayoutLeaseIdentityTest {
    @Test fun identicalLayoutsFromDifferentOutputsAreDistinctPublications() {
        val layout = checkNotNull(PcmLayouts.fromAndroidMask(0xfc, PcmLayoutEvidence.TRUSTED_CALLER))
        val first = FakePcmOutput(24)
        val second = FakePcmOutput(24)
        val lanes = (0 until 6).toList()
        val old = PcmLayoutReport(layout, layout, layout, lanes, first)
        val current = PcmLayoutReport(layout, layout, layout, lanes, second)
        assertNotEquals(old, current)
        assertEquals(old, PcmLayoutReport(layout, layout, layout, lanes, first))
        assertSame(first, old.outputIdentity)
    }
}
