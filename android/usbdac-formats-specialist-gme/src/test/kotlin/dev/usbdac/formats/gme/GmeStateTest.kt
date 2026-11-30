package dev.usbdac.formats.gme

import org.junit.Assert.*
import org.junit.Test

class GmeStateTest {
    @Test fun policyLengthIsNotNaturalEndMetadata() {
        val info = GmeInfo(1,0,48000,96000,96000,96000,1,false,false,-1,-1,-1,150000,"","","","","","","","a","b",true,false,0.0,90.0,"token",0,1)
        assertFalse(info.engineEndedEarly)
        assertEquals(150000, info.estimatedPlayMs)
        assertEquals(96000L, info.intervalFrames)
    }

    @Test fun oneInFlightWaitsForBothWorkerAndCallerAndOldTicketCannotReleaseNew() {
        val gate = GmeOperationGate()
        val first = requireNotNull(gate.enter())
        assertNull(gate.enter())
        first.callerFinished()
        assertNull(gate.enter())
        first.workerFinished()
        val second = requireNotNull(gate.enter())
        first.workerFinished(); first.callerFinished()
        assertNull(gate.enter())
        second.workerFinished()
        assertNull(gate.enter())
        second.callerFinished()
        assertNotNull(gate.enter())
    }
}
