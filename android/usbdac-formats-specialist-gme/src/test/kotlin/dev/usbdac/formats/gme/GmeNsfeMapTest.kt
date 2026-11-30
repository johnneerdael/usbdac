package dev.usbdac.formats.gme

import org.junit.Assert.*
import org.junit.Test

class GmeNsfeMapTest {
    @Test fun duplicatePhysicalProgramsRemainDistinctLogicalChoices() {
        val first=GmeProgramInfo(0,1,1,1600,"High","source:logical0:physical1",GmeSourceProfile.NSFE_NTSC_APU,"source","map")
        val repeated=GmeProgramInfo(2,1,1,1600,"High","source:logical2:physical1",GmeSourceProfile.NSFE_NTSC_APU,"source","map")
        assertEquals(first.physical,repeated.physical);assertNotEquals(first.stableId,repeated.stableId)
        assertEquals(first.sourceTimeMs,repeated.sourceTimeMs)
    }
}
