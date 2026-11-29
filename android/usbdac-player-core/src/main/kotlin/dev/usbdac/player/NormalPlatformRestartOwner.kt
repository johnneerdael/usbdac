package dev.usbdac.player

import android.os.Handler
import android.os.Looper
import androidx.annotation.OptIn
import androidx.media3.common.MediaItem
import androidx.media3.common.C
import androidx.media3.common.TrackSelectionParameters
import androidx.media3.common.util.UnstableApi
import androidx.media3.exoplayer.source.MediaSource
import java.util.Collections
import java.util.concurrent.atomic.AtomicBoolean

/** Immutable caller intent; entries keep their original source and independent routing policy. */
@OptIn(UnstableApi::class)
internal sealed interface RestartQueueEntry {
    data class Item(val rowId: Long, val mediaItem: MediaItem, val originalFactory: Any) : RestartQueueEntry
    /** Ordinary playback remains available; recreation is not inferred from this object. */
    data class OpaqueSource(val rowId: Long, val source: MediaSource) : RestartQueueEntry
}
@OptIn(UnstableApi::class)
internal class RestartQueueSnapshot(
    val revision: Long,
    entries: List<RestartQueueEntry>,
    val currentIndex: Int,
    val startPositionMs: Long,
    val playWhenReady: Boolean,
    val repeatMode: Int,
    val shuffleEnabled: Boolean,
    shuffleOrder: List<Int>,
    val tracks: TrackSelectionParameters,
) {
    val entries = Collections.unmodifiableList(entries.toList())
    val shuffleOrder = Collections.unmodifiableList(shuffleOrder.toList())
    init {
        require(revision > 0 && currentIndex in this.entries.indices && startPositionMs >= 0 && repeatMode in 0..2)
        require(this.shuffleOrder.size == this.entries.size && this.shuffleOrder.toSet() == this.entries.indices.toSet())
    }
}

