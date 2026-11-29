@file:androidx.annotation.OptIn(androidx.media3.common.util.UnstableApi::class)

package dev.usbdac.media3

import androidx.annotation.RestrictTo
import dev.usbdac.PlayerPcmProgress
import java.util.ArrayDeque

/** Co-observed transform ranges; resampler lookahead can overlap adjacent source blocks.
 * originalSource is the decoded PCM producer range; DSD bit spans remain in dsdSpan evidence. */
@RestrictTo(RestrictTo.Scope.LIBRARY_GROUP)
data class PlayerPcmTransformDependency(
    val occurrence: NativePcmOccurrence?,
    val stockOccurrenceToken: String?,
    val nativeBlock: NativePcmBlockKey?,
    val dsdSpan: DsdConversionSpanKey?,
    val ledgerEpoch: Long,
    val outputEpoch: Long,
    val converterGeneration: Long?,
    val originalSource: PcmFrameRange?,
    val playableIngested: PcmFrameRange,
    val generated: PcmFrameRange,
    val physicallyAccepted: PcmFrameRange?,
    val converterMayShareDependencies: Boolean,
    val capturedFutureInputEnd: Long? = null,
)

/** Compacted co-observed ranges; no source frame is inferred from a resampled wire frame. */
@RestrictTo(RestrictTo.Scope.LIBRARY_GROUP)
data class PlayerPcmTransformSummary(
    val nativeOccurrence: NativePcmOccurrence?, val dsdOccurrence: DsdOccurrenceKey?, val stockOccurrenceToken: String?,
    val originalSource: PcmFrameRange?, val playable: PcmFrameRange, val generated: PcmFrameRange, val physicallyAccepted: PcmFrameRange,
)

