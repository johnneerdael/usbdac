package dev.usbdac.formats.essential

import androidx.annotation.OptIn
import androidx.media3.common.C
import androidx.media3.common.util.UnstableApi
import androidx.media3.decoder.DecoderInputBuffer
import androidx.media3.exoplayer.FormatHolder
import androidx.media3.exoplayer.source.SampleStream
import java.nio.ByteBuffer
import java.nio.ByteOrder
import org.junit.Assert.*
import org.junit.Test

@OptIn(UnstableApi::class)
class NativeSampleStreamTest {
    @Test fun supersededSeekReplacesPositionEpochAndIntentTogether() {
        val stream = NativeSampleStream(descriptor()); val seeks = SeekRequestGate(Any())
        seeks.request(1000, stream); seeks.associate(10)
        seeks.request(2000, stream); seeks.associate(11)
        val claim = seeks.claim(stream)
        assertEquals(2000L, claim.positionUs!!); assertEquals(11L, claim.intentFence!!)
        assertEquals(stream.generation(), claim.generation)
        assertNull(seeks.claim(stream).intentFence)
        stream.close()
    }
    private fun descriptor(): ByteArray = ByteBuffer.allocate(57).order(ByteOrder.LITTLE_ENDIAN)
        .put("UFD4".toByteArray()).putInt(1).putInt(1).putInt(48000).putInt(2).putInt(32).putInt(1).putInt(48000).putLong(1152).putLong(-1).putInt(0).putInt(1).put(1).array()
    private fun packet(pts: Long): ByteArray = ByteBuffer.allocate(33).order(ByteOrder.LITTLE_ENDIAN)
        .put("UFP1".toByteArray()).putLong(pts).putLong(pts).putLong(480).putInt(1).put(9).array()
    @Test fun peekAndOmitDoNotConsumeAndResetRejectsStaleProducer() {
        val stream = NativeSampleStream(descriptor()); val holder = FormatHolder(); val buffer = DecoderInputBuffer(1)
        val generation = stream.generation()
        assertTrue(stream.offer(generation, packet(4800)))
        assertEquals(C.RESULT_FORMAT_READ, stream.readData(holder, buffer, 0))
        assertEquals(C.RESULT_BUFFER_READ, stream.readData(holder, buffer, SampleStream.FLAG_PEEK or SampleStream.FLAG_OMIT_SAMPLE_DATA))
        assertEquals(100000, buffer.timeUs)
        assertEquals(C.RESULT_BUFFER_READ, stream.readData(holder, buffer, 0))
        assertEquals(33, buffer.data!!.position())
        val next = stream.reset()
        assertFalse(stream.offer(generation, packet(4800)))
        assertTrue(stream.offer(next, packet(0)))
        stream.close()
    }
    @Test fun seekPublishesTargetAndEpochTogetherAcrossInFlightRead() {
        val stream = NativeSampleStream(descriptor())
        val seeks = SeekRequestGate(Any())
        val original = seeks.claim(stream)
        val started = java.util.concurrent.CountDownLatch(1)
        val complete = java.util.concurrent.CountDownLatch(1)
        val accepted = java.util.concurrent.atomic.AtomicBoolean(true)
        val loader = Thread {
            started.countDown(); check(complete.await(2, java.util.concurrent.TimeUnit.SECONDS))
            accepted.set(stream.offer(original.generation, packet(4800)))
        }
        loader.start(); assertTrue(started.await(2, java.util.concurrent.TimeUnit.SECONDS))
        seeks.request(12000, stream)
        val claim = seeks.claim(stream)
        assertEquals(12000L, claim.positionUs!!)
        assertNotEquals(original.generation, claim.generation)
        complete.countDown(); loader.join(2000)
        assertFalse(loader.isAlive); assertFalse(accepted.get())
        assertTrue(stream.offer(claim.generation, packet(0)))
        stream.close()
    }
    @Test fun readFinishingAfterSeekCannotPublishOldPacket() {
        val stream = NativeSampleStream(descriptor())
        val old = stream.generation()
        val readStarted = java.util.concurrent.CountDownLatch(1)
        val readMayFinish = java.util.concurrent.CountDownLatch(1)
        val accepted = java.util.concurrent.atomic.AtomicBoolean(true)
        val loader = Thread {
            readStarted.countDown()
            check(readMayFinish.await(2, java.util.concurrent.TimeUnit.SECONDS))
            accepted.set(stream.offer(old, packet(4800)))
        }
        loader.start()
        assertTrue(readStarted.await(2, java.util.concurrent.TimeUnit.SECONDS))
        val next = stream.reset()
        readMayFinish.countDown(); loader.join(2000)
        assertFalse(loader.isAlive); assertFalse(accepted.get())
        assertTrue(stream.offer(next, packet(0)))
        stream.close()
    }
    @Test fun unknownTimestampFailsClosed() {
        val stream = NativeSampleStream(descriptor())
        try { stream.offer(stream.generation(), packet(Long.MIN_VALUE)); fail("expected timestamp error") } catch (_: NativeFormatException) { }
    }
}
