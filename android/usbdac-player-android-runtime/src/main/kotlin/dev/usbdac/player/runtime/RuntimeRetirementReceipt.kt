package dev.usbdac.player.runtime

import dev.usbdac.player.PlaybackRetirementOutcome
import dev.usbdac.player.PlaybackRetirementSnapshot
import kotlinx.coroutines.flow.StateFlow

/** Release return is a local observation; aggregate status comes only from the shared registry. */
internal class RuntimeRetirementReceipt {
    private var releaseReturned = false
    private var releaseFailed = false
    private var configuredRequired = false
    private var configuredRetired = false
    private var snapshot: StateFlow<PlaybackRetirementSnapshot>? = null

    companion object {
        private val notifier = java.util.concurrent.Executors.newSingleThreadScheduledExecutor { task ->
            Thread(task, "usbdac-retirement-notifier").apply { isDaemon = true }
        }
        fun schedule(delayMs: Long, action: () -> Unit): Boolean = try {
            notifier.schedule(java.lang.Runnable { action() }, delayMs, java.util.concurrent.TimeUnit.MILLISECONDS); true
        } catch (_: java.util.concurrent.RejectedExecutionException) { false }
    }
    @Synchronized fun bind(source: StateFlow<PlaybackRetirementSnapshot>) { check(snapshot == null); snapshot = source }
    @Synchronized fun requireConfigured() { configuredRequired = true }
    @Synchronized fun configuredRetired() { configuredRetired = true }
    @Synchronized fun configuredDone(): Boolean = !configuredRequired || configuredRetired
    @Synchronized fun releaseReturned() { releaseReturned = true }
    @Synchronized fun releaseFailed() { releaseFailed = true }
    @Synchronized fun releaseCompleted(): Boolean = releaseReturned || releaseFailed
    @Synchronized fun outputDispositionMayBeChecked(): Boolean = releaseReturned && !releaseFailed
    @Synchronized fun terminalOutcome(): Int {
        if (releaseFailed || snapshot?.value?.outcome == PlaybackRetirementOutcome.FAILED) return PlaybackWireIds.FAILED
        return if (releaseReturned && configuredDone() && snapshot?.value?.outcome == PlaybackRetirementOutcome.SUCCEEDED) PlaybackWireIds.SUCCEEDED
            else PlaybackWireIds.UNRESOLVED
    }
}
