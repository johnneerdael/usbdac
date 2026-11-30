package dev.usbdac.player

import androidx.annotation.OptIn
import androidx.media3.common.C
import androidx.media3.common.Timeline
import androidx.media3.common.util.UnstableApi
import androidx.media3.exoplayer.analytics.AnalyticsListener
import androidx.media3.exoplayer.source.MediaSource
import kotlinx.coroutines.flow.MutableStateFlow
import kotlinx.coroutines.flow.StateFlow
import kotlinx.coroutines.flow.asStateFlow

/** Selected presentation identity, distinct from renderer read-ahead and source URLs. */
@OptIn(UnstableApi::class)
internal class PlatformDrmSelectedVisitTracker(private val onSelectionChanged: (Selected?) -> Unit = {}) {
    internal data class Selected(val visitId: Long, val period: MediaSource.MediaPeriodId,
        internal val windowUid: Any, internal val windowSequence: Long, val revision: Long)
    internal class ResetAlias internal constructor(internal val owner: PlatformDrmSelectedVisitTracker,
        internal val visitId: Long, internal val plan: PlatformFallbackPlan) {
        internal var restoredSourceOwner: SourceOwner? = null
    }
    /** Captured by the source owner when it binds a source or seek generation. */
    internal class SelectionFence internal constructor(internal val owner: PlatformDrmSelectedVisitTracker)
    /** Identity carried from a concrete source instance into its renderer-bound streams. */
    internal class SourceOwner internal constructor(internal val tracker: PlatformDrmSelectedVisitTracker,
        internal val sourceIdentity: Any, internal var fence: SelectionFence) {
        internal var retired = false
        internal var retirementRequested = false
        internal var retiredWindowWatermark = -1L
    }
    internal class StreamBinding internal constructor(internal val tracker: PlatformDrmSelectedVisitTracker,
        internal val source: SourceOwner, internal val period: MediaSource.MediaPeriodId, internal val stream: Any) {
        internal var retired = false
    }
    internal enum class OutputLeg { STOCK_PCM, NATIVE_PCM, DSD, STOCK_ENCODED, IEC }
    internal enum class OutputHistoryState { ACCEPTED, PROVEN_ZERO, UNKNOWN }
    private enum class Coverage { UNPROVEN, DECLARED_DRM_STOCK, CERTIFIED_CLEAR_STOCK }
    private data class OutputKey(val source: SourceOwner, val windowSequence: Long)
    private class OutputBucket {
        var accepted = false; var unknown = false; var parent: OutputBucket? = null
        var acceptedBytes = 0L; var retiredBindings = 0
        val bindings = java.util.IdentityHashMap<StreamBinding, Coverage>()
        var hadBinding = false; var retiredCoverageGood = true
        val encodedAttempts = LinkedHashMap<androidx.media3.common.Format, Int>()
        var encodedAttemptCount = 0; var encodedAttemptOverflow = false
        fun root(): OutputBucket { var current = this; while (current.parent != null) current = checkNotNull(current.parent); return current }
    }
    internal class OutputHistory internal constructor(internal val tracker: PlatformDrmSelectedVisitTracker,
        internal val binding: StreamBinding, val leg: OutputLeg, internal val bucketIdentity: Any) {
        internal var retired = false
    }
    internal class ZeroOutputWitness internal constructor(internal val tracker: PlatformDrmSelectedVisitTracker,
        internal val visitId: Long, internal val bucketIdentity: Any)
    internal class ExactAcceptedOutputWitness internal constructor(internal val tracker: PlatformDrmSelectedVisitTracker,
        internal val visitId: Long, internal val bucketIdentity: Any, internal val acceptedBytes: Long, internal val binding: StreamBinding)

