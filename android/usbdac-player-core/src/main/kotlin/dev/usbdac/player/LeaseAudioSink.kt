package dev.usbdac.player

import androidx.annotation.OptIn
import androidx.media3.common.util.UnstableApi
import androidx.media3.exoplayer.audio.AudioSink
import androidx.media3.exoplayer.audio.ForwardingAudioSink
import java.nio.ByteBuffer

/** Binds a delegate sink to one router lease; callbacks are attributed to that lease. */
@OptIn(UnstableApi::class)
internal class LeaseAudioSink(private val delegate: AudioSink, private val lease: SinkLease, private val digitalBridge: RouterDigitalLeaseBridge? = null,
    private val onTrack: ((AudioSink.AudioTrackConfig) -> Unit)? = null) : ForwardingAudioSink(delegate), PlatformDrmAudioSink, dev.usbdac.media3.NativePcmKeyedSink, dev.usbdac.media3.NativeDrainOutputSource, dev.usbdac.media3.NativePcmIntervalSink, dev.usbdac.media3.PcmLayoutSink, dev.usbdac.media3.SourcePcmPrecisionSink, dev.usbdac.media3.PcmFrameProgressSource, dev.usbdac.media3.DsdPcmProvenanceSink, dev.usbdac.media3.PlayerRolloverSink, dev.usbdac.media3.PlayerPcmOriginSink, ConfiguredClearPrefixSink {
    override fun queryOriginAdmission(format: androidx.media3.common.Format, layout: dev.usbdac.media3.PcmLayoutDescriptor?,
        numericKind: dev.usbdac.media3.NativePcmNumericKind, validBits: Int?): dev.usbdac.media3.PlayerPcmOriginAdmission =
        (delegate as? dev.usbdac.media3.PlayerPcmOriginSink)?.queryOriginAdmission(format, layout, numericKind, validBits)
            ?: dev.usbdac.media3.PlayerPcmOriginAdmission.UNAVAILABLE
    private var boundOriginOffer: dev.usbdac.media3.PlayerPcmOriginOffer? = null
    private var boundOriginBuffer: ByteBuffer? = null
    override fun beginOrigin(offer: dev.usbdac.media3.PlayerPcmOriginOffer, buffer: ByteBuffer): dev.usbdac.media3.OriginOfferResult {
        if (token?.let(lease::mayWrite) != true) return dev.usbdac.media3.OriginOfferResult.UNAVAILABLE
        if (boundOriginOffer != null && (boundOriginOffer !== offer || boundOriginBuffer !== buffer)) return dev.usbdac.media3.OriginOfferResult.BACKPRESSURE
        val result = (delegate as? dev.usbdac.media3.PlayerPcmOriginSink)?.beginOrigin(offer, buffer)
            ?: dev.usbdac.media3.OriginOfferResult.UNAVAILABLE
        if (result == dev.usbdac.media3.OriginOfferResult.BOUND) { boundOriginOffer = offer; boundOriginBuffer = buffer }
        return result
    }
    override fun retireOriginTrim(offer: dev.usbdac.media3.PlayerPcmOriginOffer, buffer: ByteBuffer, trimmedFrames: Long): Boolean =
        boundOriginOffer === offer && boundOriginBuffer === buffer && token?.let(lease::mayWrite) == true &&
            (delegate as? dev.usbdac.media3.PlayerPcmOriginSink)?.retireOriginTrim(offer, buffer, trimmedFrames) == true
    override fun takeOriginTransfers(buffer: ByteBuffer) = if (boundOriginOffer != null && boundOriginBuffer === buffer)
        (delegate as? dev.usbdac.media3.PlayerPcmOriginSink)?.takeOriginTransfers(buffer) ?: emptyList() else emptyList()
    override fun endOriginInput(buffer: ByteBuffer) {
        check(boundOriginOffer != null && boundOriginBuffer === buffer)
        (delegate as? dev.usbdac.media3.PlayerPcmOriginSink)?.endOriginInput(buffer)
        boundOriginOffer = null; boundOriginBuffer = null
    }
    override fun cancelOrigin(offer: dev.usbdac.media3.PlayerPcmOriginOffer, reason: dev.usbdac.media3.OriginCancellation) {
        if (boundOriginOffer !== offer) return
        (delegate as? dev.usbdac.media3.PlayerPcmOriginSink)?.cancelOrigin(offer, reason)
        boundOriginOffer = null; boundOriginBuffer = null
    }
    override fun capturePlayerTerminalBoundary(revision: Long) = if (token?.let(lease::mayWrite) == true)
        (delegate as? dev.usbdac.media3.PlayerRolloverSink)?.capturePlayerTerminalBoundary(revision) else null
    override fun bindPlayerSuccessor(identity: Any?, revision: Long, sameSinkTransition: Boolean) { (delegate as? dev.usbdac.media3.PlayerRolloverSink)?.bindPlayerSuccessor(identity, revision, sameSinkTransition) }
    override fun detachPlayerRetainedLeg(boundary: dev.usbdac.PlayerTerminalBoundary): dev.usbdac.media3.OpenedOutput {
        check(token?.let(lease::mayWrite) == true)
        return checkNotNull(delegate as? dev.usbdac.media3.PlayerRolloverSink).detachPlayerRetainedLeg(boundary)
    }
    override fun mayPumpRetainedOrigins(): Boolean = token?.let(lease::mayWrite) == true &&
        ((delegate as? dev.usbdac.media3.PlayerRolloverSink)?.mayPumpRetainedOrigins() ?: true)
    override fun hasRetainedOriginInput(buffer: java.nio.ByteBuffer): Boolean = token?.let(lease::mayWrite) == true && (delegate as? dev.usbdac.media3.PlayerRolloverSink)?.hasRetainedOriginInput(buffer) == true
    override fun writeRetainedOrigin(buffer: java.nio.ByteBuffer, mapping: dev.usbdac.media3.PlayerPcmFrameMapping, progress: () -> dev.usbdac.PlayerPcmProgress,
        process: (java.nio.ByteBuffer) -> dev.usbdac.PlayerPcmProcessResult): Boolean =
        token?.let(lease::mayWrite) == true && (delegate as? dev.usbdac.media3.PlayerRolloverSink)?.writeRetainedOrigin(buffer, mapping, progress, process) == true
    override fun advanceRetainedOrigins(frontier: dev.usbdac.PlayerPcmTransformFrontier) {
        if (token?.let(lease::mayWrite) == true) (delegate as? dev.usbdac.media3.PlayerRolloverSink)?.advanceRetainedOrigins(frontier)
    }
    override fun cancelRetainedOrigins(reason: dev.usbdac.media3.OriginCancellation) {
        (delegate as? dev.usbdac.media3.PlayerRolloverSink)?.cancelRetainedOrigins(reason)
    }
    override fun noteRetainedNativeInput(buffer: ByteBuffer, completed: Boolean) { if (token?.let(lease::mayWrite) == true)
        (delegate as? dev.usbdac.media3.PlayerRolloverSink)?.noteRetainedNativeInput(buffer, completed) }
    override fun retainedDsdBlock() = if (token?.let(lease::mayWrite) == true)
        (delegate as? dev.usbdac.media3.PlayerRolloverSink)?.retainedDsdBlock() else null
    override fun retainedNativeBlock() = if (token?.let(lease::mayWrite) == true)
        (delegate as? dev.usbdac.media3.PlayerRolloverSink)?.retainedNativeBlock() else null
    override fun retainedNativeSourceTerminal(occurrence: dev.usbdac.media3.NativePcmOccurrence) = if (token?.let(lease::mayWrite) == true)
        (delegate as? dev.usbdac.media3.PlayerRolloverSink)?.retainedNativeSourceTerminal(occurrence) else null
    override fun playerTransformedNativeProgress() = if (token?.let(lease::mayWrite) == true)
        (delegate as? dev.usbdac.media3.PlayerRolloverSink)?.playerTransformedNativeProgress() else null
    override fun playerTransformedNativeTerminal(occurrence: dev.usbdac.media3.NativePcmOccurrence) = if (token?.let(lease::mayWrite) == true)
        (delegate as? dev.usbdac.media3.PlayerRolloverSink)?.playerTransformedNativeTerminal(occurrence) else null
    override fun playerTransformDependencies() = if (token?.let(lease::mayWrite) == true)
        (delegate as? dev.usbdac.media3.PlayerRolloverSink)?.playerTransformDependencies() ?: emptyList() else emptyList()
    override fun captureFailedPlayerTrim(buffer: java.nio.ByteBuffer) = if (token?.let(lease::mayWrite) == true)
        (delegate as? dev.usbdac.media3.PlayerRolloverSink)?.captureFailedPlayerTrim(buffer) else null
    override fun detachFrozenPlayerPcm(buffer: java.nio.ByteBuffer, snapshot: dev.usbdac.media3.PlayerPcmTrimSnapshot) =
        if (token?.let(lease::mayWrite) == true) (delegate as? dev.usbdac.media3.PlayerRolloverSink)?.detachFrozenPlayerPcm(buffer, snapshot) else null
    override fun bindPlatformReadAuthority(authority: PlatformDrmReadAuthority?) { (delegate as? PlatformDrmAudioSink)?.bindPlatformReadAuthority(authority) }
    override fun armProtectedRollover(): Boolean = (delegate as? PlatformDrmAudioSink)?.armProtectedRollover() == true
    override fun beginPlatformCapability(protectedContent: Boolean) { (delegate as? PlatformDrmAudioSink)?.beginPlatformCapability(protectedContent) }
    override fun endPlatformCapability() { (delegate as? PlatformDrmAudioSink)?.endPlatformCapability() }
    override fun stagePlatformOutput(protectedContent: Boolean, layout: PlatformProducerLayout?) { (delegate as? PlatformDrmAudioSink)?.stagePlatformOutput(protectedContent, layout) }
    override fun beginPlatformBuffer(protectedContent: Boolean, permitsDirect: Boolean, report: PlatformDrmReportContext?) { (delegate as? PlatformDrmAudioSink)?.beginPlatformBuffer(protectedContent, permitsDirect, report) }
    override fun endPlatformBuffer() { (delegate as? PlatformDrmAudioSink)?.endPlatformBuffer() }
    override fun protectedAcceptance(): PlatformDrmPcmRoutingSink.Acceptance? = (delegate as? PlatformDrmAudioSink)?.protectedAcceptance()
    override fun confirmsNoProtectedDirectOutput(): Boolean = (delegate as? PlatformDrmAudioSink)?.confirmsNoProtectedDirectOutput() == true
    override fun requestPlatformRestartRetirement(marker: Any): Boolean = (delegate as? PlatformDrmAudioSink)?.requestPlatformRestartRetirement(marker) == true
    override fun cancelPlatformRestartRetirement(marker: Any): Boolean = (delegate as? PlatformDrmAudioSink)?.cancelPlatformRestartRetirement(marker) == true
    override fun advancePlatformRestartRetirement(marker: Any, shouldPlay: Boolean): PlatformRestartRetirement =
        (delegate as? PlatformDrmAudioSink)?.advancePlatformRestartRetirement(marker, shouldPlay)
            ?: PlatformRestartRetirement.Unavailable("Platform output retirement unavailable")
    val hasDigitalBridge: Boolean get() = digitalBridge != null
    private var dsdTagOwner: Pair<Long, dev.usbdac.media3.DsdConversionSpanKey>? = null
    override fun beginDsdPcmBlock(evidence: dev.usbdac.media3.DsdConversionSpanEvidence, buffer: ByteBuffer,
        firstPcmFrame: Long, frameCount: Int, listener: dev.usbdac.media3.DsdPcmAcceptanceListener): Boolean {
        val owner = token ?: return false
        if (!lease.mayWrite(owner)) return false
        if (dsdTagOwner?.let { it.first != owner || it.second != evidence.key } == true) return false
        val accepted = (delegate as? dev.usbdac.media3.DsdPcmProvenanceSink)?.beginDsdPcmBlock(evidence, buffer, firstPcmFrame, frameCount, listener) == true
        if (accepted) dsdTagOwner = owner to evidence.key
        return accepted
    }
    override fun endDsdPcmBlock(key: dev.usbdac.media3.DsdConversionSpanKey, discardedFrames: Int) {
        val owner = token ?: return
        if (dsdTagOwner != (owner to key)) return
        (delegate as? dev.usbdac.media3.DsdPcmProvenanceSink)?.endDsdPcmBlock(key, discardedFrames)
        dsdTagOwner = null
    }
    override fun abandonDsdPcmBlock(key: dev.usbdac.media3.DsdConversionSpanKey) {
        val owner = token ?: return
        if (dsdTagOwner != (owner to key)) return
        (delegate as? dev.usbdac.media3.DsdPcmProvenanceSink)?.abandonDsdPcmBlock(key)
        dsdTagOwner = null
    }
    override fun pcmFrameProgress(): dev.usbdac.media3.PcmFrameProgress? =
        if (token?.let(lease::mayWrite) == true) (delegate as? dev.usbdac.media3.PcmFrameProgressSource)?.pcmFrameProgress() else null
    override fun supportsSourcePcmPrecision(format: androidx.media3.common.Format, layout: dev.usbdac.media3.PcmLayoutDescriptor,
        kind: dev.usbdac.media3.NativePcmNumericKind, validBits: Int?): Boolean =
        (delegate as? dev.usbdac.media3.SourcePcmPrecisionSink)?.supportsSourcePcmPrecision(format, layout, kind, validBits)
            ?: supportsPcmLayout(format, layout)
    override fun configureSourcePcmPrecision(evidence: dev.usbdac.media3.PcmNumericDescriptor) {
        check(token?.let(lease::mayWrite) == true) { "PCM output lease unavailable" }
        (delegate as? dev.usbdac.media3.SourcePcmPrecisionSink)?.configureSourcePcmPrecision(evidence)
    }
    override fun clearSourcePcmPrecision() { if (token?.let(lease::mayWrite) == true) (delegate as? dev.usbdac.media3.SourcePcmPrecisionSink)?.clearSourcePcmPrecision() }
    override fun beginSourcePcmBlock(occurrence: dev.usbdac.media3.NativePcmOccurrence, buffer: java.nio.ByteBuffer) {
        check(token?.let(lease::mayWrite) == true) { "PCM output lease unavailable" }
        (delegate as? dev.usbdac.media3.SourcePcmPrecisionSink)?.beginSourcePcmBlock(occurrence, buffer)
    }
    override fun finishSourcePcmBlock(buffer: java.nio.ByteBuffer) {
        check(token?.let(lease::mayWrite) == true) { "PCM output lease unavailable" }
        (delegate as? dev.usbdac.media3.SourcePcmPrecisionSink)?.finishSourcePcmBlock(buffer)
    }
    override fun supportsPcmLayout(format: androidx.media3.common.Format, layout: dev.usbdac.media3.PcmLayoutDescriptor): Boolean =
        (delegate as? dev.usbdac.media3.PcmLayoutSink)?.supportsPcmLayout(format, layout) == true
    override fun configurePcmLayout(config: AudioSink.AudioSinkConfig, layout: dev.usbdac.media3.PcmLayoutDescriptor) {
        if (token?.let(lease::mayWrite) != true) throw AudioSink.ConfigurationException("PCM output lease unavailable", config.format)
        val target = delegate as? dev.usbdac.media3.PcmLayoutSink ?: throw AudioSink.ConfigurationException("PCM layout unsupported", config.format)
        val key = digitalBridge?.configure(config)
        try { target.configurePcmLayout(config, layout); digitalBridge?.completeConfiguration(key); configurationObserver?.invoke(config) } catch (failure: Throwable) { digitalBridge?.invalidateConfiguration(key); throw failure }
    }
    override fun nativeDrainOutput(): dev.usbdac.media3.NativeDrainOutput? =
        if (digitalBridge == null && token?.let(lease::mayWrite) == true) (delegate as? dev.usbdac.media3.NativeDrainOutputSource)?.nativeDrainOutput() else null
    override fun beginNativeInterval(block: dev.usbdac.media3.NativePcmIntervalBlock, buffer: ByteBuffer) { if (digitalBridge == null && token?.let(lease::mayWrite) == true) {
        token?.let { lease.protectUnstartedOutput(it, block.retainUnstartedOutput) }
        (delegate as? dev.usbdac.media3.NativePcmIntervalSink)?.beginNativeInterval(block, buffer)
    } }
    override fun finishNativeIntervalBlock(buffer: ByteBuffer) { if (digitalBridge == null && token?.let(lease::mayWrite) == true) (delegate as? dev.usbdac.media3.NativePcmIntervalSink)?.finishNativeIntervalBlock(buffer) }
    override fun sealNativeInterval(occurrence: dev.usbdac.media3.NativePcmOccurrence) { if (digitalBridge == null && token?.let(lease::mayWrite) == true) (delegate as? dev.usbdac.media3.NativePcmIntervalSink)?.sealNativeInterval(occurrence) }
    override fun acceptedNativeInterval(occurrence: dev.usbdac.media3.NativePcmOccurrence) = if (digitalBridge == null && token?.let(lease::mayWrite) == true) (delegate as? dev.usbdac.media3.NativePcmIntervalSink)?.acceptedNativeInterval(occurrence) else null
    override fun supportsNativePcmKeys(): Boolean = (delegate as? dev.usbdac.media3.NativePcmKeyedSink)?.supportsNativePcmKeys() == true
    override fun beginNativePcmBlock(key: dev.usbdac.media3.NativePcmBlockKey, channel: dev.usbdac.media3.NativePcmObservationChannel, buffer: ByteBuffer): Boolean =
        token?.let(lease::mayWrite) == true && (delegate as? dev.usbdac.media3.NativePcmKeyedSink)?.beginNativePcmBlock(key, channel, buffer) == true
    private var configuredPrefix: ConfiguredClearPrefix? = null
    private var configuredBufferBytes = 0L
    private var configuredBuffer: ByteBuffer? = null
    private var configuredBufferAccessUnits = 0
    fun bindConfiguredPrefix(prefix: ConfiguredClearPrefix) { configuredPrefix = prefix }
    override fun requestConfiguredBoundary(stream: androidx.media3.exoplayer.source.SampleStream, marker: Any) = configuredPrefix?.request(stream, marker) == true
    override fun configuredOutputUncertain() { configuredPrefix?.uncertain() }
    override fun configuredBoundaryProgress(marker: Any, shouldPlay: Boolean): ClearLegBoundaryProgress {
        val progress = configuredPrefix?.receipt(marker) ?: return ClearLegBoundaryProgress.Unavailable("clear_prefix_missing")
        if (progress !is ClearLegBoundaryProgress.Submitted) return progress
        if (shouldPlay) play() else pause()
        playToEndOfStream()
        return if (isEnded && !hasPendingData()) ClearLegBoundaryProgress.Drained(progress.receipt) else progress
    }
    private var token: Long? = null
    private var stockGuardIdentity: Any? = null
    fun bindStockGuard(identity: Any, current: () -> Boolean) {
        stockGuardIdentity = identity; (delegate as? ConfiguredStockGuardBinding)?.bindStockGuard(identity, current)
    }
    fun confirmedStockEncoding(identity: Any): Int? =
        (delegate as? ConfiguredStockGuardBinding)?.confirmedStockEncoding(identity)
    fun stockGuardInstalled(): Boolean = (delegate as? ConfiguredStockGuardBinding)?.stockGuardInstalled() == true
    private var trackEncodingObserver: ((AudioSink.AudioTrackConfig) -> Unit)? = null
    private var configurationObserver: ((AudioSink.AudioSinkConfig) -> Unit)? = null
    fun setConfigurationObserver(observer: ((AudioSink.AudioSinkConfig) -> Unit)?) { configurationObserver = observer }
    fun setTrackEncodingObserver(observer: ((AudioSink.AudioTrackConfig) -> Unit)?) { trackEncodingObserver = observer }
    private var acceptedOutput: ((Long, Long) -> Unit)? = null
    private var uncertainOutput: ((Long) -> Unit)? = null
    private var submissionLive: (() -> Boolean)? = null
    fun bind(token: Long, stream: androidx.media3.exoplayer.source.SampleStream? = null,
        period: androidx.media3.exoplayer.source.MediaSource.MediaPeriodId? = null,
        onAcceptedOutput: ((Long, Long) -> Unit)? = null, onUncertainOutput: ((Long) -> Unit)? = null,
        isSubmissionLive: (() -> Boolean)? = null) { check(this.token == null); this.token = token; acceptedOutput = onAcceptedOutput; uncertainOutput = onUncertainOutput; submissionLive = isSubmissionLive; digitalBridge?.bind(token, stream, period) }
    fun captureConfiguredPhysicalFacts(visit: Long, selectionRevision: Long): ConfiguredSignalPhysicalFacts? =
        if (token?.let(lease::mayWrite) == true) (delegate as? ConfiguredSignalFactsSource)?.captureConfiguredPhysicalFacts(visit, selectionRevision) else null
    fun bindPcmPlayback(binding: PcmPlaybackBinding) {
        check(token == binding.leaseToken && token?.let(lease::mayWrite) == true)
        (delegate as? PcmPlaybackBindingSink)?.bindPcmPlayback(binding)
        (delegate as? dev.usbdac.media3.PlayerPcmOriginScopeSink)?.bindOriginDeliveryScope(RouterPcmOriginDeliveryScope(binding))
    }
    fun unbind() {
        boundOriginOffer?.let { (delegate as? dev.usbdac.media3.PlayerPcmOriginSink)?.cancelOrigin(it, dev.usbdac.media3.OriginCancellation.RELEASE) }
        boundOriginOffer = null; boundOriginBuffer = null
        stockGuardIdentity?.let { (delegate as? ConfiguredStockGuardBinding)?.unbindStockGuard(it) }; stockGuardIdentity = null; trackEncodingObserver = null; configurationObserver = null; (delegate as? dev.usbdac.media3.PlayerPcmOriginScopeSink)?.bindOriginDeliveryScope(null); (delegate as? PcmPlaybackBindingSink)?.bindPcmPlayback(null); configuredPrefix = null; configuredBufferBytes = 0; configuredBuffer = null; configuredBufferAccessUnits = 0; digitalBridge?.unbind(); dsdTagOwner = null; acceptedOutput = null; uncertainOutput = null; submissionLive = null; token = null }
    override fun setListener(listener: AudioSink.Listener) {
        val bound = checkNotNull(token) { "Sink has no output lease" }
        super.setListener(object : AudioSink.Listener by listener {
            override fun onAudioTrackInitialized(audioTrackConfig: AudioSink.AudioTrackConfig) {
                if (digitalBridge == null) lease.trackOpened(bound)
                if (lease.mayWrite(bound)) { trackEncodingObserver?.invoke(audioTrackConfig); onTrack?.invoke(audioTrackConfig); listener.onAudioTrackInitialized(audioTrackConfig) }
            }
            override fun onAudioTrackReleased(audioTrackConfig: AudioSink.AudioTrackConfig) {
                if (digitalBridge == null) lease.trackReleased(bound); listener.onAudioTrackReleased(audioTrackConfig)
            }
            override fun onPositionAdvancing(playoutStartSystemTimeMs: Long) {
                if (digitalBridge == null) lease.diagnostic(bound, "presentation_advancing", "playoutStartMs=$playoutStartSystemTimeMs")
                listener.onPositionAdvancing(playoutStartSystemTimeMs)
            }
        })
    }
    override fun configure(audioSinkConfig: AudioSink.AudioSinkConfig) {
        if (token?.let(lease::mayWrite) != true) throw AudioSink.ConfigurationException("Output lease unavailable", audioSinkConfig.format)
        val key = digitalBridge?.configure(audioSinkConfig)
        try { super.configure(audioSinkConfig); digitalBridge?.completeConfiguration(key); configurationObserver?.invoke(audioSinkConfig) } catch (failure: Throwable) { digitalBridge?.invalidateConfiguration(key); throw failure }
    }
    override fun handleBuffer(buffer: ByteBuffer, presentationTimeUs: Long, encodedAccessUnitCount: Int): Boolean {
        if (token?.let(lease::mayWrite) != true) return false
        if (submissionLive?.invoke() == false) throw IllegalStateException("Encoded source epoch expired before PCM submission")
        if (configuredPrefix != null) {
            if (configuredBuffer == null) { configuredBuffer = buffer; configuredBufferAccessUnits = encodedAccessUnitCount }
            else if (configuredBuffer !== buffer || configuredBufferAccessUnits != encodedAccessUnitCount) configuredPrefix?.uncertain()
        }
        val before = buffer.position()
        var complete = false
        return try { super.handleBuffer(buffer, presentationTimeUs, encodedAccessUnitCount).also { complete = it } }
        catch (failure: Throwable) { configuredPrefix?.uncertain(); token?.let { uncertainOutput?.invoke(it) }; throw failure }
        finally {
            val consumed = buffer.position() - before
            if (configuredPrefix != null) {
                if (consumed < 0) configuredPrefix?.uncertain() else try { configuredBufferBytes = Math.addExact(configuredBufferBytes, consumed.toLong()) } catch (_: ArithmeticException) { configuredPrefix?.uncertain() }
                if (complete) {
                    if (buffer.hasRemaining()) configuredPrefix?.uncertain()
                    configuredPrefix?.accepted(encodedAccessUnitCount, configuredBufferBytes)
                    configuredBufferBytes = 0; configuredBuffer = null; configuredBufferAccessUnits = 0
                }
            }
            token?.let {
            val consumed = buffer.position() - before
            if (consumed < 0) { uncertainOutput?.invoke(it); lease.invalidateAccounting(it) } else {
                if (consumed > 0) acceptedOutput?.invoke(it, consumed.toLong())
                if (digitalBridge == null && consumed > 0) {
                    val output = try { (delegate as? dev.usbdac.media3.NativeDrainOutputSource)?.nativeDrainOutput() } catch (_: Exception) { null }
                    if (output != null) lease.observeNativeOutput(it, output.identity)
                    else playerTransformedNativeProgress()?.takeIf { progress -> progress.acceptedWireFrames > 0 }
                        ?.let { progress -> lease.observeNativeOutput(it, progress.outputIdentity) }
                }
                lease.sinkConsumed(it, consumed)
            }
        } }
    }
    override fun play() { super.play(); token?.let(lease::playRequested) }
    override fun pause() { super.pause(); token?.let(lease::paused) }
    override fun flush() { super.flush(); token?.let(lease::flushed) }
    override fun playToEndOfStream() {
        if (token?.let(lease::deferUnstartedDrain) == true) {
            token?.let { lease.diagnostic(it, "drain_deferred_unstarted", "accepted output is unstarted or paused") }
            return
        }
        val pending = super.hasPendingData()
        token?.let { lease.diagnostic(it, "drain_requested", "pending=$pending") }
        super.playToEndOfStream()
    }
    override fun isEnded(): Boolean {
        if (token?.let(lease::deferUnstartedDrain) == true) return false
        val ended = super.isEnded()
        if (ended) {
            val pending = super.hasPendingData()
            token?.let { lease.diagnostic(it, "drain_ended", "pending=$pending") }
        }
        return ended
    }
    override fun reset() {
        super.reset()
        token?.let(lease::sinkResetCompleted)
    }
    override fun release() {
        super.release()
        token?.let(lease::sinkResetCompleted)
    }
}
