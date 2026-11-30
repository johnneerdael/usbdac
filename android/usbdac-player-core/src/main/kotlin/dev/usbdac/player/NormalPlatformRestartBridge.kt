package dev.usbdac.player

import android.os.Handler
import android.os.Looper
import androidx.annotation.OptIn
import androidx.media3.common.util.UnstableApi
import androidx.media3.exoplayer.ExoPlayer
import androidx.media3.exoplayer.source.ShuffleOrder
import kotlinx.coroutines.CoroutineScope
import kotlinx.coroutines.Job
import kotlinx.coroutines.flow.StateFlow
import kotlinx.coroutines.launch
import kotlinx.coroutines.flow.collect

/** Narrow pre-output assessment. Any unproven condition preserves the original platform error. */
@OptIn(UnstableApi::class)
internal class NormalPlatformRestartBridge(
    private val player: ExoPlayer,
    private val applicationLooper: Looper,
    private val ledger: RestartIntentLedger,
    private val visits: PlatformDrmSelectedVisitTracker,
    private val selected: StateFlow<PlatformDrmSelectedVisit?>,
    private val coordinator: PlatformFallbackCoordinator,
    private val owner: NormalPlatformRestartOwner,
    private val provider: PlatformDrmSessionManagerProvider,
    private val factory: PlayerMediaSourceFactory,
    private val scope: CoroutineScope,
    private val permit: (NormalPlatformRestartOwner.Transaction, Boolean) -> Unit,
    private val unavailable: (String, Throwable) -> Unit = { _, _ -> },
) {
    private val playback = Handler(player.playbackLooper)
    private val application = Handler(applicationLooper)
    private class Assessment(val renderer: LayoutMediaCodecAudioRenderer, val failure: PlatformRendererFailureEvidence,
        val selected: PlatformDrmSelectedVisitTracker.Selected, val binding: PlatformDrmSelectedVisitTracker.StreamBinding,
        val predecessor: PlatformPredecessorWitness, val zero: PlatformDrmSelectedVisitTracker.ZeroOutputWitness?,
        val accepted: PlatformDrmSelectedVisitTracker.ExactAcceptedOutputWitness?, val frozen: FrozenFlacFrontier?,
        val source: StockAttemptRetirement, val revision: Long) {
        var transaction: NormalPlatformRestartOwner.Transaction? = null
        var selection: RestartTrackSelection? = null
        var sinkRetired = false
        var stopRequested = false
        var rebuildRequested = false
        var trackRestored: Boolean? = null
        @Volatile var restoration: RestartTrackRestoration? = null
        val jobs = mutableListOf<Job>()
    }
    private var active: Assessment? = null // playback looper only
    private fun checkPlayback() = check(Looper.myLooper() === player.playbackLooper)

    fun offer(renderer: LayoutMediaCodecAudioRenderer, failure: PlatformRendererFailureEvidence): Boolean {
        checkPlayback()
        if (active != null || failure.stream.normalPlatformRestart() || !failure.stream.platformProtectedItem ||
            failure.attempt.snapshot().preference != PlatformDrmAttemptReceipt.Preference.APPLIED) return false
        val current = visits.selected.value ?: return false
        val binding = failure.stream.visitBinding(failure.period) ?: return false
        if (!visits.matches(current.visitId, failure.period, current.revision, binding)) return false
        val zero = visits.captureZeroOutput(current.visitId)
        var frozen: FrozenFlacFrontier? = null
        var accepted: PlatformDrmSelectedVisitTracker.ExactAcceptedOutputWitness? = null
        if (zero != null) {
            if (!renderer.confirmsNoProtectedDirectOutput()) return false
        } else {
            frozen = renderer.freezeFlacAcceptedFrontier() ?: return false
            val frontier = frozen.frontier
            val physical = renderer.protectedAcceptance() ?: return false
            if (!physical.certain || physical.acceptedFrames != frontier.acceptedFrames || physical.sampleRate != frontier.sampleRate ||
                frozen.source !== failure.stream || frozen.period != failure.period || frozen.codecGeneration != failure.codecGeneration) return false
            val bytes = try { Math.multiplyExact(frontier.acceptedFrames, Math.multiplyExact(frontier.channels, frontier.bytesPerSample).toLong()) }
                catch (_: ArithmeticException) { return false }
            accepted = visits.captureExactAcceptedOutput(current.visitId, binding, bytes) ?: return false
        }
        val predecessor = renderer.noPlatformPredecessor?.invoke(failure) ?: return false
        val source = failure.stream.stockAttemptRetirement() ?: return false
        val pending = Assessment(renderer, failure, current, binding, predecessor, zero, accepted, frozen, source, ledger.revisionForPlayback())
        active = pending
        if (!application.post { assessOnApplication(pending) }) { active = null; return false }
        if (!playback.postDelayed({ if (active === pending && pending.transaction == null) reject(pending) }, 10_000)) { active = null; return false }
        return true
    }

    private fun assessOnApplication(pending: Assessment) {
        val assessment = try {
            val pair = selected.value
            val expected = PlatformDrmSelectedVisit(pending.selected.visitId, pending.selected.revision)
            val queue = if (pair == expected && ledger.currentRevision() == pending.revision) ledger.snapshot(player, pending.selected) else null
            val track = if (queue != null) RestartTrackSelection.capture(player.currentTracks, pending.failure.inputFormat, pair, expected) else null
            val finite = if (queue != null && pending.frozen != null) ledger.finiteSeekableWitness(player, pending.selected) else null
            Triple(queue, track, finite)
        } catch (_: RuntimeException) { Triple(null, null, null) }
        val (queue, track, finite) = assessment
        if (!playback.post {
            if (active !== pending) return@post
            if (queue == null || track == null || !stillSelected(pending) || ledger.revisionForPlayback() != queue.revision) { reject(pending); return@post }
            val direct = provider.direct ?: run { reject(pending); return@post }
            val items = queue.entries.map { (it as? RestartQueueEntry.Item)?.mediaItem ?: run { reject(pending); return@post } }
            val continuation = if (pending.frozen == null) PlatformFallbackContinuation.BeforeOutput(queue.startPositionMs) else {
                val frozen = pending.frozen
                val witness = finite ?: run { reject(pending); return@post }
                val sourceTime = try { Math.subtractExact(frozen.presentationTime.floorUs, frozen.streamOffsetUs) } catch (_: ArithmeticException) { reject(pending); return@post }
                val seek = pending.failure.stream.planRestartSeek(witness, sourceTime) ?: run { reject(pending); return@post }
                if (!seek.isCurrent() || seek.sourceAttempt !== pending.source) { reject(pending); return@post }
                PlatformFallbackContinuation.AfterOutput(seek.sourceSeekUs / 1000, sourceTime, frozen.frontier.firstUnacceptedFrame,
                    frozen.frontier.sampleRate, FlacContinuationEvidence(seek, frozen))
            }
            val snapshot = PlatformFallbackSnapshot(pending.selected.visitId, queue.revision, pending.failure.attempt, direct,
                items, queue.currentIndex, track, queue.tracks, queue.repeatMode, queue.shuffleEnabled, queue.shuffleOrder,
                queue.playWhenReady, queue.startPositionMs, true, continuation)
            val begin = coordinator.begin(snapshot, pending.failure.failure, provider, pending.selected.visitId, queue.revision,
                pending.frozen?.frontier?.acceptedFrames ?: 0, true, true, true,
                verifyRendererContinuation = { it.rendererEvidence is FlacContinuationEvidence && it.rendererEvidence.seek.isCurrent() })
            val plan = (begin as? PlatformFallbackCoordinator.Begin.WaitingForRetirement)?.plan ?: run { reject(pending); return@post }
            val bound = NormalPlatformRestartOwner.BoundFailure(pending.selected.visitId, pending.selected.revision,
                pending.failure.period, pending.binding, pending.failure.attempt, pending.failure.original)
            val transaction = owner.freeze(bound, queue, plan) { cancelRenderer(pending) } ?: run { reject(pending); return@post }
            pending.transaction = transaction; pending.selection = track
            if (!pending.renderer.requestPlatformRestartRetirement(transaction)) { cancelPending(pending, "output_retirement_unavailable"); return@post }
            if (!playback.postDelayed({ if (active === pending && !pending.stopRequested) cancelPending(pending, "output_retirement_deadline_exceeded") }, 30_000)) {
                cancelPending(pending, "output_retirement_deadline_unavailable"); return@post
            }
            observe(pending)
            tick(pending.renderer, pending.failure)
        }) unavailable("assessment_delivery_unavailable", pending.failure.original)
    }

    private fun stillSelected(pending: Assessment): Boolean =
        visits.matches(pending.selected.visitId, pending.failure.period, pending.selected.revision, pending.binding) &&
            outputStillValid(pending) && frozenResourceCurrent(pending) && pending.renderer.isPlatformPredecessorCurrent?.invoke(pending.predecessor) == true

    private fun frozenResourceCurrent(pending: Assessment): Boolean {
        val expected = pending.frozen?.sourceEvidence ?: return true
        val actual = pending.source.protectedFlacTiming() ?: return false
        return actual.table === expected.table && actual.sameResource(expected)
    }

    private fun outputStillValid(pending: Assessment): Boolean =
        pending.zero?.let(visits::zeroOutputStillValid) ?: pending.accepted?.let(visits::acceptedOutputStillValid) ?: false

    fun tick(renderer: LayoutMediaCodecAudioRenderer, failure: PlatformRendererFailureEvidence) {
        checkPlayback(); val pending = active ?: return
        if (pending.renderer !== renderer || pending.failure !== failure) return
        val transaction = pending.transaction ?: return
        if (!transaction.active.get() || ledger.revisionForPlayback() != transaction.queue.revision) { cancelPending(pending, "restart_cancelled"); return }
        if (pending.stopRequested) { progress(pending); return }
        if (!stillSelected(pending)) { cancelPending(pending, "selected_binding_changed"); return }
        when (renderer.advancePlatformRestartRetirement(transaction, transaction.queue.playWhenReady)) {
            PlatformRestartRetirement.Waiting -> Unit
            is PlatformRestartRetirement.Unavailable -> cancelPending(pending, "output_retirement_unavailable")
            PlatformRestartRetirement.Retired -> {
                pending.sinkRetired = true
                val fence = RestartRetirementFence { renderer.isPlatformPredecessorCurrent?.invoke(pending.predecessor) == true }
                pending.stopRequested = owner.requestStop(transaction, fence,
                    { ledger.currentRevision() == it.revision },
                    { permit(transaction, true); player.setForegroundMode(false); player.stop() }, { progress(pending) }, { cancelPending(pending, "stop_dispatch_unavailable") },
                    { permit(transaction, false); unavailable("stop_dispatch_unavailable", pending.failure.original) })
                if (!pending.stopRequested) cancelPending(pending, "stop_dispatch_unavailable")
                else if (!playback.postDelayed({ if (active === pending && !pending.rebuildRequested) cancelPending(pending, "retirement_deadline_exceeded") }, 30_000))
                    cancelPending(pending, "retirement_deadline_unavailable")
            }
        }
    }

    private fun observe(pending: Assessment) {
        pending.jobs += scope.launch { pending.source.snapshots.collect { playback.post { progress(pending) } } }
        pending.jobs += scope.launch { pending.failure.attempt.state.collect { playback.post { progress(pending) } } }
        pending.jobs += scope.launch { pending.renderer.resetEvidence.collect { playback.post { progress(pending) } } }
    }
    private fun progress(pending: Assessment) {
        checkPlayback(); if (active !== pending) return
        val tx = pending.transaction ?: return
        if (!tx.active.get()) { finish(pending); return }
        if (tx.phase != NormalPlatformRestartOwner.Phase.WAITING_RETIREMENT || pending.rebuildRequested) return
        if (pending.source.state() == StockAttemptRetirement.State.UNRESOLVED || pending.failure.attempt.snapshot().failed) {
            cancelPending(pending, "resource_retirement_unavailable"); return
        }
        if (pending.source.state() == StockAttemptRetirement.State.RETIRED && !frozenResourceCurrent(pending)) {
            cancelPending(pending, "source_continuation_unavailable"); return
        }
        val reset = pending.renderer.resetEvidence.value ?: return
        if (reset.failure === pending.failure && reset.renderer === pending.renderer && !reset.success) { cancelPending(pending, "decoder_retirement_failed"); return }
        if (pending.source.state() != StockAttemptRetirement.State.RETIRED || !pending.failure.attempt.snapshot().released ||
            reset.failure !== pending.failure || reset.renderer !== pending.renderer || !reset.success || !pending.sinkRetired ||
            !outputStillValid(pending)) return
        val evidence = RestartRetirementAggregate(pending.failure.attempt, pending.source.restartFence(),
            RestartRetirementFence { reset.failure === pending.failure && reset.renderer === pending.renderer && reset.success },
            RestartRetirementFence { pending.failure.attempt.snapshot().released }, RestartRetirementFence { pending.sinkRetired },
            RestartRetirementFence { pending.predecessor.failure === pending.failure }, RestartRetirementFence { outputStillValid(pending) })
        pending.rebuildRequested = owner.rebuild(tx, evidence, { ledger.currentRevision() == it.revision },
            { queue, _, plan, alias, fence -> restore(pending, queue, plan, alias, fence) }, { finishRestorationIfReady(pending) }, { cancelPending(pending, "restart_rebuild_unavailable") },
            { permit(tx, false); unavailable("restart_rebuild_unavailable", pending.failure.original) })
        if (!pending.rebuildRequested) cancelPending(pending, "restart_rebuild_unavailable")
    }

    private fun restore(pending: Assessment, queue: RestartQueueSnapshot, plan: PlatformFallbackPlan,
        alias: PlatformDrmSelectedVisitTracker.ResetAlias, fence: PlatformDrmSelectedVisitTracker.SelectionFence) {
        val tx = checkNotNull(pending.transaction); val selection = checkNotNull(pending.selection)
        val gate = RestartTrackGate(selection)
        val sources = factory.createRestartSources(queue, plan, alias, fence, gate)
        permit(tx, true)
        player.setMediaSources(sources, queue.currentIndex, plan.continuation.seekPositionMs)
        player.repeatMode = queue.repeatMode
        player.setShuffleOrder(ShuffleOrder.DefaultShuffleOrder(queue.shuffleOrder.toIntArray(), 0L))
        player.shuffleModeEnabled = queue.shuffleEnabled
        player.trackSelectionParameters = queue.tracks
        player.playWhenReady = queue.playWhenReady
        player.prepare()
        val restoration = RestartTrackRestoration(player, applicationLooper, selected, queue.tracks, selection, gate, scope) { success ->
            playback.post {
                if (active === pending) {
                    pending.trackRestored = success
                    if (!success) application.post { unavailable("track_restoration_unavailable", pending.failure.original) }
                    finishRestorationIfReady(pending)
                }
            }
        }
        pending.restoration = restoration
        restoration.start()
    }
    private fun finishRestorationIfReady(pending: Assessment) {
        if (active !== pending) return
        val tx = pending.transaction ?: return
        val success = pending.trackRestored ?: return
        if (tx.phase != NormalPlatformRestartOwner.Phase.WAITING_RESTORED) return
        if (!success || ledger.revisionForPlayback() != tx.queue.revision || !owner.restored(tx)) owner.cancel(tx)
        application.post { permit(tx, false) }
        finish(pending)
    }
    private fun cancelRenderer(pending: Assessment) {
        pending.transaction?.let { pending.renderer.cancelPlatformRestartRetirement(it) }
        pending.renderer.cancelPlatformRestart(pending.failure)
    }
    private fun cancelPending(pending: Assessment, reason: String) {
        if (active !== pending) return
        pending.transaction?.let { owner.cancel(it) } ?: cancelRenderer(pending)
        pending.transaction?.let { tx -> application.post { permit(tx, false); unavailable(reason, pending.failure.original) } } ?: application.post { unavailable(reason, pending.failure.original) }
        finish(pending)
    }
    fun invalidate() {
        checkPlayback(); val pending = active ?: return
        val tx = pending.transaction
        if (tx != null) owner.cancel(tx) else cancelRenderer(pending)
        tx?.let { application.post { permit(it, false) } }; finish(pending)
    }
    private fun reject(pending: Assessment) { if (active !== pending) return; cancelRenderer(pending); finish(pending) }
    private fun finish(pending: Assessment) {
        pending.jobs.forEach { it.cancel() }; pending.jobs.clear()
        pending.restoration?.let { restoration -> application.post { restoration.cancel() } }
        pending.restoration = null
        if (active === pending) active = null
    }
}
