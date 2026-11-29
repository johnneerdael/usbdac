package dev.usbdac.player

import android.os.Handler
import android.os.Looper
import androidx.annotation.OptIn
import androidx.media3.common.C
import androidx.media3.common.Player
import androidx.media3.common.TrackSelectionParameters
import androidx.media3.common.Tracks
import androidx.media3.common.util.UnstableApi
import kotlinx.coroutines.CoroutineScope
import kotlinx.coroutines.Job
import kotlinx.coroutines.flow.StateFlow
import kotlinx.coroutines.launch
import kotlinx.coroutines.flow.collect

/** App-looper observer for one rebuilt source; it never starts or ungates output itself. */
@OptIn(UnstableApi::class)
internal class RestartTrackRestoration(
    private val player: Player,
    private val looper: Looper,
    private val selected: StateFlow<PlatformDrmSelectedVisit?>,
    private val original: TrackSelectionParameters,
    private val selection: RestartTrackSelection,
    private val gate: RestartTrackGate,
    private val scope: CoroutineScope,
    private val completed: (Boolean) -> Unit,
) {
    private val handler = Handler(looper)
    private var job: Job? = null
    private var done = false
    private var overrideApplied = false
    private val deadline = Runnable { finish(false) }
    private val listener = object : Player.Listener {
        override fun onTracksChanged(tracks: Tracks) = assess()
        override fun onPlayerError(error: androidx.media3.common.PlaybackException) = finish(false)
    }
    fun start() {
        check(Looper.myLooper() === looper)
        player.addListener(listener)
        if (!handler.postDelayed(deadline, 10_000)) { finish(false); return }
        job = scope.launch { selected.collect { handler.post { assess() } } }
        assess() // Media3 may retain an equal Tracks value and emit no change event.
    }
    private fun assess() {
        if (done) return
        val visit = selected.value ?: return
        if (visit.occurrenceId != selection.selectedVisit.occurrenceId || visit.selectionRevision <= selection.selectedVisit.selectionRevision) return
        val tracks = player.currentTracks
        if (!overrideApplied) {
            val next = selection.restore(tracks, original) ?: return
            overrideApplied = true
            try { player.trackSelectionParameters = next } catch (_: RuntimeException) { finish(false); return }
        }
        if (gate.confirm(visit, player.currentTracks)) finish(true)
    }
    fun cancel() { check(Looper.myLooper() === looper); finish(false) }
    private fun finish(success: Boolean) {
        if (done) return
        done = true; handler.removeCallbacks(deadline); player.removeListener(listener); job?.cancel(); job = null
        if (!success) gate.unavailable()
        completed(success)
    }
}
