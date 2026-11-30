package dev.usbdac.formats.vgmstream

import java.util.concurrent.CompletableFuture
import java.util.concurrent.CancellationException
import java.util.concurrent.ExecutionException
import java.util.concurrent.Future

/** Wait outside the decoder worker: close itself must enqueue onto that worker. */
internal object VgmstreamLateRetirement {
    fun awaitCompletion(done: Future<*>) {
        var interrupted = false
        try {
            while (true) {
                try { done.get(); break }
                catch (_: InterruptedException) { interrupted = true }
                catch (failure: ExecutionException) {
                    val cause = failure.cause
                    if (cause is VgmstreamException && cause.code == "retirement_failed") throw cause
                    throw VgmstreamException("retirement_failed",cause)
                }
                catch (failure: CancellationException) { throw VgmstreamException("retirement_failed",failure) }
            }
        } finally { if (interrupted) Thread.currentThread().interrupt() }
    }
    fun <T> start(future: Future<T>, close: (T) -> Unit, shutdown: () -> Unit): CompletableFuture<Unit> {
        val retired = CompletableFuture<Unit>()
        Thread({
            var problem: Throwable? = null
            fun awaitPreparation(): T {
                var interrupted = false
                try {
                    while (true) {
                        try { return future.get() } catch (_: InterruptedException) { interrupted = true }
                    }
                } finally { if (interrupted) Thread.currentThread().interrupt() }
            }
            try {
                val late = awaitPreparation()
                close(late)
            } catch (failure: ExecutionException) {
                val cause = failure.cause
                if ((cause as? VgmstreamException)?.code == "retirement_failed") problem = cause
                // Other preparation failures are terminal only after cleanup.
            } catch (failure: Throwable) {
                problem = failure
            } finally {
                try { shutdown() } catch (failure: Throwable) {
                    if (problem == null) problem = failure else problem?.addSuppressed(failure)
                }
                val terminalProblem = problem
                if (terminalProblem == null) retired.complete(Unit) else retired.completeExceptionally(terminalProblem)
            }
        }, "usbdac-vgmstream-prepare-retirement").apply { isDaemon = true; start() }
        return retired
    }
}