    private val mutableSelected = MutableStateFlow<Selected?>(null)
    val selected: StateFlow<Selected?> = mutableSelected.asStateFlow()
    /** Callback is synchronous and must only update nonblocking state, without reentering this tracker. */
    private fun publish(value: Selected?) {
        if (mutableSelected.value == value) return
        mutableSelected.value = value
        onSelectionChanged(value)
        pruneOutputHistory()
    }
    private var nextVisit = 1L
    private var onVisitUnreachable: ((Long) -> Unit)? = null
    /** Callback is synchronous under the tracker lock and must not reenter the tracker. */
    @Synchronized fun bindVisitUnreachableListener(listener: (Long) -> Unit) {
        check(onVisitUnreachable == null); onVisitUnreachable = listener
    }
    @Synchronized fun unbindVisitUnreachableListener(listener: (Long) -> Unit): Boolean {
        if (onVisitUnreachable !== listener) return false
        onVisitUnreachable = null; return true
    }
    /** IDs at or below this frontier cannot be selected, resumed or reattached. */
    @Synchronized fun unreachableVisitFrontier(): Long {
        val reachable = ArrayList<Long>(visitOutput.size + 3)
        reachable.addAll(visitOutput.keys)
        mutableSelected.value?.let { reachable.add(it.visitId) }
        suspendedSeek?.let { reachable.add(it.visitId) }
        pendingAlias?.let { reachable.add(it.visitId) }
        return (reachable.minOrNull() ?: nextVisit) - 1
    }
    private var revision = 0L
    private var pendingAlias: ResetAlias? = null
    private var suspendedSeek: Selected? = null
    private var fence = SelectionFence(this)
    private data class PeriodOwner(val owner: SourceOwner, val fence: SelectionFence, val resetPlan: PlatformFallbackPlan? = null,
        val streams: java.util.IdentityHashMap<Any, StreamBinding> = java.util.IdentityHashMap(), var periodRetired: Boolean = false)
    private val periodOwners = linkedMapOf<MediaSource.MediaPeriodId, PeriodOwner>()
    private val sourceOwners = java.util.IdentityHashMap<Any, MutableSet<SourceOwner>>()
    private var sourceOwnerCount = 0
    private val outputBuckets = linkedMapOf<OutputKey, OutputBucket>()
    private val visitOutput = linkedMapOf<Long, OutputBucket>()
    private val outputLeases = java.util.Collections.newSetFromMap(java.util.IdentityHashMap<OutputHistory, Boolean>())
    private fun owns(source: SourceOwner): Boolean = sourceOwners[source.sourceIdentity]?.contains(source) == true
    @Synchronized fun selectionFence(): SelectionFence = fence

    /** Capture once at source construction, then carry this exact object with its streams. */
    @Synchronized fun bindSourceOwner(sourceIdentity: Any, capturedFence: SelectionFence): SourceOwner? {
        if (capturedFence !== fence || sourceOwnerCount >= 256) return null
        return SourceOwner(this, sourceIdentity, capturedFence).also { sourceOwners.getOrPut(sourceIdentity) { mutableSetOf() }.add(it); sourceOwnerCount++ }
    }

    /** Register only the outer ID delivered with the actual renderer-bound stream. */
    @Synchronized fun bindRendererStream(source: SourceOwner, outerPeriod: MediaSource.MediaPeriodId, stream: Any): StreamBinding? {
        if (source.tracker !== this || source.retired || source.retirementRequested || !owns(source)) return null
        val existed = periodOwners.containsKey(outerPeriod)
        if (!registerOuterPeriod(outerPeriod, source, source.fence)) return null
        return bindStream(source, outerPeriod, stream).also { if (it == null && !existed && periodOwners[outerPeriod]?.streams?.isEmpty() == true) periodOwners.remove(outerPeriod) }
    }

    @Synchronized fun bindResetRendererStream(source: SourceOwner, outerPeriod: MediaSource.MediaPeriodId,
        stream: Any, alias: ResetAlias, plan: PlatformFallbackPlan): StreamBinding? {
        if (source.tracker !== this || source.retired || source.retirementRequested || !owns(source)) return null
        val existing = periodOwners[outerPeriod]
        if (existing == null && pendingAlias == null && mutableSelected.value?.visitId == alias.visitId && alias.restoredSourceOwner === source) {
            if (!registerOuterPeriod(outerPeriod, source, source.fence)) return null
            return bindStream(source, outerPeriod, stream).also { if (it == null && periodOwners[outerPeriod]?.streams?.isEmpty() == true) periodOwners.remove(outerPeriod) }
        }
        if (existing == null && !registerResetOuterPeriod(outerPeriod, source, source.fence, alias, plan)) return null
        if (periodOwners[outerPeriod]?.let { it.owner === source && it.fence === source.fence && it.resetPlan === plan } != true) return null
        return bindStream(source, outerPeriod, stream).also { if (it == null && existing == null && periodOwners[outerPeriod]?.streams?.isEmpty() == true) periodOwners.remove(outerPeriod) }
    }

