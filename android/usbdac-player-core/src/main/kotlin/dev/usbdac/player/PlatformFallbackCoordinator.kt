package dev.usbdac.player

import android.media.MediaCodec
import android.os.Looper
import android.os.Handler
import androidx.annotation.OptIn
import androidx.media3.common.MediaItem
import androidx.media3.common.C
import androidx.media3.common.TrackSelectionParameters
import androidx.media3.common.util.UnstableApi
import androidx.media3.exoplayer.drm.DrmSession
import androidx.media3.exoplayer.drm.DrmSessionManagerProvider
import java.util.Collections
import java.util.concurrent.atomic.AtomicBoolean

/** Actual failures of the platform direct attempt that can require a normal-security restart. */
@OptIn(UnstableApi::class)
internal sealed interface PlatformFallbackFailure {
    data object PreferredSecurityRefused : PlatformFallbackFailure
    data class License(val cause: DrmSession.DrmSessionException) : PlatformFallbackFailure
    data class Crypto(val cause: MediaCodec.CryptoException) : PlatformFallbackFailure
    /** A clear leaf was stopped at its own protected source boundary. */
    data class LateProtection(val marker: PlatformHandoffPending, val sourceOwner: Any) : PlatformFallbackFailure
}

/** A source-proven continuation, with an exact decoded-frame discard boundary. */
internal sealed interface PlatformFallbackContinuation {
    val seekPositionMs: Long

    data class BeforeOutput(override val seekPositionMs: Long) : PlatformFallbackContinuation

    data class AfterOutput(
        override val seekPositionMs: Long,
        val firstUnacceptedTimeUs: Long,
        val firstUnacceptedFrame: Long,
        val sampleRate: Int,
        val rendererEvidence: Any,
    ) : PlatformFallbackContinuation
}

/** Preserved caller queue and selection for one library-owned playback visit. */
@OptIn(UnstableApi::class)
internal class PlatformFallbackSnapshot(
    val visitId: Long,
    val intentGeneration: Long,
    val directAttempt: Any,
    val directDrmProvider: DrmSessionManagerProvider,
    mediaItems: List<MediaItem>,
    val itemIndex: Int,
    val selectedTrackIdentity: Any,
    val trackSelectionParameters: TrackSelectionParameters,
    val repeatMode: Int,
    val shuffleEnabled: Boolean,
    shuffleOrder: List<Int>,
    val playWhenReady: Boolean,
    val originalStartPositionMs: Long,
    val sourceCanRestart: Boolean,
    val continuation: PlatformFallbackContinuation?,
) {
    val mediaItems: List<MediaItem> = Collections.unmodifiableList(mediaItems.toList())
    val shuffleOrder: List<Int> = Collections.unmodifiableList(shuffleOrder.toList())

    init {
        require(visitId > 0 && intentGeneration >= 0 && itemIndex in this.mediaItems.indices && originalStartPositionMs >= 0)
        require(repeatMode in 0..2 && this.shuffleOrder.size == this.mediaItems.size &&
            this.shuffleOrder.toSet() == this.mediaItems.indices.toSet())
    }
}

/** Completion must come from the same failed attempt's real resource owners. */
internal data class PlatformFallbackRetirement(
    val directAttempt: Any,
    val sourceRetired: Boolean,
    val decoderRetired: Boolean,
    val drmRetired: Boolean,
    val directOutputRetired: Boolean,
    val acceptedFramesSettled: Boolean,
    val precedingOutputSettled: Boolean,
)

internal enum class PlatformFallbackRefusal {
    NOT_CURRENT_VISIT,
    DIRECT_ATTEMPT_UNPROVEN,
    ATTEMPT_ALREADY_USED,
    RESTART_UNAVAILABLE,
    CONTINUATION_UNAVAILABLE,
    INTENT_CHANGED,
    RETIREMENT_UNPROVEN,
    RESET_FAILED,
}

