package dev.usbdac.formats.essential

import java.nio.ByteBuffer
import java.nio.ByteOrder
import org.junit.Assert.*
import org.junit.Test

class PcmPrerollTest {
    @Test fun exactTwelveMillisecondSeekKeepsAllRemainingLowBits() {
        val samples = ByteBuffer.allocate(1152 * 8).order(ByteOrder.LITTLE_ENDIAN)
        repeat(1152) { samples.putInt(16777217 + it).putInt(-1 - it) }
        samples.flip()
        val trimmed = trimPreroll(DecodedFrame(0, 1152, samples), 1, 48000, 0, 12000, 48000, 2)!!
        assertEquals(12000L, trimmed.ptsUs)
        assertEquals(576 * 8, trimmed.data.remaining())
        assertEquals(16777217 + 576, trimmed.data.order(ByteOrder.LITTLE_ENDIAN).int)
    }
    @Test fun dropsWholePrerollFrameAndRejectsLateLanding() {
        val frame = DecodedFrame(0, 480, ByteBuffer.allocate(480 * 8))
        assertNull(trimPreroll(frame, 1, 48000, 0, 12000, 48000, 2))
        try { trimPreroll(frame.copy(pts = 624), 1, 48000, 0, 12000, 48000, 2); fail("late seek must fail") } catch (_: NativeFormatException) { }
    }
    @Test fun fractionalMicrosecondLandingKeepsTheExactTargetFrame() {
        val frame = DecodedFrame(598016, 4096, ByteBuffer.allocate(4096 * 8))
        val result = trimPreroll(frame, 1, 48000, 0, 12_500_000, 48000, 2)!!
        assertEquals(1984 * 8, result.data.position())
        assertEquals(12_500_000L, result.ptsUs)
    }
    @Test fun streamOffsetAndLargeTimestampRemainInTheSameSampleDomain() {
        val frame = DecodedFrame(4_800_000_001L, 4096, ByteBuffer.allocate(4096 * 8))
        val target = 100_000_025_000L + 7_000_000L
        val result = trimPreroll(frame, 1, 48000, 7_000_000L, target, 48000, 2)!!
        assertEquals(1199 * 8, result.data.position())
        assertEquals(target, result.ptsUs)
    }
    @Test fun nonIntegralTimeBaseAndFractionalTargetRoundOnlyOnce() {
        val frame = DecodedFrame(1, 100, ByteBuffer.allocate(100 * 4))
        val result = trimPreroll(frame, 1, 1000, 0, 1500, 44100, 1)!!
        assertEquals(23 * 4, result.data.position())
        assertEquals(1521L, result.ptsUs)
    }
}