    private fun bindStream(source: SourceOwner, period: MediaSource.MediaPeriodId, stream: Any): StreamBinding? {
        val bound = periodOwners[period] ?: return null
        if (bound.owner !== source || bound.periodRetired || bound.streams.size >= 64 && !bound.streams.containsKey(stream)) return null
        bound.streams[stream]?.let { return it }
        val key = OutputKey(source, period.windowSequenceNumber)
        if (!outputBuckets.containsKey(key) && period.windowSequenceNumber <= source.retiredWindowWatermark) return null
        val bucket = outputBuckets[key] ?: run { if (outputBuckets.size >= 256) return null; OutputBucket().also { outputBuckets[key] = it } }
        return StreamBinding(this, source, period, stream).also { bound.streams[stream] = it; bucket.root().bindings[it] = Coverage.UNPROVEN; bucket.root().hadBinding = true }
    }

    /** Enroll the exact stream/period output before that renderer can accept data. */
    @Synchronized fun beginOutputHistory(binding: StreamBinding, leg: OutputLeg): OutputHistory? {
        val owner = periodOwners[binding.period] ?: return null
        if (binding.tracker !== this || binding.retired || owner.owner !== binding.source || owner.streams[binding.stream] !== binding) return null
        val key = OutputKey(binding.source, binding.period.windowSequenceNumber)
        val bucket = outputBuckets[key] ?: run {
            if (outputBuckets.size >= 256) return null
            OutputBucket().also { outputBuckets[key] = it }
        }
        bucket.root().bindings[binding] = Coverage.UNPROVEN
        if (outputLeases.size >= 1024) return null
        mutableSelected.value?.takeIf { it.windowSequence == binding.period.windowSequenceNumber && periodOwners[it.period]?.owner === binding.source }?.let { selected ->
            mergeOutput(selected.visitId, bucket)
        }
        return OutputHistory(this, binding, leg, bucket).also(outputLeases::add)
    }
    /** Attempts belong to the source/outer sequence even before analytics selects its visit. */
    @Synchronized fun consumeEncodedAttempt(binding: StreamBinding, format: androidx.media3.common.Format, native: Boolean): Boolean {
        val owner = periodOwners[binding.period] ?: return false
        if (binding.tracker !== this || binding.retired || owner.owner !== binding.source || owner.streams[binding.stream] !== binding) return false
        val root = outputBuckets[OutputKey(binding.source, binding.period.windowSequenceNumber)]?.root() ?: return false
        val bit = if (native) 2 else 1
        val current = root.encodedAttempts[format] ?: 0
        if (root.encodedAttemptOverflow || root.encodedAttemptCount >= 16 || current and bit != 0) return false
        root.encodedAttempts[format] = current or bit; root.encodedAttemptCount++
        return true
    }
    @Synchronized fun encodedAttempts(visitId: Long): List<Pair<androidx.media3.common.Format, Boolean>>? {
        val root = visitOutput[visitId]?.root() ?: return null
        if (root.encodedAttemptOverflow) return null
        return root.encodedAttempts.flatMap { (format, bits) -> listOfNotNull(if (bits and 1 != 0) format to false else null,
            if (bits and 2 != 0) format to true else null) }
    }