@OptIn(UnstableApi::class)
internal class PlatformFallbackPlan internal constructor(
    val snapshot: PlatformFallbackSnapshot,
    val continuation: PlatformFallbackContinuation,
    val normalDrmProvider: DrmSessionManagerProvider,
    val failure: PlatformFallbackFailure,
)

/**
 * Playback-thread transaction for a single platform-only reset per visit.
 * The owner constructs the tracked normal sources from the returned plan and
 * performs the actual reset. It must retain the visit alias and reapply the
 * selected track and shuffle order before it reports reset completion.
 */
@OptIn(UnstableApi::class)
internal class PlatformFallbackCoordinator(private val playbackLooper: Looper) {
    private data class Pending(val plan: PlatformFallbackPlan, val active: AtomicBoolean = AtomicBoolean(true), var dispatched: Boolean = false)
    private val attemptedVisits = HashSet<Long>()
    private var pending: Pending? = null

    private fun checkThread() = check(Looper.myLooper() === playbackLooper) { "Platform fallback must run on its playback looper" }
    fun owns(plan: PlatformFallbackPlan): Boolean { checkThread(); return pending?.let { it.plan === plan && it.active.get() } == true }
    fun finishRestored(plan: PlatformFallbackPlan): Boolean {
        checkThread(); val transaction = pending ?: return false
        if (transaction.plan !== plan || !transaction.active.get()) return false
        transaction.active.set(false); pending = null; return true
    }

    sealed interface Begin {
        data class WaitingForRetirement(val plan: PlatformFallbackPlan) : Begin
        data class Refused(val reason: PlatformFallbackRefusal) : Begin
    }

    sealed interface Resume {
        data object Dispatched : Resume
        data object Applied : Resume
        data class Refused(val reason: PlatformFallbackRefusal) : Resume
        data class ResetFailed(val cause: Exception) : Resume
    }

    /** The witness is issued for the actual current-playing visit on this turn. */
    fun begin(
        snapshot: PlatformFallbackSnapshot,
        failure: PlatformFallbackFailure,
        provider: PlatformDrmSessionManagerProvider,
        currentVisitId: Long?,
        currentIntentGeneration: Long,
        acceptedDirectFrames: Long,
        acceptedFramesCertain: Boolean,
        directAttemptStarted: Boolean,
        preferenceWasRequested: Boolean,
        boundLateStream: AdmittedSampleStream? = null,
        verifyRendererContinuation: (PlatformFallbackContinuation.AfterOutput) -> Boolean,
    ): Begin {
        checkThread()
        if (currentVisitId != snapshot.visitId) return Begin.Refused(PlatformFallbackRefusal.NOT_CURRENT_VISIT)
        val eligible = if (failure is PlatformFallbackFailure.LateProtection) {
            failure.sourceOwner === snapshot.directAttempt && boundLateStream?.latePlatformHandoff() === failure.marker
        } else directAttemptStarted && provider.direct === snapshot.directDrmProvider &&
            snapshot.mediaItems[snapshot.itemIndex].localConfiguration?.drmConfiguration?.scheme == C.WIDEVINE_UUID &&
            (failure is PlatformFallbackFailure.Crypto || preferenceWasRequested)
        if (!eligible)
            return Begin.Refused(PlatformFallbackRefusal.DIRECT_ATTEMPT_UNPROVEN)
        if (snapshot.intentGeneration != currentIntentGeneration) return Begin.Refused(PlatformFallbackRefusal.INTENT_CHANGED)
        if (!attemptedVisits.add(snapshot.visitId)) return Begin.Refused(PlatformFallbackRefusal.ATTEMPT_ALREADY_USED)
        if (!snapshot.sourceCanRestart) return Begin.Refused(PlatformFallbackRefusal.RESTART_UNAVAILABLE)
        val continuation = snapshot.continuation
        if (!acceptedFramesCertain || acceptedDirectFrames < 0 || continuation == null ||
            !validContinuation(continuation, snapshot.originalStartPositionMs, acceptedDirectFrames) ||
            (continuation is PlatformFallbackContinuation.AfterOutput && !verifyRendererContinuation(continuation)))
            return Begin.Refused(PlatformFallbackRefusal.CONTINUATION_UNAVAILABLE)
        if (pending != null) return Begin.Refused(PlatformFallbackRefusal.RETIREMENT_UNPROVEN)
        val plan = PlatformFallbackPlan(snapshot, continuation, provider.normal, failure)
        pending = Pending(plan)
        return Begin.WaitingForRetirement(plan)
    }

