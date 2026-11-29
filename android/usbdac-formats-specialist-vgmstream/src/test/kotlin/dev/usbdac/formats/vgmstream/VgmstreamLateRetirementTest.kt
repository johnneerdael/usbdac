package dev.usbdac.formats.vgmstream

import org.junit.Assert.*
import org.junit.Test
import java.util.concurrent.Executors
import java.util.concurrent.TimeUnit
import java.util.concurrent.CompletableFuture
import java.util.concurrent.ExecutionException
import java.util.concurrent.atomic.AtomicBoolean
import java.util.concurrent.atomic.AtomicReference

class VgmstreamLateRetirementTest {
    @Test fun lateCloseCanReturnToTheSameWorkerWithoutDeadlock() {
        val worker=Executors.newSingleThreadExecutor()
        val prepared=worker.submit<String> { "prepared" }
        val retired=VgmstreamLateRetirement.start(prepared, { value ->
            assertEquals("prepared",value)
            assertEquals("closed",worker.submit<String> { "closed" }.get(2,TimeUnit.SECONDS))
        }, { worker.shutdown() })
        retired.get(3,TimeUnit.SECONDS);assertTrue(worker.isShutdown)
    }
    @Test fun actualTerminalFailureCompletesWithoutFalseSuccess() {
        val preparation = CompletableFuture<String>()
        val shutdown = AtomicBoolean()
        val retired = VgmstreamLateRetirement.start(preparation, {}, { shutdown.set(true) })
        assertFalse(retired.isDone)
        preparation.completeExceptionally(VgmstreamException("retirement_failed"))
        val failure = assertThrows(ExecutionException::class.java) { retired.get(3,TimeUnit.SECONDS) }
        assertEquals("retirement_failed",(failure.cause as VgmstreamException).code)
        assertTrue(shutdown.get())
    }
    @Test fun interruptedBorrowedWaitStillObservesTheActualTerminalFailure() {
        val completion = CompletableFuture<Unit>()
        val entered = java.util.concurrent.CountDownLatch(1)
        val result = AtomicReference<String>()
        val restored = AtomicBoolean()
        val thread = Thread {
            entered.countDown()
            try { VgmstreamLateRetirement.awaitCompletion(completion); result.set("success") }
            catch (failure: VgmstreamException) { result.set(failure.code) }
            finally { restored.set(Thread.currentThread().isInterrupted) }
        }
        thread.start(); assertTrue(entered.await(2,TimeUnit.SECONDS)); thread.interrupt()
        assertFalse(completion.isDone)
        completion.completeExceptionally(VgmstreamException("retirement_failed"))
        thread.join(2000); assertFalse(thread.isAlive)
        assertEquals("retirement_failed",result.get()); assertTrue(restored.get())
    }
}