    /** Router calls only after the declared-DRM stock lease is bound and before renderer enable. */
    @Synchronized fun sealStockOutputEnrollment(history: OutputHistory): Boolean {
        val source = history.binding.stream as? AdmittedSampleStream
        if (history.tracker !== this || history.retired || history !in outputLeases || history.leg != OutputLeg.STOCK_PCM ||
            source == null || !source.platformProtectedItem || !source.hasTrustedStockAdmission()) return false
        val owner = periodOwners[history.binding.period] ?: return false
        if (owner.streams[history.binding.stream] !== history.binding || history.binding.retired) return false
        (history.bucketIdentity as OutputBucket).root().bindings[history.binding] = Coverage.DECLARED_DRM_STOCK
        return true
    }
    /** Separate from DRM: a real upstream encoded authority must certify this clear stream. */
    @Synchronized fun sealEncodedStockOutputEnrollment(history: OutputHistory): Boolean {
        val source = history.binding.stream as? AdmittedSampleStream ?: return false
        if (history.tracker !== this || history.retired || history !in outputLeases || history.leg != OutputLeg.STOCK_PCM ||
            source.platformProtectedItem || !source.hasTrustedStockAdmission() || !source.hasCertifiedEncodedAuthority()) return false
        val owner = periodOwners[history.binding.period] ?: return false
        if (owner.streams[history.binding.stream] !== history.binding || history.binding.retired) return false
        (history.bucketIdentity as OutputBucket).root().bindings[history.binding] = Coverage.CERTIFIED_CLEAR_STOCK
        return true
    }

