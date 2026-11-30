package dev.usbdac.formats.essential

import java.nio.ByteBuffer
import java.nio.ByteOrder
import org.junit.Assert.*
import org.junit.Test

class CafOutputLedgerTest {
    private fun frame(pts: Long, count: Int): DecodedFrame {
        val bytes = ByteBuffer.allocate(count * 8).order(ByteOrder.LITTLE_ENDIAN)
        repeat(count) { bytes.putInt(it).putInt(-it) }; bytes.flip()
        return DecodedFrame(pts, count, bytes)
    }
    @Test fun alreadyShortFinalFrameIsNotTrimmedTwice() {
        val ledger = CafOutputLedger(896, 3200, 0, 2)
        val output = ledger.clip(frame(0, 896))!!
        assertEquals(896, output.frames); assertEquals(896 * 8, output.pcm.remaining()); ledger.finish()
    }
    @Test fun paddedDecoderOutputIsClippedToValidatedInterval() {
        val ledger = CafOutputLedger(896, 3200, 0, 2)
        val output = ledger.clip(frame(0, 4096))!!
        assertEquals(896, output.frames); assertEquals(896 * 8, output.pcm.remaining()); ledger.finish()
    }
    @Test fun seekKeepsExactSuffixAndUnderflowCannotPass() {
        val ledger = CafOutputLedger(896, 3200, 384, 2)
        val output = ledger.clip(frame(0, 896))!!
        assertEquals(384, output.pts); assertEquals(512, output.frames)
        assertEquals(384, output.pcm.order(ByteOrder.LITTLE_ENDIAN).int)
        ledger.finish()
        val incomplete = CafOutputLedger(896, 3200, 384, 2)
        incomplete.clip(frame(0, 500))
        try { incomplete.finish(); fail("missing frames must fail") } catch (_: NativeFormatException) { }
    }
    @Test fun gapOverlapAndOverflowFailClosed() {
        try { CafOutputLedger(896, 3200, 0, 2).clip(frame(1, 1)); fail("gap") } catch (_: NativeFormatException) { }
        val ledger = CafOutputLedger(896, 3200, 0, 2); ledger.clip(frame(0, 10))
        try { ledger.clip(frame(9, 10)); fail("overlap") } catch (_: NativeFormatException) { }
        try { CafOutputLedger(896, 3200, 0, 2).clip(frame(Long.MAX_VALUE, 2)); fail("overflow") } catch (_: NativeFormatException) { }
        try { CafOutputLedger(896, 3200, 0, 2).clip(frame(0, 4097)); fail("out of nominal tail") } catch (_: NativeFormatException) { }
        val tail = CafOutputLedger(896, 3200, 0, 2)
        tail.clip(frame(0, 896)); assertNull(tail.clip(frame(896, 3200))); tail.finish()
        try { tail.clip(frame(4097, 1)); fail("late padding beyond nominal") } catch (_: NativeFormatException) { }
    }
}
