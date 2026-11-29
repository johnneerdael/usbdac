package dev.usbdac.player.runtime

import org.junit.Assert.assertEquals
import org.junit.Assert.assertFalse
import org.junit.Assert.assertTrue
import org.junit.Test

class RuntimeRetirementReceiptTest {
    @Test fun playerReleaseReturnDoesNotProveAggregateRetirement() {
        val receipt = RuntimeRetirementReceipt()
        assertFalse(receipt.outputDispositionMayBeChecked())
        assertEquals(PlaybackWireIds.UNRESOLVED, receipt.terminalOutcome())
        receipt.releaseReturned()
        assertTrue(receipt.outputDispositionMayBeChecked())
        assertEquals(PlaybackWireIds.UNRESOLVED, receipt.terminalOutcome())
    }
    @Test fun explicitPlayerReleaseFailureStaysFailed() {
        val receipt = RuntimeRetirementReceipt()
        receipt.releaseFailed()
        assertFalse(receipt.outputDispositionMayBeChecked())
        assertEquals(PlaybackWireIds.FAILED, receipt.terminalOutcome())
    }
}