    /** Positive acceptance is retained even if the visit is not selected yet. */
    @Synchronized fun recordOutput(history: OutputHistory, amount: Long): Boolean {
        if (history.tracker !== this || history.retired || history !in outputLeases || amount <= 0) return false
        val bucket = (history.bucketIdentity as OutputBucket).root()
        bucket.accepted = true
        bucket.acceptedBytes = try { Math.addExact(bucket.acceptedBytes, amount) } catch (_: ArithmeticException) { bucket.unknown = true; return false }
        return true
    }
    @Synchronized fun markOutputHistoryUnknown(history: OutputHistory) {
        if (history.tracker === this && !history.retired && history in outputLeases) (history.bucketIdentity as OutputBucket).root().unknown = true
    }
    @Synchronized fun invalidateOutputCoverage(binding: StreamBinding) {
        if (binding.tracker !== this || binding.retired) return
        outputBuckets[OutputKey(binding.source, binding.period.windowSequenceNumber)]?.root()?.bindings?.set(binding, Coverage.UNPROVEN)
    }
    @Synchronized fun retireOutputHistory(history: OutputHistory) {
        if (history.tracker === this && !history.retired && outputLeases.remove(history)) { history.retired = true; foldRetiredBinding(history.binding); pruneOutputHistory() }
    }
    /** Missing or incomplete leg enrollment can never be a positive-zero witness. */
    @Synchronized fun outputHistory(visitId: Long): OutputHistoryState {
        val bucket = visitOutput[visitId] ?: return OutputHistoryState.UNKNOWN
        val root = bucket.root()
        return when { root.accepted -> OutputHistoryState.ACCEPTED
            !root.unknown && root.hadBinding && root.retiredCoverageGood && root.bindings.all { (binding, covered) ->
                val source = binding.stream as? AdmittedSampleStream
                covered != Coverage.UNPROVEN && (binding.retired || source != null && source.hasTrustedStockAdmission() &&
                    (covered != Coverage.CERTIFIED_CLEAR_STOCK || source.hasCertifiedEncodedAuthority()))
            } -> OutputHistoryState.PROVEN_ZERO
            else -> OutputHistoryState.UNKNOWN }
    }
    @Synchronized fun captureZeroOutput(visitId: Long): ZeroOutputWitness? {
        if (outputHistory(visitId) != OutputHistoryState.PROVEN_ZERO) return null
        return ZeroOutputWitness(this, visitId, checkNotNull(visitOutput[visitId]).root())
    }
    /** Recheck sticky evidence after teardown; it cannot upgrade an initially unknown history. */
    @Synchronized fun zeroOutputStillValid(witness: ZeroOutputWitness): Boolean {
        if (witness.tracker !== this) return false
        val root = (witness.bucketIdentity as OutputBucket).root()
        return visitOutput[witness.visitId]?.root() === root && !root.accepted && !root.unknown && root.hadBinding &&
            root.retiredCoverageGood && root.bindings.values.all { it != Coverage.UNPROVEN }
    }
    /** Exact accepted interval is eligible only when every byte belongs to one observed stock binding. */
    @Synchronized fun captureExactAcceptedOutput(visitId: Long, binding: StreamBinding, expectedBytes: Long): ExactAcceptedOutputWitness? {
        val root = visitOutput[visitId]?.root() ?: return null
        if (expectedBytes <= 0 || root.unknown || !root.accepted || root.acceptedBytes != expectedBytes || root.retiredBindings != 0 ||
            root.bindings.size != 1 || root.bindings[binding] != Coverage.DECLARED_DRM_STOCK || binding.retired ||
            (binding.stream as? AdmittedSampleStream)?.hasTrustedStockAdmission() != true) return null
        return ExactAcceptedOutputWitness(this, visitId, root, expectedBytes, binding)
    }
    @Synchronized fun acceptedOutputStillValid(witness: ExactAcceptedOutputWitness): Boolean {
        if (witness.tracker !== this) return false
        val root = (witness.bucketIdentity as OutputBucket).root()
        return visitOutput[witness.visitId]?.root() === root && !root.unknown && root.accepted && root.acceptedBytes == witness.acceptedBytes
    }
    /** Retire only once no period or output lease can still add evidence to this visit. */
    @Synchronized fun retireOutputVisit(visitId: Long): Boolean {
        val root = visitOutput[visitId]?.root() ?: return false
        if (mutableSelected.value?.visitId == visitId || suspendedSeek?.visitId == visitId || pendingAlias?.visitId == visitId) return false
        if (outputLeases.any { (it.bucketIdentity as OutputBucket).root() === root }) return false
        if (periodOwners.any { (period, owner) -> outputBuckets[OutputKey(owner.owner, period.windowSequenceNumber)]?.root() === root }) return false
        if (visitOutput.any { (id, bucket) -> id != visitId && bucket.root() === root }) return false
        visitOutput.remove(visitId)
        outputBuckets.entries.removeAll { entry ->
            if (entry.value.root() !== root) false else { entry.key.source.retiredWindowWatermark = maxOf(entry.key.source.retiredWindowWatermark, entry.key.windowSequence); true }
        }
        onVisitUnreachable?.invoke(visitId)
        return true
    }
    private fun pruneOutputHistory() {
        visitOutput.keys.toList().forEach { retireOutputVisit(it) }
        val activeRoots = visitOutput.values.map { it.root() }.toSet()
        val leasedRoots = outputLeases.map { (it.bucketIdentity as OutputBucket).root() }.toSet()
        val periodRoots = periodOwners.mapNotNull { (period, owner) -> outputBuckets[OutputKey(owner.owner, period.windowSequenceNumber)]?.root() }.toSet()
        outputBuckets.entries.removeAll { entry ->
            val root = entry.value.root()
            if (root !in activeRoots && root !in leasedRoots && root !in periodRoots) {
                entry.key.source.retiredWindowWatermark = maxOf(entry.key.source.retiredWindowWatermark, entry.key.windowSequence); true
            } else false
        }
    }
    private fun mergeOutput(visitId: Long, bucket: OutputBucket) {
        val target = bucket.root()
        val previous = visitOutput[visitId]?.root()
        if (previous != null && previous !== target) {
            target.accepted = target.accepted || previous.accepted
            target.acceptedBytes = try { Math.addExact(target.acceptedBytes, previous.acceptedBytes) } catch (_: ArithmeticException) { target.unknown = true; 0L }
            target.retiredBindings = try { Math.addExact(target.retiredBindings, previous.retiredBindings) } catch (_: ArithmeticException) { target.unknown = true; Int.MAX_VALUE }
            target.unknown = target.unknown || previous.unknown
            previous.bindings.forEach { (binding, covered) -> target.bindings[binding] = covered }
            target.hadBinding = target.hadBinding || previous.hadBinding
            target.retiredCoverageGood = target.retiredCoverageGood && previous.retiredCoverageGood
            target.encodedAttemptCount += previous.encodedAttemptCount
            target.encodedAttemptOverflow = target.encodedAttemptOverflow || previous.encodedAttemptOverflow || target.encodedAttemptCount > 16
            previous.encodedAttempts.forEach { (format, bits) ->
                val existing = target.encodedAttempts[format] ?: 0
                if (existing and bits != 0) target.encodedAttemptOverflow = true
                if (existing == 0 && target.encodedAttempts.size >= 16) target.encodedAttemptOverflow = true
                else target.encodedAttempts[format] = existing or bits
            }
            previous.parent = target
        }
        visitOutput[visitId] = target
    }
    private fun foldRetiredBinding(binding: StreamBinding) {
        if (!binding.retired || outputLeases.any { it.binding === binding }) return
        val bucket = outputBuckets[OutputKey(binding.source, binding.period.windowSequenceNumber)]?.root() ?: return
        val covered = bucket.bindings.remove(binding) ?: return
        bucket.retiredBindings = try { Math.addExact(bucket.retiredBindings, 1) } catch (_: ArithmeticException) { bucket.unknown = true; Int.MAX_VALUE }
        if (covered == Coverage.UNPROVEN) bucket.retiredCoverageGood = false
    }