    private fun validContinuation(value: PlatformFallbackContinuation, initialMs: Long, accepted: Long): Boolean = when (value) {
        is PlatformFallbackContinuation.BeforeOutput -> accepted == 0L && value.seekPositionMs == initialMs
        is PlatformFallbackContinuation.AfterOutput -> accepted > 0 && value.seekPositionMs >= 0 &&
            value.firstUnacceptedTimeUs >= 0 && value.firstUnacceptedFrame >= 0 && value.sampleRate > 0 &&
            value.seekPositionMs <= value.firstUnacceptedTimeUs / 1000
    }

    /**
     * Execute only after the same owner proves all old resources retired.
     * Dispatch once to the player's application looper. The owner rechecks
     * current visit, intent and renderer continuation there before resetting.
     */
    fun resume(
        plan: PlatformFallbackPlan,
        retirement: PlatformFallbackRetirement,
        currentVisitId: Long?,
        currentIntentGeneration: Long,
        applicationLooper: Looper,
        isCurrentOnApplicationLooper: (PlatformFallbackPlan) -> Boolean,
        applyReset: (PlatformFallbackPlan) -> Unit,
        onComplete: (Resume) -> Unit,
    ): Resume {
        checkThread()
        val transaction = pending
        if (transaction?.plan !== plan || transaction.dispatched) return Resume.Refused(PlatformFallbackRefusal.ATTEMPT_ALREADY_USED)
        if (currentVisitId != plan.snapshot.visitId || currentIntentGeneration != plan.snapshot.intentGeneration) {
            transaction.active.set(false); pending = null
            return Resume.Refused(PlatformFallbackRefusal.INTENT_CHANGED)
        }
        if (retirement.directAttempt !== plan.snapshot.directAttempt || !retirement.sourceRetired ||
            !retirement.decoderRetired || !retirement.drmRetired || !retirement.directOutputRetired ||
            !retirement.acceptedFramesSettled || !retirement.precedingOutputSettled)
            return Resume.Refused(PlatformFallbackRefusal.RETIREMENT_UNPROVEN)
        transaction.dispatched = true
        val posted = Handler(applicationLooper).post {
            val result = try {
                if (!transaction.active.get() || !isCurrentOnApplicationLooper(plan)) {
                    Resume.Refused(PlatformFallbackRefusal.INTENT_CHANGED)
                } else {
                    applyReset(plan)
                    Resume.Applied
                }
            } catch (failure: Exception) {
                Resume.ResetFailed(failure)
            }
            Handler(playbackLooper).post {
                if (pending === transaction) pending = null
                transaction.active.set(false)
                onComplete(result)
            }
        }
        if (!posted) {
            transaction.active.set(false); pending = null
            return Resume.Refused(PlatformFallbackRefusal.RESET_FAILED)
        }
        return Resume.Dispatched
    }

    /** A changed user intent cancels waiting work without resetting the visit budget. */
    fun cancel(plan: PlatformFallbackPlan) {
        checkThread()
        if (pending?.plan === plan) { pending?.active?.set(false); pending = null }
    }

    /** Drop only after the owning playlist has retired the complete visit. */
    fun retireVisit(visitId: Long) {
        checkThread()
        check(pending?.plan?.snapshot?.visitId != visitId)
        attemptedVisits.remove(visitId)
    }
}
