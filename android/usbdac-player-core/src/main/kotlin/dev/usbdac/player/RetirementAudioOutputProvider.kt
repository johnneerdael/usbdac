package dev.usbdac.player

import android.media.AudioTrack
import androidx.annotation.OptIn
import androidx.media3.common.util.UnstableApi
import androidx.media3.exoplayer.audio.AudioOutput
import androidx.media3.exoplayer.audio.AudioOutputProvider
import androidx.media3.exoplayer.audio.AudioTrackAudioOutput
import androidx.media3.exoplayer.audio.ForwardingAudioOutputProvider
import java.util.IdentityHashMap
import java.util.concurrent.atomic.AtomicBoolean

/** Observes returned stock output instances without wrapping or replacing them. */
@OptIn(UnstableApi::class)
internal class RetirementAudioOutputProviders(private val registry: PlaybackRetirementRegistry,
    initial: AudioOutputProvider) {
    private val observers = IdentityHashMap<AudioOutputProvider, Observer>()
    private val retained = IdentityHashMap<AudioTrackAudioOutput, AudioOutput.Listener>()
    private var installed: AudioOutputProvider? = initial
    val initial: AudioOutputProvider = observer(initial).also { it.markInstalled() }
    @Synchronized private fun observer(provider: AudioOutputProvider): Observer =
        if (provider is Observer && provider.owner === this) provider
        else observers[provider]?.takeUnless { it.released } ?: Observer(provider).also { observers[provider] = it }
    data class Installation(val original: AudioOutputProvider, val wrapped: AudioOutputProvider, val ticket: PlaybackRetirementTicket)
    /** Compare the original providers before introducing observers, in the sink's direction. */
    @Synchronized fun prepare(provider: AudioOutputProvider): Installation? {
        val original = if (provider is Observer && provider.owner === this) provider.original else provider
        if (original == installed) return null
        val candidate = observer(original)
        val ticket = try { registry.register("AUDIO_PROVIDER_INSTALL") } catch (error: Throwable) {
            if (!candidate.everInstalled && candidate.liveChildren == 0) {
                candidate.providerTicket.notApplicable()
                if (observers[original] === candidate) observers.remove(original)
            }
            throw error
        }
        return Installation(original, candidate, ticket)
    }
    @Synchronized fun installed(attempt: Installation) {
        val candidate = attempt.wrapped as Observer
        val equalTarget = candidate.equalTarget
        if (equalTarget != null) {
            installed = equalTarget.original
            if (!candidate.everInstalled && candidate.liveChildren == 0) {
                candidate.providerTicket.notApplicable()
                if (observers[attempt.original] === candidate) observers.remove(attempt.original)
            }
        } else {
            installed = attempt.original; candidate.markInstalled()
        }
        candidate.equalTarget = null
        attempt.ticket.releaseRequested(); attempt.ticket.quiescent(); prune()
    }
    @Synchronized private fun prune() {
        val iterator = observers.entries.iterator()
        while (iterator.hasNext()) {
            val entry = iterator.next()
            if (entry.key !== installed && entry.value.released && entry.value.liveChildren == 0) iterator.remove()
        }
    }
    @Synchronized fun installationUnknown(attempt: Installation, error: Throwable) {
        installed = null
        (attempt.wrapped as Observer).markPossiblyInstalled()
        attempt.ticket.unknown("provider installation disposition unknown: ${error.javaClass.simpleName}")
    }
    private inner class Observer(val original: AudioOutputProvider) : ForwardingAudioOutputProvider(original) {
        val owner get() = this@RetirementAudioOutputProviders
        val providerTicket = registry.register("AUDIO_PROVIDER")
        var everInstalled = false; private set
        var equalTarget: Observer? = null
        fun markPossiblyInstalled() {
            everInstalled = true
            providerTicket.unknown("provider may have been installed before failure")
        }
        fun markInstalled() {
            everInstalled = true
            if (original !is androidx.media3.exoplayer.audio.AudioTrackAudioOutputProvider) providerTicket.unknown("opaque provider disposal has no authority")
        }
        override fun equals(other: Any?): Boolean {
            val equal = other is RetirementAudioOutputProviders.Observer && other.owner === owner && original == other.original
            if (equal) equalTarget = other as Observer
            return equal
        }
        override fun hashCode(): Int = original.hashCode()
        var released = false; private set
        var liveChildren = 0; private set
        override fun release() {
            providerTicket.releaseRequested()
            try {
                super.release()
                synchronized(this@RetirementAudioOutputProviders) { released = true; prune() }
                if (original is androidx.media3.exoplayer.audio.AudioTrackAudioOutputProvider) providerTicket.quiescent()
            } catch (error: Throwable) { providerTicket.failed("provider release failed: ${error.javaClass.simpleName}"); throw error }
        }
        override fun getAudioOutput(config: AudioOutputProvider.OutputConfig): AudioOutput {
            val ticket = registry.register("AUDIO_TRACK")
            val output = try { super.getAudioOutput(config) } catch (error: Throwable) {
                ticket.unknown("output construction disposition unknown: ${error.javaClass.simpleName}")
                throw error
            }
            if (output !is AudioTrackAudioOutput) {
                synchronized(this@RetirementAudioOutputProviders) { liveChildren++ }
                ticket.unknown("opaque audio output has no instance retirement authority")
                return output
            }
            try {
                val track = output.audioTrack
                if (track.state != AudioTrack.STATE_INITIALIZED) {
                    ticket.unknown("returned AudioTrack was not initialized")
                    return output
                }
                val completed = AtomicBoolean(false)
                val listener = object : AudioOutput.Listener {
                    override fun onPositionAdvancing(playoutStartSystemTimeMs: Long) = Unit
                    override fun onOffloadDataRequest() = Unit
                    override fun onOffloadPresentationEnded() = Unit
                    override fun onUnderrun() = Unit
                    override fun onReleased() {
                        if (!completed.compareAndSet(false, true)) return
                        try {
                            val state = track.state
                            try { output.removeListener(this) } catch (error: Throwable) {
                                ticket.unknown("output listener removal failed: ${error.javaClass.simpleName}"); return
                            }
                            synchronized(this@RetirementAudioOutputProviders) { retained.remove(output); liveChildren--; prune() }
                            ticket.loopWorkDone()
                            ticket.releaseRequested()
                            if (state == AudioTrack.STATE_UNINITIALIZED) ticket.quiescent()
                            else ticket.unknown("released callback observed initialized track")
                        } catch (error: Throwable) { ticket.unknown("track release state unavailable: ${error.javaClass.simpleName}") }
                    }
                }
                output.addListener(listener)
                synchronized(this@RetirementAudioOutputProviders) { retained[output] = listener; liveChildren++ }
            } catch (error: Throwable) {
                ticket.unknown("output observation unavailable: ${error.javaClass.simpleName}")
            }
            return output
        }
    }
}
