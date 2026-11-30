package dev.usbdac.formats.essential

import androidx.annotation.OptIn
import androidx.media3.common.C
import androidx.media3.common.util.UnstableApi
import androidx.media3.decoder.DecoderInputBuffer
import androidx.media3.exoplayer.FormatHolder
import androidx.media3.exoplayer.source.MediaPeriod
import androidx.media3.exoplayer.source.SampleStream
import androidx.media3.exoplayer.trackselection.ExoTrackSelection
import dev.usbdac.media3.PcmLayoutEvidence
import dev.usbdac.media3.PcmLayouts
import dev.usbdac.sourceio.LocalResourceReceipt
import dev.usbdac.sourceio.OwnedLocalInputLease
import java.io.IOException
import java.security.MessageDigest
import java.util.concurrent.CountDownLatch
import java.util.concurrent.TimeUnit
import org.junit.Assert.*
import org.junit.Test

@OptIn(UnstableApi::class)
class FrameAddressedWaveSourceTest {
    private class Owner(val bytes: ByteArray) : OwnedLocalInputLease {
        @Volatile var changed = false; @Volatile var cancelled = false
        val reads = java.util.concurrent.atomic.AtomicInteger()
        var started: CountDownLatch? = null; var resume: CountDownLatch? = null; private var blocked = false
        override fun readAt(relative: Long, buffer: ByteArray, offset: Int, count: Int): Int {
            reads.incrementAndGet()
            if (relative >= 68 && started != null && !blocked) { blocked = true; started!!.countDown(); resume!!.await(2, TimeUnit.SECONDS) }
            val n = minOf(count, bytes.size - relative.toInt()); if (n <= 0) return C.RESULT_END_OF_INPUT
            bytes.copyInto(buffer, offset, relative.toInt(), relative.toInt() + n); return n
        }
        override fun grantedLength() = bytes.size.toLong()
        override fun validateIdentity() { if (changed) throw IOException("source changed") }
        override fun resourceReceipt() = LocalResourceReceipt("owner", 0, bytes.size.toLong(), "test")
        override fun cancel() { cancelled = true }; override fun isCancelled() = cancelled; override fun close() = Unit
    }
    private class Fixture(frames: Int = 147) {
        val bytes = ByteArray(68 + frames * 24) { it.toByte() }
        val owner = Owner(bytes)
        val geometry = FrameWaveGeometry(48000, 6, 32, 68, (frames * 24).toLong())
        val evidence = RiffPcmLayoutEvidence.Clear(PcmLayouts.fromAndroidMask(0xfc, PcmLayoutEvidence.WAVE_HEADER)!!, 0x3f, 0xfc, 48000, 6, 32, 68, (frames * 24).toLong())
        val proof = RiffLayoutLeaseEvidence({ owner }, { owner.cancelled }, 68, MessageDigest.getInstance("SHA-256").digest(bytes.copyOf(68)), { 0 })
        val retired = CountDownLatch(1)
        val period = FrameAddressedWavePeriod(owner, evidence, geometry, proof, { retired.countDown() }, { it() })
        val streams = arrayOfNulls<SampleStream>(1)
        val selection = java.lang.reflect.Proxy.newProxyInstance(ExoTrackSelection::class.java.classLoader, arrayOf(ExoTrackSelection::class.java)) { _, method, _ -> throw AssertionError(method.name) } as ExoTrackSelection
        fun prepare(position: Long) {
            period.prepare(object : MediaPeriod.Callback {
                override fun onPrepared(mediaPeriod: MediaPeriod) = Unit
                override fun onContinueLoadingRequested(source: MediaPeriod) = Unit
            }, position)
            period.selectTracks(arrayOf(selection), booleanArrayOf(false), streams, booleanArrayOf(false), position)
        }
        fun next(): DecoderInputBuffer {
            val stream = checkNotNull(streams[0]); val deadline = System.nanoTime() + TimeUnit.SECONDS.toNanos(2)
            while (System.nanoTime() < deadline) {
                val buffer = DecoderInputBuffer(DecoderInputBuffer.BUFFER_REPLACEMENT_MODE_NORMAL)
                when (stream.readData(FormatHolder(), buffer, 0)) {
                    C.RESULT_BUFFER_READ -> { buffer.flip(); return buffer }
                    C.RESULT_NOTHING_READ -> stream.maybeThrowError()
                }
                Thread.yield()
            }
            throw AssertionError("WAVE sample timeout")
        }
        fun close() { period.release(); assertTrue(retired.await(2, TimeUnit.SECONDS)) }
    }
    @Test fun initialAndPostEosSeeksUseTheSameExactFrameCursor() {
        val f = Fixture(); try {
            f.prepare(1000); val suffix = f.next()
            assertEquals(1000L, suffix.timeUs); assertEquals(99 * 24, suffix.data!!.remaining())
            val actual = ByteArray(suffix.data!!.remaining()); suffix.data!!.get(actual)
            assertArrayEquals(f.bytes.copyOfRange(68 + 48 * 24, f.bytes.size), actual)
            assertTrue(f.next().isEndOfStream)
            assertEquals(3041L, f.period.seekToUs(3041)); assertEquals(24, f.next().data!!.remaining())
            assertTrue(f.next().isEndOfStream)
            assertEquals(3062L, f.period.seekToUs(999999)); assertTrue(f.next().isEndOfStream)
            f.period.selectTracks(arrayOfNulls<ExoTrackSelection>(1), booleanArrayOf(false), f.streams, booleanArrayOf(false), 0)
            f.period.selectTracks(arrayOf(f.selection), booleanArrayOf(false), f.streams, booleanArrayOf(false), 0)
            val replay = f.next(); assertEquals(0L, replay.timeUs); assertEquals(147 * 24, replay.data!!.remaining())
        } finally { f.close() }
    }
    @Test fun staleBlockedReadCannotPublishAfterSeekAndChangedOwnerFailsClosed() {
        val f = Fixture(3000); f.owner.started = CountDownLatch(1); f.owner.resume = CountDownLatch(1)
        try {
            f.prepare(0); assertTrue(f.owner.started!!.await(2, TimeUnit.SECONDS))
            f.period.seekToUs(1000); f.owner.resume!!.countDown()
            val suffix = f.next(); assertEquals(1000L, suffix.timeUs)
            assertEquals(f.bytes[68 + 48 * 24], suffix.data!!.get())
            f.owner.changed = true; f.period.seekToUs(2000)
            val deadline = System.nanoTime() + TimeUnit.SECONDS.toNanos(2); var failed = false
            while (!failed && System.nanoTime() < deadline) { try { f.streams[0]!!.maybeThrowError() } catch (_: IOException) { failed = true }; Thread.yield() }
            assertTrue("changed owner must fail", failed)
        } finally { f.owner.resume?.countDown(); f.close() }
    }
    @Test fun peekAndOmitDoNotLoseTheFirstSample() {
        val f = Fixture(); try {
            f.prepare(0); val stream = f.streams[0]!!
            assertEquals(C.RESULT_FORMAT_READ, stream.readData(FormatHolder(), DecoderInputBuffer(0), SampleStream.FLAG_PEEK or SampleStream.FLAG_OMIT_SAMPLE_DATA))
            assertEquals(C.RESULT_FORMAT_READ, stream.readData(FormatHolder(), DecoderInputBuffer(0), SampleStream.FLAG_OMIT_SAMPLE_DATA))
            val deadline = System.nanoTime() + TimeUnit.SECONDS.toNanos(2); var peeked = false
            while (!peeked && System.nanoTime() < deadline) {
                val buffer = DecoderInputBuffer(0)
                if (stream.readData(FormatHolder(), buffer, SampleStream.FLAG_PEEK or SampleStream.FLAG_OMIT_SAMPLE_DATA) == C.RESULT_BUFFER_READ) {
                    assertFalse(buffer.isEndOfStream); assertEquals(0L, buffer.timeUs); peeked = true
                } else { stream.maybeThrowError(); Thread.yield() }
            }
            assertTrue(peeked)
            val actual = f.next(); assertEquals(0L, actual.timeUs); assertEquals(147 * 24, actual.data!!.remaining())
        } finally { f.close() }
    }
    @Test fun seekWithinLongerQueuedInputDropsOldGeneration() {
        val f = Fixture(3000); try {
            f.prepare(0); assertEquals(1024 * 24, f.next().data!!.remaining())
            assertEquals(50000L, f.period.seekToUs(50000))
            val suffix = f.next(); assertEquals(50000L, suffix.timeUs); assertEquals(600 * 24, suffix.data!!.remaining())
            val actual = ByteArray(suffix.data!!.remaining()); suffix.data!!.get(actual)
            assertArrayEquals(f.bytes.copyOfRange(68 + 2400 * 24, f.bytes.size), actual)
            assertTrue(f.next().isEndOfStream)
        } finally { f.close() }
    }
    @Test fun fractionalFrameTimeRoundsUpAndBoundsOffsets() {
        val geometry = FrameWaveGeometry(48000, 6, 32, 68, 147L * 24)
        assertEquals(1L, geometry.frameAtOrAfter(1)); assertEquals(2L, geometry.frameAtOrAfter(21))
        assertEquals(48L, geometry.frameAtOrAfter(1000)); assertEquals(146L, geometry.frameAtOrAfter(3041))
        assertEquals(147L, geometry.frameAtOrAfter(Long.MAX_VALUE)); assertEquals(68L + 48 * 24, geometry.bytePosition(48))
    }
    @Test fun currentOwnerCancellationFailsWithoutRetryingTheSameFrame() {
        val f = Fixture(); f.owner.cancelled = true
        try {
            f.prepare(0)
            val deadline = System.nanoTime() + TimeUnit.SECONDS.toNanos(2); var failed = false
            while (!failed && System.nanoTime() < deadline) { try { f.streams[0]!!.maybeThrowError() } catch (_: IOException) { failed = true }; Thread.yield() }
            assertTrue(failed)
            val count = f.owner.reads.get(); Thread.sleep(25)
            assertEquals(count, f.owner.reads.get()); assertFalse(f.streams[0]!!.isReady)
        } finally { f.close() }
    }
}
