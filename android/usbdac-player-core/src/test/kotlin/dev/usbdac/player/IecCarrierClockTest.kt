package dev.usbdac.player

import org.junit.Assert.*
import org.junit.Test

class IecCarrierClockTest {
    @Test fun staleResetAndImpossibleHeadNeverBecomeApparentDrain() {
        val c=IecCarrierClock(48000); c.acceptedBytes(16)
        assertEquals(0L,c.observe(500)); assertEquals(0L,c.observe(0)); assertEquals(2L,c.observe(2))
        assertEquals(2L,c.observe(5)); assertFalse(c.reliable); assertEquals(2L,c.observe(4))
        c.reset(); c.acceptedBytes(16); assertEquals(0L,c.observe(999)); assertEquals(0L,c.observe(0)); assertEquals(4L,c.observe(4))
    }
    @Test fun genuineUint32WrapIsMonotonicButSmallRegressionFailsClosed() {
        val c=IecCarrierClock(48000); c.observe(0); c.acceptedBytes((0x1_00000000L+8)*4)
        assertEquals(0xfffffff0L,c.observe(0xfffffff0L)); assertEquals(0x1_00000004L,c.observe(4))
        assertTrue(c.reliable); assertEquals(0x1_00000004L,c.observe(3)); assertFalse(c.reliable)
    }
}
