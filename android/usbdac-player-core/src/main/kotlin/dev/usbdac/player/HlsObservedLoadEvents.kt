package dev.usbdac.player

import androidx.annotation.OptIn
import androidx.media3.common.C
import androidx.media3.common.util.UnstableApi
import androidx.media3.exoplayer.source.LoadEventInfo
import androidx.media3.exoplayer.source.MediaLoadData
import androidx.media3.exoplayer.source.MediaSource
import androidx.media3.exoplayer.source.MediaSourceEventListener
import java.io.IOException

/** Actual stock load events; epoch-bound callbacks do not authorize a load by themselves. */
@OptIn(UnstableApi::class)
internal class HlsObservedLoadEvents {
    data class Event(val sourceEpoch: Long, val period: MediaSource.MediaPeriodId?, val kind: Kind,
        val info: LoadEventInfo, val media: MediaLoadData)
    enum class Kind { START, COMPLETE, CANCEL, ERROR }
    private val events = ArrayList<Event>()
    private var available = true
    internal class Pin(val epoch: Long, val period: MediaSource.MediaPeriodId, val task: Long,
        val request: androidx.media3.datasource.DataSpec, val attemptStartedMs: Long) {
        @Volatile var valid = true
        var references = 1
    }
    private val pins = ArrayList<Pin>()
    @Synchronized fun pin(epoch: Long, period: MediaSource.MediaPeriodId, task: Long,
        request: androidx.media3.datasource.DataSpec, attemptStartedMs: Long): Pin? {
        if (!available || pins.size >= 128) return null
        val matching = events.filter { it.sourceEpoch == epoch && it.period == period }
        if (matching.filter { it.kind == Kind.START && sameRequest(it.info.dataSpec, request) }.map { it.info.loadTaskId }.distinct() != listOf(task) ||
            matching.any { it.info.loadTaskId == task && it.kind in setOf(Kind.CANCEL, Kind.ERROR) && it.info.elapsedRealtimeMs >= attemptStartedMs }) return null
        return Pin(epoch, period, task, request, attemptStartedMs).also(pins::add)
    }
    @Synchronized fun retain(pin: Pin): Boolean {
        if (!pin.valid || pin !in pins || pin.references == Int.MAX_VALUE) return false
        pin.references++; return true
    }
    @Synchronized fun release(pin: Pin) {
        if (pin !in pins || pin.references <= 0) return
        if (--pin.references == 0) pins.remove(pin)
    }
    private fun sameRequest(a: androidx.media3.datasource.DataSpec, b: androidx.media3.datasource.DataSpec): Boolean =
        a.uri == b.uri && a.position == b.position && a.length == b.length && a.uriPositionOffset == b.uriPositionOffset && a.key == b.key && a.flags == b.flags &&
            a.httpMethod == b.httpMethod && a.httpRequestHeaders == b.httpRequestHeaders &&
            ((a.httpBody == null && b.httpBody == null) || (a.httpBody != null && b.httpBody != null && a.httpBody!!.contentEquals(b.httpBody!!)))
    @Synchronized private fun add(epoch: Long, period: MediaSource.MediaPeriodId?, kind: Kind, info: LoadEventInfo, media: MediaLoadData) {
        if (media.dataType != C.DATA_TYPE_MEDIA) return
        pins.filter { it.epoch == epoch && it.period == period }.forEach { pin ->
            if ((info.loadTaskId == pin.task && info.elapsedRealtimeMs >= pin.attemptStartedMs && (kind == Kind.CANCEL || kind == Kind.ERROR)) ||
                (kind == Kind.START && info.loadTaskId != pin.task && sameRequest(info.dataSpec, pin.request))) pin.valid = false
        }
        if (!available) return
        if (events.size >= 1024) { available = false; events.clear(); return }
        events.add(Event(epoch, period, kind, info, media))
    }
    fun listener(epoch: Long): MediaSourceEventListener = object : MediaSourceEventListener {
        override fun onLoadStarted(windowIndex: Int, mediaPeriodId: MediaSource.MediaPeriodId?, loadEventInfo: LoadEventInfo,
            mediaLoadData: MediaLoadData, retryCount: Int) = add(epoch, mediaPeriodId, Kind.START, loadEventInfo, mediaLoadData)
        override fun onLoadCompleted(windowIndex: Int, mediaPeriodId: MediaSource.MediaPeriodId?, loadEventInfo: LoadEventInfo,
            mediaLoadData: MediaLoadData) = add(epoch, mediaPeriodId, Kind.COMPLETE, loadEventInfo, mediaLoadData)
        override fun onLoadCanceled(windowIndex: Int, mediaPeriodId: MediaSource.MediaPeriodId?, loadEventInfo: LoadEventInfo,
            mediaLoadData: MediaLoadData) = add(epoch, mediaPeriodId, Kind.CANCEL, loadEventInfo, mediaLoadData)
        override fun onLoadError(windowIndex: Int, mediaPeriodId: MediaSource.MediaPeriodId?, loadEventInfo: LoadEventInfo,
            mediaLoadData: MediaLoadData, error: IOException, wasCanceled: Boolean) = add(epoch, mediaPeriodId, Kind.ERROR, loadEventInfo, mediaLoadData)
    }
    @Synchronized fun completed(epoch: Long, task: Long): Boolean {
        val found = events.filter { it.sourceEpoch == epoch && it.info.loadTaskId == task }
        val complete = found.singleOrNull { it.kind == Kind.COMPLETE } ?: return false
        return found.none { it.kind in setOf(Kind.CANCEL, Kind.ERROR) && it.info.elapsedRealtimeMs >= complete.info.elapsedRealtimeMs }
    }
    @Synchronized fun discardLoad(epoch: Long, task: Long) {
        events.removeAll { it.sourceEpoch == epoch && it.info.loadTaskId == task }
    }
    @Synchronized fun snapshot(): List<Event> = if (available) events.toList() else emptyList()
    @Synchronized fun clear() { events.clear(); pins.forEach { it.valid = false }; available = true }
}
