package dev.usbdac.player

import androidx.annotation.OptIn
import androidx.media3.common.C
import androidx.media3.common.Player
import androidx.media3.common.Timeline
import androidx.media3.common.util.UnstableApi
import androidx.media3.exoplayer.source.MediaSource
import dev.usbdac.media3.NativePresentedTerminal
import java.util.concurrent.atomic.AtomicLong
import java.util.concurrent.atomic.AtomicReference

@OptIn(UnstableApi::class)
internal class NativeTerminalPositionTracker : dev.usbdac.media3.NativeSeekIntentScope {
    val intent = AtomicLong()
    private val terminal = AtomicReference<NativePresentedTerminal?>(null)
    private val selected = AtomicReference<MediaSource.MediaPeriodId?>(null)
    private data class Bound(val identity: dev.usbdac.media3.NativePcmOccurrence, val outer: MediaSource.MediaPeriodId, val revision: Long, val naturalFence: Long, val noOpAlias: Boolean = false, val stillCurrent: () -> Boolean)
    private val bound = AtomicReference<Bound?>(null)
    private val armed = linkedMapOf<Long, dev.usbdac.media3.NativeSeekIntent>()
    private val claimed = mutableSetOf<Long>()
    private var sourceFence = 0L
    @Synchronized fun invalidate(expectReset: Boolean = true, sourceChange: Boolean = false): Long {
        val next = intent.updateAndGet { check(it < Long.MAX_VALUE) { "Position intent exhausted" }; it + 1 }
        if (sourceChange) sourceFence = next
        if (!expectReset) { armed.clear(); claimed.clear() }
        terminal.set(null)
        return next
    }
    @Synchronized fun bind(identity: dev.usbdac.media3.NativePcmOccurrence, outer: MediaSource.MediaPeriodId, revision: Long, stillCurrent: () -> Boolean = { true }) {
        val current = bound.get()
        if (current != null && current.identity == identity && current.outer == outer && current.revision == revision) return
        bound.set(Bound(identity, outer, revision, if (sourceFence == intent.get()) sourceFence else -1, stillCurrent = stillCurrent))
    }
    @Synchronized fun unbind() { bound.set(null); clear() }
    fun prepareIntent(fence: Long, targetUs: Long): dev.usbdac.media3.NativeSeekIntent? {
        val current = bound.get() ?: return null
        if (selected.get() != current.outer || current.outer.isAd || fence != intent.get() || targetUs < 0) return null
        return dev.usbdac.media3.NativeSeekIntent(fence, current.outer, current.identity, targetUs, current.revision)
    }
    @Synchronized fun arm(tag: dev.usbdac.media3.NativeSeekIntent) {
        val current = bound.get() ?: return
        if (armed.size + claimed.size >= 64 || tag.fence != intent.get() || current.identity != tag.baseline || current.outer != tag.outerPeriodId || current.revision != tag.bindingFence || selected.get() != tag.outerPeriodId || !current.stillCurrent()) return
        armed[tag.fence] = tag
    }
    @Synchronized fun disarm(fence: Long): dev.usbdac.media3.NativeSeekIntentOutcome {
        if (claimed.remove(fence)) return if (fence == intent.get()) dev.usbdac.media3.NativeSeekIntentOutcome.SOURCE_EPOCH_CLAIMED else dev.usbdac.media3.NativeSeekIntentOutcome.SUPERSEDED
        val tag = armed.remove(fence) ?: return dev.usbdac.media3.NativeSeekIntentOutcome.UNCORRELATED
        if (fence != intent.get()) return dev.usbdac.media3.NativeSeekIntentOutcome.SUPERSEDED
        val current = bound.get() ?: return dev.usbdac.media3.NativeSeekIntentOutcome.UNCORRELATED
        if (selected.get() == tag.outerPeriodId && current.identity == tag.baseline && current.outer == tag.outerPeriodId && current.revision == tag.bindingFence && current.stillCurrent()) {
            bound.set(current.copy(naturalFence = fence, noOpAlias = true))
            return dev.usbdac.media3.NativeSeekIntentOutcome.NO_SOURCE_RESET
        }
        return dev.usbdac.media3.NativeSeekIntentOutcome.UNCORRELATED
    }
    @Synchronized override fun claim(targetUs: Long, before: dev.usbdac.media3.NativePcmOccurrence, after: dev.usbdac.media3.NativePcmOccurrence): Long? {
        val current = bound.get() ?: return null
        val tag = armed.values.lastOrNull() ?: return null
        armed.remove(tag.fence) // An incompatible source seek is not a proven no-op.
        if (tag.fence != intent.get() || tag.targetUs != targetUs || tag.baseline != before ||
            after != before.copy(seekGeneration = before.seekGeneration + 1) ||
            current.identity != before || current.outer != tag.outerPeriodId || current.revision != tag.bindingFence || selected.get() != tag.outerPeriodId) return null
        claimed.add(tag.fence)
        return tag.fence
    }
    fun eligibleFence(identity: dev.usbdac.media3.NativePcmOccurrence, outer: MediaSource.MediaPeriodId, revision: Long, ack: dev.usbdac.media3.NativeSeekPositionAck?): Long {
        val current = bound.get() ?: return -1
        if (current.identity != identity || current.outer != outer || current.revision != revision) return -1
        if (ack != null && ack.intentFence == null && !current.noOpAlias) return -1
        return maxOf(ack?.intentFence ?: -1, current.naturalFence)
    }
    fun clear() { terminal.set(null) }
    internal fun snapshot(): NativePresentedTerminal? = terminal.get()
    fun select(id: MediaSource.MediaPeriodId?) { selected.set(id) }
    internal fun isSelected(id: MediaSource.MediaPeriodId): Boolean = selected.get() == id
    internal fun isSettledNoOp(identity: dev.usbdac.media3.NativePcmOccurrence,
                               outer: MediaSource.MediaPeriodId, revision: Long): Boolean {
        val current = bound.get() ?: return false
        return current.noOpAlias && current.naturalFence == intent.get() && current.identity == identity &&
            current.outer == outer && current.revision == revision && selected.get() == outer && current.stillCurrent()
    }
    fun publish(value: NativePresentedTerminal): Boolean {
        if (value.intentFence != intent.get()) return false
        terminal.set(value)
        return value.intentFence == intent.get()
    }
    fun cap(player: Player, raw: Long): Long {
        val value = terminal.get() ?: return raw
        if (value.intentFence != intent.get() || player.playbackState != Player.STATE_ENDED || player.isPlayingAd || player.playerError != null) return raw
        val id = selected.get() ?: return raw
        if (id != value.periodId || id.isAd) return raw
        val timeline = player.currentTimeline
        val index = timeline.getIndexOfPeriod(id.periodUid)
        if (index == C.INDEX_UNSET || index != player.currentPeriodIndex) return raw
        val period = timeline.getPeriod(index, Timeline.Period(), true)
        if (period.windowIndex != player.currentMediaItemIndex) return raw
        val window = timeline.getWindow(period.windowIndex, Timeline.Window())
        if (window.isDynamic || window.isLive || window.firstPeriodIndex != index || window.lastPeriodIndex != index || window.durationUs == C.TIME_UNSET) return raw
        val endpoint = value.position.endpoint ?: return raw
        if (!value.position.presentationEnded || !value.position.sourceEnded || endpoint.identity != value.position.identity) return raw
        val endUs = try {
            val periodEnd = endpoint.positionUs()
            if (period.durationUs != periodEnd) return raw
            Math.addExact(period.positionInWindowUs, periodEnd)
        } catch (_: ArithmeticException) { return raw }
        if (endUs < 0 || endUs != window.durationUs) return raw
        return minOf(raw, endUs / 1000)
    }
}
