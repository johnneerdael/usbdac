package dev.usbdac.player

import dev.usbdac.OutputKind
import dev.usbdac.OutputPolicy
import dev.usbdac.media3.OutputSource
import java.util.Collections

/** Source and renderer planning read this snapshot without opening an output. */
enum class PlaybackRouteMode { ANDROID_PCM, SDK_PCM, SUPPLIED_PCM, MIXED_DIGITAL, ENCODED, IEC }

class PlaybackRouteSnapshot internal constructor(
    val revision: Long,
    val intentGeneration: Long,
    val mode: PlaybackRouteMode,
    val outputIdentity: Any?,
    val permittedKinds: Set<OutputKind>,
    val policy: OutputPolicy?,
    val iecAuthorizationIdentity: Any?,
) {
    /** Mixed digital plans need the selected-format decision before source replacement. */
    val permitsEncodedPcmCandidate: Boolean get() = mode in setOf(
        PlaybackRouteMode.ANDROID_PCM, PlaybackRouteMode.SDK_PCM, PlaybackRouteMode.SUPPLIED_PCM, PlaybackRouteMode.MIXED_DIGITAL)
    val permitsPrivateRawSource: Boolean get() = mode == PlaybackRouteMode.SUPPLIED_PCM ||
        (mode == PlaybackRouteMode.SDK_PCM && policy?.force == OutputKind.DIRECT_USB)
}

interface PlaybackRouteProvider {
    fun appliedRoute(): PlaybackRouteSnapshot
    fun pendingRoute(): PlaybackRouteSnapshot?
    fun intentGeneration(): Long
    /** Atomic decision point for an uncommitted source or renderer attempt. */
    fun commitIfCurrent(snapshot: PlaybackRouteSnapshot): Boolean
}

internal fun freezeOutputPolicy(policy: OutputPolicy): OutputPolicy {
    val quirks = policy.dacConfig.quirks.map { entry ->
        entry.copy(quirks = Collections.unmodifiableList(entry.quirks.toList()))
    }
    val limits = policy.downstreamLimits?.let { value ->
        value.copy(allowedValidBits = Collections.unmodifiableSet(value.allowedValidBits.toSet()))
    }
    return policy.copy(dacConfig = policy.dacConfig.copy(quirks = Collections.unmodifiableList(quirks)), downstreamLimits = limits)
}

/** The controller publishes selector and route at the same output boundary. */
internal class PlaybackRouteState(
    mode: PlaybackRouteMode,
    output: OutputSource?,
    policy: OutputPolicy?,
    iecAuthorizationIdentity: Any?,
) : PlaybackRouteProvider {
    private val outputIdentity = output ?: if (policy != null) Any() else null
    private val iecIdentity = iecAuthorizationIdentity
    private var intent = 1L
    private var applied = snapshot(1, 1, mode, policy)
    private var pending: PlaybackRouteSnapshot? = null

    @Synchronized override fun appliedRoute(): PlaybackRouteSnapshot = applied
    @Synchronized override fun intentGeneration(): Long = intent

    @Synchronized fun stageSdkPolicy(policy: OutputPolicy): PlaybackRouteSnapshot {
        check(applied.mode == PlaybackRouteMode.SDK_PCM || applied.mode == PlaybackRouteMode.MIXED_DIGITAL)
        intent = Math.addExact(intent, 1)
        return snapshot(intent, intent, applied.mode, policy).also { pending = it }
    }

    @Synchronized override fun pendingRoute(): PlaybackRouteSnapshot? = pending
    @Synchronized override fun commitIfCurrent(snapshot: PlaybackRouteSnapshot): Boolean =
        pending == null && applied === snapshot && intent == snapshot.intentGeneration
    @Synchronized fun applyPending(revision: Long, publishSelector: () -> Unit): PlaybackRouteSnapshot? {
        val next = pending?.takeIf { it.revision == revision } ?: return null
        publishSelector()
        applied = next; pending = null
        return next
    }

    private fun snapshot(revision: Long, generation: Long, mode: PlaybackRouteMode, policy: OutputPolicy?): PlaybackRouteSnapshot {
        val frozen = policy?.let(::freezeOutputPolicy)
        val kinds = when {
            frozen?.force != null -> setOf(checkNotNull(frozen.force))
            frozen != null ->
                OutputKind.entries.filter { it != OutputKind.DIRECT_USB || frozen?.allowDirectUsb != false }.toSet()
            mode == PlaybackRouteMode.ANDROID_PCM || (mode == PlaybackRouteMode.MIXED_DIGITAL && outputIdentity == null) -> setOf(OutputKind.ANDROID_STANDARD)
            else -> emptySet()
        }
        return PlaybackRouteSnapshot(revision, generation, mode, outputIdentity,
            Collections.unmodifiableSet(kinds), frozen, iecIdentity)
    }
}
