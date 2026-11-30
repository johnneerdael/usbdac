package dev.usbdac.player

import android.os.Handler
import android.os.SystemClock
import java.util.concurrent.atomic.AtomicBoolean
import java.util.concurrent.SynchronousQueue
import java.util.concurrent.ThreadPoolExecutor
import java.util.concurrent.TimeUnit

/** Core-created only after a real qualification attempt has fully retired its output. */
class IecCompletedPhysicalAttempt internal constructor(
    val attemptId: String, val planId: String, val contentId: String, val route: IecStableRoute,
    val codec: IecCodec, val carrier: IecCarrier, val attributes: IecAttributes,
    val startedAtMs: Long, val finishedAtMs: Long, val submittedBytes: Long, val submittedBursts: Long,
    val attachment: IecAttachment, val routeGeneration: Long, val openToken: Long,
    val confirmedAtMs: Long, val drainedAtMs: Long, val sourceAuCount: Int, val sourceManifestSha256: String,
    val routeObservationCoverage: String,
    val legs: List<IecPhysicalLegEvidence>, val completedSeekActionIds: Set<Long>,
) { internal val consumed=AtomicBoolean(false) }

data class IecSourceOrdinalInterval(val firstInclusive: Int, val lastInclusive: Int)
data class IecPhysicalLegEvidence(val openToken: Long, val epoch: Long, val openedAtMs: Long, val confirmedAtMs: Long?, val drainedAtMs: Long?,
    val retiredAtMs: Long, val acceptedBytes: Long, val discardedSourceTickets: Int, val discardedCarrierBytes: Long, val completedSeekActionId: Long?,
    val sourceOrdinals: List<IecSourceOrdinalInterval>)

data class IecReceiverObservation(val attemptId: String, val planId: String, val contentId: String,
    val route: IecStableRoute, val codec: IecCodec, val carrier: IecCarrier, val attributes: IecAttributes,
    val receiverInputEvidence: String, val receiverDecodeEvidence: String, val scopedOutputEvidence: String,
    val provenance: String, val evidenceVersion: String, val observedAtMs: Long, val expiresAtMs: Long)

data class IecQualificationReview(val accepted: Boolean, val reviewedRecordId: String, val evidenceVersion: String)
/** Integration-owned review boundary; callback must identify reviewed documentation, not infer output from Android. */
fun interface IecQualificationReviewer {
    fun review(attempt: IecCompletedPhysicalAttempt, observation: IecReceiverObservation, reply: (IecQualificationReview) -> Unit)
}

internal object IecQualificationAdmission {
    const val REVIEW_TIMEOUT_MS=5_000L
    private val reviewerWorker=ThreadPoolExecutor(0,1,30,TimeUnit.SECONDS,SynchronousQueue(),
        { task -> Thread(task,"usbdac-iec-record-review").apply { isDaemon=true } },ThreadPoolExecutor.AbortPolicy())
    /** No track, lease or player barrier is held during external review. */
    fun request(attempt: IecCompletedPhysicalAttempt, observation: IecReceiverObservation,
        reviewer: IecQualificationReviewer, handler: Handler, complete: (IecQualification?) -> Unit) {
        if (!attempt.consumed.compareAndSet(false,true)) { complete(null); return }
        val now=SystemClock.elapsedRealtime()
        val valid=observation.attemptId==attempt.attemptId && observation.planId==attempt.planId && observation.contentId==attempt.contentId &&
            observation.route==attempt.route && observation.codec==attempt.codec && observation.carrier==attempt.carrier &&
            observation.attributes==attempt.attributes && observation.observedAtMs in attempt.startedAtMs..attempt.finishedAtMs &&
            observation.expiresAtMs>now && listOf(observation.receiverInputEvidence,observation.receiverDecodeEvidence,
                observation.scopedOutputEvidence,observation.provenance,observation.evidenceVersion).all { it.isNotBlank() && it.length<=4096 }
        if(!valid) { complete(null); return }
        val resolved=AtomicBoolean(false)
        val expires=now+REVIEW_TIMEOUT_MS
        val timeout=Runnable { if(resolved.compareAndSet(false,true)) complete(null) }
        handler.postDelayed(timeout,REVIEW_TIMEOUT_MS)
        try {
            reviewerWorker.execute {
                try { reviewer.review(attempt,observation) { review ->
                handler.post {
                    if(resolved.compareAndSet(false,true)) {
                        handler.removeCallbacks(timeout)
                        val accepted=SystemClock.elapsedRealtime()<=expires && review.accepted && review.reviewedRecordId.isNotBlank() &&
                            review.reviewedRecordId.length<=256 && review.evidenceVersion==observation.evidenceVersion && observation.expiresAtMs>SystemClock.elapsedRealtime()
                        complete(if(accepted) IecQualification(review.reviewedRecordId,observation.route,observation.codec,observation.carrier,
                            observation.attributes,observation.evidenceVersion,observation.expiresAtMs) else null)
                    }
                }
                } } catch (_: Throwable) { handler.post { if(resolved.compareAndSet(false,true)) { handler.removeCallbacks(timeout); complete(null) } } }
            }
        } catch (_: Throwable) { if(resolved.compareAndSet(false,true)) { handler.removeCallbacks(timeout); complete(null) } }
    }
}
