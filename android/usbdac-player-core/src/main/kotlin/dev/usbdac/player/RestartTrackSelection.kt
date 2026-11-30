package dev.usbdac.player

import androidx.annotation.OptIn
import androidx.media3.common.C
import androidx.media3.common.Format
import androidx.media3.common.TrackSelectionOverride
import androidx.media3.common.TrackSelectionParameters
import androidx.media3.common.Tracks
import androidx.media3.common.util.UnstableApi
import java.util.concurrent.atomic.AtomicReference

/** Actual selected audio formats; no source URI, title, or list index identifies a track. */
@OptIn(UnstableApi::class)
internal class RestartTrackSelection private constructor(private val formats: List<Format>, val selectedVisit: PlatformDrmSelectedVisit) {
    private fun match(tracks: Tracks): Pair<Tracks.Group, List<Int>>? {
        val candidates = tracks.groups.filter { it.type == C.TRACK_TYPE_AUDIO }.mapNotNull { group ->
            val indices = formats.map { target ->
                val matches = (0 until group.length).filter { group.getTrackFormat(it) == target && group.isTrackSupported(it) }
                matches.singleOrNull() ?: return@mapNotNull null
            }
            if (indices.toSet().size != indices.size) null else group to indices
        }
        return candidates.singleOrNull()
    }
    /** Return null for absent or ambiguous matches; callers keep output gated in that case. */
    fun restore(tracks: Tracks, original: TrackSelectionParameters): TrackSelectionParameters? {
        val match = match(tracks) ?: return null
        return original.buildUpon().setOverrideForType(TrackSelectionOverride(match.first.mediaTrackGroup, match.second)).build()
    }
    fun isRestored(tracks: Tracks): Boolean {
        val match = match(tracks) ?: return false
        val selectedGroups = tracks.groups.filter { it.type == C.TRACK_TYPE_AUDIO && it.isSelected }
        if (selectedGroups.size != 1 || selectedGroups.single() !== match.first) return false
        return (0 until match.first.length).all { match.first.isTrackSelected(it) == (it in match.second) }
    }
    companion object {
        /** The failure's exact holder format must belong to the sole selected audio group. */
        fun capture(tracks: Tracks, failedInput: Format, currentVisit: PlatformDrmSelectedVisit?, expectedVisit: PlatformDrmSelectedVisit): RestartTrackSelection? {
            if (currentVisit != expectedVisit) return null
            val selected = tracks.groups.filter { it.type == C.TRACK_TYPE_AUDIO && it.isSelected }
            val group = selected.singleOrNull() ?: return null
            val formats = (0 until group.length).filter { group.isTrackSelected(it) }.map { group.getTrackFormat(it) }
            if (formats.isEmpty() || formats.count { it == failedInput } != 1 || formats.distinct().size != formats.size) return null
            return RestartTrackSelection(formats.toList(), expectedVisit)
        }
    }
}

/** One rebuilt source only; unrelated playlist rows never share this gate. */
@OptIn(UnstableApi::class)
internal class RestartTrackGate(private val selection: RestartTrackSelection, timeoutMs: Long = 10_000) {
    enum class State { PENDING, READY, UNAVAILABLE }
    private val value = AtomicReference(State.PENDING)
    private val deadline = android.os.SystemClock.elapsedRealtime() + timeoutMs.coerceIn(1_000, 60_000)
    fun state(): State {
        if (value.get() == State.PENDING && android.os.SystemClock.elapsedRealtime() >= deadline) value.compareAndSet(State.PENDING, State.UNAVAILABLE)
        return value.get()
    }
    fun confirm(current: PlatformDrmSelectedVisit?, tracks: Tracks): Boolean {
        if (value.get() != State.PENDING || current == null || current.occurrenceId != selection.selectedVisit.occurrenceId ||
            current.selectionRevision <= selection.selectedVisit.selectionRevision || !selection.isRestored(tracks)) return false
        return value.compareAndSet(State.PENDING, State.READY)
    }
    fun unavailable() { value.compareAndSet(State.PENDING, State.UNAVAILABLE) }
}
