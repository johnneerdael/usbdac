package dev.usbdac.formats.essential

import java.util.concurrent.CountDownLatch
import java.util.concurrent.TimeUnit
import org.junit.Assert.*
import org.junit.Test

class SourceRetirementReceiptTest {
    @Test fun noRetiredEventBeforeActualCloseReturns() {
        val started = CountDownLatch(1); val allowClose = CountDownLatch(1); val published = CountDownLatch(1)
        var state: String? = null
        val receipt = SourceRetirementReceipt { value, _ -> state = value; published.countDown() }
        val closer = Thread { receipt.finish { started.countDown(); check(allowClose.await(2, TimeUnit.SECONDS)); true } }
        closer.start(); assertTrue(started.await(2, TimeUnit.SECONDS)); assertFalse(published.await(20, TimeUnit.MILLISECONDS))
        allowClose.countDown(); assertTrue(published.await(2, TimeUnit.SECONDS)); closer.join(2000)
        assertEquals("source_retired", state)
        receipt.finish { error("close must be once") }
    }
    @Test fun closeFailureIsNotReportedAsRetired() {
        var state: String? = null
        SourceRetirementReceipt { value, _ -> state = value }.finish { throw java.io.IOException("close failed") }
        assertEquals("source_retirement_failed", state)
    }
}
