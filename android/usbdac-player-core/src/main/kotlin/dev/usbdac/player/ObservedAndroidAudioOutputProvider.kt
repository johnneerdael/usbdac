package dev.usbdac.player

import android.media.AudioTrack
import android.media.AudioRouting
import android.os.Handler
import android.os.Looper
import androidx.annotation.OptIn
import androidx.media3.common.util.UnstableApi
import androidx.media3.exoplayer.audio.AudioOutput
import androidx.media3.exoplayer.audio.AudioOutputProvider
import androidx.media3.exoplayer.audio.AudioTrackAudioOutput
import androidx.media3.exoplayer.audio.ForwardingAudioOutputProvider

/** Evidence for the Android leg only. This does not replace or release Media3 outputs. */
@OptIn(UnstableApi::class)
internal class ObservedAndroidAudioOutputProvider(
    delegate: AudioOutputProvider,
    private val onChanged: (Long) -> Unit,
) : ForwardingAudioOutputProvider(delegate) {
    internal data class Snapshot(
        val generation: Long,
        val acceptedFrames: Long,
        val playbackAdvanced: Boolean,
        val routedDeviceId: Int?,
        val routedDeviceType: Int?,
        val routeChangesObservable: Boolean,
        /** True only after this output's release callback and the actual track is uninitialized. */
        val retired: Boolean,
    )
    private data class Entry(
        val output: AudioTrackAudioOutput,
        val track: AudioTrack,
        var previousHead: Long,
        var acceptedFrames: Long = 0,
        var playbackAdvanced: Boolean = false,
        var callbackReleased: Boolean = false,
        var observationFailed: Boolean = false,
        var retirementObserved: Boolean = false,
        var routeChangesObservable: Boolean = false,
        var routeListener: AudioRouting.OnRoutingChangedListener? = null,
        var listener: AudioOutput.Listener? = null,
    )
    private val entries = LinkedHashMap<Long, Entry>()
    private var nextGeneration = 1L
    private var creationEpoch = 0L
    private var creationsInFlight = 0
    private var opaqueOutput = false
    internal class RetirementFence internal constructor(internal val owner: ObservedAndroidAudioOutputProvider, internal val epoch: Long)
    internal enum class PlayerFenceState { PENDING, RELEASED, UNRESOLVED }
    internal class PlayerRetirementFence internal constructor(internal val status: () -> PlayerFenceState)

    /** Snapshot exact output objects so later same-provider creations cannot invalidate old proof. */
    @Synchronized fun capturePlayerRetirementFence(): PlayerRetirementFence {
        val invalid = opaqueOutput || creationsInFlight != 0
        val captured = entries.values.toList()
        return PlayerRetirementFence {
            synchronized(this) {
                if (invalid || captured.any { it.observationFailed }) PlayerFenceState.UNRESOLVED
                else try {
                    if (captured.all { it.callbackReleased && it.track.state == AudioTrack.STATE_UNINITIALIZED }) PlayerFenceState.RELEASED
                    else PlayerFenceState.PENDING
                } catch (_: RuntimeException) { PlayerFenceState.UNRESOLVED }
            }
        }
    }
    private fun changed(generation: Long) { try { onChanged(generation) } catch (_: RuntimeException) { /* Observation must not change the output lifecycle. */ } }

    override fun getAudioOutput(config: AudioOutputProvider.OutputConfig): AudioOutput {
        synchronized(this) {
            if (creationEpoch == Long.MAX_VALUE || creationsInFlight == Int.MAX_VALUE) opaqueOutput = true
            else { creationEpoch++; creationsInFlight++ }
        }
        val output = try { super.getAudioOutput(config) } catch (error: Throwable) {
            synchronized(this) { if (creationsInFlight > 0) creationsInFlight--; opaqueOutput = true }
            changed(0)
            throw error
        }
        var createdGeneration = 0L
        try {
        if (output !is AudioTrackAudioOutput) {
            synchronized(this) { opaqueOutput = true }
            return output
        }
        val track = try { output.audioTrack } catch (_: RuntimeException) { synchronized(this) { opaqueOutput = true }; return output }
        val created = try { synchronized(this) {
            entries.entries.removeAll { it.value.retirementObserved }
            if (entries.size >= 256 || nextGeneration == Long.MAX_VALUE || track.state != AudioTrack.STATE_INITIALIZED) {
                opaqueOutput = true
                return output
            }
            val generation = nextGeneration++
            val entry = Entry(output, track, track.playbackHeadPosition.toLong() and 0xffffffffL)
            entries[generation] = entry
            generation to entry
        } } catch (_: RuntimeException) { synchronized(this) { opaqueOutput = true }; return output }
        val (generation, entry) = created
        createdGeneration = generation
        val listener = object : AudioOutput.Listener {
            override fun onPositionAdvancing(playoutStartSystemTimeMs: Long) { changed(generation) }
            override fun onOffloadDataRequest() = Unit
            override fun onOffloadPresentationEnded() = Unit
            override fun onUnderrun() = Unit
            override fun onReleased() {
                entry.routeListener?.let { try { track.removeOnRoutingChangedListener(it) } catch (_: RuntimeException) { /* Routing observation only. */ } }
                val removed = try { output.removeListener(this); true } catch (_: RuntimeException) { false }
                synchronized(this@ObservedAndroidAudioOutputProvider) {
                    if (!removed) entry.observationFailed = true
                    entry.callbackReleased = true
                }
                changed(generation)
            }
        }
        synchronized(this) { entry.listener = listener }
        val looper = Looper.myLooper()
        if (looper != null) {
            val routeListener = AudioRouting.OnRoutingChangedListener {
                val active = synchronized(this) { !entry.callbackReleased && entries[generation] === entry }
                if (active) changed(generation)
            }
            try { track.addOnRoutingChangedListener(routeListener, Handler(looper)); synchronized(this) { entry.routeListener = routeListener; entry.routeChangesObservable = true } }
            catch (_: RuntimeException) { /* Snapshot readback remains available without notifications. */ }
        }
        try { output.addListener(listener) } catch (_: RuntimeException) {
            synchronized(this) { entry.observationFailed = true }
        }
        return output
        } finally {
            synchronized(this) { if (creationsInFlight > 0) creationsInFlight-- }
            changed(createdGeneration)
        }
    }

    /** Return an unambiguous live Android leg, otherwise force the caller to wait. */
    @Synchronized fun currentGeneration(): Long? {
        if (opaqueOutput || creationsInFlight != 0) return null
        if (entries.any { (generation, entry) -> entry.observationFailed || entry.callbackReleased && snapshot(generation)?.retired != true }) return null
        val live = entries.filterValues { !it.callbackReleased }
        return live.keys.singleOrNull()
    }

    /** Capture only after the sink stops creating Android outputs; later creation invalidates this fence. */
    @Synchronized fun captureRetirementFence(): RetirementFence = RetirementFence(this, creationEpoch)

    /** All output generations on this leg, including earlier incarnations, must be proven retired. */
    @Synchronized fun retirementFenceSatisfied(fence: RetirementFence): Boolean {
        if (fence.owner !== this || fence.epoch != creationEpoch || opaqueOutput || creationsInFlight != 0) return false
        return entries.keys.toList().all { snapshot(it)?.retired == true }
    }

    /** Begin a sink-owned interval only after its prior output has been drained or flushed. */
    @Synchronized fun beginInterval(generation: Long): Boolean {
        val entry = entries[generation] ?: return false
        if (entry.callbackReleased || entry.observationFailed || currentGeneration() != generation) return false
        return try {
            if (entry.track.state != AudioTrack.STATE_INITIALIZED) false else {
                entry.previousHead = entry.track.playbackHeadPosition.toLong() and 0xffffffffL
                entry.acceptedFrames = 0; entry.playbackAdvanced = false; true
            }
        } catch (_: RuntimeException) { entry.observationFailed = true; false }
    }

    /** The sink calls this only for frames accepted by this exact bound Android leg. */
    fun accepted(generation: Long, frames: Long): Boolean {
        synchronized(this) {
            val entry = entries[generation] ?: return false
            if (frames < 0 || entry.callbackReleased || entry.observationFailed || currentGeneration() != generation) return false
            entry.acceptedFrames = try { Math.addExact(entry.acceptedFrames, frames) } catch (_: ArithmeticException) { return false }
        }
        if (frames > 0) changed(generation)
        return true
    }

    /** Read physical routing and head position from the captured track, not the preferred request. */
    @Synchronized fun snapshot(generation: Long): Snapshot? {
        val entry = entries[generation] ?: return null
        return try {
            val state = entry.track.state
            val retired = entry.callbackReleased && !entry.observationFailed && state == AudioTrack.STATE_UNINITIALIZED
            if (retired) entry.retirementObserved = true
            val routed = if (state == AudioTrack.STATE_INITIALIZED && !entry.callbackReleased) entry.track.routedDevice else null
            val head = if (state == AudioTrack.STATE_INITIALIZED && !entry.callbackReleased)
                entry.track.playbackHeadPosition.toLong() and 0xffffffffL else entry.previousHead
            val delta = (head - entry.previousHead) and 0xffffffffL
            if (entry.acceptedFrames > 0 && delta in 1..0x7fffffffL) entry.playbackAdvanced = true
            entry.previousHead = head
            Snapshot(generation, entry.acceptedFrames, entry.playbackAdvanced,
                routed?.id, routed?.type, entry.routeChangesObservable, retired)
        } catch (_: RuntimeException) { entry.observationFailed = true; null }
    }

    /** Forget only a proven retired track after its consumer has observed the receipt. */
    @Synchronized fun forgetRetired(generation: Long): Boolean {
        if (snapshot(generation)?.retired != true) return false
        entries.remove(generation)
        return true
    }
}
