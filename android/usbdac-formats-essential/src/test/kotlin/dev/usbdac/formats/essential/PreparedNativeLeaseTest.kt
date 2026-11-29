package dev.usbdac.formats.essential

import java.io.Closeable
import org.junit.Assert.*
import org.junit.Test

class PreparedNativeLeaseTest {
    private class Native : Closeable { var closes = 0; override fun close() { closes++ } }
    @Test fun releaseBeforeTransferClosesExactlyOnce() {
        val native = Native(); val lease = PreparedNativeLease(native)
        lease.close(); lease.close(); assertEquals(1, native.closes)
        try { lease.transfer(); fail("released") } catch (_: java.io.IOException) { }
    }
    @Test fun transferredTransactionBelongsOnlyToThePeriod() {
        val native = Native(); val lease = PreparedNativeLease(native)
        assertSame(native, lease.transfer()); lease.close(); assertEquals(0, native.closes)
        try { lease.transfer(); fail("already transferred") } catch (_: java.io.IOException) { }
        native.close(); assertEquals(1, native.closes)
    }
}
