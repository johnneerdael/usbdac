package dev.usbdac.player

import androidx.annotation.OptIn
import androidx.media3.common.C
import androidx.media3.common.util.UnstableApi
import androidx.media3.decoder.DecoderInputBuffer
import androidx.media3.exoplayer.FormatHolder
import androidx.media3.exoplayer.source.SampleStream
import java.io.IOException

/** Rejects protected or unproven samples before any renderer, including bypass renderers. */
@OptIn(UnstableApi::class)
internal class AdmittedSampleStream(internal val child: SampleStream, private var iecSource: IecAdmittedSource? = null,
    private val platformOutputReady: Boolean = false, stockOnly: Boolean = false,
    internal val platformProtectedItem: Boolean = false,
    private val visitTracker: PlatformDrmSelectedVisitTracker? = null,
    private val sourceOwner: PlatformDrmSelectedVisitTracker.SourceOwner? = null,
    private val admission: SourceStreamAdmissionIssuer? = null,
    private val onVisitBound: (androidx.media3.exoplayer.source.MediaSource.MediaPeriodId) -> Unit = {},
    private val restart: PlayerMediaSourceFactory.RestartSourceContext? = null,
    private val restartSeekPlanner: (AdmittedSampleStream, RestartFiniteSeekableWitness, Long) -> RestartSourceSeekReceipt? = { _, _, _ -> null },
    private val restoredSeekAcknowledger: (AdmittedSampleStream, androidx.media3.exoplayer.source.MediaSource.MediaPeriodId) -> RestartRestoredSeekReceipt? = { _, _ -> null },
    private val configuredIecIdentity: ConfiguredIecSourceIdentity? = null) : EncodedPcmOwnedStream, EncodedPcmOccurrenceStream, dev.usbdac.media3.NativeBackendRetirementStream, dev.usbdac.media3.NativeTerminalPositionStream, dev.usbdac.media3.PcmSourceLayoutStream, dev.usbdac.media3.DsdReportSource, dev.usbdac.media3.DsdBlockStream, dev.usbdac.media3.DsdConversionEvidenceSource, IecAdmittedSampleStream {
    /** Set only on the exact failed row rebuilt with the normal platform provider. */
    internal fun normalPlatformRestart(): Boolean = restart != null
    internal fun normalPlatformTrackGate(): RestartTrackGate? = restart?.trackGate
    internal fun requiresFlacDiscard(): Boolean = restart?.plan?.continuation is PlatformFallbackContinuation.AfterOutput
    @Volatile private var admissionLease = admission?.capture(child)
    internal class AdmissionRebind internal constructor(internal val owner: AdmittedSampleStream,
        internal val lease: SourceStreamAdmissionIssuer.Stream, val sourcePositionUs: Long)
    private var pendingAdmissionLease: AdmissionRebind? = null
    private var committedAdmissionRebind: AdmissionRebind? = null
    @Volatile private var encodedEpoch = 0L
    internal fun invalidateAdmission() {
        admissionLease = null; pendingAdmissionLease = null; committedAdmissionRebind = null; encodedEpoch++
        visitBindings.values.forEach { visitTracker?.invalidateOutputCoverage(it) }
        handoff.reset()
    }
    /** A retained reader cannot inherit the new lease until its renderer reset is acknowledged. */
    internal fun stageAdmissionRebind(sourcePositionUs: Long) {
        handoff.reset(); admissionLease = null; committedAdmissionRebind = null; encodedEpoch++
        visitBindings.values.forEach { visitTracker?.invalidateOutputCoverage(it) }
        pendingAdmissionLease = if (sourceRetired) null else admission?.capture(child)?.let { AdmissionRebind(this, it, sourcePositionUs) }
    }
    internal fun pendingAdmissionRebind(): AdmissionRebind? = pendingAdmissionLease
    internal fun commitAdmissionRebind(receipt: AdmissionRebind): Boolean {
        if (sourceRetired || receipt.owner !== this || pendingAdmissionLease !== receipt) return false
        if (admission?.contract(child, receipt.lease) == null) { pendingAdmissionLease = null; return false }
        admissionLease = receipt.lease; pendingAdmissionLease = null; committedAdmissionRebind = receipt; return true
    }
    /** Advance the visit fence only after the same source receipt has been committed. */
    internal fun acknowledgeVisitSeek(outerId: androidx.media3.exoplayer.source.MediaSource.MediaPeriodId, receipt: AdmissionRebind): Boolean {
        if (receipt !== committedAdmissionRebind || receipt.owner !== this || visitBindings[outerId] == null || admission?.contract(child, receipt.lease) == null) return false
        val tracker = visitTracker ?: return false
        val owner = sourceOwner ?: return false
        val result = tracker.acknowledgeSourceSeek(owner, outerId, owner.fence, tracker.selectionFence())
        if (result) committedAdmissionRebind = null
        return result
    }
    private fun admittedContract(): SourceStreamAdmissionIssuer.Contract? = admissionLease?.let { admission?.contract(child, it) }
    private val unavailableEncodedReceipt = object : EncodedSourceReceipt {
        override val sourceKind = "unavailable"; override val representationIdentity = "unavailable"; override val generation = 0L
        override val clear = false; override fun isCurrent() = false
    }
    private val unavailableEncodedAuthority = object : EncodedSourceStreamAuthority {
        override val receipt = unavailableEncodedReceipt
        override fun ownsStream(stream: SampleStream) = false
        override fun ownsInitialPosition(stream: SampleStream) = false
        override fun hasRequiredPreroll(format: androidx.media3.common.Format) = false
    }
    private var cachedEncodedSource: EncodedSourceStreamAuthority? = null
    private var cachedEncodedReceipt: EncodedSourceReceipt? = null
    private var cachedEncodedEpoch = -1L
    private var cachedEncodedLease: SourceStreamAdmissionIssuer.Stream? = null
    private var cachedEncodedProxy: EncodedSourceStreamAuthority? = null
    override val encodedAuthority: EncodedSourceStreamAuthority get() {
        val source = (child as? EncodedPcmOwnedStream)?.encodedAuthority ?: return unavailableEncodedAuthority
        val sourceReceipt = source.receipt; val epoch = encodedEpoch; val sourceLease = admissionLease
        if (cachedEncodedSource === source && cachedEncodedReceipt === sourceReceipt && cachedEncodedEpoch == epoch && cachedEncodedLease === sourceLease)
            cachedEncodedProxy?.let { return it }
        fun valid() = sourceLease != null && admissionLease === sourceLease && encodedEpoch == epoch && !sourceRetired && !platformProtectedItem && !protectedFormat && failure == null &&
            admittedContract() != null && handoff.pending() == null && source.receipt === sourceReceipt && sourceReceipt.clear && sourceReceipt.isCurrent() && source.ownsStream(child)
        val proxy = if (source is UsacEncodedStreamAuthority) object : UsacEncodedStreamAuthority {
            private val configuration = source.configurationIdentity
            override val receipt get() = sourceReceipt
            override val configurationIdentity get() = configuration
            override fun immutableAudioSpecificConfig() = if (valid() && source.configurationIdentity == configuration) source.immutableAudioSpecificConfig().copyOf() else ByteArray(0)
            override fun guaranteesBoundedConsumption(maxAudioBytes: Int) = valid() && source.guaranteesBoundedConsumption(maxAudioBytes)
            override fun isWorkerEpochCurrent(generation: Long, representationIdentity: String, configurationIdentity: String) =
                sourceLease != null && admissionLease === sourceLease && encodedEpoch == epoch && !sourceRetired && !protectedFormat &&
                    configurationIdentity == configuration && source.isWorkerEpochCurrent(generation, representationIdentity, configurationIdentity)
            override fun supportsUnprocessedPresentation() = valid() && source.supportsUnprocessedPresentation()
            override fun processingRequirement() = if (valid()) source.processingRequirement() else UsacProcessingRequirement.UNSUPPORTED
            override fun ownsStream(stream: SampleStream) = stream === this@AdmittedSampleStream && valid()
            override fun ownsInitialPosition(stream: SampleStream) = stream === this@AdmittedSampleStream && valid() && source.ownsInitialPosition(child)
            override fun hasRequiredPreroll(format: androidx.media3.common.Format) = valid() && source.hasRequiredPreroll(format)
            override fun consumedUsacAccessUnit(stream: SampleStream): UsacEncodedAccessUnitProof? =
                if (stream === this@AdmittedSampleStream && valid()) source.consumedUsacAccessUnit(child) else null
        } else if (source is Eac3EncodedStreamAuthority) object : Eac3EncodedStreamAuthority {
            override val receipt get() = sourceReceipt
            override fun ownsStream(stream: SampleStream) = stream === this@AdmittedSampleStream && valid()
            override fun ownsInitialPosition(stream: SampleStream) = stream === this@AdmittedSampleStream && valid() && source.ownsInitialPosition(child)
            override fun hasRequiredPreroll(format: androidx.media3.common.Format) = valid() && source.hasRequiredPreroll(format)
            override fun captureInitialCheckpoint(stream: SampleStream) =
                if (stream === this@AdmittedSampleStream && valid()) source.captureInitialCheckpoint(child) else null
            override fun eac3Readiness(stream: SampleStream) =
                if (stream === this@AdmittedSampleStream && valid()) source.eac3Readiness(child)
                else Eac3SourceReadiness.Unavailable(sourceReceipt.generation, "eac3_source_revoked")
            override fun firstEac3AccessUnit(stream: SampleStream) =
                if (stream === this@AdmittedSampleStream && valid()) source.firstEac3AccessUnit(child) else null
            override fun resolvePendingEac3AccessUnit(stream: SampleStream) =
                if (stream === this@AdmittedSampleStream && valid()) source.resolvePendingEac3AccessUnit(child) else null
            override fun consumedEac3Origin(stream: SampleStream) =
                if (stream === this@AdmittedSampleStream) source.consumedEac3Origin(child) else null
            override fun consumedEac3AccessUnit(stream: SampleStream) =
                if (stream === this@AdmittedSampleStream && valid()) source.consumedEac3AccessUnit(child) else null
        } else object : EncodedSourceStreamAuthority {
            override val receipt get() = sourceReceipt
            override fun ownsStream(stream: SampleStream) = stream === this@AdmittedSampleStream && valid()
            override fun ownsInitialPosition(stream: SampleStream) = stream === this@AdmittedSampleStream && valid() && source.ownsInitialPosition(child)
            override fun hasRequiredPreroll(format: androidx.media3.common.Format) = valid() && source.hasRequiredPreroll(format)
        }
        cachedEncodedSource = source; cachedEncodedReceipt = sourceReceipt; cachedEncodedEpoch = epoch; cachedEncodedLease = sourceLease; cachedEncodedProxy = proxy
        return proxy
    }
    internal fun hasTrustedStockAdmission(): Boolean = admittedContract() == SourceStreamAdmissionIssuer.Contract.STOCK_METADATA_PEEK
    internal fun hasCertifiedEncodedAuthority(): Boolean = encodedAuthority.ownsStream(this)
    override fun encodedPcmOccurrence(): dev.usbdac.media3.NativePcmOccurrence? =
        if (hasCertifiedEncodedAuthority()) (child as? EncodedPcmOccurrenceStream)?.encodedPcmOccurrence() else null
    internal fun stockAttemptRetirement(): StockAttemptRetirement? = admissionLease?.let { admission?.stockAttempt(child, it) }
    internal fun captureStockAdmission(): SourceStreamAdmissionIssuer.Stream? = admissionLease?.takeIf {
        admission?.contract(child, it) == SourceStreamAdmissionIssuer.Contract.STOCK_METADATA_PEEK
    }
    internal fun isCurrentStockAdmission(lease: SourceStreamAdmissionIssuer.Stream): Boolean =
        admissionLease === lease && admission?.contract(child, lease) == SourceStreamAdmissionIssuer.Contract.STOCK_METADATA_PEEK
    internal fun planRestartSeek(witness: RestartFiniteSeekableWitness, targetUs: Long): RestartSourceSeekReceipt? =
        if (sourceRetired) null else restartSeekPlanner(this, witness, targetUs)
    internal fun acknowledgeRestoredSeek(outer: androidx.media3.exoplayer.source.MediaSource.MediaPeriodId): RestartRestoredSeekReceipt? =
        if (sourceRetired) null else restoredSeekAcknowledger(this, outer)
    /** Installed before codec input only for metadata observed on this exact stock source. */
    internal fun createProtectedFlacMapping(format: androidx.media3.common.Format, streamOffsetUs: Long,
        outer: androidx.media3.exoplayer.source.MediaSource.MediaPeriodId): FlacRendererMapping? {
        if (!platformProtectedItem || sourceRetired || format.sampleMimeType != "audio/flac" || format.encoderDelay != 0 || format.encoderPadding != 0) return null
        val lease = captureStockAdmission() ?: return null
        val attempt = stockAttemptRetirement() ?: return null
        val evidence = attempt.protectedFlacTiming() ?: return null
        val table = evidence.table
        val config = table.configuration()
        if (config.size < 4 || format.id != table.trackId.toString() || format.sampleRate != table.sampleRate || format.channelCount != table.channels ||
            format.initializationData.size != 1 || !format.initializationData[0].contentEquals(byteArrayOf(0x66, 0x4c, 0x61, 0x43) + config.copyOfRange(4, config.size))) return null
        val continuation = (restart?.plan?.continuation as? PlatformFallbackContinuation.AfterOutput)?.rendererEvidence as? FlacContinuationEvidence
        if (requiresFlacDiscard() && continuation == null) return null
        val restored = if (continuation != null) acknowledgeRestoredSeek(outer) ?: return null else null
        if (continuation != null && (restored?.isCurrent() != true || !evidence.sameResource(continuation.frozen.sourceEvidence) ||
                !table.sameTiming(continuation.frozen.sourceEvidence.table) || continuation.seek !== restored.original)) return null
        val configuration = continuation?.frozen?.frontier?.configurationIdentity ?: Any()
        val trim = continuation?.frozen?.frontier?.trimIdentity ?: Any()
        val current = {
            val now = attempt.protectedFlacTiming()
            isCurrentStockAdmission(lease) && stockAttemptRetirement() === attempt && now != null && now.table === table && now.sameResource(evidence) &&
                (restored == null || restored.isCurrent())
        }
        val ledger = FlacSourceFrameLedger.create(this, lease, table, streamOffsetUs, configuration, trim, true, current) ?: return null
        val accepted = FlacAcceptedPcmLedger(this, lease, configuration, trim)
        val frontier = continuation?.frozen?.frontier
        val gate = frontier?.let { RestartPcmDiscardGate(it.firstUnacceptedFrame, it.sampleRate, it.channels, it.bytesPerSample, configuration, trim) }
        return FlacRendererMapping(this, ledger, accepted, table.sampleRate, table.channels, configuration, trim, evidence, gate, frontier?.firstUnacceptedFrame)
    }
    private val handoff = LatePlatformHandoffGate(child)
    private val visitBindings = LinkedHashMap<androidx.media3.exoplayer.source.MediaSource.MediaPeriodId, PlatformDrmSelectedVisitTracker.StreamBinding>()
    @Volatile private var sourceRetired = false
    internal fun bindVisitPeriod(outerId: androidx.media3.exoplayer.source.MediaSource.MediaPeriodId): Boolean {
        if (sourceRetired) return false
        if (visitBindings.containsKey(outerId)) return true
        val tracker = visitTracker ?: return false
        val owner = sourceOwner ?: return false
        val binding = if (restart != null) tracker.bindResetRendererStream(owner, outerId, this, restart.alias, restart.plan)
            else tracker.bindRendererStream(owner, outerId, this)
        if (binding == null) return false
        visitBindings[outerId] = binding
        onVisitBound(outerId)
        return true
    }
    internal fun releaseVisitAlias(outerId: androidx.media3.exoplayer.source.MediaSource.MediaPeriodId) {
        val binding = visitBindings.remove(outerId) ?: return
        visitTracker?.retireRendererStream(binding)
        if (sourceRetired && visitBindings.isEmpty()) handoff.reset()
    }
    internal fun visitBinding(outerId: androidx.media3.exoplayer.source.MediaSource.MediaPeriodId): PlatformDrmSelectedVisitTracker.StreamBinding? =
        visitBindings[outerId]
    internal fun beginOutputHistory(outerId: androidx.media3.exoplayer.source.MediaSource.MediaPeriodId,
        leg: PlatformDrmSelectedVisitTracker.OutputLeg): PlatformDrmSelectedVisitTracker.OutputHistory? {
        val binding = visitBindings[outerId] ?: return null
        return visitTracker?.beginOutputHistory(binding, leg)
    }
    internal fun recordOutput(history: PlatformDrmSelectedVisitTracker.OutputHistory, amount: Long): Boolean =
        visitTracker?.recordOutput(history, amount) == true
    internal fun sealStockOutputEnrollment(history: PlatformDrmSelectedVisitTracker.OutputHistory): Boolean =
        visitTracker?.sealStockOutputEnrollment(history) == true
    internal fun sealEncodedStockOutputEnrollment(history: PlatformDrmSelectedVisitTracker.OutputHistory): Boolean =
        visitTracker?.sealEncodedStockOutputEnrollment(history) == true
    internal fun markOutputHistoryUnknown(history: PlatformDrmSelectedVisitTracker.OutputHistory) { visitTracker?.markOutputHistoryUnknown(history) }
    internal fun retireOutputHistory(history: PlatformDrmSelectedVisitTracker.OutputHistory) { visitTracker?.retireOutputHistory(history) }
    internal fun consumeEncodedAttempt(outerId: androidx.media3.exoplayer.source.MediaSource.MediaPeriodId,
        format: androidx.media3.common.Format, native: Boolean): Boolean {
        val binding = visitBindings[outerId] ?: return false
        return visitTracker?.consumeEncodedAttempt(binding, format, native) == true
    }
    internal fun visitOuterPeriods(): List<androidx.media3.exoplayer.source.MediaSource.MediaPeriodId> = visitBindings.keys.toList()
    internal fun releaseSourceStream() {
        sourceRetired = true
        admissionLease = null; pendingAdmissionLease = null; committedAdmissionRebind = null; encodedEpoch++
        if (visitBindings.isEmpty()) handoff.reset()
    }
    internal fun latePlatformHandoff(): PlatformHandoffPending? = handoff.pending()
    internal fun requiresPlatformBinding(): Boolean = admittedContract() == null
    internal fun claimPlatformHandoff(marker: PlatformHandoffPending): Boolean = platformOutputReady && handoff.claim(marker)
    internal fun cancelLatePlatformHandoff() = handoff.reset()
    private var platformRenderer = stockOnly && platformOutputReady
    @Volatile private var protectedFormat = false
    internal fun bindPlatformRenderer(enabled: Boolean) { platformRenderer = enabled && platformOutputReady }
    private var clearSampleObserved=false
    private var configuredPrefix: ConfiguredClearPrefix? = null
    internal fun bindConfiguredPrefix(prefix: ConfiguredClearPrefix?) { configuredPrefix = prefix }
    internal fun configuredClearBoundaryCurrent(period: androidx.media3.exoplayer.source.MediaSource.MediaPeriodId): Boolean =
        !sourceRetired && !platformProtectedItem && failure == null && visitBindings[period] != null && handoff.pending() != null
    private var clearFormatConsumed = false
    private var configuredIecEpoch: Long? = null
    internal fun configuredIecReference(period: androidx.media3.exoplayer.source.MediaSource.MediaPeriodId): ConfiguredIecSourceReference? {
        if (!configuredClearCurrent(period)) return null
        val identity = configuredIecIdentity ?: return null
        val binding = visitBindings[period] ?: return null
        return ConfiguredIecSourceReference(this, period, encodedEpoch, binding, identity.contentId, identity.uriSha256)
    }
    internal fun attachConfiguredIec(reference: ConfiguredIecSourceReference, request: IecRequest): Boolean {
        if (reference.stream !== this || reference.sourceEpoch != encodedEpoch || iecSource != null ||
            !configuredClearCurrent(reference.period) || visitBindings[reference.period] !== reference.binding) return false
        iecSource = configuredIecIdentity?.admit(request, reference.period) ?: return false
        configuredIecEpoch = encodedEpoch
        return true
    }
    internal fun detachConfiguredIec() { if (configuredIecIdentity != null) { iecSource = null; configuredIecEpoch = null } }
    /** Exact protected source/visit authority; decoded-byte permission remains per-buffer at the renderer. */
    /** Captures this exact source epoch and visit; session/codec proof is supplied separately by the renderer. */
    internal fun protectedReadFence(period: androidx.media3.exoplayer.source.MediaSource.MediaPeriodId): (() -> Boolean)? {
        val binding = visitBindings[period] ?: return null
        val tracker = visitTracker ?: return null
        val epoch = encodedEpoch
        if (sourceRetired || failure != null || !tracker.isBindingLive(binding)) return null
        return { !sourceRetired && failure == null && encodedEpoch == epoch && visitBindings[period] === binding && tracker.isBindingLive(binding) }
    }
    internal fun configuredProtectedCurrent(period: androidx.media3.exoplayer.source.MediaSource.MediaPeriodId,
        admittedProtectedFormat: Boolean): Boolean = !sourceRetired && failure == null && visitBindings[period] != null &&
        (platformProtectedItem || protectedFormat || admittedProtectedFormat) && handoff.pending() == null
    internal fun configuredClearCurrent(period: androidx.media3.exoplayer.source.MediaSource.MediaPeriodId): Boolean =
        !sourceRetired && !platformProtectedItem && !protectedFormat && failure == null &&
            admittedContract() != null && handoff.pending() == null && visitBindings[period] != null
    internal fun hasAdmittedClearFormat(): Boolean = failure == null && admittedFormat && clearFormatConsumed
    override fun pcmSourceLayout(): dev.usbdac.media3.PcmSourceLayoutEvidence? =
        if (failure == null && admittedFormat && clearFormatConsumed) (child as? dev.usbdac.media3.PcmSourceLayoutStream)?.pcmSourceLayout() else null
    override fun authorizeExactPcm(): Boolean = failure == null && admittedFormat && clearFormatConsumed &&
        (child as? dev.usbdac.media3.PcmSourceLayoutStream)?.authorizeExactPcm() == true
    private fun admittedDsd(expected: dev.usbdac.media3.NativePcmOccurrence): Boolean =
        failure == null && admittedFormat && clearFormatConsumed && activationEligible == expected &&
            currentRetirement?.first == expected && nativeOccurrence() == expected
    override fun dsdSourceBinding(): dev.usbdac.media3.DsdSourceBinding? {
        val occurrence = nativeOccurrence() ?: return null
        if (!admittedDsd(occurrence)) return null
        val binding = (child as? dev.usbdac.media3.DsdReportSource)?.dsdSourceBinding() ?: return null
        return binding.takeIf { admittedDsd(occurrence) }
    }
    override fun bindDsdOccurrence(key: dev.usbdac.media3.DsdOccurrenceKey): Boolean =
        admittedDsd(key.occurrence) && (child as? dev.usbdac.media3.DsdReportSource)?.bindDsdOccurrence(key) == true && admittedDsd(key.occurrence)
    override fun originalDsd(expected: dev.usbdac.media3.DsdOccurrenceKey): dev.usbdac.media3.OriginalDsdReport? {
        if (!admittedDsd(expected.occurrence)) return null
        return (child as? dev.usbdac.media3.DsdReportSource)?.originalDsd(expected)?.takeIf { it.key == expected && admittedDsd(expected.occurrence) }
    }
    override fun dsdDescriptor(expected: dev.usbdac.media3.NativePcmOccurrence): dev.usbdac.media3.DsdStreamDescriptor? {
        if (!admittedDsd(expected)) return null
        return (child as? dev.usbdac.media3.DsdBlockStream)?.dsdDescriptor(expected)?.takeIf { admittedDsd(expected) }
    }
    override fun pollDsdBlock(expected: dev.usbdac.media3.NativePcmOccurrence): dev.usbdac.media3.DsdBlockRead {
        if (!admittedDsd(expected)) return dev.usbdac.media3.DsdBlockRead.Failure("DSD occurrence not admitted")
        val result = (child as? dev.usbdac.media3.DsdBlockStream)?.pollDsdBlock(expected)
            ?: return dev.usbdac.media3.DsdBlockRead.Failure("DSD source unavailable")
        return if (admittedDsd(expected)) result else dev.usbdac.media3.DsdBlockRead.Failure("DSD occurrence changed")
    }
    private val admittedConversionSpans = mutableSetOf<dev.usbdac.media3.DsdConversionSpanKey>()
    override fun dsdConversionSpan(expected: dev.usbdac.media3.DsdConversionSpanKey): dev.usbdac.media3.DsdConversionSpanEvidence? {
        if (!admittedDsd(expected.occurrence.occurrence)) return null
        val evidence = (child as? dev.usbdac.media3.DsdConversionEvidenceSource)?.dsdConversionSpan(expected) ?: return null
        if (evidence.key != expected || !admittedDsd(expected.occurrence.occurrence)) return null
        admittedConversionSpans.add(expected); return evidence
    }
    override fun dsdConversionProgress(expected: dev.usbdac.media3.DsdConversionSpanKey): dev.usbdac.media3.DsdConversionSpanProgress? =
        if (expected in admittedConversionSpans) (child as? dev.usbdac.media3.DsdConversionEvidenceSource)?.dsdConversionProgress(expected) else null
    override fun accepted(key: dev.usbdac.media3.DsdConversionSpanKey, firstPcmFrame: Long, acceptedFrames: Int) {
        if (key !in admittedConversionSpans) return
        val target = child as? dev.usbdac.media3.DsdConversionEvidenceSource ?: return
        if (admittedDsd(key.occurrence.occurrence)) target.accepted(key, firstPcmFrame, acceptedFrames) else target.unavailable(key)
    }
    override fun discarded(key: dev.usbdac.media3.DsdConversionSpanKey, firstPcmFrame: Long, discardedFrames: Int) {
        if (key in admittedConversionSpans) (child as? dev.usbdac.media3.DsdConversionEvidenceSource)?.discarded(key, firstPcmFrame, discardedFrames)
    }
    override fun unavailable(key: dev.usbdac.media3.DsdConversionSpanKey) {
        if (key in admittedConversionSpans) (child as? dev.usbdac.media3.DsdConversionEvidenceSource)?.unavailable(key)
    }
    override fun retireDsdConversionSpan(expected: dev.usbdac.media3.DsdConversionSpanKey): Boolean {
        if (expected !in admittedConversionSpans) return false
        val result = (child as? dev.usbdac.media3.DsdConversionEvidenceSource)?.retireDsdConversionSpan(expected) == true
        if (result) admittedConversionSpans.remove(expected)
        return result
    }
    private var currentRetirement: Pair<dev.usbdac.media3.NativePcmOccurrence, dev.usbdac.media3.NativeBackendRetirementStream>? = null
    private var activationEligible: dev.usbdac.media3.NativePcmOccurrence? = null
    private val pendingRetirements = LinkedHashMap<dev.usbdac.media3.NativePcmOccurrence, dev.usbdac.media3.NativeBackendRetirementStream>()
    override fun iecAdmittedSource(): IecAdmittedSource? = if(failure==null && admittedFormat && clearSampleObserved &&
        (configuredIecIdentity == null || configuredIecEpoch == encodedEpoch)) iecSource else null
    override fun nativeOccurrence(): dev.usbdac.media3.NativePcmOccurrence? =
        if (failure == null && admittedFormat && !protectedFormat) (child as? dev.usbdac.media3.NativeOccurrenceStream)?.nativeOccurrence() else null
    override fun nativeTerminalPosition(): dev.usbdac.media3.NativeTerminalPosition? {
        if (failure != null || !admittedFormat) return null
        val position = (child as? dev.usbdac.media3.NativeTerminalPositionStream)?.nativeTerminalPosition() ?: return null
        return position.takeIf { activationEligible == it.identity && currentRetirement?.first == it.identity && nativeOccurrence() == it.identity }
    }
    override fun markBackendOccurrenceAdmitted(expected: dev.usbdac.media3.NativePcmOccurrence): Boolean =
        failure == null && admittedFormat && currentRetirement?.first == expected
    private fun retirementFor(expected: dev.usbdac.media3.NativePcmOccurrence): dev.usbdac.media3.NativeBackendRetirementStream? =
        pendingRetirements[expected] ?: currentRetirement?.takeIf { it.first == expected }?.second
    override fun requestBackendRetirement(expected: dev.usbdac.media3.NativePcmOccurrence): Boolean {
        val capability = retirementFor(expected) ?: return false
        if (!capability.requestBackendRetirement(expected)) return false
        pendingRetirements[expected] = capability
        return true
    }
    override fun backendRetired(expected: dev.usbdac.media3.NativePcmOccurrence): Boolean {
        return retirementFor(expected)?.backendRetired(expected) == true
    }
    override fun backendRetirementPending(expected: dev.usbdac.media3.NativePcmOccurrence): Boolean =
        retirementFor(expected)?.backendRetirementPending(expected) == true
    override fun claimBackendHandoff(expected: dev.usbdac.media3.NativePcmOccurrence): dev.usbdac.media3.NativeBackendHandoff {
        val result = retirementFor(expected)?.claimBackendHandoff(expected) ?: dev.usbdac.media3.NativeBackendHandoff.STALE
        if (result == dev.usbdac.media3.NativeBackendHandoff.CLAIMED) pendingRetirements.remove(expected)
        return result
    }
    override fun authorizeBackendReselection(expected: dev.usbdac.media3.NativePcmOccurrence): Boolean =
        failure == null && admittedFormat && currentRetirement?.first == expected &&
            currentRetirement?.second?.authorizeBackendReselection(expected) == true
    override fun activateBackend(expected: dev.usbdac.media3.NativePcmOccurrence): Boolean =
        failure == null && admittedFormat && activationEligible == expected && currentRetirement?.first == expected &&
            currentRetirement?.second?.activateBackend(expected) == true
    override fun cancelPendingBackendRetirement(expected: dev.usbdac.media3.NativePcmOccurrence): Boolean {
        if (failure != null || !admittedFormat) return false
        val cancelled = retirementFor(expected)?.cancelPendingBackendRetirement(expected) == true
        if (cancelled) pendingRetirements.remove(expected)
        return cancelled
    }
    @Volatile private var failure: IOException? = null
    private var admittedFormat = false
    internal fun setNativeSeekIntentScope(scope: dev.usbdac.media3.NativeSeekIntentScope?) {
        (child as? dev.usbdac.media3.NativeSeekIntentReceiver)?.setNativeSeekIntentScope(scope)
    }

    override fun isReady(): Boolean = failure == null && child.isReady
    override fun maybeThrowError() { failure?.let { throw it }; child.maybeThrowError() }
    override fun skipData(positionUs: Long): Int {
        if (configuredPrefix != null || failure != null || !platformRenderer || !handoff.canSkipPlatform()) return 0
        return child.skipData(positionUs).also { if (it > 0) iecSource?.invalidate() }
    }
    override fun getFlags(): Int = child.flags

    override fun readData(holder: FormatHolder, buffer: DecoderInputBuffer, readFlags: Int): Int {
        if (failure != null || sourceRetired) return C.RESULT_NOTHING_READ
        if (admittedContract() == null && !platformRenderer) return C.RESULT_NOTHING_READ
        val inputPosition = buffer.data?.position() ?: 0
        val result = handoff.read(holder, buffer, readFlags, platformRenderer)
        if (handoff.pending() != null) {
            admittedFormat = false; clearFormatConsumed = false; clearSampleObserved = false
            protectedFormat = true; activationEligible = null
            return C.RESULT_NOTHING_READ
        }
        val reason = when {
            result == C.RESULT_FORMAT_READ && (holder.format?.drmInitData != null || holder.format?.cryptoType != C.CRYPTO_TYPE_NONE || holder.drmSession != null) && !platformRenderer -> "Protected format requires platform renderer"
            result == C.RESULT_FORMAT_READ && holder.format == null -> "Missing format"
            result == C.RESULT_BUFFER_READ && !buffer.isEndOfStream && !admittedFormat -> "Sample before admitted format"
            result == C.RESULT_BUFFER_READ && !buffer.isEndOfStream && buffer.isEncrypted && !platformRenderer -> "Encrypted sample requires platform renderer"
            else -> null
        }
        if (reason != null) {
            admittedFormat = false
            clearFormatConsumed = false
            activationEligible = null
            failure = SourceProtectionException(reason)
            holder.clear()
            buffer.clear()
            buffer.data?.limit(0)
            buffer.supplementalData?.limit(0)
            buffer.cryptoInfo.set(0, intArrayOf(), intArrayOf(), byteArrayOf(), byteArrayOf(), 0, 0, 0)
            return C.RESULT_NOTHING_READ
        }
        if (result == C.RESULT_FORMAT_READ) {
            admittedFormat = true
            protectedFormat = holder.format?.drmInitData != null || holder.format?.cryptoType != C.CRYPTO_TYPE_NONE || holder.drmSession != null
            if (protectedFormat) clearSampleObserved = false
            // OMIT applies to sample payload, not to a delivered format. MediaCodecRenderer
            // consumes its initial format with OMIT set; only PEEK leaves it unconsumed.
            clearFormatConsumed = !protectedFormat && readFlags and SampleStream.FLAG_PEEK == 0
            val retirement = if (protectedFormat) null else child as? dev.usbdac.media3.NativeBackendRetirementStream
            val occurrence = retirement?.nativeOccurrence()
            if (retirement != null && occurrence != null && retirement.markBackendOccurrenceAdmitted(occurrence)) {
                val pending = pendingRetirements.entries.iterator()
                while (pending.hasNext()) {
                    val item = pending.next()
                    if (!item.value.backendRetirementPending(item.key) && !item.value.backendRetired(item.key)) pending.remove()
                }
                currentRetirement = occurrence to retirement
                activationEligible = if (readFlags and (SampleStream.FLAG_OMIT_SAMPLE_DATA or SampleStream.FLAG_PEEK) == 0) occurrence else null
            } else { currentRetirement = null; activationEligible = null }
        }
        if (result == C.RESULT_BUFFER_READ && !buffer.isEndOfStream && readFlags and SampleStream.FLAG_PEEK == 0 &&
            readFlags and SampleStream.FLAG_OMIT_SAMPLE_DATA != 0) { configuredPrefix?.uncertain(); iecSource?.invalidate() }
        if (result == C.RESULT_BUFFER_READ && (readFlags and (SampleStream.FLAG_OMIT_SAMPLE_DATA or SampleStream.FLAG_PEEK))==0) {
            if (buffer.isEncrypted) { protectedFormat = true; clearFormatConsumed = false; clearSampleObserved = false }
            if(buffer.isEndOfStream) iecSource?.recordEnd()
            else if(!buffer.isEncrypted && !protectedFormat) {
                clearSampleObserved=true
                // Media3 1.11 no longer exposes a decode-only sample flag here.
                // Do not certify a bypass prefix or IEC access unit without that proof.
                configuredPrefix?.uncertain()
                iecSource?.invalidate()
            }
        }
        return result
    }
}

class SourceProtectionException(message: String) : IOException(message)
