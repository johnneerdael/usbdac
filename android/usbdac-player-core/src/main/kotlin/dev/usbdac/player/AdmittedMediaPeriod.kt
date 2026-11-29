package dev.usbdac.player

import androidx.annotation.OptIn
import androidx.media3.common.util.UnstableApi
import androidx.media3.common.C
import androidx.media3.exoplayer.source.MediaPeriod
import androidx.media3.exoplayer.source.SampleStream
import androidx.media3.exoplayer.trackselection.ExoTrackSelection
import java.util.IdentityHashMap

@OptIn(UnstableApi::class)
internal class AdmittedMediaPeriod(internal val child: MediaPeriod, private val iecSource: IecAdmittedSource? = null,
    private val terminalTracker: NativeTerminalPositionTracker? = null, private val platformOutputReady: Boolean = false,
    private val stockOnly: Boolean = false, private val platformProtectedItem: Boolean = false,
    private val visitTracker: PlatformDrmSelectedVisitTracker? = null,
    private val sourceOwner: PlatformDrmSelectedVisitTracker.SourceOwner? = null,
    private val admission: SourceStreamAdmissionIssuer? = null,
    private val restart: PlayerMediaSourceFactory.RestartSourceContext? = null,
    private val configuredIecIdentity: ConfiguredIecSourceIdentity? = null) : MediaPeriod by child {
    private val visitStreams = java.util.Collections.newSetFromMap(IdentityHashMap<AdmittedSampleStream, Boolean>())
    private val activeStreams = java.util.Collections.newSetFromMap(IdentityHashMap<AdmittedSampleStream, Boolean>())
    private val boundOuterPeriods = linkedSetOf<androidx.media3.exoplayer.source.MediaSource.MediaPeriodId>()
    private var lastAppliedSourcePositionUs: Long? = null
    private var lastRequestedSourcePositionUs: Long? = null
    internal fun planRestartSeek(stream: AdmittedSampleStream, witness: RestartFiniteSeekableWitness, targetUs: Long): RestartSourceSeekReceipt? {
        if (stream !in activeStreams || targetUs !in 0..witness.durationUs || !stream.hasTrustedStockAdmission()) return null
        val binding = stream.visitBinding(witness.outerPeriod) ?: return null
        if (visitTracker?.matches(witness.visitId, witness.outerPeriod, witness.selectedRevision, binding) != true) return null
        val sourceLease = stream.captureStockAdmission() ?: return null
        val attempt = stream.stockAttemptRetirement() ?: return null
        val adjusted = try { child.getAdjustedSeekPositionUs(targetUs, androidx.media3.exoplayer.SeekParameters.PREVIOUS_SYNC) }
            catch (_: RuntimeException) { return null }
        if (adjusted !in 0..targetUs || !stream.isCurrentStockAdmission(sourceLease) ||
            visitTracker?.matches(witness.visitId, witness.outerPeriod, witness.selectedRevision, binding) != true) return null
        return RestartSourceSeekReceipt(witness, this, stream, binding, attempt, sourceLease, checkNotNull(visitTracker), targetUs, adjusted)
    }
    internal fun acknowledgeRestoredSeek(stream: AdmittedSampleStream, outer: androidx.media3.exoplayer.source.MediaSource.MediaPeriodId): RestartRestoredSeekReceipt? {
        val context = restart ?: return null
        val continuation = context.plan.continuation as? PlatformFallbackContinuation.AfterOutput ?: return null
        val old = (continuation.rendererEvidence as? FlacContinuationEvidence)?.seek ?: return null
        if (stream !in activeStreams || context.trackGate.state() != RestartTrackGate.State.READY) return null
        val position = lastAppliedSourcePositionUs ?: return null
        val requested = try { Math.multiplyExact(continuation.seekPositionMs, 1000L) } catch (_: ArithmeticException) { return null }
        if (lastRequestedSourcePositionUs != requested) return null
        if (position !in 0..old.requestedTargetUs || position > old.sourceSeekUs) return null
        val binding = stream.visitBinding(outer) ?: return null
        val tracker = visitTracker ?: return null
        val selected = tracker.selected.value ?: return null
        if (selected.visitId != old.witness.visitId || selected.revision <= old.witness.selectedRevision ||
            !tracker.matches(selected.visitId, outer, selected.revision, binding)) return null
        val lease = stream.captureStockAdmission() ?: return null
        return RestartRestoredSeekReceipt(old, stream, binding, selected.revision, position, lease, tracker)
    }
    internal fun releaseVisitAliases() {
        visitStreams.forEach { it.releaseSourceStream() }
        if (sourceOwner != null) boundOuterPeriods.forEach { visitTracker?.retireOuterPeriod(sourceOwner, it) }
        boundOuterPeriods.clear()
        visitStreams.clear()
        activeStreams.clear()
    }
    override fun prepare(callback: MediaPeriod.Callback, positionUs: Long) {
        child.prepare(object : MediaPeriod.Callback {
            override fun onPrepared(mediaPeriod: MediaPeriod) = callback.onPrepared(this@AdmittedMediaPeriod)
            override fun onContinueLoadingRequested(source: MediaPeriod) = callback.onContinueLoadingRequested(this@AdmittedMediaPeriod)
        }, positionUs)
    }
    override fun selectTracks(selections: Array<out ExoTrackSelection?>, mayRetainStreamFlags: BooleanArray,
        streams: Array<SampleStream?>, streamResetFlags: BooleanArray, positionUs: Long): Long {
        val old = IdentityHashMap<SampleStream, AdmittedSampleStream>()
        val children = Array<SampleStream?>(streams.size) { i ->
            (streams[i] as? AdmittedSampleStream)?.also { old[it.child] = it }?.child
        }
        val result = child.selectTracks(selections, mayRetainStreamFlags, children, streamResetFlags, positionUs)
        lastRequestedSourcePositionUs = positionUs
        lastAppliedSourcePositionUs = result
        val nextActive = java.util.Collections.newSetFromMap(IdentityHashMap<AdmittedSampleStream, Boolean>())
        for (i in streams.indices) streams[i] = children[i]?.let { childStream ->
            val wrapper = old[childStream] ?: AdmittedSampleStream(childStream, iecSource?.forStream(), platformOutputReady, stockOnly, platformProtectedItem, visitTracker, sourceOwner, admission, { boundOuterPeriods.add(it) }, restart,
                { stream, witness, target -> planRestartSeek(stream, witness, target) }, { stream, outer -> acknowledgeRestoredSeek(stream, outer) }, configuredIecIdentity).also(visitStreams::add)
            if (streamResetFlags[i] && old[childStream] != null) wrapper.stageAdmissionRebind(result)
            nextActive.add(wrapper)
            wrapper
        }.also { (it as? AdmittedSampleStream)?.setNativeSeekIntentScope(terminalTracker) }
        activeStreams.filter { it !in nextActive }.forEach { it.invalidateAdmission() }
        activeStreams.clear(); activeStreams.addAll(nextActive)
        return result
    }
    override fun seekToUs(positionUs: Long): Long {
        activeStreams.forEach { it.invalidateAdmission() }
        val result = child.seekToUs(positionUs)
        lastRequestedSourcePositionUs = positionUs
        lastAppliedSourcePositionUs = result
        activeStreams.forEach { it.stageAdmissionRebind(result) }
        return result
    }
    override fun readDiscontinuity(): Long {
        val result = child.readDiscontinuity()
        if (result != C.TIME_UNSET) { lastRequestedSourcePositionUs = null; lastAppliedSourcePositionUs = result; activeStreams.forEach { it.invalidateAdmission(); it.stageAdmissionRebind(result) } }
        return result
    }
}
