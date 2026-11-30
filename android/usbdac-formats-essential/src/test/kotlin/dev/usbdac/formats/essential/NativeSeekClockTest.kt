package dev.usbdac.formats.essential

import org.junit.Assert.*
import org.junit.Test

class NativeSeekClockTest {
    @Test fun terminalRawMicrosecondsAreCorrectedWithoutChangingNonterminalRounding() {
        val end = NativeSeekResult(9, 4096, true, "NATIVE_GROUP")
        assertEquals(85333L, NativeSeekClock.discontinuityUs(4096, end, 48000, 85332))
        assertNull(NativeSeekClock.discontinuityUs(4096, end, 48000, 85333))
        assertEquals(85333L, NativeSeekClock.discontinuityUs(4097, end, 48000, 85334))
        assertNull(NativeSeekClock.discontinuityUs(4080, NativeSeekResult(9, 4080, false, "NATIVE_GROUP"), 48000, 84999))
    }
    @Test fun exactIntegerMillisecondEndIsNotRoundedForward() {
        val result = NativeSeekResult(4, 4800, true, "NATIVE_GROUP")
        assertEquals(100000L, NativeSeekClock.discontinuityUs(4848, result, 48000))
        assertNull(NativeSeekClock.discontinuityUs(4800, result, 48000))
    }
    @Test fun exactKnownClampPublishesActualEndEvenWhenBackendAcknowledgesClampedFrame() {
        val lastInterval = NativeSeekResult(6, 4080, false, "NATIVE_GROUP") // 85 ms remains in range
        assertNull(NativeSeekClock.discontinuityUs(4080, lastInterval, 48000))
        val requested = 4128L // 86 ms at 48 kHz
        val result = NativeSeekResult(7, 4096, true, "NATIVE_GROUP")
        assertEquals(85333L, NativeSeekClock.discontinuityUs(requested, result, 48000))
        assertNull(NativeSeekClock.discontinuityUs(4096, result, 48000))
    }
    @Test fun boundedEarlyEndKeepsItsExactGenerationAndPosition() {
        val result = NativeSeekResult(12, 1001, true, "RECREATE_REPLAY")
        assertEquals(20854L, NativeSeekClock.discontinuityUs(2000, result, 48000))
        assertEquals(12, result.epoch)
    }
    @Test fun onlyRenderedAtEndCanAcknowledgeAnEarlierFrame() {
        val bounded = NativeBackendLength.RenderBounded(1_440_000)
        NativeSeekClock.validate(2, 2000, bounded, "RECREATE_REPLAY", NativeSeekResult(2, 1000, true, "RECREATE_REPLAY"))
        fun refused(block: () -> Unit) { try { block(); fail("must reject") } catch (_: NativeFormatException) { } }
        refused { NativeSeekClock.validate(2, 2000, bounded, "RECREATE_REPLAY", NativeSeekResult(2, 1000, false, "RECREATE_REPLAY")) }
        refused { NativeSeekClock.validate(2, 2000, NativeBackendLength.ExactKnown(4096), "NATIVE_GROUP", NativeSeekResult(2, 1000, true, "NATIVE_GROUP")) }
        refused { NativeSeekClock.validate(3, 2000, bounded, "RECREATE_REPLAY", NativeSeekResult(2, 2000, false, "RECREATE_REPLAY")) }
    }
}
