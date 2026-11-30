package dev.usbdac.player

import dev.usbdac.PlayerOwnedOutputSession
import dev.usbdac.PlayerTerminalBoundary
import dev.usbdac.PlayerVolumeBoundary
import dev.usbdac.RetainedPlayerLeg
import dev.usbdac.media3.OpenedOutput
import dev.usbdac.media3.PcmLayoutRequest
import dev.usbdac.StreamRequest
import dev.usbdac.OutputSelector
import dev.usbdac.SelectedOutput
import dev.usbdac.SelectedPcmLayout
import java.util.concurrent.CompletableFuture

internal enum class PlayerBoundaryResult { WAIT, RETAINED, UNAVAILABLE }

/** Playback-thread transition record; the hardware readback completes on the volume worker. */
internal class PlayerDacSessionOwner {
    data class Reading(val old: OpenedOutput, val boundary: PlayerTerminalBoundary,
        val successor: Any, val logical: LogicalDacVolumeSession.Snapshot,
        val future: CompletableFuture<PlayerVolumeBoundary>, val deadlineNs: Long, val attempt: Int = 0,
        val androidPolicyRevision: Long? = null)
    data class Retained(val old: OpenedOutput, val boundary: PlayerTerminalBoundary,
        val successor: Any, val owner: PlayerOwnedOutputSession, val leg: RetainedPlayerLeg,
        val volumeSequence: Long, val logical: LogicalDacVolumeSession.Snapshot, val refenceAttempts: Int = 0,
        val baseline: LogicalDacVolumeSession.Snapshot = logical)
    data class Retiring(val retained: Retained, val future: CompletableFuture<*>, val deadlineNs: Long, val finalizing: Boolean = false)
    data class ReopenContext(val session: dev.usbdac.DacSession, val successor: Any?, val revision: Long)
    data class Reopened(val selector: OutputSelector, val selected: SelectedOutput, val receipt: SelectedPcmLayout?,
        val readback: CompletableFuture<PlayerVolumeBoundary>)
    data class ReopenAttempt(val retained: ReopenContext, val request: StreamRequest, val layout: PcmLayoutRequest?,
        val future: CompletableFuture<Reopened>, val deadlineNs: Long,
        var intentApply: CompletableFuture<PlayerVolumeBoundary>? = null,
        var appliedIntent: LogicalDacVolumeSession.Snapshot? = null,
        val cleanup: CompletableFuture<dev.usbdac.PlayerOpenCleanup> = CompletableFuture())

    val token = Any()
    val retirementExecutor = java.util.concurrent.Executors.newSingleThreadExecutor { task ->
        Thread(task, "usbdac-player-rollover-retirement").apply { isDaemon = true }
    }
    val receiptScope = kotlinx.coroutines.CoroutineScope(kotlinx.coroutines.SupervisorJob() + kotlinx.coroutines.Dispatchers.IO)
    var reading: Reading? = null
    var refence: Reading? = null
    var retained: Retained? = null
    var retiring: Retiring? = null
    var reopen: ReopenContext? = null
    var activeOwner: PlayerOwnedOutputSession? = null
    var precommitted: OpenedOutput? = null
    var precommittedLayout: dev.usbdac.media3.LayoutOpenedOutput? = null
    var reopenAttempt: ReopenAttempt? = null
    var finalizeAfterRetirement = false
    var allowSuccessorRebind = false
    var disposed = false
    var stagedRetirementPending = false
    var failedClearRetiring = false
    var failedClearFinalRequested = false
    val pendingControls = mutableSetOf<CompletableFuture<PlayerDeviceControlResult>>()

    fun cancelReading() { reading?.future?.cancel(false); reading = null; refence?.future?.cancel(false); refence = null }
}
