package dev.usbdac.player

import org.junit.Assert.*
import org.junit.Test

class SinkLeaseTest {
    @Test fun asynchronousTrackRetirementBlocksSuccessorUntilRelease() {
        val lease = SinkLease(); val first = lease.acquire()!!
        lease.trackOpened(first); lease.beginRetirement(first); lease.sinkResetCompleted(first)
        assertFalse(lease.mayWrite(first)); assertNull(lease.acquire()); assertFalse(lease.isRetired(first))
        lease.trackReleased(first)
        val second = lease.acquire()!!
        assertNotEquals(first, second); assertTrue(lease.mayWrite(second))
        lease.trackReleased(first); lease.sinkResetCompleted(first)
        assertTrue(lease.mayWrite(second))
    }
    @Test fun resetWhileActiveDoesNotRetireLaterOutput() {
        val lease = SinkLease(); val token = lease.acquire()!!
        lease.sinkResetCompleted(token)
        lease.beginRetirement(token)
        assertNull(lease.acquire()); assertFalse(lease.isRetired(token))
        lease.sinkResetCompleted(token)
        assertTrue(lease.isRetired(token))
    }
    @Test fun synchronousDirectOutputRetiresAfterResetReturns() {
        val lease = SinkLease(); val first = lease.acquire()!!
        lease.beginRetirement(first); assertNull(lease.acquire())
        lease.sinkResetCompleted(first); assertTrue(lease.isRetired(first)); assertNotNull(lease.acquire())
    }
}
