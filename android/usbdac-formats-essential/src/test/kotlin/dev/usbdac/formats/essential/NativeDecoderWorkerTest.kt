package dev.usbdac.formats.essential

import java.nio.ByteBuffer
import java.nio.ByteOrder
import java.util.concurrent.CountDownLatch
import java.util.concurrent.TimeUnit
import java.util.concurrent.atomic.AtomicInteger
import org.junit.Assert.*
import org.junit.Test

class NativeDecoderWorkerTest {
    @Test fun seekDiscardsLateDecodeAndFlushesBeforeNewGeneration() {
        val entered = CountDownLatch(1); val release = CountDownLatch(1); val second = CountDownLatch(1)
        val calls = AtomicInteger(); val flushes = AtomicInteger(); val closes = AtomicInteger()
        val backend = object : DecoderBackend {
            override fun decode(packet: ByteArray?): ByteArray {
                if (calls.incrementAndGet() == 1) { entered.countDown(); check(release.await(2, TimeUnit.SECONDS)) } else second.countDown()
                return ByteBuffer.allocate(8).order(ByteOrder.LITTLE_ENDIAN).put("UFB1".toByteArray()).putInt(0).array()
            }
            override fun flush() { flushes.incrementAndGet() }
            override fun close() { closes.incrementAndGet() }
        }
        val worker = NativeDecoderWorker({ backend }, 2, 48000)
        try {
            val old = worker.currentGeneration()
            assertTrue(worker.offer(old, byteArrayOf(1), 10))
            assertTrue(entered.await(2, TimeUnit.SECONDS))
            val next = worker.advanceGeneration()
            assertNull(worker.poll(old))
            assertTrue(worker.offer(next, byteArrayOf(2), 10))
            release.countDown()
            assertTrue(second.await(2, TimeUnit.SECONDS))
            var output: NativeDecoderWorker.Output? = null
            val deadline = System.nanoTime() + TimeUnit.SECONDS.toNanos(2)
            while (output == null && System.nanoTime() < deadline) { output = worker.poll(next); Thread.yield() }
            assertNotNull(output); assertEquals(next, output!!.generation); assertEquals(1, flushes.get())
        } finally { release.countDown(); worker.close(); assertTrue(worker.awaitClosed(2000)) }
        assertEquals(1, closes.get())
    }
    @Test fun decodedOutputLeaseAppliesBackpressureUntilReleased() {
        val first = CountDownLatch(1); val second = CountDownLatch(1); val calls = AtomicInteger()
        val backend = object : DecoderBackend {
            override fun decode(packet: ByteArray?): ByteArray {
                if (calls.incrementAndGet() == 1) first.countDown() else second.countDown()
                return byteArrayOf(85, 70, 66, 49, 0, 0, 0, 0)
            }
            override fun flush() = Unit
            override fun close() = Unit
        }
        val worker = NativeDecoderWorker({ backend }, 2, 48000)
        try {
            val generation = worker.currentGeneration()
            assertTrue(worker.offer(generation, byteArrayOf(1), 0)); assertTrue(worker.offer(generation, byteArrayOf(2), 0))
            assertTrue(first.await(2, TimeUnit.SECONDS))
            var output: NativeDecoderWorker.Output? = null
            val deadline = System.nanoTime() + TimeUnit.SECONDS.toNanos(2)
            while (output == null && System.nanoTime() < deadline) { output = worker.poll(generation); Thread.yield() }
            assertNotNull(output); assertFalse(second.await(10, TimeUnit.MILLISECONDS))
            worker.release(output!!)
            assertTrue(second.await(2, TimeUnit.SECONDS))
        } finally { worker.close(); assertTrue(worker.awaitClosed(2000)) }
    }
    @Test fun closeDefersNativeFreeUntilDecodeReturns() {
        val entered = CountDownLatch(1); val release = CountDownLatch(1); val closes = AtomicInteger()
        val backend = object : DecoderBackend {
            override fun decode(packet: ByteArray?): ByteArray { entered.countDown(); check(release.await(2, TimeUnit.SECONDS)); return byteArrayOf(85, 70, 66, 49, 0, 0, 0, 0) }
            override fun flush() = Unit
            override fun close() { closes.incrementAndGet() }
        }
        val worker = NativeDecoderWorker({ backend }, 1, 48000)
        try {
            assertTrue(worker.offer(worker.currentGeneration(), byteArrayOf(1), 0))
            assertTrue(entered.await(2, TimeUnit.SECONDS))
            worker.close()
            assertFalse(worker.awaitClosed(10)); assertEquals(0, closes.get())
        } finally { release.countDown(); assertTrue(worker.awaitClosed(2000)) }
        assertEquals(1, closes.get())
    }
}
