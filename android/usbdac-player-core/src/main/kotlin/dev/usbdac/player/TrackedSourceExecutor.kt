package dev.usbdac.player

import androidx.annotation.OptIn
import androidx.media3.common.util.UnstableApi
import androidx.media3.exoplayer.util.ReleasableExecutor
import java.util.concurrent.LinkedBlockingQueue
import java.util.concurrent.ArrayBlockingQueue
import java.util.concurrent.ThreadPoolExecutor
import java.util.concurrent.TimeUnit
import java.util.concurrent.atomic.AtomicBoolean

/** One actual Media3 Loader executor. Termination follows its queued ReleaseTask. */
@OptIn(UnstableApi::class)
internal class TrackedSourceExecutor(registry: PlaybackRetirementRegistry, tracker: StockSourceRetirement,
    private val attempt: StockAttemptRetirement? = null) : ReleasableExecutor {
    private val period = tracker.current().also { if (it == null) { if (attempt == null) tracker.unknown("stock loader lacks period association") } else it.loaderCreated() }
    private val ticket = registry.register("STOCK_LOADER")
    private val attemptTicket = attempt?.register()
    private val releasing = AtomicBoolean(false)
    private val executor = object : ThreadPoolExecutor(1, 1, 0, TimeUnit.MILLISECONDS,
        LinkedBlockingQueue(), { runnable -> Thread(runnable, "usbdac-stock-loader") }) {
        override fun terminated() {
            super.terminated()
            val stopped = this
            try { notifier.execute {
                try {
                    stopped.awaitTermination(Long.MAX_VALUE, TimeUnit.NANOSECONDS)
                    if (releasing.get()) { ticket.quiescent(); period?.loaderTerminated(); attemptTicket?.let { attempt?.completed(it) } }
                    else { ticket.unknown("loader terminated without release"); attempt?.unresolved(attemptTicket) }
                } catch (_: InterruptedException) { Thread.currentThread().interrupt(); ticket.unknown("loader termination wait interrupted"); attempt?.unresolved(attemptTicket) }
            } } catch (_: java.util.concurrent.RejectedExecutionException) { ticket.unknown("loader retirement notifier full"); attempt?.unresolved(attemptTicket) }
        }
    }
    override fun execute(command: Runnable) {
        try {
            executor.execute {
                try { command.run() }
                catch (failure: Throwable) { ticket.failed("loader task failed: ${failure.javaClass.simpleName}"); attempt?.unresolved(attemptTicket); throw failure }
            }
        } catch (failure: Throwable) {
            ticket.failed("loader task rejected: ${failure.javaClass.simpleName}")
            attempt?.unresolved(attemptTicket)
            throw failure
        }
    }
    override fun release() {
        if (releasing.compareAndSet(false, true)) { ticket.releaseRequested(); executor.shutdown() }
    }
    companion object {
        private val notifier = ThreadPoolExecutor(2, 2, 0, TimeUnit.MILLISECONDS, ArrayBlockingQueue(256),
            { task -> Thread(task, "usbdac-loader-retirement-notifier").apply { isDaemon = true } })
    }
}
