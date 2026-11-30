package dev.usbdac.formats.archive

import androidx.annotation.OptIn
import androidx.media3.common.util.UnstableApi
import dev.usbdac.sourceio.LocalResourceReceipt
import java.util.concurrent.CountDownLatch
import java.util.concurrent.TimeUnit
import java.util.concurrent.atomic.AtomicInteger
import java.util.concurrent.atomic.AtomicReference
import org.junit.Assert.*
import org.junit.Test

@OptIn(UnstableApi::class)
class ResolverGateTest {
    private fun request() = WavPackCompanionRequest("source", LocalResourceReceipt("owner", 3, 100, "stable_handle_mutation_checked_seconds"), "attempt")
    private fun now() = System.nanoTime() / 1_000_000
    @Test fun synchronousResultRetiresWithoutASecondAttemptOrOutput() {
        val gate = ResolverGate()
        val resolver = object : WavPackCompanionResolver {
            override fun resolve(request: WavPackCompanionRequest, completion: (WavPackCompanionResult) -> Unit): WavPackResolution {
                completion(WavPackCompanionResult.Absent); return WavPackResolution { }
            }
        }
        assertTrue(gate.await(resolver, request(), { false }, ::now, now() + 2000) is ResolverGate.Outcome.Resolved)
        gate.close()
    }
    @Test fun stalledResolverTimesOutAndStaleWorkKeepsGateBusyUntilItReturns() {
        val entered = CountDownLatch(1); val release = CountDownLatch(1); val finished = CountDownLatch(1); val cancellations = AtomicInteger()
        val resolver = object : WavPackCompanionResolver {
            override fun resolve(request: WavPackCompanionRequest, completion: (WavPackCompanionResult) -> Unit): WavPackResolution {
                entered.countDown(); release.await(); completion(WavPackCompanionResult.Absent); return WavPackResolution { cancellations.incrementAndGet(); finished.countDown() }
            }
        }
        val gate = ResolverGate()
        try {
            assertEquals(ResolverGate.Outcome.TimedOut, gate.await(resolver, request(), { false }, ::now, now() + 100))
            assertTrue(entered.await(1, TimeUnit.SECONDS))
            assertEquals(ResolverGate.Outcome.Busy, gate.await(resolver, request(), { false }, ::now, now() + 100))
        } finally { release.countDown(); assertTrue(finished.await(1, TimeUnit.SECONDS)); assertEquals(1, cancellations.get()); gate.close() }
    }
    @Test fun interruptedWaitingLoaderCancelsReturnedHandleExactlyOnceAndQuarantinesWork() {
        val started = CountDownLatch(1); val cancelled = CountDownLatch(1); val calls = AtomicInteger()
        val callback = AtomicReference<((WavPackCompanionResult) -> Unit)?>()
        val resolver = object : WavPackCompanionResolver {
            override fun resolve(request: WavPackCompanionRequest, completion: (WavPackCompanionResult) -> Unit): WavPackResolution {
                callback.set(completion); started.countDown(); return WavPackResolution { calls.incrementAndGet(); cancelled.countDown() }
            }
        }
        val gate = ResolverGate(); val result = AtomicReference<ResolverGate.Outcome>(); val interruptRestored = AtomicReference(false)
        val loader = Thread {
            result.set(gate.await(resolver, request(), { false }, ::now, now() + 5000))
            interruptRestored.set(Thread.currentThread().isInterrupted)
        }
        loader.start(); assertTrue(started.await(1, TimeUnit.SECONDS)); loader.interrupt(); loader.join(1000)
        assertFalse(loader.isAlive); assertEquals(ResolverGate.Outcome.Cancelled, result.get()); assertTrue(interruptRestored.get())
        assertTrue(cancelled.await(1, TimeUnit.SECONDS)); assertEquals(1, calls.get())
        assertEquals(ResolverGate.Outcome.Busy, gate.await(resolver, request(), { false }, ::now, now() + 100))
        callback.get()!!.invoke(WavPackCompanionResult.Absent); gate.close()
    }
    @Test fun synchronousSuccessBeforeHandleReturnDoesNotCancelAndStaysQuarantined() {
        val callbackSent = CountDownLatch(1); val release = CountDownLatch(1); val returned = CountDownLatch(1); val cancellations = AtomicInteger()
        val resolver = object : WavPackCompanionResolver {
            override fun resolve(request: WavPackCompanionRequest, completion: (WavPackCompanionResult) -> Unit): WavPackResolution {
                completion(WavPackCompanionResult.Absent); callbackSent.countDown(); release.await(); returned.countDown()
                return WavPackResolution { cancellations.incrementAndGet() }
            }
        }
        val gate = ResolverGate()
        try {
            assertTrue(gate.await(resolver, request(), { false }, ::now, now() + 2000) is ResolverGate.Outcome.Resolved)
            assertTrue(callbackSent.await(1, TimeUnit.SECONDS))
            assertEquals(ResolverGate.Outcome.Busy, gate.await(resolver, request(), { false }, ::now, now() + 100))
        } finally { release.countDown(); assertTrue(returned.await(1, TimeUnit.SECONDS)); gate.close() }
        assertEquals(0, cancellations.get())
    }
}