/** Only the application owner mutates intent; every caller mutation invalidates pending work. */
@OptIn(UnstableApi::class)
internal class RestartIntentLedger(private val applicationLooper: Looper) {
    private var revision = 1L
    private val publishedRevision = java.util.concurrent.atomic.AtomicLong(1L)
    private var snapshot: RestartQueueSnapshot? = null
    private var nextRow = 1L
    private val entries = ArrayList<RestartQueueEntry>()
    private var requestedPosition: Pair<Int, Long>? = null
    private var requestedDefaultStart = false
    private fun checkThread() = check(Looper.myLooper() === applicationLooper)
    fun invalidate(): Long { checkThread(); check(revision < Long.MAX_VALUE); snapshot = null; revision++; publishedRevision.set(revision); return revision }
    fun install(value: RestartQueueSnapshot): Boolean {
        checkThread(); if (value.revision != revision) return false; snapshot = value; return true
    }
    fun current(): RestartQueueSnapshot? { checkThread(); return snapshot }
    fun currentRevision(): Long { checkThread(); return revision }
    fun revisionForPlayback(): Long = publishedRevision.get()
    private fun row(): Long { check(nextRow < Long.MAX_VALUE); return nextRow++ }
    fun replaceAll(items: List<MediaItem>, factory: Any) {
        checkThread(); invalidate(); requestedPosition = null; requestedDefaultStart = false; entries.clear(); entries.addAll(items.map { RestartQueueEntry.Item(row(), it, factory) })
    }
    fun insert(index: Int, items: List<MediaItem>, factory: Any) {
        checkThread(); invalidate(); clearPosition(); if (index !in 0..entries.size) { entries.clear(); return }; entries.addAll(index, items.map { RestartQueueEntry.Item(row(), it, factory) })
    }
    fun remove(from: Int, to: Int) { checkThread(); invalidate(); clearPosition(); if (from >= entries.size) return; if (from < 0 || to < from) { entries.clear(); return }; entries.subList(from, to.coerceAtMost(entries.size)).clear() }
    fun move(from: Int, to: Int, destination: Int) {
        checkThread(); invalidate(); clearPosition(); if (from >= entries.size) return; if (from < 0 || to < from || destination < 0) { entries.clear(); return }; val end = to.coerceAtMost(entries.size); val moved = entries.subList(from, end).toList(); entries.subList(from, end).clear(); entries.addAll(destination.coerceIn(0, entries.size), moved)
    }
    fun replace(from: Int, to: Int, items: List<MediaItem>, factory: Any) {
        checkThread(); invalidate(); clearPosition(); if (from > entries.size) return; if (from < 0 || to < from) { entries.clear(); return }; entries.subList(from, to.coerceAtMost(entries.size)).clear(); entries.addAll(from, items.map { RestartQueueEntry.Item(row(), it, factory) })
    }
    fun recordOpaque(source: MediaSource) { checkThread(); invalidate(); clearPosition(); entries.clear(); entries.add(RestartQueueEntry.OpaqueSource(row(), source)) }
    fun recordPosition(index: Int, positionMs: Long) { checkThread(); requestedDefaultStart = false; requestedPosition = (index to positionMs).takeIf { index in entries.indices && positionMs >= 0 } }
    fun recordDefaultStart() { checkThread(); requestedPosition = null; requestedDefaultStart = true }
    fun clearPosition() { checkThread(); requestedPosition = null; requestedDefaultStart = false }
    fun requestedPosition(): Pair<Int, Long>? { checkThread(); return requestedPosition }
    fun queue(): List<RestartQueueEntry> { checkThread(); return entries.toList() }
    fun verifyCount(count: Int) { checkThread(); if (count != entries.size) { invalidate(); clearPosition(); entries.clear() } }
    /** Capture only from the application looper with the exact current shuffle permutation. */
    fun snapshot(player: androidx.media3.exoplayer.ExoPlayer, selected: PlatformDrmSelectedVisitTracker.Selected): RestartQueueSnapshot? {
        checkThread()
        val timeline = player.currentTimeline
        val periodIndex = timeline.getIndexOfPeriod(selected.period.periodUid)
        if (periodIndex == C.INDEX_UNSET || timeline.getPeriod(periodIndex, androidx.media3.common.Timeline.Period(), true).windowIndex != player.currentMediaItemIndex) return null
        val start = requestedPosition ?: if (requestedDefaultStart && player.currentMediaItemIndex in 0 until timeline.windowCount) {
            val window = timeline.getWindow(player.currentMediaItemIndex, androidx.media3.common.Timeline.Window())
            if (window.isDynamic || window.isLive || window.durationUs == C.TIME_UNSET || window.defaultPositionMs == C.TIME_UNSET || window.defaultPositionMs < 0) return null
            player.currentMediaItemIndex to window.defaultPositionMs
        } else return null
        if (entries.size != player.mediaItemCount || start.first != player.currentMediaItemIndex || start.first !in entries.indices) return null
        val order = player.shuffleOrder
        if (order.length != entries.size) return null
        val permutation = ArrayList<Int>(entries.size)
        var index = order.firstIndex
        while (index != C.INDEX_UNSET && permutation.size < entries.size) {
            if (index !in entries.indices || index in permutation) return null
            permutation.add(index); index = order.getNextIndex(index)
        }
        if (index != C.INDEX_UNSET || permutation.size != entries.size) return null
        return RestartQueueSnapshot(revision, entries, start.first, start.second, player.playWhenReady,
            player.repeatMode, player.shuffleModeEnabled, permutation, player.trackSelectionParameters).also { snapshot = it }
    }
    fun finiteSeekableWitness(player: androidx.media3.exoplayer.ExoPlayer,
        selected: PlatformDrmSelectedVisitTracker.Selected): RestartFiniteSeekableWitness? {
        checkThread()
        val timeline = player.currentTimeline
        val periodIndex = timeline.getIndexOfPeriod(selected.period.periodUid)
        if (periodIndex == C.INDEX_UNSET) return null
        val period = timeline.getPeriod(periodIndex, androidx.media3.common.Timeline.Period(), true)
        if (period.windowIndex != player.currentMediaItemIndex || period.windowIndex !in 0 until timeline.windowCount) return null
        val window = timeline.getWindow(period.windowIndex, androidx.media3.common.Timeline.Window())
        if (window.isLive || window.isDynamic || !window.isSeekable || window.durationUs <= 0 ||
            window.durationUs == C.TIME_UNSET || window.firstPeriodIndex != periodIndex || window.lastPeriodIndex != periodIndex || period.positionInWindowUs != 0L) return null
        return RestartFiniteSeekableWitness(selected.visitId, selected.revision, selected.period, window.durationUs)
    }
}

