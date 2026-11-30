package dev.usbdac.formats.archive

import java.util.concurrent.CountDownLatch
import java.util.concurrent.ArrayBlockingQueue
import java.util.concurrent.LinkedBlockingQueue
import java.util.concurrent.ThreadPoolExecutor
import java.util.concurrent.TimeUnit
import java.util.concurrent.atomic.AtomicBoolean

/** One per archive composition. Unresolved host work prevents another resolver task. */
internal class ResolverGate : AutoCloseable {
    sealed interface Outcome {
        data class Resolved(val value: WavPackCompanionResult) : Outcome
        data object Cancelled : Outcome
        data object TimedOut : Outcome
        data object Busy : Outcome
        data object Failed : Outcome
    }
    private val executor = object : ThreadPoolExecutor(1, 1, 0, TimeUnit.MILLISECONDS, LinkedBlockingQueue(),
        { work -> Thread(work, "usbdac-wv-resolver").apply { isDaemon = true } }) {
        override fun terminated() {
            super.terminated()
            // The shared notifier only waits after the executor's actual termination hook.
            val terminatedExecutor = this
            try {
                retirementNotifier.execute {
                    try { terminatedExecutor.awaitTermination(Long.MAX_VALUE, TimeUnit.NANOSECONDS) }
                    catch (_: InterruptedException) { Thread.currentThread().interrupt(); retirementFailed.set(true) }
                    notifyIfRetired()
                }
            } catch (_: java.util.concurrent.RejectedExecutionException) { retirementFailed.set(true) }
        }
    }
    private val occupied = AtomicBoolean(false)
    private val closed = AtomicBoolean(false)
    private val retirementFailed = AtomicBoolean(false)
    private val retirementLock = Any()
    private val retirementListeners = mutableListOf<(Boolean) -> Unit>()
    private var notified = false
    private fun notifyIfRetired() {
        val listeners = synchronized(retirementLock) {
            if (notified || !closed.get() || occupied.get() || !executor.isTerminated) return
            notified = true; retirementListeners.toList().also { retirementListeners.clear() }
        }
        listeners.forEach { listener -> runCatching { listener(!retirementFailed.get()) } }
    }
    fun onRetired(listener: (Boolean) -> Unit) {
        val immediate = synchronized(retirementLock) { if (notified) true else { retirementListeners.add(listener); false } }
        if (immediate) listener(!retirementFailed.get()) else notifyIfRetired()
    }

    fun await(resolver: WavPackCompanionResolver, request: WavPackCompanionRequest,
        cancelled: () -> Boolean, nowMillis: () -> Long, deadlineMillis: Long): Outcome {
        if (closed.get() || !occupied.compareAndSet(false, true)) return Outcome.Busy
        val lock = Any(); val ready = CountDownLatch(1)
        var active = true; var abandoned = false; var returned = false; var completed = false; var waiterDone = false
        var cancelDone = true; var attemptRetired = false
        var result: WavPackCompanionResult? = null; var failed = false; var handle: WavPackResolution? = null
        fun retireIfDone() {
            if (!attemptRetired && returned && completed && cancelDone && waiterDone) { attemptRetired = true; occupied.set(false); if (closed.get()) { executor.shutdown(); notifyIfRetired() } }
        }
        try {
            executor.execute {
                try {
                    val resolution = resolver.resolve(request) { value ->
                        synchronized(lock) {
                            if (!completed) { completed = true; if (active) result = value; ready.countDown() }
                            retireIfDone()
                        }
                    }
                    val cancelLate = synchronized(lock) {
                        handle = resolution; returned = true
                        if (abandoned) cancelDone = false
                        retireIfDone(); abandoned
                    }
                    if (cancelLate) {
                        runCatching { resolution.cancel() }.onFailure { retirementFailed.set(true) }
                        synchronized(lock) { cancelDone = true; retireIfDone() }
                    }
                } catch (_: Throwable) {
                    retirementFailed.set(true)
                    synchronized(lock) { returned = true; completed = true; failed = true; ready.countDown(); retireIfDone() }
                }
            }
        } catch (_: java.util.concurrent.RejectedExecutionException) { occupied.set(false); notifyIfRetired(); return Outcome.Busy }
        var outcome: Outcome? = null
        var interrupted = false
        try {
            while (outcome == null) {
                val now = nowMillis()
                outcome = when {
                    cancelled() || closed.get() -> Outcome.Cancelled
                    now >= deadlineMillis -> Outcome.TimedOut
                    ready.await(minOf(25L, deadlineMillis - now), TimeUnit.MILLISECONDS) -> synchronized(lock) {
                        if (failed) Outcome.Failed else result?.let { Outcome.Resolved(it) }
                    }
                    else -> null
                }
            }
        } catch (_: InterruptedException) { interrupted = true; outcome = Outcome.Cancelled }
        val cancellation = synchronized(lock) {
            active = false; abandoned = outcome !is Outcome.Resolved; waiterDone = true
            val value = if (abandoned && handle != null) { cancelDone = false; handle } else null
            retireIfDone(); value
        }
        if (cancellation != null) runCatching { executor.execute {
            runCatching { cancellation.cancel() }.onFailure { retirementFailed.set(true) }
            synchronized(lock) { cancelDone = true; retireIfDone() }
        } }
        if (closed.get()) executor.shutdown()
        if (interrupted) Thread.currentThread().interrupt()
        return checkNotNull(outcome)
    }

    override fun close() {
        if (!closed.compareAndSet(false, true)) return
        if (!occupied.get()) executor.shutdown()
        notifyIfRetired()
    }
    companion object {
        private val retirementNotifier = ThreadPoolExecutor(1, 1, 0, TimeUnit.MILLISECONDS, ArrayBlockingQueue(256),
            { work -> Thread(work, "usbdac-resolver-retirement-notifier").apply { isDaemon = true } })
    }
}
