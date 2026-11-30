package dev.usbdac.media3

import androidx.annotation.OptIn
import androidx.media3.common.util.UnstableApi
import androidx.media3.exoplayer.source.MediaSource
import java.nio.ByteBuffer
import org.junit.Assert.*
import org.junit.Test

@OptIn(UnstableApi::class)
class NativePcmObservationTest {
    private fun key() = NativePcmBlockKey(NativePcmOccurrence("run", "occurrence", "queue-entry", MediaSource.MediaPeriodId("period", 4), "audio:0", 2, 0),
        sequence = 9, sourceFrameStart = 100, frameCount = 2, sourceValidBits = 24, sampleRate = 48000, channels = 1,
        sourcePts = 100, timeBaseNumerator = 1, timeBaseDenominator = 48000)
    @Test fun observationBackpressuresUntilAcknowledgedAndKeepsReadOnlyViews() {
        val channel = NativePcmObservationChannel("run", capacityBytes = 8).also { it.registerOccurrence(key().occurrence.copy(trackId = null)) }
        val lease = channel.offerNormalized(key(), ByteBuffer.wrap(byteArrayOf(1,2,3,4,5,6,7,8)))!!
        val following = key().copy(sequence = 10, sourceFrameStart = 102, sourcePts = 102)
        assertNull(channel.offerNormalized(following, ByteBuffer.wrap(ByteArray(8))))
        val event = channel.poll() as NativePcmEvent.Normalized
        assertTrue(event.pcm.isReadOnly); assertFalse(lease.isAcknowledged())
        channel.acknowledge(event)
        assertTrue(lease.isAcknowledged()); assertTrue(channel.isDrained())
        assertNotNull(channel.offerNormalized(following, ByteBuffer.wrap(ByteArray(8))))
        channel.acknowledge(channel.poll() as NativePcmEvent.Normalized)
        assertTrue(channel.isDrained())
    }
    @Test fun zeroAndPartialWritesRetainTheirFullBackingChargeUntilAcknowledged() {
        val channel = NativePcmObservationChannel("run", capacityBytes = 8).also { it.registerOccurrence(key().occurrence.copy(trackId = null)) }
        repeat(2) { accepted ->
            val reservation = channel.reserveAccepted(key(), 100, 2, 4, ByteBuffer.wrap(ByteArray(8)))!!
            channel.commit(reservation, accepted)
            val event = channel.poll() as NativePcmEvent.Accepted
            assertNull(channel.reserveAccepted(key(), 100, 1, 4, ByteBuffer.wrap(ByteArray(4))))
            channel.acknowledge(event)
            assertTrue(channel.isDrained())
        }
    }
    @Test fun reservationsCannotBeSettledByAnotherChannel() {
        val first = NativePcmObservationChannel("run", 16).also { it.registerOccurrence(key().occurrence.copy(trackId = null)) }
        val other = NativePcmObservationChannel("run", 16).also { it.registerOccurrence(key().occurrence.copy(trackId = null)) }
        val reservation = first.reserveAccepted(key(), 100, 1, 4, ByteBuffer.wrap(ByteArray(4)))!!
        try { other.commit(reservation, 1); fail("cross-channel reservation") } catch (_: IllegalArgumentException) { }
        first.cancel(reservation)
        assertTrue(first.isDrained())
    }
    @Test fun acceptedSlicesReflectOnlyCommittedFramesAndRetirement() {
        val channel = NativePcmObservationChannel("run", capacityBytes = 32).also { it.registerOccurrence(key().occurrence.copy(trackId = null)) }
        assertTrue(channel.reserveRetirement(key()))
        val reservation = channel.reserveAccepted(key(), 100, 2, 4, ByteBuffer.wrap(byteArrayOf(1,2,3,4,5,6,7,8)))!!
        channel.commit(reservation, 1)
        channel.retire(key(), staged = 2, accepted = 1, reason = "seek")
        val accepted = channel.poll() as NativePcmEvent.Accepted
        assertEquals(2, accepted.attemptedFrames); assertEquals(1, accepted.acceptedFrames)
        val bytes = ByteArray(accepted.pcm.remaining()); accepted.pcm.get(bytes)
        assertArrayEquals(byteArrayOf(1,2,3,4), bytes)
        channel.acknowledge(accepted)
        val retired = channel.poll() as NativePcmEvent.Retired
        assertEquals(1, retired.discardedFrames!!); assertEquals("seek", retired.reason)
        channel.acknowledge(retired); assertTrue(channel.isDrained())
    }
}
