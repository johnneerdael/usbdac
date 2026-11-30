package dev.usbdac.player

import androidx.annotation.OptIn
import androidx.media3.common.util.UnstableApi
import androidx.media3.exoplayer.source.MediaPeriod
import androidx.media3.exoplayer.source.MediaSource

/** Issued from the actual selected finite, seekable, single-period timeline. */
@OptIn(UnstableApi::class)
internal class RestartFiniteSeekableWitness internal constructor(
    val visitId: Long, val selectedRevision: Long, val outerPeriod: MediaSource.MediaPeriodId, val durationUs: Long,
)

/** Actual old source period's adjusted seek response, bound to its selected stream and generation. */
@OptIn(UnstableApi::class)
internal class RestartSourceSeekReceipt internal constructor(
    val witness: RestartFiniteSeekableWitness,
    val period: MediaPeriod,
    val stream: AdmittedSampleStream,
    val binding: PlatformDrmSelectedVisitTracker.StreamBinding,
    val sourceAttempt: StockAttemptRetirement,
    internal val sourceLease: SourceStreamAdmissionIssuer.Stream,
    internal val tracker: PlatformDrmSelectedVisitTracker,
    val requestedTargetUs: Long,
    val sourceSeekUs: Long,
) {
    fun isCurrent(): Boolean = stream.isCurrentStockAdmission(sourceLease) && stream.stockAttemptRetirement() === sourceAttempt &&
        tracker.matches(witness.visitId, witness.outerPeriod, witness.selectedRevision, binding)
}

/** The rebuilt period has actually selected/searched the source at this returned position. */
@OptIn(UnstableApi::class)
internal class RestartRestoredSeekReceipt internal constructor(
    val original: RestartSourceSeekReceipt,
    val restoredStream: AdmittedSampleStream,
    val restoredBinding: PlatformDrmSelectedVisitTracker.StreamBinding,
    val restoredRevision: Long,
    val actualSourcePositionUs: Long,
    internal val sourceLease: SourceStreamAdmissionIssuer.Stream,
    internal val tracker: PlatformDrmSelectedVisitTracker,
) {
    fun isCurrent(): Boolean = restoredStream.isCurrentStockAdmission(sourceLease) &&
        tracker.matches(original.witness.visitId, restoredBinding.period, restoredRevision, restoredBinding)
}

/** Frozen old source/decoder acceptance and its source-owned seek proposal. */
internal data class FlacContinuationEvidence(val seek: RestartSourceSeekReceipt, val frozen: FrozenFlacFrontier)
