package dev.usbdac.formats.essential

import androidx.annotation.OptIn
import androidx.media3.common.util.UnstableApi
import androidx.media3.exoplayer.source.MediaSource
import dev.usbdac.media3.NativePcmOccurrence
import dev.usbdac.media3.NativeBackendHandoff
import org.junit.Assert.*
import org.junit.Test

@OptIn(UnstableApi::class)
class BackendRetirementGateTest {
    private fun occurrence(epoch: Long) = NativePcmOccurrence("run", "period", "queue", MediaSource.MediaPeriodId("uid", 7), "audio:0", epoch, 0)
    @Test fun pendingRetirementCanBeCancelledBySamePeriodSeek() {
        val gate = BackendRetirementGate(Any()) {}
        val old = occurrence(0); assertTrue(gate.request(old, old)); assertTrue(gate.cancel(old)); assertNull(gate.begin())
        assertFalse(gate.acknowledged(old)); assertTrue(gate.request(occurrence(1), occurrence(1)))
    }
    @Test fun closingCannotBeCancelledAndOnlyExactEpochIsAcknowledged() {
        val gate = BackendRetirementGate(Any()) {}; val old = occurrence(0)
        assertTrue(gate.request(old, old)); assertEquals(old, gate.begin()); assertFalse(gate.cancel(old))
        assertTrue(gate.request(old, old)); assertFalse(gate.request(occurrence(1), occurrence(1)))
        gate.acknowledge(old); assertTrue(gate.acknowledged(old)); assertFalse(gate.acknowledged(occurrence(1)))
        assertTrue(gate.request(old, occurrence(1))); assertFalse(gate.request(occurrence(2), occurrence(1)))
        assertTrue(gate.beginReprepare()); gate.activated(); assertTrue(gate.acknowledged(old))
    }
    @Test fun reprepareWinnerRevokesOldHandoffButRetainsHistoricalClose() {
        val gate = BackendRetirementGate(Any()) {}; val old = occurrence(0)
        assertTrue(gate.request(old, old)); gate.begin(); gate.acknowledge(old)
        assertTrue(gate.beginReprepare()); assertTrue(gate.acknowledged(old))
        assertEquals(NativeBackendHandoff.RESELECTED, gate.claim(old))
        gate.activated(); assertEquals(NativeBackendHandoff.RESELECTED, gate.claim(old))
        assertEquals(NativeBackendHandoff.STALE, gate.claim(occurrence(9)))
    }
    @Test fun handoffWinnerBlocksOldReprepareUntilExactLaterReselection() {
        val gate = BackendRetirementGate(Any()) {}; val old = occurrence(0); val next = occurrence(1)
        assertTrue(gate.request(old, old)); gate.begin(); gate.acknowledge(old)
        assertEquals(NativeBackendHandoff.CLAIMED, gate.claim(old)); assertFalse(gate.beginReprepare())
        assertFalse(gate.authorizeReselection(old, old)); assertFalse(gate.authorizeReselection(next, occurrence(2)))
        assertTrue(gate.authorizeReselection(next, next)); assertTrue(gate.needsReprepare())
        gate.activated(); assertTrue(gate.acknowledged(old))
    }
}
