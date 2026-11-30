package dev.usbdac.formats.essential

import android.os.Handler
import android.os.Looper
import androidx.annotation.OptIn
import androidx.media3.common.C
import androidx.media3.common.MediaItem
import androidx.media3.common.Timeline
import androidx.media3.common.util.UnstableApi
import androidx.media3.datasource.DataSource
import androidx.media3.datasource.DataSpec
import androidx.media3.datasource.TransferListener
import androidx.media3.exoplayer.LoadingInfo
import androidx.media3.exoplayer.SeekParameters
import androidx.media3.exoplayer.source.CompositeMediaSource
import androidx.media3.exoplayer.source.DefaultMediaSourceFactory
import androidx.media3.exoplayer.source.ForwardingTimeline
import androidx.media3.exoplayer.source.MediaPeriod
import androidx.media3.exoplayer.source.MediaSource
import androidx.media3.exoplayer.source.SampleStream
import androidx.media3.exoplayer.source.SinglePeriodTimeline
import androidx.media3.exoplayer.source.TrackGroupArray
import androidx.media3.exoplayer.trackselection.ExoTrackSelection
import androidx.media3.exoplayer.upstream.Allocator
import androidx.media3.exoplayer.upstream.Loader
import java.io.IOException
import java.util.concurrent.atomic.AtomicBoolean

