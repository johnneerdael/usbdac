package dev.usbdac.formats.fluidsynth

sealed class FluidSynthFailure(message: String) : Exception(message) {
    class ResourceBusy : FluidSynthFailure("Another full-bank session owns the residency permit")
    class ResourceLimit : FluidSynthFailure("Device memory does not meet the development preparation policy")
    class Asset(message: String) : FluidSynthFailure(message)
    class Cancelled : FluidSynthFailure("Session cancelled")
    class UnsupportedSource : FluidSynthFailure("MIDI source is malformed, unsupported or outside the SMF0 bounds")
    class Native : FluidSynthFailure("Native preparation or rendering failed")
}

data class FluidSynthDescriptor(
    val sampleRate: Int = 48000,
    val channels: Int = 2,
    val sampleFormat: String = "IEEE float32",
    val assetSha256: String = BundledSoundFont.SHA256,
    val settingsId: String = "fluidsynth-cd8b576-48000-gain005-poly128-gm-noeffects-q64",
    val arbitrarySeekSupported: Boolean = false,
)

data class FluidSynthTimeline(val scoreEndFrame: Long, val effectiveLastEventFrame: Long, val renderedEndFrame: Long, val emittedFrames: Long)
data class FluidSynthRetirement(val discardedFrames: Long, val voicesBeforeCleanup: Int, val silenceVerified: Boolean)
enum class FluidSynthCloseResult { RETIRED, UNRESOLVED }

/** A block is valid only while its originating generation and identity remain current. */
class FluidSynthBlock internal constructor(
    private val data: FloatArray,
    internal val generation: Long,
    internal val identity: Long,
    internal val owner: FluidSynthSession,
) {
    val frames: Int get() = data.size / 2
    fun isCurrent(): Boolean = owner.isCurrent(this)
    /** Call isCurrent again at the sink handoff; cancellation revokes this block. */
    fun copySamples(): FloatArray {
        check(isCurrent()) { "Block is stale, paused, or cancelled" }
        return data.copyOf()
    }
}
