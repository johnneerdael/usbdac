package dev.usbdac.media3

import java.nio.ByteBuffer
import org.junit.Assert.assertArrayEquals
import org.junit.Assert.assertEquals
import org.junit.Assert.assertNull
import org.junit.Assert.assertThrows
import org.junit.Test

class PlayerPcmLedgerTest {
    private val occurrence = PlayerPcmOccurrenceBinding.Stock("player", "visit", "renderer", "occurrence", 0, 0)
    private fun trimmed(segment: PlayerPcmSegment) = PlayerPcmDisposition.IntentionalTrim(segment.source)
    @Test fun capturedBytesAreIndependentAndRetireInOrder() {
        val ledger = PlayerPcmLedger(1, 2, 3)
        val source = ByteBuffer.wrap(byteArrayOf(1, 2, 3, 4))
        val first = ledger.capture(occurrence, source)!!
        source.put(0, 9)
        val copy = ByteArray(4)
        first.copyTo(ByteBuffer.wrap(copy))
        assertArrayEquals(byteArrayOf(1, 2, 3, 4), copy)
        assertEquals(PcmFrameRange(0, 2, PcmFrameDomain.SOURCE, 1), first.source)
        val second = ledger.capture(occurrence, ByteBuffer.wrap(byteArrayOf(5, 6)))!!
        assertThrows(IllegalStateException::class.java) { ledger.retireFirst(second, trimmed(second)) }
        ledger.retireFirst(first, trimmed(first))
        ledger.retireFirst(second, trimmed(second))
        assertEquals(0, ledger.retainedBytes)
    }

    @Test fun boundedCaptureBackpressuresAndResumes() {
        val ledger = PlayerPcmLedger(0, 4, 65_536)
        val input = ByteBuffer.allocate(PlayerPcmLedger.MAX_SOURCE_BYTES + 4)
        val first = ledger.capture(occurrence, input)!!
        repeat(3) { ledger.capture(occurrence, input)!! }
        assertNull(ledger.capture(occurrence, input))
        ledger.retireFirst(first, trimmed(first))
        assertEquals(1L, ledger.capture(occurrence, input)!!.source.frames)
    }

    @Test fun timestampsUseAnchorAndRejectOverflow() {
        assertEquals(1_000_022L, PlayerPcmLedger.timestampUs(1_000_000L, 1, 44_100))
        assertThrows(ArithmeticException::class.java) { PlayerPcmLedger.timestampUs(Long.MAX_VALUE, 1, 1) }
    }
}