    /** Rebind a retained source only after its actual seek acknowledgement. */
    @Synchronized fun acknowledgeSourceSeek(source: SourceOwner, outerPeriod: MediaSource.MediaPeriodId,
        previousFence: SelectionFence, nextFence: SelectionFence): Boolean {
        if (source.tracker !== this || source.retired || !owns(source) || source.fence !== previousFence) return false
        if (!rebindAfterAcknowledgedSeek(outerPeriod, source, previousFence, nextFence)) return false
        source.fence = nextFence
        return true
    }

    /** The renderer retires its exact stream binding after its last owner releases it. */
    @Synchronized fun retireRendererStream(binding: StreamBinding): Boolean {
        if (binding.tracker !== this || binding.retired) return false
        val bound = periodOwners[binding.period] ?: return false
        if (bound.owner !== binding.source || bound.streams[binding.stream] !== binding) return false
        binding.retired = true; bound.streams.remove(binding.stream)
        foldRetiredBinding(binding)
        val selected = mutableSelected.value
        if (selected?.period == binding.period) {
            if (bound.streams.isEmpty()) publish(null)
            else { check(revision < Long.MAX_VALUE); publish(selected.copy(revision = ++revision)) }
        }
        prunePeriod(binding.period, bound)
        return true
    }

    /** The source separately acknowledges real retirement of the outer period. */
    @Synchronized fun retireOuterPeriod(source: SourceOwner, outerPeriod: MediaSource.MediaPeriodId): Boolean {
        val bound = periodOwners[outerPeriod] ?: return false
        if (source.tracker !== this || source.retired || !owns(source) || bound.owner !== source || bound.periodRetired) return false
        bound.periodRetired = true
        prunePeriod(outerPeriod, bound)
        return true
    }

    private fun prunePeriod(period: MediaSource.MediaPeriodId, bound: PeriodOwner) {
        if (!bound.periodRetired || bound.streams.isNotEmpty()) return
        if (mutableSelected.value?.period == period) publish(null)
        periodOwners.remove(period)
        finishSourceRetirement(bound.owner)
        pruneOutputHistory()
    }

    /** Call after the actual source/period ownership is retired, never on a speculative switch. */
    @Synchronized fun retireSourceOwner(source: SourceOwner): Boolean {
        if (source.tracker !== this || source.retired || !owns(source)) return false
        source.retirementRequested = true
        return finishSourceRetirement(source)
    }
    private fun finishSourceRetirement(source: SourceOwner): Boolean {
        if (!source.retirementRequested) return false
        if (periodOwners.values.any { it.owner === source }) return false
        source.retired = true
        val generations = sourceOwners[source.sourceIdentity] ?: return false
        generations.remove(source); sourceOwnerCount--; if (generations.isEmpty()) sourceOwners.remove(source.sourceIdentity)
        pruneOutputHistory()
        return true
    }