/** A real resource owner supplies this fence; false or unknown never advances a reset. */
internal fun interface RestartRetirementFence { fun isRetired(): Boolean }
/** All fences are captured from the owners of the same stopped attempt. */
internal class RestartRetirementAggregate(
    val attempt: Any,
    val source: RestartRetirementFence,
    val decoder: RestartRetirementFence,
    val drm: RestartRetirementFence,
    val output: RestartRetirementFence,
    val predecessor: RestartRetirementFence,
    val acceptedInterval: RestartRetirementFence,
) {
    fun retiredFor(expected: Any): Boolean = attempt === expected && source.isRetired() && decoder.isRetired() &&
        drm.isRetired() && output.isRetired() && predecessor.isRetired() && acceptedInterval.isRetired()
}

/** Playback-thread single-attempt coordinator. No callback is itself a retirement receipt. */
@OptIn(UnstableApi::class)
internal class NormalPlatformRestartOwner(
    private val playbackLooper: Looper,
    private val applicationLooper: Looper,
    private val visits: PlatformDrmSelectedVisitTracker,
    private val coordinator: PlatformFallbackCoordinator,
) {
    internal data class BoundFailure(
        val visitId: Long,
        val selectedRevision: Long,
        val outerPeriod: MediaSource.MediaPeriodId,
        val stream: PlatformDrmSelectedVisitTracker.StreamBinding,
        val attempt: Any,
        val originalFailure: Throwable,
    )
    internal enum class Phase { FROZEN, STOP_REQUESTED, WAITING_RETIREMENT, REBUILD_DISPATCHED, WAITING_RESTORED, CANCELLED }
    internal class Transaction internal constructor(
        val failure: BoundFailure,
        val queue: RestartQueueSnapshot,
        val plan: PlatformFallbackPlan,
        val alias: PlatformDrmSelectedVisitTracker.ResetAlias,
        internal val cancelFailure: () -> Unit,
        internal val active: AtomicBoolean = AtomicBoolean(true),
        internal var phase: Phase = Phase.FROZEN,
    ) { @Volatile var failureCause: Throwable? = null }
    private var pending: Transaction? = null
    private fun checkThread() = check(Looper.myLooper() === playbackLooper)
    private fun reapCancelled() { pending?.takeUnless { it.active.get() }?.let(::cancel) }

    /** Only a selected current-playing binding can reserve the one attempt. */
    fun freeze(failure: BoundFailure, queue: RestartQueueSnapshot, plan: PlatformFallbackPlan, cancelFailure: () -> Unit): Transaction? {
        checkThread()
        reapCancelled()
        val itemEntries = queue.entries.map { it as? RestartQueueEntry.Item ?: run { if (pending == null && coordinator.owns(plan)) coordinator.cancel(plan); return null } }
        if (pending != null || !coordinator.owns(plan) || failure.visitId != plan.snapshot.visitId || queue.revision != plan.snapshot.intentGeneration ||
            failure.attempt !== plan.snapshot.directAttempt || queue.currentIndex != plan.snapshot.itemIndex ||
            queue.startPositionMs != plan.snapshot.originalStartPositionMs || queue.playWhenReady != plan.snapshot.playWhenReady ||
            queue.repeatMode != plan.snapshot.repeatMode || queue.shuffleEnabled != plan.snapshot.shuffleEnabled ||
            queue.shuffleOrder != plan.snapshot.shuffleOrder || queue.tracks != plan.snapshot.trackSelectionParameters ||
            itemEntries.size != plan.snapshot.mediaItems.size || itemEntries.indices.any { itemEntries[it].mediaItem !== plan.snapshot.mediaItems[it] } ||
            !visits.matches(failure.visitId, failure.outerPeriod, failure.selectedRevision, failure.stream)) {
            if (pending == null && coordinator.owns(plan)) coordinator.cancel(plan)
            return null
        }
        val alias = visits.prepareResetAlias(plan) ?: run { coordinator.cancel(plan); return null }
        return Transaction(failure, queue, plan, alias, cancelFailure).also { pending = it }
    }

    /** The supplied predecessor fence must be actual settled presentation evidence. */
    fun requestStop(transaction: Transaction, predecessor: RestartRetirementFence,
        stillCurrent: (RestartQueueSnapshot) -> Boolean, stop: () -> Unit, onDelivered: () -> Unit = {}, onFailed: () -> Unit = {},
        onAckPostFailure: () -> Unit = {}): Boolean {
        checkThread()
        if (pending !== transaction || transaction.phase != Phase.FROZEN || !transaction.active.get() || !predecessor.isRetired()) return false
        transaction.phase = Phase.STOP_REQUESTED
        if (!Handler(applicationLooper).post {
            val delivered = try {
                if (transaction.active.get() && stillCurrent(transaction.queue)) { stop(); true } else false
            } catch (error: Exception) { transaction.failureCause = error; false }
            if (!Handler(playbackLooper).post {
                if (pending === transaction) {
                    if (delivered) { if (stopDelivered(transaction)) onDelivered() } else { cancel(transaction); onFailed() }
                }
            }) { transaction.active.set(false); onAckPostFailure() }
        }) { cancel(transaction); return false }
        return true
    }

    /** Called on playback only after the stop command was actually delivered. */
    fun stopDelivered(transaction: Transaction): Boolean {
        checkThread(); if (pending !== transaction || !transaction.active.get() || transaction.phase != Phase.STOP_REQUESTED) return false
        transaction.phase = Phase.WAITING_RETIREMENT; return true
    }

    /** Rebuild exactly the failed row as stock; all other entries retain their original route. */
    fun rebuild(transaction: Transaction, retirement: RestartRetirementAggregate, stillCurrent: (RestartQueueSnapshot) -> Boolean,
        apply: (RestartQueueSnapshot, Int, PlatformFallbackPlan, PlatformDrmSelectedVisitTracker.ResetAlias, PlatformDrmSelectedVisitTracker.SelectionFence) -> Unit,
        onDelivered: () -> Unit = {}, onFailed: () -> Unit = {}, onAckPostFailure: () -> Unit = {}): Boolean {
        checkThread()
        if (pending !== transaction || !transaction.active.get() || transaction.phase != Phase.WAITING_RETIREMENT || !retirement.retiredFor(transaction.failure.attempt)) return false
        val resetFence = visits.invalidateForReset(transaction.alias) ?: run { cancel(transaction); return false }
        transaction.phase = Phase.REBUILD_DISPATCHED
        if (!Handler(applicationLooper).post {
            val delivered = try {
                if (transaction.active.get() && stillCurrent(transaction.queue)) { apply(transaction.queue, transaction.queue.currentIndex, transaction.plan, transaction.alias, resetFence); true } else false
            } catch (error: Exception) { transaction.failureCause = error; false }
            if (!Handler(playbackLooper).post {
                if (pending === transaction) {
                    if (delivered) { if (rebuildDelivered(transaction)) onDelivered() } else { cancel(transaction); onFailed() }
                }
            }) { transaction.active.set(false); onAckPostFailure() }
        }) { cancel(transaction); return false }
        return true
    }
    fun restored(transaction: Transaction): Boolean {
        checkThread(); if (pending !== transaction || !transaction.active.get() || transaction.phase != Phase.WAITING_RESTORED) return false
        if (!coordinator.finishRestored(transaction.plan)) return false
        transaction.active.set(false); pending = null; return true
    }
    fun rebuildDelivered(transaction: Transaction): Boolean {
        checkThread(); if (pending !== transaction || !transaction.active.get() || transaction.phase != Phase.REBUILD_DISPATCHED) return false
        transaction.phase = Phase.WAITING_RESTORED; return true
    }
    fun cancel(transaction: Transaction) {
        checkThread(); if (pending === transaction) {
            transaction.active.set(false); transaction.phase = Phase.CANCELLED; visits.cancelResetAlias(transaction.alias); coordinator.cancel(transaction.plan); pending = null
            try { transaction.cancelFailure() } catch (error: Exception) { transaction.failureCause = error }
        }
    }
    fun invalidateIntent() { checkThread(); pending?.let(::cancel) }
}
