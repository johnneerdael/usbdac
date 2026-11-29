package dev.usbdac.player

import androidx.annotation.OptIn
import androidx.media3.common.util.UnstableApi
import androidx.media3.exoplayer.LoadControl
import androidx.media3.exoplayer.analytics.PlayerId
import androidx.media3.exoplayer.source.MediaSource
import androidx.media3.exoplayer.source.TrackGroupArray
import androidx.media3.exoplayer.trackselection.ExoTrackSelection
import androidx.media3.common.Timeline

/** One player's playback-thread guard; no work or media data is retained here. */
@OptIn(UnstableApi::class)
internal class NativeDrainStartGate {
    private var check: ((LoadControl.Parameters) -> Boolean)? = null
    fun install(value: (LoadControl.Parameters) -> Boolean) { check = value }
    fun clear() { check = null }
    fun permits(parameters: LoadControl.Parameters): Boolean = check?.invoke(parameters) == true
}

/** The stock allocator, load decisions and lifecycle remain owned by the baseline. */
@OptIn(UnstableApi::class)
internal class NativeDrainStartLoadControl(private val baseline: LoadControl, private val gate: NativeDrainStartGate) : LoadControl {
    override fun getAllocator(playerId: PlayerId) = baseline.getAllocator(playerId)
    override fun onPrepared(playerId: PlayerId) = baseline.onPrepared(playerId)
    override fun onTracksSelected(parameters: LoadControl.Parameters, trackGroups: TrackGroupArray, trackSelections: Array<out ExoTrackSelection?>) =
        baseline.onTracksSelected(parameters, trackGroups, trackSelections)
    override fun onStopped(playerId: PlayerId) = baseline.onStopped(playerId)
    override fun onReleased(playerId: PlayerId) = baseline.onReleased(playerId)
    override fun getBackBufferDurationUs(playerId: PlayerId): Long = baseline.getBackBufferDurationUs(playerId)
    override fun retainBackBufferFromKeyframe(playerId: PlayerId): Boolean = baseline.retainBackBufferFromKeyframe(playerId)
    override fun shouldContinueLoading(parameters: LoadControl.Parameters): Boolean = baseline.shouldContinueLoading(parameters)
    override fun shouldContinuePreloading(playerId: PlayerId, timeline: Timeline, mediaPeriodId: MediaSource.MediaPeriodId, bufferedDurationUs: Long): Boolean =
        baseline.shouldContinuePreloading(playerId, timeline, mediaPeriodId, bufferedDurationUs)
    override fun shouldStartPlayback(parameters: LoadControl.Parameters): Boolean =
        baseline.shouldStartPlayback(parameters) || gate.permits(parameters)
}