    /** Register an actual outer period using the fence captured by its source owner. */
    private fun registerOuterPeriod(period: MediaSource.MediaPeriodId, owner: SourceOwner, sourceFence: SelectionFence): Boolean {
        if (sourceFence !== fence || period.windowSequenceNumber < 0) return false
        val existing = periodOwners[period]
        if (existing != null) return existing.owner === owner && existing.fence === sourceFence
        if (periodOwners.size >= 256) return false
        periodOwners[period] = PeriodOwner(owner, sourceFence)
        return true
    }

    /** The reset source owner calls this only for the plan's proven restored item. */
    private fun registerResetOuterPeriod(period: MediaSource.MediaPeriodId, owner: SourceOwner,
        sourceFence: SelectionFence, alias: ResetAlias, plan: PlatformFallbackPlan): Boolean {
        if (sourceFence !== fence || pendingAlias !== alias || alias.owner !== this || alias.plan !== plan || alias.restoredSourceOwner !== owner ||
            plan.snapshot.visitId != alias.visitId || period.windowSequenceNumber < 0 || periodOwners.containsKey(period) || periodOwners.size >= 256) return false
        periodOwners[period] = PeriodOwner(owner, sourceFence, plan)
        return true
    }

    /** Rebind only after the source owner has acknowledged the seek on this exact period. */
    private fun rebindAfterAcknowledgedSeek(period: MediaSource.MediaPeriodId, owner: SourceOwner,
        previousFence: SelectionFence, nextFence: SelectionFence): Boolean {
        val existing = periodOwners[period] ?: return false
        if (existing.owner !== owner || existing.fence !== previousFence || nextFence !== fence) return false
        periodOwners[period] = existing.copy(fence = nextFence)
        return true
    }

    /** Never substitutes the currently active fence for an unregistered event. */
    @Synchronized fun selectRegistered(event: AnalyticsListener.EventTime): Selected? {
        val period = event.currentMediaPeriodId
        val owner = period?.let { periodOwners[it] }
        if (owner == null || owner.streams.isEmpty() || owner.owner.retired) return null
        val pending = pendingAlias
        if (pending != null) {
            val plan = owner.resetPlan ?: return null
            return selectResetAlias(event, pending, plan, owner.fence)
        }
        return select(event, owner.fence)
    }

    /** Invalidate before source replacement/seek intent, not after an asynchronous callback. */
    @Synchronized fun clear() {
        pendingAlias = null
        suspendedSeek = null
        fence = SelectionFence(this)
        publish(null)
    }

    /** Fence output reports immediately while preserving a same-window seek visit. */
    @Synchronized fun invalidateSeek() {
        suspendedSeek = mutableSelected.value ?: suspendedSeek
        pendingAlias = null
        fence = SelectionFence(this)
        publish(null)
    }

    /** Called only for the currently selected event, using currentTimeline/currentMediaPeriodId. */
    private fun select(event: AnalyticsListener.EventTime, sourceFence: SelectionFence): Selected? {
        if (sourceFence !== fence) return null
        return select(event, null)
    }

    /** Reserve a single alias for the coordinator's actual, already selected reset plan. */
    @Synchronized fun prepareResetAlias(plan: PlatformFallbackPlan): ResetAlias? {
        val current = mutableSelected.value ?: return null
        if (plan.snapshot.visitId != current.visitId || pendingAlias != null) return null
        return ResetAlias(this, current.visitId, plan).also { pendingAlias = it }
    }
    @Synchronized fun cancelResetAlias(alias: ResetAlias) {
        if (pendingAlias === alias) { pendingAlias = null; pruneOutputHistory() }
    }

    /** The reset owner calls this at the actual replacement boundary. */
    @Synchronized fun invalidateForReset(alias: ResetAlias): SelectionFence? {
        val current = mutableSelected.value
        if (alias.owner !== this || pendingAlias !== alias || (current != null && current.visitId != alias.visitId)) return null
        suspendedSeek = null
        publish(null)
        fence = SelectionFence(this)
        return fence
    }

