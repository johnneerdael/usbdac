package dev.usbdac.formats.essential

import org.junit.Assert.*
import org.junit.Test

class MovAllocationBudgetTest {
    @Test fun countsBothScannerAndNativeChunkMapStorage() {
        assertTrue(MovAllocationBudget.allows(352, 2, 2, 2, 4096))
        assertFalse(MovAllocationBudget.allows(131072, 131072, 131072, 131072, 4L * 1024 * 1024))
        assertFalse(MovAllocationBudget.allows(Long.MAX_VALUE, 1, 1, 1, 0))
        assertFalse(MovAllocationBudget.allows(1, 1, 1, 1, Long.MAX_VALUE))
    }
}
