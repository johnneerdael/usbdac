package dev.usbdac.formats.essential

import java.io.IOException
import org.junit.Assert.assertEquals
import org.junit.Assert.assertSame
import org.junit.Test

class StockRepositionFailureTest {
    @Test fun recordsRequestAndPreservesOwnerFailure() {
        val original = IOException("PCM layout rebind requires same owner")
        val reported = stockRepositionFailure(5_184_068, 5_184_000, -1, original)
        assertEquals("Stock DataSpec reposition refused: position=5184068 relative=5184000 length=-1", reported.message)
        assertSame(original, reported.cause)
    }
}