    /** Called by the reset coordinator after it creates and identifies the plan's restored source. */
    @Synchronized fun bindRestoredSource(alias: ResetAlias, plan: PlatformFallbackPlan, sourceOwner: SourceOwner): Boolean {
        if (sourceOwner.tracker !== this || sourceOwner.retired || sourceOwner.fence !== fence || !owns(sourceOwner) ||
            alias.owner !== this || pendingAlias !== alias || alias.plan !== plan || alias.restoredSourceOwner != null || mutableSelected.value != null) return false
        alias.restoredSourceOwner = sourceOwner
        return true
    }

    /** The reset owner must prove this event is its restored source before using its one-shot alias. */
    @Synchronized fun selectResetAlias(event: AnalyticsListener.EventTime, alias: ResetAlias, plan: PlatformFallbackPlan, sourceFence: SelectionFence): Selected? {
        if (sourceFence !== fence || alias.owner !== this || pendingAlias !== alias || alias.plan !== plan || plan.snapshot.visitId != alias.visitId) return null
        val period = event.currentMediaPeriodId ?: return null
        val bound = periodOwners[period] ?: return null
        if (bound.fence !== sourceFence || bound.resetPlan !== plan || bound.streams.isEmpty() || bound.owner.retired) return null
        val selected = select(event, alias)
        if (selected != null) pendingAlias = null
        return selected
    }

    private fun select(event: AnalyticsListener.EventTime, alias: ResetAlias?): Selected? {
        val period = event.currentMediaPeriodId
        val timeline = event.currentTimeline
        val index = period?.let { timeline.getIndexOfPeriod(it.periodUid) } ?: C.INDEX_UNSET
        if (period == null || period.windowSequenceNumber < 0 || index == C.INDEX_UNSET ||
            timeline.getPeriod(index, Timeline.Period(), true).windowIndex != event.currentWindowIndex ||
            event.currentWindowIndex !in 0 until timeline.windowCount) {
            publish(null)
            if (alias == null) pendingAlias = null
            return null
        }
        val windowUid = timeline.getWindow(event.currentWindowIndex, Timeline.Window()).uid
        val previous = mutableSelected.value ?: suspendedSeek
        if (alias == null && mutableSelected.value != null && previous != null && previous.period == period && previous.windowUid == windowUid) return previous
        val sameVisit = previous != null && previous.windowUid == windowUid && previous.windowSequence == period.windowSequenceNumber
        val visit = when {
            alias != null -> alias.visitId
            sameVisit -> checkNotNull(previous).visitId
            else -> { check(nextVisit < Long.MAX_VALUE); nextVisit++ }
        }
        check(revision < Long.MAX_VALUE)
        val current = Selected(visit, period, windowUid, period.windowSequenceNumber, ++revision)
        val bindingOwner = periodOwners[period]?.owner
        val key = bindingOwner?.let { OutputKey(it, period.windowSequenceNumber) }
        val bucket = key?.let { outputBuckets[it] }
        if (bucket != null) mergeOutput(visit, bucket)
        suspendedSeek = null
        publish(current)
        if (alias == null && !sameVisit) pendingAlias = null
        return current
    }

    /** The renderer/output owner must provide the exact selected outer MediaPeriodId. */
    @Synchronized fun matches(visitId: Long, period: MediaSource.MediaPeriodId, selectedRevision: Long, binding: StreamBinding): Boolean {
        val current = mutableSelected.value ?: return false
        val owner = periodOwners[period] ?: return false
        return current.visitId == visitId && current.period == period && current.revision == selectedRevision &&
            binding.tracker === this && !binding.retired && binding.period == period && owner.owner === binding.source && owner.streams[binding.stream] === binding
    }
    @Synchronized fun isBindingLive(binding: StreamBinding): Boolean {
        val owner = periodOwners[binding.period] ?: return false
        return binding.tracker === this && !binding.retired && owner.owner === binding.source && owner.streams[binding.stream] === binding
    }
}