/** Bounded production metadata; it does not alter NativePcmEvent exact-source-byte observations. */
@RestrictTo(RestrictTo.Scope.LIBRARY_GROUP)
class PlayerPcmTransformDependencies(private val ledgerEpoch: Long,
    initialRecords: List<PlayerPcmTransformDependency> = emptyList(),
    initialSummaries: List<PlayerPcmTransformSummary> = emptyList()) {
    companion object { const val MAX_RECORDS = 8192; const val ACCOUNTED_RECORD_BYTES = 256 }
    private val records = ArrayDeque<PlayerPcmTransformDependency>()
    private val compacted = LinkedHashMap<Any, PlayerPcmTransformSummary>()
    private var reserved = 0
    private val dependencyWatermarks = java.util.IdentityHashMap<PlayerPcmTransformDependency, Long>()
    private var revoked = false
    init {
        require(ledgerEpoch >= 0 && initialRecords.size + initialSummaries.size <= MAX_RECORDS &&
            initialRecords.all { it.ledgerEpoch == ledgerEpoch })
        records.addAll(initialRecords)
        initialSummaries.forEach { summary ->
            val identity = summary.nativeOccurrence ?: summary.dsdOccurrence ?: summary.stockOccurrenceToken
                ?: throw IllegalArgumentException("transform summary lacks occurrence")
            compacted[identity to summary.physicallyAccepted.epoch] = summary
        }
    }

    /** Reserve before consuming a source slice or producing transform output. */
    @Synchronized fun reserve(): Boolean {
        if (revoked || records.size + compacted.size + reserved >= MAX_RECORDS) return false
        reserved++
        return true
    }
    /** Compact only records beyond converter history whose generated output is physically accepted. */
    @Synchronized fun compact(progress: PlayerPcmProgress) {
        if (revoked || progress.transformPoisoned || progress.pendingWireFrames != 0) return
        val accepted = progress.globalAcceptedWireFrames ?: return
        if (accepted != progress.generatedFrames) return
        while (records.isNotEmpty()) {
            val first = records.peekFirst() ?: return
            val dependencyEnd = first.capturedFutureInputEnd ?: if (first.originalSource?.frames?.let { it > 0 } == true)
                return else first.playableIngested.endExclusive
            if (first.generated.endExclusive > accepted || progress.sourceFrames < dependencyEnd ||
                progress.sourceFrames - dependencyEnd < progress.historyFrames.toLong()) return
            if (first.physicallyAccepted == null) return
            compactFirst(first)
        }
    }
    /** Freeze each prefix's generated watermark once future converter input can no longer depend on it. */
    @Synchronized fun compactFrontier(frontier: dev.usbdac.PlayerPcmTransformFrontier) {
        if (revoked || frontier.poisoned) return
        val accepted = frontier.globallyPhysicallyAcceptedThrough ?: return
        for (record in records) {
            if (record.converterGeneration != frontier.converterInstanceGeneration || dependencyWatermarks.containsKey(record)) continue
            val dependencyEnd = record.capturedFutureInputEnd ?: if (record.originalSource?.frames?.let { it > 0 } == true) {
                if (frontier.sourceSealed && frontier.tailComplete) {
                    dependencyWatermarks[record] = frontier.generatedThrough
                }
                continue
            } else record.playableIngested.endExclusive
            if (frontier.sourceFutureDependencyLowerBound >= dependencyEnd ||
                frontier.sourceSealed && frontier.tailComplete) dependencyWatermarks[record] = frontier.generatedThrough
        }
        while (records.isNotEmpty()) {
            val first = records.peekFirst() ?: return
            val watermark = dependencyWatermarks[first] ?: return
            if (accepted < watermark || first.physicallyAccepted == null) return
            compactFirst(first)
        }
    }
    private fun compactFirst(first: PlayerPcmTransformDependency) {
        val occurrence = first.occurrence ?: first.dsdSpan?.occurrence ?: first.stockOccurrenceToken ?: return
        val summaryKey = occurrence to first.outputEpoch
        val prior = compacted[summaryKey]
        val physical = first.physicallyAccepted ?: return
        val original = when {
            prior == null -> first.originalSource
            prior.originalSource != null && first.originalSource != null && prior.originalSource.endExclusive == first.originalSource.start ->
                PcmFrameRange(prior.originalSource.start, first.originalSource.endExclusive, PcmFrameDomain.SOURCE, ledgerEpoch)
            else -> null
        }
        compacted[summaryKey] = PlayerPcmTransformSummary(first.occurrence, first.dsdSpan?.occurrence, first.stockOccurrenceToken, original,
            PcmFrameRange(prior?.playable?.start ?: first.playableIngested.start, first.playableIngested.endExclusive, PcmFrameDomain.PLAYABLE, ledgerEpoch),
            PcmFrameRange(prior?.generated?.start ?: first.generated.start, first.generated.endExclusive, PcmFrameDomain.TRANSFORM, ledgerEpoch),
            PcmFrameRange(prior?.physicallyAccepted?.start ?: physical.start, physical.endExclusive, PcmFrameDomain.WIRE, first.outputEpoch))
        records.removeFirst()
        dependencyWatermarks.remove(first)
    }
    @Synchronized fun cancelReservation() { check(reserved > 0); reserved-- }
    @Synchronized fun commit(occurrence: NativePcmOccurrence?, nativeBlock: NativePcmBlockKey?,
        dsdSpan: DsdConversionSpanKey?, before: PlayerPcmProgress, after: PlayerPcmProgress,
        stockOccurrenceToken: String? = null, originalSource: PcmFrameRange? = null,
        frontier: dev.usbdac.PlayerPcmTransformFrontier? = null, capturedFutureInputEnd: Long? = null): PlayerPcmTransformDependency {
        check(!revoked && reserved > 0)
        require(before.outputEpoch == after.outputEpoch && before.sourceFrames <= after.sourceFrames &&
            before.generatedFrames <= after.generatedFrames && (occurrence != null || dsdSpan != null || !stockOccurrenceToken.isNullOrBlank()) &&
            (nativeBlock == null || nativeBlock.occurrence == occurrence) &&
            (originalSource == null || originalSource.domain == PcmFrameDomain.SOURCE && originalSource.epoch == ledgerEpoch) &&
            (capturedFutureInputEnd == null || capturedFutureInputEnd >= after.sourceFrames))
        val beforeAccepted = before.acceptedWireFrames
        val afterAccepted = after.acceptedWireFrames
        val physical = if (beforeAccepted != null && afterAccepted != null) {
            require(beforeAccepted <= afterAccepted)
            PcmFrameRange(beforeAccepted, afterAccepted, PcmFrameDomain.WIRE, after.outputEpoch)
        } else null
        val record = PlayerPcmTransformDependency(occurrence, stockOccurrenceToken, nativeBlock, dsdSpan, ledgerEpoch, after.outputEpoch,
            frontier?.converterInstanceGeneration, originalSource,
            PcmFrameRange(before.sourceFrames, after.sourceFrames, PcmFrameDomain.PLAYABLE, ledgerEpoch),
            PcmFrameRange(before.generatedFrames, after.generatedFrames, PcmFrameDomain.TRANSFORM, ledgerEpoch),
            physical, converterMayShareDependencies = true, capturedFutureInputEnd = capturedFutureInputEnd)
        reserved--
        records.addLast(record)
        return record
    }
    @Synchronized fun snapshot(): List<PlayerPcmTransformDependency> = records.toList()
    @Synchronized fun summaries(): List<PlayerPcmTransformSummary> = compacted.values.toList()
    /** Called only after dependent occurrences reach a proven terminal boundary. */
    @Synchronized fun retireThrough(record: PlayerPcmTransformDependency) {
        check(!revoked && records.any { it === record })
        while (records.isNotEmpty()) {
            if (records.removeFirst() === record) return
        }
        error("transform dependency is not pending")
    }
    @Synchronized fun cancel() { revoked = true; records.clear(); compacted.clear(); dependencyWatermarks.clear(); reserved = 0 }
}
