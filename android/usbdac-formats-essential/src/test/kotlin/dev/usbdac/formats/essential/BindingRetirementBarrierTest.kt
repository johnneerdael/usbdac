package dev.usbdac.formats.essential

import org.junit.Assert.*
import org.junit.Test

class BindingRetirementBarrierTest {
    @Test fun failedRootReceiptRetiresScopeOnlyAfterAllUsersActuallyStop() {
        val barrier = BindingRetirementBarrier()
        assertFalse(barrier.claim(true, true, false, false, true))
        assertFalse(barrier.claim(true, true, true, true, true))
        assertFalse(barrier.claim(true, true, true, false, false))
        // The terminal receipt can report failed root close; it is not a success claim.
        assertTrue(barrier.claim(true, true, true, false, true))
        assertFalse(barrier.claim(true, true, true, false, true))
    }
}