/** Stable occurrence and admitted child; no source bytes are read on the playback thread. */
@OptIn(UnstableApi::class)
internal class RoutingMediaSource(private val item: MediaItem, private val dataSources: DataSource.Factory, private val onDecision: (dev.usbdac.player.SourceDecision) -> Unit,
    private val observation: dev.usbdac.media3.NativePcmObservationChannel?,
    private val defaultOrigin: dev.usbdac.player.DefaultDataSourceOrigin? = null,
    private val backends: List<NativeAudioBackendRegistration> = emptyList(),
    private val periodLifetime: NativePeriodLifetime? = null,
    private val retirementRegistry: dev.usbdac.player.PlaybackRetirementRegistry? = null,
    private val stockSourceFactory: ((androidx.media3.datasource.DataSource.Factory) -> MediaSource.Factory)? = null,
    private val routeProvider: dev.usbdac.player.PlaybackRouteProvider? = null,
    private val admissionScope: dev.usbdac.player.BuiltinSourceAdmissionScope? = null) : CompositeMediaSource<Int>() {
    private var admissionSource: dev.usbdac.player.RoutedSourceAdmission? = null
    private val queueOccurrenceToken = java.util.UUID.randomUUID().toString()
    private var transferListener: TransferListener? = null
    private val periods = linkedSetOf<RoutingPeriod>()
    private val children = RoutingChildren<RoutingPeriod>()
    private var timelineOwner: RoutingPeriod? = null
    override fun getMediaItem() = item
    override fun prepareSourceInternal(mediaTransferListener: TransferListener?) {
        admissionSource = admissionScope?.routedSource(this)
        super.prepareSourceInternal(mediaTransferListener)
        transferListener = mediaTransferListener
        refreshSourceInfo(SinglePeriodTimeline(C.TIME_UNSET, false, false, false, null, item))
    }
    override fun createPeriod(id: MediaSource.MediaPeriodId, allocator: Allocator, startPositionUs: Long): MediaPeriod {
        val occurrence = dev.usbdac.media3.NativePcmOccurrence(observation?.observerToken ?: "unobserved-${java.util.UUID.randomUUID()}",
            java.util.UUID.randomUUID().toString(), queueOccurrenceToken, id, null, 0, 0)
        check(periodLifetime?.acquire() != false) { "Player extension is retiring" }
        var claim: NativePreparationClaim? = null
        var constructed: RoutingPeriod? = null
        var rootTicket: dev.usbdac.player.PlaybackRetirementTicket? = null
        var loaderTicket: dev.usbdac.player.PlaybackRetirementTicket? = null
        return try {
            claim = periodLifetime?.registerPreparation(occurrence)
            rootTicket = retirementRegistry?.register("ROUTING_HOST_ROOT")
            loaderTicket = retirementRegistry?.register("ROUTING_PREFLIGHT_LOADER")
            RoutingPeriod(id, allocator, occurrence, claim, rootTicket, loaderTicket).also {
                constructed = it
                observation?.registerOccurrence(occurrence)
                periods.add(it)
                if (timelineOwner == null) timelineOwner = it
            }
        }
        catch (failure: Throwable) {
            if (constructed == null) { rootTicket?.releaseRequested(); rootTicket?.quiescent(); loaderTicket?.failed("preflight construction did not complete") }
            try { constructed?.abandonConstruction() } catch (cleanup: Throwable) { failure.addSuppressed(cleanup) }
            try { claim?.cancel() } catch (cleanup: Throwable) { failure.addSuppressed(cleanup) }
            try { claim?.retired() } catch (cleanup: Throwable) { failure.addSuppressed(cleanup) }
            try { periodLifetime?.retired() } catch (cleanup: Throwable) { failure.addSuppressed(cleanup) }
            throw failure
        }
    }
    override fun releasePeriod(mediaPeriod: MediaPeriod) {
        val period = mediaPeriod as? RoutingPeriod ?: error("Unknown routed period")
        check(periods.remove(period)) { "Routed period already released" }
        val cleanup = CleanupAttempts(period::retirementFailed)
        cleanup.run { period.release() }
        period.activeKey?.let { key ->
            children.remove(key)
            cleanup.run { releaseChildSource(key) }
        }
        if (timelineOwner === period) {
            timelineOwner = periods.firstOrNull()
            cleanup.run { timelineOwner?.let { next -> next.lastTimeline?.let { publishTimeline(next, it) } } }
        }
        cleanup.run { period.childOwnershipRetired() }
        cleanup.throwIfFailed()
    }
    override fun releaseSourceInternal() {
        val ending = admissionSource; admissionSource = null
        ending?.releaseRequested(); super.releaseSourceInternal(); ending?.retired()
    }
    override fun onChildSourceInfoRefreshed(id: Int, mediaSource: MediaSource, timeline: Timeline) {
        val period = children[id] ?: return
        if (timeline.periodCount == 0) return
        val real = timeline.getUidOfPeriod(0)
        period.childUid = real; period.lastTimeline = timeline
        if (timelineOwner === period) publishTimeline(period, timeline)
        period.childReady(mediaSource, real)
    }
    private fun publishTimeline(period: RoutingPeriod, timeline: Timeline) {
        val outer = period.outerId.periodUid
        val forwarded = object : ForwardingTimeline(timeline) {
            override fun getUidOfPeriod(periodIndex: Int): Any = if (periodIndex == 0) outer else super.getUidOfPeriod(periodIndex)
            override fun getIndexOfPeriod(uid: Any): Int = if (uid == outer) 0 else super.getIndexOfPeriod(uid)
            override fun getPeriod(periodIndex: Int, period: Timeline.Period, setIds: Boolean): Timeline.Period =
                super.getPeriod(periodIndex, period, setIds).also { if (setIds && periodIndex == 0) it.uid = outer }
        }
        refreshSourceInfo(forwarded)
    }
    override fun getMediaPeriodIdForChildMediaPeriodId(id: Int, mediaPeriodId: MediaSource.MediaPeriodId): MediaSource.MediaPeriodId? =
        children[id]?.let { period -> if (mediaPeriodId.periodUid == period.childUid) mediaPeriodId.copyWithPeriodUid(period.outerId.periodUid) else null }

    private inner class RoutingPeriod(val outerId: MediaSource.MediaPeriodId, private val allocator: Allocator,
        private val occurrence: dev.usbdac.media3.NativePcmOccurrence?, private val preparationClaim: NativePreparationClaim?,
        private val rootTicket: dev.usbdac.player.PlaybackRetirementTicket?, private val loaderTicket: dev.usbdac.player.PlaybackRetirementTicket?) : MediaPeriod,
        Loader.Callback<RoutingPeriod.Preflight> {
        private val lock = Any()
        private val admissionForPeriod = admissionSource
        var activeKey: Int? = null
        var childUid: Any? = null
        var lastTimeline: Timeline? = null
        private var childSource: MediaSource? = null
        private var callback: MediaPeriod.Callback? = null
        private var childPeriod: MediaPeriod? = null
        private var admissionOwned = false
        private var admissionPeriod: dev.usbdac.player.CommittedPeriodAdmission? = null
        private val admissionStreams = java.util.Collections.newSetFromMap(java.util.IdentityHashMap<SampleStream, Boolean>())
        private var host: HostInputSession? = null
        private var replay: ReplayHostIo? = null
        private var replayFactory: ReplayDataSourceFactory? = null
        private var riffEvidence: RiffPcmLayoutEvidence.Clear? = null
        private var riffLeaseEvidence: RiffLayoutLeaseEvidence? = null
        private var usacPlan: UsacIsoStreamPlan? = null
        private val usacStreams = java.util.Collections.newSetFromMap(java.util.IdentityHashMap<UsacIsoOwnedStream, Boolean>())
        private var prepareError: IOException? = null
        private var initialPositionUs = 0L
        @Volatile private var released = false
        private var preflightRetired = false
        private var nativeRetired = true
        private var terminalRetirementObserved = false
        private var childOwnershipRetired = false
        private var cleanupFailed = false
        private var failedHostCloseStarted = false
        private val bindingRetirement = BindingRetirementBarrier()
        private val retirement = SourceRetirementReceipt { state, detail ->
            occurrence?.let { try { (periodLifetime as? SourceCloseDiagnostics)?.sourceClose(it, state, detail) } catch (_: Exception) { /* Diagnostic loss cannot alter retirement. */ } }
            occurrence?.let { if (observation?.offerSource(it, state, detail) == false) observation.fail("Source retirement event queue full") }
            if (state == "source_retirement_failed") { rootTicket?.failed(detail); observation?.fail("Source retirement failed: $detail") }
            else if (state == "source_retired") rootTicket?.quiescent()
            if (state == "source_retired" || state == "source_retirement_failed") {
                if (state == "source_retired") preparationClaim?.retired()
                synchronized(lock) { terminalRetirementObserved = true }
                maybeRetireBinding()
            }
        }
        private val task = Preflight()
        private val dispatcher = createEventDispatcher(outerId)
        // Construct the worker last: a malformed MediaItem must not strand an idle Loader.
        private val preflight = Loader("usbdac-routing-preflight")
        fun abandonConstruction() {
            rootTicket?.releaseRequested(); rootTicket?.quiescent(); loaderTicket?.releaseRequested()
            try { preflight.release(Loader.ReleaseCallback { loaderTicket?.quiescent() }) }
            catch (error: Throwable) { loaderTicket?.failed("preflight loader release failed"); throw error }
        }
        override fun prepare(callback: MediaPeriod.Callback, positionUs: Long) {
            this.callback = callback; initialPositionUs = positionUs
            occurrence?.let { if (observation?.offerSource(it, "preparing", "native or stock source preflight") == false) observation.fail("Source event queue full") }
            val started = preflight.startLoading(task, this, 0)
            dispatcher.loadStarted(androidx.media3.exoplayer.source.LoadEventInfo.Builder(task.eventId, task.spec, started).build(), C.DATA_TYPE_MEDIA)
        }
        override fun maybeThrowPrepareError() { prepareError?.let { throw it }; childPeriod?.maybeThrowPrepareError(); preflight.maybeThrowError() }
        override fun getTrackGroups(): TrackGroupArray = childPeriod?.trackGroups ?: TrackGroupArray.EMPTY
        override fun selectTracks(selections: Array<out ExoTrackSelection?>, mayRetainStreamFlags: BooleanArray,
            streams: Array<SampleStream?>, streamResetFlags: BooleanArray, positionUs: Long): Long {
            val evidence = riffEvidence
            val result = if (evidence == null && usacPlan != null) {
                val old = java.util.IdentityHashMap<SampleStream, UsacIsoOwnedStream>()
                val children = Array<SampleStream?>(streams.size) { i -> (streams[i] as? UsacIsoOwnedStream)?.also { old[it.child] = it }?.child ?: streams[i] }
                val value = checkNotNull(childPeriod).selectTracks(selections, mayRetainStreamFlags, children, streamResetFlags, positionUs)
                val next = java.util.Collections.newSetFromMap(java.util.IdentityHashMap<UsacIsoOwnedStream, Boolean>())
                for (i in streams.indices) {
                    val child = children[i]
                    val existing = child?.let { old[it] }
                    val format = selections[i]?.selectedFormat
                    val plan = checkNotNull(usacPlan)
                    val wrapped = if (child != null && existing != null && !streamResetFlags[i]) existing
                        else if (child != null && format != null && occurrence != null && initialPositionUs == 0L && positionUs == 0L && value == 0L &&
                            format.sampleMimeType == "audio/mp4a-latm" && format.initializationData.size == 1 &&
                            format.initializationData[0].contentEquals(plan.config) && format.drmInitData == null && format.cryptoType == C.CRYPTO_TYPE_NONE)
                            UsacIsoOwnedStream(child, plan, occurrence, true)
                        else null
                    streams[i] = wrapped ?: child
                    if (wrapped != null) next.add(wrapped)
                }
                if (usacStreams.any { it !in next }) {
                    usacPlan?.invalidate()
                    next.forEach { it.invalidate() }
                }
                usacStreams.filter { it !in next }.forEach { it.invalidate() }
                usacStreams.clear(); usacStreams.addAll(next)
                value
            } else if (evidence == null) checkNotNull(childPeriod).selectTracks(selections, mayRetainStreamFlags, streams, streamResetFlags, positionUs)
            else {
                val old = java.util.IdentityHashMap<SampleStream, RiffLayoutSampleStream>()
                val children = Array<SampleStream?>(streams.size) { i -> (streams[i] as? RiffLayoutSampleStream)?.also { old[it.child] = it }?.child }
                val value = checkNotNull(childPeriod).selectTracks(selections, mayRetainStreamFlags, children, streamResetFlags, positionUs)
                for (i in streams.indices) streams[i] = children[i]?.let { old[it] ?: RiffLayoutSampleStream(it, evidence, riffLeaseEvidence) }
                value
            }
            val period = admissionPeriod
            if (period != null) {
                val current = java.util.Collections.newSetFromMap(java.util.IdentityHashMap<SampleStream, Boolean>())
                streams.forEachIndexed { i, stream ->
                    if (stream != null) {
                        current.add(stream)
                        period.selected(stream, streamResetFlags[i]); admissionStreams.add(stream)
                    }
                }
                admissionStreams.toList().filter { it !in current }.forEach { period.deselected(it); admissionStreams.remove(it) }
            }
            return result
        }
        override fun discardBuffer(positionUs: Long, toKeyframe: Boolean) { childPeriod?.discardBuffer(positionUs, toKeyframe) }
        override fun readDiscontinuity(): Long {
            val result = childPeriod?.readDiscontinuity() ?: C.TIME_UNSET
            if (result != C.TIME_UNSET) { usacPlan?.invalidate(); usacStreams.forEach { it.invalidate() }; admissionStreams.forEach { admissionPeriod?.selected(it, true) } }
            return result
        }
        override fun seekToUs(positionUs: Long): Long {
            usacPlan?.invalidate(); usacStreams.forEach { it.invalidate() }
            admissionStreams.forEach { admissionPeriod?.deselected(it) }
            val result = checkNotNull(childPeriod).seekToUs(positionUs)
            admissionStreams.forEach { admissionPeriod?.selected(it, true) }
            return result
        }
        override fun getAdjustedSeekPositionUs(positionUs: Long, seekParameters: SeekParameters): Long =
            childPeriod?.getAdjustedSeekPositionUs(positionUs, seekParameters) ?: positionUs
        override fun getBufferedPositionUs(): Long = childPeriod?.bufferedPositionUs ?: 0
        override fun getNextLoadPositionUs(): Long = childPeriod?.nextLoadPositionUs ?: 0
        override fun continueLoading(loadingInfo: LoadingInfo): Boolean = childPeriod?.continueLoading(loadingInfo) ?: false
        override fun isLoading(): Boolean = childPeriod?.isLoading ?: preflight.isLoading
        override fun reevaluateBuffer(positionUs: Long) { childPeriod?.reevaluateBuffer(positionUs) }
        fun childReady(source: MediaSource, uid: Any) {
            if (released || childPeriod != null) return
            if (source is NativeMediaSource || source is FrameAddressedWaveSource) synchronized(lock) { nativeRetired = false }
            val child = try { source.createPeriod(outerId.copyWithPeriodUid(uid), allocator, initialPositionUs) }
                catch (error: Throwable) { if (source is NativeMediaSource || source is FrameAddressedWaveSource) synchronized(lock) { nativeRetired = true }; throw error }
            childPeriod = child
            child.prepare(object : MediaPeriod.Callback {
                override fun onPrepared(mediaPeriod: MediaPeriod) {
                    if (!released && childPeriod === mediaPeriod) {
                        replay?.commit()
                        task.committedHost?.commit()
                        if (replayFactory != null) host?.allowStockReopen()
                        admissionPeriod = if (admissionOwned) admissionForPeriod?.commitOwnedPeriod(mediaPeriod) else {
                            val receipt = (mediaPeriod as? dev.usbdac.player.StockPeriodReceiptCarrier)?.stockPeriodReceipt()
                            if (receipt != null) admissionForPeriod?.commitStockPeriod(mediaPeriod, receipt) else null
                        }
                        if (admissionPeriod?.pinnedProgressiveExtractor() != null) usacPlan?.confirmPinnedExtractor()
                        callback?.onPrepared(this@RoutingPeriod)
                    }
                }
                override fun onContinueLoadingRequested(source: MediaPeriod) {
                    if (!released && childPeriod === source) callback?.onContinueLoadingRequested(this@RoutingPeriod)
                }
            }, initialPositionUs)
        }
        override fun onLoadCompleted(loadable: Preflight, elapsedRealtimeMs: Long, loadDurationMs: Long) {
            dispatcher.loadCompleted(androidx.media3.exoplayer.source.LoadEventInfo.Builder(loadable.eventId, loadable.spec, elapsedRealtimeMs)
                .setLoadDurationMs(loadDurationMs).build(), C.DATA_TYPE_MEDIA)
            if (released) {
                val cleanup = CleanupAttempts(::retirementFailed)
                cleanup.run { loadable.prepared?.close() }
                cleanup.run { loadable.backendPrepared?.close() }
                cleanup.run { loadable.usacPlan?.close() }
                return
            }
            val routeSensitive = loadable.backendId in setOf("ffmpeg-dolby-raw", "ffmpeg-dts-raw", "ffmpeg-mlp-raw",
                "ffmpeg-dts-wave", "ffmpeg-surround-mov")
            if (routeSensitive && !loadable.commitNativeSurroundRoute()) {
                val dtsWaveCarrier = loadable.backendId == "ffmpeg-dts-wave"
                try { loadable.backendPrepared?.close() }
                catch (error: Throwable) {
                    retirementFailed(error)
                    prepareError = IOException("Superseded source could not retire", error)
                    callback?.onContinueLoadingRequested(this)
                    return
                }
                loadable.backendPrepared = null; loadable.backendId = null; loadable.committedHost = null
                if (dtsWaveCarrier) {
                    prepareError = NativeFormatException("Output policy changed before DTS WAVE source commitment")
                    callback?.onContinueLoadingRequested(this)
                    return
                }
                loadable.decision = ContainerAdmission.Decision.Stock("Output policy changed before native source commitment")
            }
            val decision = loadable.decision
            val frameAddressedWave = loadable.backendPrepared == null && decision !is ContainerAdmission.Decision.Native &&
                decision !is ContainerAdmission.Decision.Protected && decision !is ContainerAdmission.Decision.Corrupt &&
                loadable.riffEvidence != null && loadable.riffLeaseEvidence != null && host?.stableLocalOwner() != null
            val status = if (loadable.backendPrepared != null) dev.usbdac.player.SourceDecisionStatus.NATIVE_CANDIDATE else when (decision) {
                is ContainerAdmission.Decision.Native -> dev.usbdac.player.SourceDecisionStatus.NATIVE_CANDIDATE
                is ContainerAdmission.Decision.Stock -> dev.usbdac.player.SourceDecisionStatus.STOCK
                is ContainerAdmission.Decision.Unqualified -> dev.usbdac.player.SourceDecisionStatus.UNQUALIFIED
                is ContainerAdmission.Decision.Protected -> dev.usbdac.player.SourceDecisionStatus.PROTECTED
                is ContainerAdmission.Decision.Corrupt -> dev.usbdac.player.SourceDecisionStatus.CORRUPT
            }
            val reasonBase = if (frameAddressedWave) "Frame-addressed local WAVE; stock raw renderer"
                else if (loadable.backendPrepared != null) "${loadable.backendId} normalized PCM candidate" else when (decision) {
                is ContainerAdmission.Decision.Native -> "${decision.candidate.container} ${decision.candidate.codec} candidate"
                is ContainerAdmission.Decision.Stock -> decision.reason
                is ContainerAdmission.Decision.Unqualified -> decision.reason
                is ContainerAdmission.Decision.Protected -> decision.reason
                is ContainerAdmission.Decision.Corrupt -> decision.reason
            }
            val withCarrier = loadable.riffCarrierDetail?.let { "$reasonBase; $it" } ?: reasonBase
            val reason = loadable.stabilityReceipt?.let { "$withCarrier; source_stability=$it" } ?: withCarrier
            onDecision(dev.usbdac.player.SourceDecision(item.mediaId, outerId.windowSequenceNumber, status, reason))
            occurrence?.let { if (observation?.offerSource(it, status.name, reason) == false) observation.fail("Source event queue full") }
            if (decision is ContainerAdmission.Decision.Protected || decision is ContainerAdmission.Decision.Corrupt) {
                prepareError = if (decision is ContainerAdmission.Decision.Protected) dev.usbdac.player.SourceProtectionException(reason) else NativeFormatException(reason)
                callback?.onContinueLoadingRequested(this)
                return
            }
            val input = checkNotNull(replay)
            input.rewindForCandidate()
            riffEvidence = loadable.riffEvidence
            riffLeaseEvidence = loadable.riffLeaseEvidence
            usacPlan = loadable.usacPlan.takeIf { it != null && it.profile != null &&
                loadable.backendPrepared == null && decision is ContainerAdmission.Decision.Stock && !frameAddressedWave }
            if (usacPlan == null) { loadable.usacPlan?.close(); loadable.usacPlan = null }
            val backendInput = if (loadable.committedHost != null) object : NativeHostIo by input {
                // Reopenable unverified streams do not claim same-representation seek.
                override fun isSeekable() = false
            } else input
            val source = if (loadable.backendPrepared != null) {
                NativeMediaSource(item, backendInput, null, occurrence, observation, backend = loadable.backendPrepared, retirementRegistry = retirementRegistry) { clean ->
                    synchronized(lock) { nativeRetired = true }
                    if (!clean) retirementFailed(IOException("Native backend retirement failed"))
                    maybeCloseHost()
                }
            } else if (decision is ContainerAdmission.Decision.Native) {
                NativeMediaSource(item, loadable.nativeView ?: input, decision.candidate, occurrence, observation, loadable.prepared, retirementRegistry = retirementRegistry) { clean ->
                    synchronized(lock) { nativeRetired = true }
                    if (!clean) retirementFailed(IOException("Native backend retirement failed"))
                    maybeCloseHost()
                }
            } else if (frameAddressedWave) {
                FrameAddressedWaveSource(item, checkNotNull(host?.stableLocalOwner()), checkNotNull(riffEvidence), checkNotNull(riffLeaseEvidence)) { clean ->
                    synchronized(lock) { nativeRetired = true }
                    if (!clean) retirementFailed(IOException("WAVE reader retirement failed"))
                    maybeCloseHost()
                }
            } else {
                val original = loadable.spec
                val factory = ReplayDataSourceFactory(original, input, { maybeCloseHost() }, checkNotNull(host),
                    { position, relative, length -> riffLeaseEvidence?.beforeReposition(position, relative, length) },
                    { usacPlan?.verifyOwner() })
                replayFactory = factory
                (stockSourceFactory?.invoke(factory) ?: DefaultMediaSourceFactory(factory)).createMediaSource(item)
            }
            admissionOwned = source is NativeMediaSource || source is FrameAddressedWaveSource
            childSource = source
            val key = children.add(this)
            activeKey = key
            occurrence?.let {
                if (observation?.offerSource(it, "child_bound", "key=$key; live=${children.size}") == false)
                    observation.fail("Source event queue full")
            }
            prepareChildSource(key, source)
        }
        override fun onLoadCanceled(loadable: Preflight, elapsedRealtimeMs: Long, loadDurationMs: Long, released: Boolean) {
            dispatcher.loadCanceled(androidx.media3.exoplayer.source.LoadEventInfo.Builder(loadable.eventId, loadable.spec, elapsedRealtimeMs)
                .setLoadDurationMs(loadDurationMs).build(), C.DATA_TYPE_MEDIA)
        }
        override fun onLoadError(loadable: Preflight, elapsedRealtimeMs: Long, loadDurationMs: Long, error: IOException, errorCount: Int): Loader.LoadErrorAction {
            dispatcher.loadError(androidx.media3.exoplayer.source.LoadEventInfo.Builder(loadable.eventId, loadable.spec, elapsedRealtimeMs)
                .setLoadDurationMs(loadDurationMs).build(), C.DATA_TYPE_MEDIA, error, true)
            if (error is dev.usbdac.player.SourceProtectionException) {
                val reason = error.message?.take(1024) ?: "Protected source"
                onDecision(dev.usbdac.player.SourceDecision(item.mediaId, outerId.windowSequenceNumber, dev.usbdac.player.SourceDecisionStatus.PROTECTED, reason))
                occurrence?.let { if (observation?.offerSource(it, "PROTECTED", reason) == false) observation.fail("Source event queue full") }
            } else if (error is TtaHeaderCorruptException) {
                val reason = error.message?.take(1024) ?: "Corrupt TTA header"
                onDecision(dev.usbdac.player.SourceDecision(item.mediaId, outerId.windowSequenceNumber, dev.usbdac.player.SourceDecisionStatus.CORRUPT, reason))
                occurrence?.let { if (observation?.offerSource(it, "CORRUPT", reason) == false) observation.fail("Source event queue full") }
            } else if (error is NativeBackendFailure && error.reason in setOf("profile_unqualified", "resource_limit")) {
                val reason = error.message?.take(1024) ?: "Native source not qualified"
                onDecision(dev.usbdac.player.SourceDecision(item.mediaId, outerId.windowSequenceNumber, dev.usbdac.player.SourceDecisionStatus.UNQUALIFIED, reason))
                occurrence?.let { if (observation?.offerSource(it, "UNQUALIFIED", reason) == false) observation.fail("Source event queue full") }
            } else occurrence?.let { if (observation?.offerSource(it, "preparation_failed", error.message?.take(1024) ?: "I/O error") == false) observation.fail("Source event queue full") }
            if (!released) { prepareError = error; callback?.onContinueLoadingRequested(this) }
            return Loader.DONT_RETRY_FATAL
        }
        fun release() {
            released = true; rootTicket?.releaseRequested(); loaderTicket?.releaseRequested()
            usacStreams.forEach { it.invalidate() }; usacPlan?.invalidate()
            admissionPeriod?.releaseRequested(); admissionStreams.clear()
            val cleanup = CleanupAttempts(::retirementFailed)
            cleanup.run { occurrence?.let { if (observation?.offerSource(it, "release_requested", "routing period release requested") == false) observation.fail("Source event queue full") } }
            cleanup.run { task.cancelLoad() }
            val oldChild = childPeriod; childPeriod = null
            cleanup.run { oldChild?.let { childSource?.releasePeriod(it) } }
            cleanup.run { admissionPeriod?.retired(); admissionPeriod = null }
            cleanup.run { replayFactory?.revoke() }
            cleanup.run { try { preflight.release(Loader.ReleaseCallback {
                val preparedCleanup = CleanupAttempts(::retirementFailed)
                preparedCleanup.run { task.prepared?.close() }
                preparedCleanup.run { task.backendPrepared?.close() }
                preparedCleanup.run { task.usacPlan?.close(); task.usacPlan = null; usacPlan = null }
                synchronized(lock) { preflightRetired = true }; loaderTicket?.quiescent(); maybeCloseHost()
            }) } catch (error: Throwable) { loaderTicket?.failed("preflight loader release failed"); throw error } }
            cleanup.throwIfFailed()
        }
        fun retirementFailed(error: Throwable) {
            synchronized(lock) { cleanupFailed = true }
            retirement.finish { throw error }
        }
        fun childOwnershipRetired() { synchronized(lock) { childOwnershipRetired = true }; maybeCloseHost() }
        private fun maybeCloseHost() {
            val ready = synchronized(lock) { released && childOwnershipRetired && preflightRetired && nativeRetired && replayFactory?.hasLease() != true }
            if (!ready) return
            val failed = synchronized(lock) {
                if (cleanupFailed && !failedHostCloseStarted) { failedHostCloseStarted = true; true } else false
            }
            if (failed) {
                val target = synchronized(lock) { host }
                try { target?.close(); synchronized(lock) { if (host === target) host = null } }
                catch (_: Throwable) { /* Failure already prevents retirement credit; never retry an ambiguous close. */ }
                maybeRetireBinding()
                return
            }
            if (synchronized(lock) { cleanupFailed }) return
            retirement.finish {
                val target = synchronized(lock) { host }
                if (target != null) {
                    target.close()
                    synchronized(lock) { if (host === target) host = null }
                    true
                } else false
            }
            maybeRetireBinding()
        }
        private fun maybeRetireBinding() {
            val complete = synchronized(lock) {
                bindingRetirement.claim(released && childOwnershipRetired, preflightRetired, nativeRetired, replayFactory?.hasLease() == true, terminalRetirementObserved)
            }
            if (complete) periodLifetime?.retired()
        }
        inner class Preflight : Loader.Loadable {
            private val sourceGeneration = java.util.UUID.randomUUID().toString()
            private val cancelled = AtomicBoolean(false)
            var decision: ContainerAdmission.Decision = ContainerAdmission.Decision.Stock("Stock progressive source")
            var prepared: PreparedNativeLease<NativeInput>? = null
            var nativeView: NativePositionalView? = null
            var stabilityReceipt: String? = null
            var backendPrepared: PreparedNativeLease<PreparedNativeAudioInput>? = null
            var backendId: String? = null
            var committedHost: CommittedHostInput? = null
            var riffEvidence: RiffPcmLayoutEvidence.Clear? = null
            var riffLeaseEvidence: RiffLayoutLeaseEvidence? = null
            var riffCarrierDetail: String? = null
            var usacPlan: UsacIsoStreamPlan? = null
            private var plannedRoute: dev.usbdac.player.PlaybackRouteSnapshot? = null
            fun nativeSurroundPcmSelected(): Boolean {
                val planned = plannedRoute ?: return false
                val provider = routeProvider ?: return false
                return planned.permitsPrivateRawSource && provider.commitIfCurrent(planned)
            }
            fun commitNativeSurroundRoute(): Boolean = nativeSurroundPcmSelected()
            val eventId: Long = androidx.media3.exoplayer.source.LoadEventInfo.getNewId()
            private val local = checkNotNull(item.localConfiguration)
            val spec: DataSpec = DataSpec.Builder().setUri(local.uri).setKey(local.customCacheKey)
                .setFlags(DataSpec.FLAG_DONT_CACHE_IF_LENGTH_UNKNOWN or DataSpec.FLAG_ALLOW_CACHE_FRAGMENTATION)
                .setHttpRequestHeaders(mapOf(ProgressiveRequestPolicy.ICY_HEADER to ProgressiveRequestPolicy.ICY_VALUE)).build()
            override fun cancelLoad() { cancelled.set(true); preparationClaim?.cancel() }
            override fun load() {
                plannedRoute = routeProvider?.appliedRoute()
                val backends = if (nativeSurroundPcmSelected()) this@RoutingMediaSource.backends +
                    listOf(RawDolbyRegistration(), RawDtsRegistration(), RawMlpRegistration(), SurroundIsoRegistration()) else this@RoutingMediaSource.backends
                if (preparationClaim?.await { cancelled.get() || released } == false || preparationClaim?.beginOpen() == false)
                    throw IOException("Source preparation cancelled")
                val dataSpec = spec
                // Media3's default factory resolves file: through its known local-file source.
                // Arbitrary custom factories and network/content URIs do not imply range support.
                val seekableFile = dataSources is androidx.media3.datasource.DefaultDataSource.Factory && local.uri.scheme == "file" && local.uri.path?.startsWith("/android_asset/") != true
                val session = HostInputSession(dataSources, dataSpec, seekable = seekableFile, defaultOrigin = defaultOrigin)
                transferListener?.let(session::addTransferListener)
                synchronized(lock) { host = session }
                val deadline = android.os.SystemClock.elapsedRealtime() + 2000
                session.open()
                if (cancelled.get() || released || session.isCancelled()) throw IOException("Source preparation cancelled")
                preparationClaim?.opened()
                stabilityReceipt = session.stableLocalOwner()?.stabilityReceipt()
                val reader = ReplayHostIo(session)
                synchronized(lock) { replay = reader }
                val prefix = ByteArray(42); var count = 0
                val positionalSniff = session.stableLocalOwner() != null
                var sniffTarget = PositionalSniff.target(positionalSniff, prefix, count)
                while (count < sniffTarget && !cancelled.get() && android.os.SystemClock.elapsedRealtime() <= deadline) {
                    val n = reader.read(prefix, count, sniffTarget - count)
                    if (n == C.RESULT_END_OF_INPUT) break
                    count += n
                    sniffTarget = PositionalSniff.target(positionalSniff, prefix, count)
                }
                if (cancelled.get()) throw IOException("Source selection cancelled")
                val initial = prefix.copyOf(count)
                val riff64Registration = backends.filterIsInstance<Riff64Registration>().singleOrNull()
                val isRf64 = initial.size >= 12 && String(initial, 0, 4, Charsets.US_ASCII) == "RF64" &&
                    String(initial, 8, 4, Charsets.US_ASCII) == "WAVE"
                if (session.stableLocalOwner() == null && riff64Registration != null &&
                    (isRf64 || riff64Registration.recognizes(initial))) {
                    var streamPrefix = initial
                    fun expandWavePrefix(includeSamples: Boolean) {
                        for (attempt in 0 until 256) {
                            val needed = Riff64StreamProbe.required(streamPrefix, includeSamples)
                            if (needed == streamPrefix.size) return
                            reader.rewindForCandidate()
                            val expanded = ByteArray(needed); var received = 0
                            while (received < needed) {
                                if (cancelled.get() || session.isCancelled() || android.os.SystemClock.elapsedRealtime() > deadline)
                                    throw IOException("WAVE stream probe cancelled")
                                val n = reader.read(expanded, received, needed - received)
                                if (n == C.RESULT_END_OF_INPUT) break
                                if (n <= 0 || n > needed - received) throw IOException("Invalid WAVE stream read")
                                received += n
                            }
                            val next = expanded.copyOf(received)
                            if (next.size < streamPrefix.size || !next.copyOf(streamPrefix.size).contentEquals(streamPrefix))
                                throw SourceChangedException("WAVE stream prefix changed")
                            streamPrefix = next
                            if (received < needed) throw NativeFormatException("WAVE stream header truncated")
                        }
                        throw NativeBackendFailure("resource_limit", false)
                    }
                    val capability = CommittedHostInput(reader, stablePositional = false) { cancelled.get() || released || session.isCancelled() }
                    fun waveRequest() = NativeHostBackendRequest(NativeAssociationKey.project(local.customCacheKey), sourceGeneration,
                        streamPrefix, capability, retirementRegistry)
                    expandWavePrefix(includeSamples = false)
                    if (isRf64 && riff64Registration.streamRf64UsesStock(waveRequest())) {
                        reader.rewindForCandidate(); decision = ContainerAdmission.Decision.Stock("RF64 retained on stock source")
                        return
                    }
                    expandWavePrefix(includeSamples = true)
                    reader.rewindForCandidate()
                    val backend = riff64Registration.prepareStream(waveRequest(), isRf64)
                    if (backend != null) {
                        try {
                            if (cancelled.get() || session.isCancelled() || backend.descriptor.backendId != riff64Registration.id)
                                throw IOException("WAVE stream preparation cancelled or changed")
                            committedHost = capability; backendId = riff64Registration.id; backendPrepared = PreparedNativeLease(backend)
                            decision = ContainerAdmission.Decision.Stock("64-bit WAVE stream backend prepared")
                        } catch (failure: Throwable) { try { backend.close() } catch (close: Throwable) { failure.addSuppressed(close) }; throw failure }
                    } else decision = ContainerAdmission.Decision.Stock("RF64 retained on stock source")
                    return
                }
                if (initial.size >= 12 && String(initial, 0, 4, Charsets.US_ASCII) == "RF64" &&
                    String(initial, 8, 4, Charsets.US_ASCII) == "WAVE") {
                    val owner = session.stableLocalOwner()
                    val registration = riff64Registration
                    if (owner != null && registration != null) {
                        val backend = registration.prepareRf64IfRequired(
                            NativeBackendRequest(NativeAssociationKey.project(local.customCacheKey), sourceGeneration, owner, retirementRegistry) {
                                cancelled.get() || session.isCancelled()
                            }
                        )
                        if (backend != null) {
                            adoptBackend(registration, backend, owner, session)
                            return
                        }
                    }
                }
                if (initial.size >= 12 && String(initial, 0, 4, Charsets.US_ASCII) == "RIFF" &&
                    String(initial, 8, 4, Charsets.US_ASCII) == "WAVE" && session.size() >= 12) {
                    reader.rewindForCandidate()
                    var typedCandidate = false
                    var confirmedCarrier = false
                    try {
                        session.stableLocalOwner()?.validateIdentity()
                        val inspected = RiffPcmLayoutEvidence.inspect(session.size(), { at, dst, offset, length ->
                            if (reader.position() != at) reader.seek(at)
                            reader.read(dst, offset, length)
                        }, { cancelled.get() || session.isCancelled() || android.os.SystemClock.elapsedRealtime() > deadline })
                        if (inspected is RiffPcmLayoutEvidence.Result.Indeterminate) throw NativeFormatException("DTS payload indeterminate: ${inspected.reason}")
                        val typed = (inspected as? RiffPcmLayoutEvidence.Result.Qualified)?.value
                        typedCandidate = typed != null
                        val stereo = inspected as? RiffPcmLayoutEvidence.Result.StereoCarrierCandidate
                        val dataOffset = typed?.dataOffset ?: stereo?.dataOffset
                        val dataBytes = typed?.dataBytes ?: stereo?.dataBytes
                        if (dataOffset != null && dataBytes != null) {
                            if (reader.position() != dataOffset) reader.seek(dataOffset)
                            val payload = ByteArray(minOf(dataBytes, DtsWaveCarrier.WINDOW_BYTES.toLong()).toInt()); var read = 0
                            while (read < payload.size) {
                                if (cancelled.get() || session.isCancelled() || android.os.SystemClock.elapsedRealtime() > deadline) throw IOException("DTS prefix cancelled")
                                val n = reader.read(payload, read, payload.size - read)
                                if (n <= 0 || n > payload.size - read) throw IOException("DTS prefix truncated")
                                read += n
                            }
                            when (val verdict = DtsWaveCarrier.classify(payload, dataBytes) { cancelled.get() || session.isCancelled() || android.os.SystemClock.elapsedRealtime() > deadline }) {
                                is DtsWaveCarrier.NoCarrierFoundInWindow -> if (typed != null) {
                                    riffCarrierDetail = "DTS prefix clear [${verdict.start},${verdict.endExclusive}) of $dataBytes bytes"
                                    val proofBytes = dataOffset + payload.size
                                    if (proofBytes <= 262144) {
                                        reader.rewindForCandidate()
                                        val digest = java.security.MessageDigest.getInstance("SHA-256"); val scratch = ByteArray(8192); var consumed = 0L
                                        while (consumed < proofBytes) {
                                            if (cancelled.get() || session.isCancelled() || android.os.SystemClock.elapsedRealtime() > deadline) throw IOException("PCM layout proof cancelled")
                                            val n = reader.read(scratch, 0, minOf(scratch.size.toLong(), proofBytes - consumed).toInt())
                                            if (n <= 0) throw IOException("PCM layout proof truncated")
                                            digest.update(scratch, 0, n); consumed += n
                                        }
                                        session.stableLocalOwner()?.validateIdentity()
                                        riffEvidence = typed; riffLeaseEvidence = RiffLayoutLeaseEvidence(session, proofBytes.toInt(), digest.digest())
                                    }
                                } else riffCarrierDetail = "DTS prefix clear [${verdict.start},${verdict.endExclusive})"
                                is DtsWaveCarrier.DtsCoreCarrier -> {
                                    confirmedCarrier = true
                                    val detail = "DTS core carrier first=${verdict.first.offset}:${verdict.first.wireLength} second=${verdict.second.offset}:${verdict.second.wireLength} packing=${verdict.first.packing}"
                                    val owner = session.stableLocalOwner()
                                    val first = verdict.first; val second = verdict.second
                                    val dynamicDts = backends.any { it is RawDtsRegistration }
                                    val supported = owner != null && (dynamicDts || first.audioMode in 0..4 && first.lfe == 0 &&
                                        second.offset == first.offset + first.wireLength) &&
                                        second.audioMode == first.audioMode && second.lfe == first.lfe &&
                                        dataOffset + payload.size <= 262144
                                    if (supported) {
                                        val proofLength = (dataOffset + payload.size).toInt()
                                        reader.rewindForCandidate()
                                        val digest = java.security.MessageDigest.getInstance("SHA-256")
                                        val scratch = ByteArray(8192); var consumed = 0
                                        while (consumed < proofLength) {
                                            if (cancelled.get() || session.isCancelled() || android.os.SystemClock.elapsedRealtime() > deadline) throw IOException("DTS proof cancelled")
                                            val n = reader.read(scratch, 0, minOf(scratch.size, proofLength - consumed))
                                            if (n <= 0) throw IOException("DTS proof truncated")
                                            digest.update(scratch, 0, n); consumed += n
                                        }
                                        checkNotNull(owner).validateIdentity()
                                        val proof = digest.digest()
                                        val source = if (dynamicDts) {
                                            val slice = DtsWaveSliceHost(owner, Math.addExact(dataOffset, first.offset.toLong()), dataBytes - first.offset,
                                                proofLength, proof) { cancelled.get() || released || session.isCancelled() }
                                            DeferredFfmpegInput(slice, "ffmpeg-dts-wave", "dts", "dts", "audio/vnd.dts")
                                        } else DtsWaveInput(owner, dataOffset, dataBytes, first, proofLength, proof) {
                                            cancelled.get() || released || session.isCancelled()
                                        }
                                        backendId = "ffmpeg-dts-wave"; backendPrepared = PreparedNativeLease(source)
                                        decision = ContainerAdmission.Decision.Stock("DTS core carrier admitted; $detail")
                                        return
                                    }
                                    // Never present a confirmed compressed carrier as raw PCM.
                                    throw NativeFormatException(detail)
                                }
                                is DtsWaveCarrier.Indeterminate -> if (typed != null) throw NativeFormatException("DTS payload indeterminate: ${verdict.reason}") else riffCarrierDetail = "DTS payload indeterminate: ${verdict.reason}"
                                is DtsWaveCarrier.Corrupt -> if (typed != null) throw NativeFormatException("DTS payload corrupt: ${verdict.reason}") else riffCarrierDetail = "DTS payload corrupt: ${verdict.reason}"
                            }
                        }
                        if (riffEvidence != null && observation != null) throw NativeFormatException("Multichannel observation is not available")
                    } catch (error: IOException) {
                        if (confirmedCarrier || error is NativeFormatException || error is SourceChangedException || cancelled.get() || session.isCancelled()) throw error
                        if (typedCandidate) throw NativeFormatException("DTS payload indeterminate: source or replay budget")
                    } finally { reader.rewindForCandidate() }
                }
                if (initial.size >= 4 && initial.copyOfRange(0, 4).contentEquals(byteArrayOf(0x30, 0x26, 0xb2.toByte(), 0x75))) {
                    session.stableLocalOwner()?.let { owner ->
                        val asfCursor = ContainerHeaderCursor(owner.grantedLength(), owner::readAt, {
                            if (cancelled.get() || released || session.isCancelled()) throw IOException("ASF preflight cancelled")
                            owner.validateIdentity()
                        }, { android.os.SystemClock.elapsedRealtime() }, deadline)
                        val result = AsfHeaderScan.inspect(asfCursor)
                        asfCursor.verifyRawEvidence(deadline, admission = true)
                        val originalPrefix = ByteArray(initial.size); var checked = 0
                        while (checked < originalPrefix.size) {
                            val n = owner.readAt(checked.toLong(), originalPrefix, checked, originalPrefix.size - checked)
                            if (n <= 0 || n > originalPrefix.size - checked) throw IOException("ASF source prefix truncated")
                            checked += n
                        }
                        owner.validateIdentity()
                        if (!initial.contentEquals(originalPrefix)) { owner.invalidate(); throw SourceChangedException("ASF source prefix changed") }
                        when (result) {
                            is AsfHeaderScan.Result.Protected -> { decision = ContainerAdmission.Decision.Protected(result.reason); return }
                            is AsfHeaderScan.Result.Corrupt -> { decision = ContainerAdmission.Decision.Corrupt(result.reason); return }
                            else -> Unit
                        }
                    }
                }
                // Only the actual built-in stable file lease may enter the indexed AAC path.
                val aacOwner = session.stableLocalOwner()
                val aacAdts = initial.size >= 2 && initial[0].toInt() and 255 == 255 && initial[1].toInt() and 0xf6 == 0xf0
                val aacMovie = ContainerAdmission.looksMov(initial)
                if (aacOwner != null && (aacAdts || aacMovie)) {
                    val proof = AacLocalPreflight(aacOwner, { android.os.SystemClock.elapsedRealtime() },
                        { cancelled.get() || released || session.isCancelled() }, deadline)
                    val admitted = if (aacAdts) proof.inspectAdts() else proof.inspectMov()
                    val prefixCheck = ByteArray(initial.size); var prefixRead = 0
                    while (prefixRead < prefixCheck.size) {
                        val n = aacOwner.readAt(prefixRead.toLong(), prefixCheck, prefixRead, prefixCheck.size - prefixRead)
                        if (n <= 0 || n > prefixCheck.size - prefixRead) throw IOException("AAC source prefix truncated")
                        prefixRead += n
                    }
                    aacOwner.validateIdentity()
                    if (!initial.contentEquals(prefixCheck)) { aacOwner.invalidate(); throw SourceChangedException("AAC source prefix changed") }
                    when (admitted) {
                        is AacAdmissionResult.Protected -> { decision = ContainerAdmission.Decision.Protected(admitted.reason); return }
                        is AacAdmissionResult.Qualified -> {
                            val source = AacPreparedInput(proof.commit(admitted.ledger), if (aacAdts) "audio/aac" else "audio/mp4a-latm")
                            if (cancelled.get() || released || session.isCancelled()) { source.close(); throw IOException("AAC selection cancelled") }
                            backendId = "ffmpeg-aac-lc"; backendPrepared = PreparedNativeLease(source)
                            decision = ContainerAdmission.Decision.Stock("AAC-LC source admitted")
                            return
                        }
                        else -> Unit // Retain the existing stock/other-codec classification.
                    }
                }
                if (aacOwner != null && aacMovie) {
                    val proof = IsoBmffAudioPreflight(aacOwner, { android.os.SystemClock.elapsedRealtime() },
                        { cancelled.get() || released || session.isCancelled() }, deadline)
                    val admitted = try { proof.inspect() }
                        catch (_: ContainerHeaderCursor.Limit) { IsoBmffAudioAdmission.Result.Other }
                        catch (_: UnsupportedIsoAudioMovieException) { IsoBmffAudioAdmission.Result.Other }
                    when (admitted) {
                        is IsoBmffAudioAdmission.Result.Protected -> { decision = ContainerAdmission.Decision.Protected(admitted.reason); return }
                        is IsoBmffAudioAdmission.Result.Qualified -> {
                            val source = proof.commitAmr(admitted.ledger)
                            if (cancelled.get() || released || session.isCancelled()) { source.close(); throw IOException("AMR movie selection cancelled") }
                            backendId = "ffmpeg-amr-mov"; backendPrepared = PreparedNativeLease(source)
                            decision = ContainerAdmission.Decision.Stock("AMR movie source admitted")
                            return
                        }
                        is IsoBmffAudioAdmission.Result.UsacQualified -> {
                            val ledger = admitted.ledger
                            if (ledger.timescale in 1..Int.MAX_VALUE.toLong() && ledger.packets.all { it.size <= 1024 * 1024 }) {
                                try {
                                    val committed = proof.commitUsac(ledger)
                                    try { usacPlan = UsacIsoStreamPlan(ledger, committed, aacOwner, stockSourceFactory == null) }
                                    catch (failure: Throwable) { try { committed.close() } catch (close: Throwable) { failure.addSuppressed(close) }; throw failure }
                                }
                                catch (_: ContainerHeaderCursor.Limit) { /* Optional proof unavailable; preserve stock playback. */ }
                                catch (_: UnsupportedIsoAudioMovieException) { /* Optional proof unavailable; preserve stock playback. */ }
                            }
                        }
                        is IsoBmffAudioAdmission.Result.SurroundQualified -> {
                            if (nativeSurroundPcmSelected() && admitted.ledger.identityTimeline && admitted.ledger.config.codec in setOf("ac3", "eac3", "dts", "truehd")) {
                                val source = proof.commitSurround(admitted.ledger)
                                when (source.inspectFirstPacket()) {
                                    SurroundFirstPacketStatus.INCONSISTENT -> throw NativeFormatException("Surround movie configuration contradicts source")
                                    SurroundFirstPacketStatus.PROFILE_PENDING -> Unit
                                    SurroundFirstPacketStatus.BOUND_HEADER -> {
                                        val input = try {
                                            SurroundIsoPcmInput(source.receipt.codec, source.receipt.sampleEntry, source.receipt.nominalRate,
                                                source.receipt.configuration(), source.packets, source.receipt.identityTimeline, source.receipt.trackId, source.receipt.headerDigest())
                                        } catch (_: NativeBackendFailure) { null }
                                        if (input != null && nativeSurroundPcmSelected()) {
                                            backendId = "ffmpeg-surround-mov"; backendPrepared = PreparedNativeLease(input)
                                            decision = ContainerAdmission.Decision.Stock("Surround movie PCM source admitted")
                                            return
                                        }
                                        input?.close()
                                    }
                                }
                            }
                        }
                        IsoBmffAudioAdmission.Result.Other -> Unit
                    }
                }
                var backendPrefix = initial
                while (true) {
                    val neededPrefix = backends.mapNotNull { (it as? NativeHostBackendRegistration)?.requiredPrefixBytes(backendPrefix.copyOf()) }.maxOrNull() ?: backendPrefix.size
                    if (neededPrefix !in backendPrefix.size..1048576) throw NativeFormatException("Native stream probe budget")
                    if (neededPrefix == backendPrefix.size) break
                    if (neededPrefix > backendPrefix.size) {
                        reader.rewindForCandidate(); val expanded = ByteArray(neededPrefix); var received = 0
                        while (received < neededPrefix) {
                            if (cancelled.get() || released || session.isCancelled() || android.os.SystemClock.elapsedRealtime() > deadline) throw IOException("Native stream probe cancelled")
                            val n = reader.read(expanded, received, neededPrefix - received)
                            if (n == C.RESULT_END_OF_INPUT) break
                            if (n <= 0 || n > neededPrefix - received) throw IOException("Native stream probe read")
                            received += n
                        }
                        val next = expanded.copyOf(received)
                        if (next.size < backendPrefix.size || !next.copyOf(backendPrefix.size).contentEquals(backendPrefix)) throw SourceChangedException("Native stream prefix changed")
                        backendPrefix = next; reader.rewindForCandidate()
                        if (received < neededPrefix) break
                    }
                }
                var probes = backends.map { it to it.probe(backendPrefix.copyOf()) }
                val positional = session.stableLocalOwner()
                val establishedMovie = positional != null && ContainerAdmission.looksMov(initial) && FixedProbeBarrier.establishedMovie(
                    positional, { cancelled.get() || released || session.isCancelled() }, { android.os.SystemClock.elapsedRealtime() }, deadline)
                val ambiguousKnownContainer = !establishedMovie && (ContainerAdmission.looksMov(initial) ||
                    ContainerAdmission.looksCaf(initial) || initial.size >= 4 && String(initial, 0, 4, Charsets.US_ASCII) in setOf("fLaC", ".snd", "OggS", "MAC ", "tBaK", "TTA1", "MPCK", ".RMF", "wvpk", "riff") ||
                    initial.size >= 12 && String(initial, 0, 4, Charsets.US_ASCII) in setOf("RIFF", "RF64", "BW64") && String(initial, 8, 4, Charsets.US_ASCII) == "WAVE" ||
                    initial.size >= 12 && String(initial, 0, 4, Charsets.US_ASCII) == "FORM" && String(initial, 8, 4, Charsets.US_ASCII) in setOf("AIFF", "AIFC") ||
                    initial.size >= 4 && (initial.copyOfRange(0, 4).contentEquals(byteArrayOf(0x30, 0x26, 0xb2.toByte(), 0x75)) ||
                        initial.copyOfRange(0, 4).contentEquals(byteArrayOf(0x1a, 0x45, 0xdf.toByte(), 0xa3.toByte()))))
                val fixedProbeWithheld = ambiguousKnownContainer && backends.any { it is NativeFixedProbeBackend }
                probes = probes.map { (registration, ordinary) ->
                    val fixed = registration as? NativeFixedProbeBackend
                    if (fixed == null) registration to ordinary
                    else if (establishedMovie || ambiguousKnownContainer) registration to NativeBackendProbe.NOT_CANDIDATE
                    else {
                        val windows = fixed.fixedProbeWindows(backendPrefix.copyOf())
                        if (windows.size > 16 || windows.distinct().size != windows.size || windows.sumOf { it.length } > 1024)
                            throw NativeFormatException("Fixed source probe budget")
                        val receipt = positional?.resourceReceipt()
                        val results = windows.map { window ->
                            if (positional == null) NativeProbeResult(window, NativeProbeStatus.UNAVAILABLE_NONSEEKABLE)
                            else if (window.offset > positional.grantedLength() || window.length.toLong() > positional.grantedLength() - window.offset)
                                NativeProbeResult(window, NativeProbeStatus.ABSENT_SHORT)
                            else {
                                val data = ByteArray(window.length); var done = 0
                                positional.validateIdentity()
                                while (done < data.size) {
                                    if (cancelled.get() || session.isCancelled() || android.os.SystemClock.elapsedRealtime() > deadline) throw IOException("Fixed source probe cancelled")
                                    val n = positional.readAt(window.offset + done, data, done, data.size - done)
                                    if (n <= 0 || n > data.size - done) throw IOException("Fixed source probe truncated")
                                    done += n
                                }
                                positional.validateIdentity()
                                if (positional.resourceReceipt() != receipt) throw SourceChangedException("Fixed source probe owner changed")
                                NativeProbeResult(window, NativeProbeStatus.BYTES, data)
                            }
                        }
                        val result = fixed.classifyFixedProbe(results)
                        if (result == NativeBackendProbe.CANDIDATE && results.any { it.status == NativeProbeStatus.UNAVAILABLE_NONSEEKABLE })
                            throw NativeFormatException("Fixed source probe requires positional owner")
                        registration to if (result == NativeBackendProbe.NOT_CANDIDATE) ordinary else result
                    }
                }
                val fixedProbeCandidates = probes.filter { it.first is NativeFixedProbeBackend && it.second == NativeBackendProbe.CANDIDATE }.map { it.first }.toSet()
                val needsMore = positional != null && probes.any { it.second == NativeBackendProbe.NEED_UP_TO_1084 }
                var coreDecision: ContainerAdmission.Decision? = null
                var inspectedBackend: Pair<NativeAudioBackendRegistration, NativeBackendInspection>? = null
                var inspectedFailure: NativeBackendFailure? = null
                var inspectedFailedId: String? = null
                if (needsMore && (initial.size >= 4 && String(initial, 0, 4, Charsets.US_ASCII) == "fLaC" ||
                        ContainerAdmission.looksMov(initial) || ContainerAdmission.looksCaf(initial))) {
                    coreDecision = classifyCore(initial, session, reader, deadline)
                    if (coreDecision is ContainerAdmission.Decision.Native || coreDecision is ContainerAdmission.Decision.Protected) {
                        decision = coreDecision; return
                    }
                }
                if (needsMore && initial.size >= 12 && String(initial, 0, 4, Charsets.US_ASCII) == "RIFF" &&
                    String(initial, 8, 4, Charsets.US_ASCII) == "WAVE") {
                    val owner = checkNotNull(positional)
                    owner.validateIdentity()
                    val established = RiffHeaderProbe.established(session.size(), owner::readAt) {
                        cancelled.get() || session.isCancelled() || android.os.SystemClock.elapsedRealtime() > deadline
                    }
                    owner.validateIdentity()
                    if (established) { decision = ContainerAdmission.Decision.Stock("Structurally identified RIFF/WAVE"); return }
                }
                if (needsMore) {
                    val immediate = probes.filter { it.second == NativeBackendProbe.CANDIDATE }.map { it.first }
                    if (immediate.size == 1) {
                        val registration = immediate.single()
                        try {
                            val inspection = registration.inspect(NativeBackendRequest(NativeAssociationKey.project(local.customCacheKey), sourceGeneration, checkNotNull(positional), retirementRegistry) {
                                cancelled.get() || session.isCancelled()
                            })
                            if (inspection != null) inspectedBackend = registration to inspection
                        } catch (failure: NativeBackendFailure) {
                            if (failure.reason !in setOf("invalid_or_unsupported", "profile_unqualified", "resource_limit")) throw failure
                            inspectedFailure = failure; inspectedFailedId = registration.id
                        }
                    }
                }
                if (inspectedBackend != null) {
                    val (registration, inspection) = inspectedBackend
                    val backend = inspection.use { it.commit() }
                    adoptBackend(registration, backend, checkNotNull(positional), session)
                    return
                }
                if (positional != null && probes.any { it.second == NativeBackendProbe.NEED_UP_TO_1084 }) {
                    val wanted = maxOf(backendPrefix.size, minOf(1084L, session.size()).toInt()); val expanded = ByteArray(wanted); var read = 0
                    positional.validateIdentity()
                    while (read < wanted) {
                        if (cancelled.get() || session.isCancelled() || android.os.SystemClock.elapsedRealtime() > deadline) throw IOException("Native sniff interrupted")
                        val n = positional.readAt(read.toLong(), expanded, read, wanted - read)
                        if (n <= 0 || n > wanted - read) throw IOException("Native sniff truncated")
                        read += n
                    }
                    positional.validateIdentity()
                    if (!expanded.copyOfRange(0, initial.size).contentEquals(initial)) { positional.invalidate(); throw SourceChangedException("Sniff prefix changed") }
                    backendPrefix = expanded
                    probes = backends.map { registration -> registration to when {
                        registration is NativeFixedProbeBackend && (establishedMovie || ambiguousKnownContainer) -> NativeBackendProbe.NOT_CANDIDATE
                        registration in fixedProbeCandidates -> NativeBackendProbe.CANDIDATE
                        else -> registration.probe(backendPrefix.copyOf())
                    } }
                }
                val recognized = probes.filter { it.second == NativeBackendProbe.CANDIDATE && it.first.id != inspectedFailedId }.map { it.first }
                if (recognized.size > 1) throw NativeFormatException("Ambiguous native backend recognition")
                if (recognized.isNotEmpty()) {
                    val registration = recognized.single()
                    val owner = session.stableLocalOwner()
                    if (owner != null) {
                        val backend = registration.prepare(NativeBackendRequest(NativeAssociationKey.project(local.customCacheKey), sourceGeneration, owner, retirementRegistry) {
                            cancelled.get() || session.isCancelled()
                        })
                        adoptBackend(registration, backend, owner, session)
                    } else {
                        val hostBackend = registration as? NativeHostBackendRegistration
                            ?: throw NativeFormatException("Recognized native source requires an authorized local owner")
                        val capability = CommittedHostInput(reader, stablePositional = false) { cancelled.get() || released || session.isCancelled() }
                        val backend = try {
                            hostBackend.prepareHost(NativeHostBackendRequest(NativeAssociationKey.project(local.customCacheKey), sourceGeneration, backendPrefix, capability, retirementRegistry))
                        } catch (failure: NativeBackendFailure) {
                            if (registration !is SurroundIsoRegistration || failure.reason != "profile_unqualified" ||
                                cancelled.get() || released || session.isCancelled()) throw failure
                            reader.rewindForCandidate()
                            decision = ContainerAdmission.Decision.Stock("Surround movie native PCM profile unavailable")
                            return
                        }
                        try {
                            if (cancelled.get() || session.isCancelled() || backend.descriptor.backendId != registration.id) throw IOException("Native host preparation cancelled or changed")
                            committedHost = capability; backendId = registration.id; backendPrepared = PreparedNativeLease(backend)
                            decision = ContainerAdmission.Decision.Stock("Host backend prepared")
                        } catch (failure: Throwable) { try { backend.close() } catch (close: Throwable) { failure.addSuppressed(close) }; throw failure }
                    }
                    return
                }
                inspectedFailure?.let { throw it }
                val selectedCore = coreDecision ?: classifyCore(initial, session, reader, deadline)
                decision = if (fixedProbeWithheld && selectedCore is ContainerAdmission.Decision.Stock)
                    ContainerAdmission.Decision.Unqualified("Fixed-offset native probe withheld for ambiguous container; stock remains eligible")
                else selectedCore
            }

            private fun adoptBackend(registration: NativeAudioBackendRegistration, backend: PreparedNativeAudioInput,
                owner: StableLocalDataSource, session: HostInputSession) {
                try {
                    if (cancelled.get() || session.isCancelled()) throw IOException("Source selection cancelled")
                    if (backend.descriptor.backendId != registration.id) throw NativeFormatException("Native backend identity mismatch")
                    owner.validateIdentity()
                    backendId = registration.id; backendPrepared = PreparedNativeLease(backend)
                    decision = ContainerAdmission.Decision.Stock("Backend prepared")
                } catch (failure: Throwable) {
                    try { backend.close() } catch (close: Throwable) { failure.addSuppressed(close) }
                    throw failure
                }
            }

            private fun classifyCore(initial: ByteArray, session: HostInputSession, reader: ReplayHostIo, deadline: Long): ContainerAdmission.Decision = when {
                    android.os.SystemClock.elapsedRealtime() > deadline -> ContainerAdmission.Decision.Unqualified("Source preflight deadline exceeded")
                    ProgressiveRequestPolicy.hasIcyMetadata(session.responseHeaders()) -> ContainerAdmission.Decision.Unqualified("ICY-interleaved source uses stock playback")
                    initial.size >= 4 && String(initial, 0, 4, Charsets.US_ASCII) == "fLaC" -> {
                        val ordinary = ContainerAdmission.flac(initial)
                        if (ordinary is ContainerAdmission.Decision.Unqualified && initial.size >= 42) {
                            val packed = java.nio.ByteBuffer.wrap(initial, 18, 8).order(java.nio.ByteOrder.BIG_ENDIAN).long
                            val channels = ((packed ushr 41) and 7).toInt() + 1
                            val bits = ((packed ushr 36) and 31).toInt() + 1
                            if (channels in setOf(6, 8) && bits in setOf(8, 12, 16, 20, 24, 32)) {
                                if (observation != null) throw NativeFormatException("Multichannel observation is not available")
                                reader.rewindForCandidate()
                                val mask = try { FlacLayoutEvidence.inspect(reader, channels) { cancelled.get() || android.os.SystemClock.elapsedRealtime() > deadline } }
                                    catch (_: FlacLayoutMissing) { null } finally { reader.rewindForCandidate() }
                                if (mask == null) ContainerAdmission.Decision.Unqualified("Untagged multichannel FLAC uses stock playback")
                                else ContainerAdmission.Decision.Native(NativeCandidate(NativeContainer.FLAC, NativeCodec.FLAC, flacMask = mask))
                            } else ordinary
                        } else ordinary
                    }
                    ContainerAdmission.looksMov(initial) || ContainerAdmission.looksCaf(initial) -> {
                        val size = session.size()
                        val owner = session.stableLocalOwner()
                        if (size > 1024 * 1024 && owner != null) {
                            val cursor = ContainerHeaderCursor(size, owner::readAt, {
                                if (cancelled.get() || session.isCancelled()) throw IOException("Input cancelled")
                            }, { android.os.SystemClock.elapsedRealtime() }, deadline)
                            val caf = ContainerAdmission.looksCaf(initial)
                            val cafResult = if (caf) CafHeaderScan.inspect(cursor) else null
                            val movResult = if (caf) null else MovHeaderScan.inspect(cursor)
                            val scanned = cafResult?.decision ?: checkNotNull(movResult).decision
                            if (scanned is ContainerAdmission.Decision.Protected || scanned is ContainerAdmission.Decision.Corrupt) scanned else {
                                // These 12 bytes are guaranteed metadata: CAF header+desc tag, or a valid ftyp header.
                                val validSniff = PositionalSniff.metadataOnly(initial, caf)
                                if (!validSniff) throw NativeFormatException("Malformed container sniff prefix")
                                fun verifyRawFallback() {
                                    RawHeaderEvidence.verify(cursor, initial, deadline, owner::validateIdentity, owner::invalidate)
                                }
                                verifyRawFallback()
                                if (scanned !is ContainerAdmission.Decision.Native) scanned else {
                                val extents = cafResult?.media?.let(::listOf) ?: checkNotNull(movResult).media
                                val expected = cafResult?.format ?: checkNotNull(movResult?.format)
                                val admittedHeaderDigest = cursor.evidenceDigest()
                                val overlay = cafResult?.unknownSizeField?.let {
                                    NativeHeaderOverlay.finalCafData(it, size, checkNotNull(cafResult.unknownRawSize), sourceGeneration,
                                        owner.resourceReceipt(), admittedHeaderDigest, expected.validBits)
                                }
                                fun verifyBoundOwner() {
                                    try {
                                        owner.validateIdentity()
                                        overlay?.verifyBinding(sourceGeneration, owner.resourceReceipt(), admittedHeaderDigest)
                                    } catch (changed: SourceChangedException) { owner.invalidate(); throw changed }
                                }
                                verifyBoundOwner()
                                val view = NativePositionalView(size, owner::readAt, extents, cursor.authorizedExtents(), overlay,
                                    ::verifyBoundOwner,
                                    { try { cursor.verifyRawEvidence(deadline, admission = true) } catch (changed: SourceChangedException) { owner.invalidate(); throw changed } },
                                    { try { cursor.verifyRawEvidence() } catch (changed: SourceChangedException) { owner.invalidate(); throw changed } }, { cancelled.get() || session.isCancelled() },
                                    { android.os.SystemClock.elapsedRealtime() }, deadline, cursor::reserveNativeRead, cursor::recordNativeRead, cursor::recordNativeSeek)
                                try {
                                    val native = NativeInput.open(view, scanned.candidate, cafResult?.packetSizes ?: movResult?.packetSizes,
                                        cafResult?.packetPositions ?: movResult?.packetPositions, cafResult?.packetTimestamps ?: movResult?.packetTimestamps, retirementRegistry)
                                    try {
                                        if (!expected.matches(NativeDescriptor.parse(native.descriptor()))) throw NativeFormatException("Native header differs from admitted structural evidence")
                                        view.commit()
                                        nativeView = view; prepared = PreparedNativeLease(native)
                                    } catch (failure: Throwable) {
                                        try { native.close() } catch (close: Throwable) { failure.addSuppressed(close); throw IOException("Native header retirement failed", failure) }
                                        throw failure
                                    }
                                    scanned
                                } catch (refusal: NativeHeaderUnqualifiedException) {
                                    verifyRawFallback()
                                    ContainerAdmission.Decision.Unqualified(refusal.message ?: "Native header requires unavailable metadata")
                                }
                                }
                            }
                        } else if (!session.isSeekable() || size < 0 || size > 1024 * 1024) {
                            ContainerAdmission.Decision.Unqualified("ALAC candidate requires a known-size seekable source within the 1 MiB structural window")
                        } else {
                            val all = ByteArray(size.toInt())
                            initial.copyInto(all, endIndex = minOf(initial.size, all.size))
                            var at = minOf(initial.size, all.size)
                            while (at < all.size && !cancelled.get() && android.os.SystemClock.elapsedRealtime() <= deadline) {
                                val n = reader.read(all, at, all.size - at)
                                if (n == C.RESULT_END_OF_INPUT) break
                                at += n
                            }
                            when {
                                cancelled.get() -> throw IOException("Source selection cancelled")
                                android.os.SystemClock.elapsedRealtime() > deadline -> ContainerAdmission.Decision.Unqualified("Source preflight deadline exceeded")
                                at != all.size -> ContainerAdmission.Decision.Corrupt("Truncated container during preflight")
                                ContainerAdmission.looksMov(all) -> ContainerAdmission.inspectMov(all)
                                else -> ContainerAdmission.inspectCaf(all)
                            }
                        }
                    }
                    else -> ContainerAdmission.Decision.Stock("Stock progressive source")
                }
        }
    }
}
