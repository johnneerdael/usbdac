package dev.usbdac.formats.vgmstream

import org.junit.Assert.*
import org.junit.Test

class VgmstreamStateTest {
    @Test fun workerAndCallerBothRetireTicket() {
        val gate = VgmstreamOperationGate()
        val t = gate.enter()!!
        t.workerFinished(); assertNull(gate.enter())
        t.callerFinished(); assertNotNull(gate.enter())
    }
}
