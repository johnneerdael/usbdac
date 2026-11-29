package dev.usbdac.player

import android.media.AudioDeviceInfo
import android.os.Handler
import android.os.Looper
import androidx.annotation.OptIn
import androidx.media3.common.AudioAttributes
import androidx.media3.common.AuxEffectInfo
import androidx.media3.common.Format
import androidx.media3.common.PlaybackParameters
import androidx.media3.common.util.Clock
import androidx.media3.common.util.UnstableApi
import androidx.media3.exoplayer.analytics.PlayerId
import androidx.media3.exoplayer.audio.AudioSink
import androidx.media3.exoplayer.audio.ForwardingAudioSink
import dev.usbdac.UsbHostHandBack
import dev.usbdac.UsbHostOpenHandBack
import dev.usbdac.UsbHostSessionHandBack
import dev.usbdac.DacPlaybackOpenException
import dev.usbdac.DacException
import dev.usbdac.StreamRequest
import dev.usbdac.media3.OpenedOutput
import dev.usbdac.media3.AcknowledgedPcmWriter
import dev.usbdac.media3.AcknowledgedPcmWriteException
import java.nio.ByteBuffer
import java.util.IdentityHashMap

/** Routes platform-decoded protected PCM through one physical output at a time. */
@OptIn(UnstableApi::class)
internal class PlatformDrmPcmRoutingSink(
    private val direct: AudioSink,
    private val androidFactory: () -> Pair<AudioSink, ObservedAndroidAudioOutputProvider>,
    private val controller: PlayerOutputController?,
    private val policy: PlatformWidevinePcmPolicy,
    private val onAndroidFallback: () -> Unit,
    private val onProtectedConfigure: (Format) -> Unit,
    private val onReport: (PlatformDrmPlaybackReport, PlatformDrmReportContext) -> Unit,
    private val initialAndroid: Boolean = false,
    private val pcmEndpointFactory: PcmContinuationEndpointFactory? = null,
    private val configuredProtectedPolicy: ConfiguredProtectedPcmPolicy? = null,
) : ForwardingAudioSink(direct), PlatformDrmAudioSink, ClearPcmSinkCapabilities, dev.usbdac.media3.PlayerRolloverSink, PcmPlaybackBindingSink, ConfiguredStockGuardBinding, dev.usbdac.media3.PlayerPcmOriginSink, dev.usbdac.media3.PlayerPcmOriginScopeSink, ConfiguredSignalFactsSource {
    private var pcmPlaybackBinding: PcmPlaybackBinding? = null
    override fun bindPcmPlayback(binding: PcmPlaybackBinding?) {
        pcmPlaybackBinding?.invalidate()
        pcmPlaybackBinding = binding
    }
    override fun captureConfiguredPhysicalFacts(visit: Long, selectionRevision: Long): ConfiguredSignalPhysicalFacts? {
        val thread = playbackHandler?.looper?.thread
        if (thread != null && thread !== Thread.currentThread()) return null
        val binding = pcmPlaybackBinding ?: return null
        if (!binding.isCurrent()) return null
        val raw = activeRawPcm
        val selected = controller?.activeOpenedOutput()?.selected
        val progress = raw?.trim?.progress() ?: selected?.playerPcmTransformProgress()
        val targetEvidence = raw?.endpoint?.currentEvidence() ?: raw?.target?.evidence
        val directPhysicalFormat = selected?.stream?.format?.let { wire ->
            dev.usbdac.WriteFormat(wire.sampleRate, wire.channels, wire.subslotBytes, wire.validBits, wire.counterRateHz, wire.encoding)
        }
        val snapshot = raw?.snapshot
        val dependencies = raw?.trim?.dependencySnapshot() ?: (direct as? dev.usbdac.media3.PlayerRolloverSink)?.playerTransformDependencies().orEmpty()
        val predecessorPlayed = raw?.frozen?.predecessorPlayed
        val predecessorAccepted = raw?.frozen?.predecessorAccepted
        return ConfiguredSignalPhysicalFacts(visit, selectionRevision, binding.configurationRevision,
            snapshot?.sourceNumeric, null, raw?.target?.format ?: selected?.format,
            targetEvidence?.physicalFormat ?: directPhysicalFormat,
            targetEvidence?.actualOutput ?: if (raw == null && selected?.stream != null) ConfiguredActualOutput.DIRECT_USB else null,
            targetEvidence?.physicalDomain ?: if (raw == null && selected?.stream != null) ConfiguredFrameDomain.WIRE else null,
            if (raw != null && targetEvidence?.physicalDomain != null) targetEvidence.outputEpoch.takeIf { it > 0 }
                else if (raw == null) selected?.stream?.playerPhysicalEpoch() else null,
            if (raw != null && targetEvidence?.playbackHeadObserved == true && progress?.playedWireFrames != null) true
                else if (raw == null && selected?.stream != null && progress?.playedWireFrames != null) true else null,
            progress, dependencies.toList(), raw?.trim?.dependencySummaries().orEmpty(),
            targetEvidence?.routeObserved, if (raw == null) null else predecessorPlayed == null || predecessorPlayed < checkNotNull(predecessorAccepted))
    }
    private class UnresolvedOpen(val failure: Throwable) : RuntimeException(failure)
    private enum class Route { DIRECT, STAGED, DRAINING, WAITING, ANDROID, RAW_CONTINUATION, DRAINING_ANDROID, WAITING_ANDROID }
    private var route = if (initialAndroid) Route.ANDROID else Route.DIRECT
    private var protectedContent = false
    private var protectedReadAuthority: PlatformDrmReadAuthority? = null
    override fun bindPlatformReadAuthority(authority: PlatformDrmReadAuthority?) { protectedReadAuthority = authority }
    private var protectedCapability = false
    private var reportContext: PlatformDrmReportContext? = null
    private var reportBinding: PlatformDrmSelectedVisitTracker.StreamBinding? = null
    private var fallbackReason: String? = null
    private var unplayedDirectFrames: Long? = null
    private var permit = false
    private var stickyAndroid = false
    private var staged: AudioSink.AudioSinkConfig? = null
    private data class StagedProtectedIdentity(val generation: Long, val config: AudioSink.AudioSinkConfig,
        val period: androidx.media3.exoplayer.source.MediaSource.MediaPeriodId,
        val binding: PlatformDrmSelectedVisitTracker.StreamBinding, val visit: Long, val revision: Long)
    private var stagedGeneration = 0L
    private var stagedProtectedIdentity: StagedProtectedIdentity? = null
    private fun stage(config: AudioSink.AudioSinkConfig) {
        if (staged !== config) { stagedGeneration = Math.addExact(stagedGeneration, 1); stagedProtectedIdentity = null }
        staged = config
    }
    private fun protectedStageCurrent(): Boolean {
        val config = staged ?: return false
        val period = config.mediaPeriodId ?: return false
        val context = reportContext ?: return false
        val selected = context.selected ?: return false
        if (selected.period != period || context.binding.period != period) return false
        val existing = stagedProtectedIdentity
        if (existing == null) {
            stagedProtectedIdentity = StagedProtectedIdentity(stagedGeneration, config, period, context.binding, selected.visitId, selected.revision)
            return true
        }
        return existing.generation == stagedGeneration && existing.config === config && existing.period == period &&
            existing.binding === context.binding && existing.visit == selected.visitId && existing.revision == selected.revision
    }
    private var playing = false
    private val handBack = ArrayList<() -> UsbHostHandBack>()
    private var handBackCloseFailed = false
    private var pendingBuffer: ByteBuffer? = null
    private var pendingPresentationUs = 0L
    private var originalPosition = 0
    private var fallbackTimestamp = 0L
    private var protectedOutput: OpenedOutput? = null
    private var protectedWireToSource: IntArray? = null
    private var producerLayout: PlatformProducerLayout? = null
    private var protectedProducerLayout: PlatformProducerLayout? = null
    private var protectedWriter: AcknowledgedPcmWriter? = null
    private var acceptedFrames = 0L
    private var reportVisit: Long? = null
    private var directStartUs: Long? = null
    private var directAcceptedFrames = 0L
    private var acceptanceCertain = true
    private var directEndRequested = false
    private var reopenAfterHandBack = false
    private var rolloverArmed = false
    private var playerVolume = 1f
    private var protectedGainUnavailable = false
    private var freshFallbackTimestamp = false
    private var handBackDeadlineNs = 0L
    private var handBackMuteUnknown = false
    private var unsafeGainTailPending = false
    private var clearAndroidIdentity: Any? = null
    private var clearAndroidRevision = 0L
    private var clearAndroidRetained = false
    private var clearAndroidFinalizing = false
    private var clearAndroidEndRequested = false
    private data class PendingRawPcm(
        val source: ByteBuffer, val sourceLimit: Int, val presentationUs: Long,
        val snapshot: dev.usbdac.media3.PlayerPcmTrimSnapshot,
        val frozen: PlayerOutputController.FrozenFailedPcm, val binding: PcmPlaybackBinding,
        val endpoint: PcmContinuationEndpoint, val preparation: PcmTargetPreparation,
        val retirement: java.util.concurrent.CompletableFuture<PlayerPhysicalRetirement>,
    )
    private data class ActiveRawPcm(val endpoint: PcmContinuationEndpoint, val target: BoundPcmTarget,
        val trim: PlayerPcmTrimContinuation, val frozen: PlayerOutputController.FrozenFailedPcm,
        val binding: PcmPlaybackBinding, val resource: PcmLeaseResource, val snapshot: dev.usbdac.media3.PlayerPcmTrimSnapshot,
        var announced: Boolean = false)
    private var pendingRawPcm: PendingRawPcm? = null
    private var activeRawPcm: ActiveRawPcm? = null
    private var rawEnded = false
    private var rawEndRequested = false
    private var rawIntentRevision = 0L
    private var failedClearPolicyTicket: PlayerOutputController.ClearFailurePolicyTicket? = null
    private var failedClearHandBack: java.util.concurrent.CompletableFuture<TemporaryUsbHandBackOutcome>? = null
    private var failedClearCloseError: Throwable? = null
    private var failedClearBufferLimit = -1
    private var failedClearBufferPending = false
    private var unsafeLostFrames: Long? = null
    private var unsafeStreamTerminationProven = false
    private val volumeDirty = java.util.concurrent.atomic.AtomicBoolean(false)
    @Volatile private var playbackHandler: android.os.Handler? = null
    private val androidSettings = linkedMapOf<String, (AudioSink) -> Unit>()
    private val fallback = lazy {
        androidFactory().also { pair -> androidSettings.values.forEach { it(pair.first) } }
    }
    private val android: AudioSink get() = fallback.value.first
    private val androidObserver: ObservedAndroidAudioOutputProvider get() = fallback.value.second
    private var androidFence: ObservedAndroidAudioOutputProvider.RetirementFence? = null
    private var androidGeneration: Long? = null
    private var reportLegKey: Pair<Int, Long>? = null
    private var reportLegRevision = 0L
    private var lastDirectLegRevision: Long? = null
    private var restartMarker: Any? = null
    private var restartDrainStarted = false
    private var restartAndroidFence: ObservedAndroidAudioOutputProvider.RetirementFence? = null
    private val logicalVolumeSubscription = controller?.observeLogicalVolume { snapshot ->
        val binding = pcmPlaybackBinding
        if (binding?.isCurrent() == true) {
            volumeDirty.set(true)
            playbackHandler?.post {
                if (pcmPlaybackBinding === binding && binding.isCurrent() &&
                    controller?.logicalVolume?.current() == snapshot) {
                    if (route == Route.RAW_CONTINUATION) applyRawIntent()
                    else if (route == Route.ANDROID && fallback.isInitialized()) applyAndroidGain()
                    else if (protectedOutput != null && route == Route.DIRECT)
                        protectedGainUnavailable = controller?.confirmPendingProtectedGain() == false
                }
            }
        }
    }
    private val current: AudioSink get() = if (route in setOf(Route.ANDROID, Route.DRAINING_ANDROID, Route.WAITING_ANDROID)) android else direct
    override fun bindOriginDeliveryScope(scope: dev.usbdac.media3.PlayerPcmOriginDeliveryScope?) {
        (direct as? dev.usbdac.media3.PlayerPcmOriginScopeSink)?.bindOriginDeliveryScope(scope)
    }
    override fun queryOriginAdmission(format: androidx.media3.common.Format, layout: dev.usbdac.media3.PcmLayoutDescriptor?,
        numericKind: dev.usbdac.media3.NativePcmNumericKind, validBits: Int?): dev.usbdac.media3.PlayerPcmOriginAdmission {
        if (protectedContent) return dev.usbdac.media3.PlayerPcmOriginAdmission.UNAVAILABLE
        if (route == Route.RAW_CONTINUATION) {
            val raw = activeRawPcm ?: return dev.usbdac.media3.PlayerPcmOriginAdmission.WAITING
            val numeric = raw.snapshot.sourceNumeric
            return if (raw.binding.isCurrent() && format.encoderDelay == 0 && format.encoderPadding == 0 &&
                numeric != null && numeric.kind == numericKind && numeric.validBits == validBits && numeric.layout == layout &&
                raw.snapshot.inputSampleBytes == 4 && format.pcmEncoding == (if (numericKind == dev.usbdac.media3.NativePcmNumericKind.IEEE_FLOAT32)
                    androidx.media3.common.C.ENCODING_PCM_FLOAT else androidx.media3.common.C.ENCODING_PCM_32BIT) &&
                raw.snapshot.sampleRate == format.sampleRate && raw.snapshot.channels == format.channelCount)
                dev.usbdac.media3.PlayerPcmOriginAdmission.AVAILABLE else dev.usbdac.media3.PlayerPcmOriginAdmission.UNAVAILABLE
        }
        val target = if (route == Route.DIRECT && !initialAndroid) direct else if (fallback.isInitialized()) android else null
        return (target as? dev.usbdac.media3.PlayerPcmOriginSink)?.queryOriginAdmission(format, layout, numericKind, validBits)
            ?: if (pcmEndpointFactory != null) dev.usbdac.media3.PlayerPcmOriginAdmission.WAITING else dev.usbdac.media3.PlayerPcmOriginAdmission.UNAVAILABLE
    }
    override fun beginOrigin(offer: dev.usbdac.media3.PlayerPcmOriginOffer, buffer: java.nio.ByteBuffer) =
        (direct as? dev.usbdac.media3.PlayerPcmOriginSink)?.beginOrigin(offer, buffer) ?: dev.usbdac.media3.OriginOfferResult.UNAVAILABLE
    override fun retireOriginTrim(offer: dev.usbdac.media3.PlayerPcmOriginOffer, buffer: java.nio.ByteBuffer, trimmedFrames: Long) =
        (direct as? dev.usbdac.media3.PlayerPcmOriginSink)?.retireOriginTrim(offer, buffer, trimmedFrames) == true
    override fun takeOriginTransfers(buffer: java.nio.ByteBuffer) =
        (direct as? dev.usbdac.media3.PlayerPcmOriginSink)?.takeOriginTransfers(buffer) ?: emptyList()
    override fun endOriginInput(buffer: java.nio.ByteBuffer) { (direct as? dev.usbdac.media3.PlayerPcmOriginSink)?.endOriginInput(buffer) }
    override fun cancelOrigin(offer: dev.usbdac.media3.PlayerPcmOriginOffer, reason: dev.usbdac.media3.OriginCancellation) {
        (direct as? dev.usbdac.media3.PlayerPcmOriginSink)?.cancelOrigin(offer, reason)
    }
    override fun capturePlayerTerminalBoundary(revision: Long): dev.usbdac.PlayerTerminalBoundary? =
        if (!protectedContent && route == Route.DIRECT && protectedOutput == null)
            (direct as? dev.usbdac.media3.PlayerRolloverSink)?.capturePlayerTerminalBoundary(revision) else null
    override fun bindPlayerSuccessor(identity: Any?, revision: Long, sameSinkTransition: Boolean) { (direct as? dev.usbdac.media3.PlayerRolloverSink)?.bindPlayerSuccessor(identity, revision, sameSinkTransition) }
    override fun detachPlayerRetainedLeg(boundary: dev.usbdac.PlayerTerminalBoundary): OpenedOutput {
        check(!protectedContent && route == Route.DIRECT && protectedOutput == null)
        return checkNotNull(direct as? dev.usbdac.media3.PlayerRolloverSink).detachPlayerRetainedLeg(boundary)
    }
    override fun noteRetainedNativeInput(buffer: ByteBuffer, completed: Boolean) {
        if (route == Route.RAW_CONTINUATION) (direct as? dev.usbdac.media3.PlayerRolloverSink)?.noteRetainedNativeInput(buffer, completed)
    }
    override fun retainedDsdBlock() = if (route == Route.RAW_CONTINUATION)
        (direct as? dev.usbdac.media3.PlayerRolloverSink)?.retainedDsdBlock() else null
    override fun retainedNativeBlock() = if (route == Route.RAW_CONTINUATION)
        (direct as? dev.usbdac.media3.PlayerRolloverSink)?.retainedNativeBlock() else null
    override fun retainedNativeSourceTerminal(occurrence: dev.usbdac.media3.NativePcmOccurrence) =
        if (route == Route.RAW_CONTINUATION) (direct as? dev.usbdac.media3.PlayerRolloverSink)?.retainedNativeSourceTerminal(occurrence) else null
    override fun playerTransformedNativeProgress(): dev.usbdac.media3.NativeTransformedPcmProgress? {
        if (!protectedContent && route == Route.DIRECT && protectedOutput == null)
            return (direct as? dev.usbdac.media3.PlayerRolloverSink)?.playerTransformedNativeProgress()
        val raw = activeRawPcm ?: return null
        val occurrence = raw.binding.currentNativeOccurrence() ?: return null
        val progress = raw.trim.progress()
        val accepted = progress.acceptedWireFrames ?: return null
        val played = progress.playedWireFrames ?: return null
        if (progress.transformPoisoned || played > accepted) return null
        return dev.usbdac.media3.NativeTransformedPcmProgress(occurrence, raw.target.output, progress.sourceFrames,
            progress.generatedFrames, accepted, played, progress.wireRate, progress.outputEpoch)
    }
    override fun playerTransformedNativeTerminal(occurrence: dev.usbdac.media3.NativePcmOccurrence): dev.usbdac.media3.NativeTransformedPcmTerminal? {
        if (!protectedContent && route == Route.DIRECT && protectedOutput == null)
            return (direct as? dev.usbdac.media3.PlayerRolloverSink)?.playerTransformedNativeTerminal(occurrence)
        val raw = activeRawPcm ?: return null
        if (raw.binding.currentNativeOccurrence() != occurrence) return null
        val source = (direct as? dev.usbdac.media3.PlayerRolloverSink)?.retainedNativeSourceTerminal(occurrence) ?: return null
        val progress = raw.trim.progress()
        val accepted = progress.acceptedWireFrames ?: return null
        val played = progress.playedWireFrames ?: return null
        val oldAccepted = raw.frozen.predecessorAccepted
        val oldPlayed = raw.frozen.predecessorPlayed
        val startDiscard = raw.trim.intentionallyTrimmedStartFrames
        val endDiscard = raw.trim.intentionallyTrimmedEndFrames ?: return null
        val playable = source.sourceFrames - source.sourceStartFrame - startDiscard - endDiscard
        if (playable < 0 || progress.transformPoisoned || progress.sourceFrames != playable || !progress.tailComplete ||
            !progress.targetDrainRequested || progress.pendingWireFrames != 0 || progress.globalAcceptedWireFrames != progress.generatedFrames ||
            played > accepted) return null
        return dev.usbdac.media3.NativeTransformedPcmTerminal(occurrence, raw.target.output, source.sourceFrames, source.sourceRate,
            progress.generatedFrames, progress.wireRate, accepted, played, progress.outputEpoch, source.rendererOffsetUs,
            oldAccepted, oldPlayed, oldPlayed == null || oldPlayed < oldAccepted,
            source.sourceStartFrame, source.sourceFrames, playable, startDiscard, endDiscard)
    }
    override fun playerTransformDependencies() = if (!protectedContent && route == Route.DIRECT && protectedOutput == null)
        (direct as? dev.usbdac.media3.PlayerRolloverSink)?.playerTransformDependencies() ?: emptyList()
        else activeRawPcm?.trim?.dependencySnapshot() ?: emptyList()
    override fun captureFailedPlayerTrim(buffer: ByteBuffer) =
        if (!protectedContent && route == Route.DIRECT && protectedOutput == null)
            (direct as? dev.usbdac.media3.PlayerRolloverSink)?.captureFailedPlayerTrim(buffer) else null
    internal data class Acceptance(val sourceStartUs: Long, val acceptedFrames: Long, val sampleRate: Int, val certain: Boolean)
    override fun protectedAcceptance(): Acceptance? {
        val start = directStartUs ?: return null
        val rate = staged?.format?.sampleRate ?: return null
        return Acceptance(start, directAcceptedFrames, rate, acceptanceCertain)
    }
    override fun confirmsNoProtectedDirectOutput(): Boolean = acceptanceCertain && directAcceptedFrames == 0L &&
        route in setOf(Route.STAGED, Route.DIRECT, Route.WAITING)
    override fun requestPlatformRestartRetirement(marker: Any): Boolean {
        if (restartMarker != null || !acceptanceCertain) return false
        restartMarker = marker
        return true
    }
    override fun cancelPlatformRestartRetirement(marker: Any): Boolean {
        if (restartMarker !== marker) return false
        restartMarker = null
        restartDrainStarted = false
        // Physical USB and Android fences stay owned until their real completion.
        if (restartAndroidFence != null) androidFence = restartAndroidFence
        restartAndroidFence = null
        return true
    }
    override fun advancePlatformRestartRetirement(marker: Any, shouldPlay: Boolean): PlatformRestartRetirement {
        if (restartMarker !== marker) return PlatformRestartRetirement.Unavailable("Platform retirement identity changed")
        val output = protectedOutput
        if (output != null) {
            val empty = directAcceptedFrames == 0L && output.output.latencyFrames == 0L
            if (!shouldPlay && !empty) return PlatformRestartRetirement.Waiting
            try {
                if (!empty) {
                    if (!restartDrainStarted) { output.output.play(); output.output.drain(); restartDrainStarted = true }
                    if (!output.output.isDrained) return PlatformRestartRetirement.Waiting
                }
            } catch (failure: dev.usbdac.DacException) {
                if (failure.code != dev.usbdac.DacErrorCode.DEVICE_LOST) return PlatformRestartRetirement.Unavailable("Direct output drain failed")
            }
            when (controller?.normalizeTransientMuteForHandBack()) {
                PlayerOutputController.MuteNormalization.RETRY -> return PlatformRestartRetirement.Waiting
                PlayerOutputController.MuteNormalization.UNKNOWN, null -> handBackMuteUnknown = true
                PlayerOutputController.MuteNormalization.CONFIRMED -> Unit
            }
            when (val result = controller?.beginTemporaryAndroidHandBack()) {
                is TemporaryUsbHandBackOutcome.Retiring -> handBack.add { result.handBack.value }
                is TemporaryUsbHandBackOutcome.Unresolved -> return PlatformRestartRetirement.Unavailable("Direct output retirement unresolved")
                null -> return PlatformRestartRetirement.Unavailable("Direct output retirement unavailable")
            }
            protectedOutput = null; protectedWriter = null
            direct.reset()
        }
        for (receipt in handBack) when (val state = receipt()) {
            UsbHostHandBack.Open, UsbHostHandBack.Pending -> return PlatformRestartRetirement.Waiting
            is UsbHostHandBack.Failed -> return PlatformRestartRetirement.Unavailable("USB hand-back failed")
            is UsbHostHandBack.Detached -> if (state.detail != null) return PlatformRestartRetirement.Unavailable("USB detach cleanup failed")
            UsbHostHandBack.Released -> Unit
        }
        if (protectedOutput == null && controller?.activeOpenedOutput() != null)
            return PlatformRestartRetirement.Unavailable("A predecessor PCM output remains owned")
        if (controller == null && route != Route.ANDROID && route != Route.WAITING_ANDROID)
            return PlatformRestartRetirement.Unavailable("Supplied PCM output retirement is unavailable")
        if (route == Route.ANDROID || route == Route.DRAINING_ANDROID) {
            if (!shouldPlay && android.hasPendingData()) return PlatformRestartRetirement.Waiting
            if (shouldPlay) android.playToEndOfStream()
            if (android.hasPendingData()) return PlatformRestartRetirement.Waiting
            android.flush(); restartAndroidFence = androidObserver.captureRetirementFence(); route = Route.WAITING_ANDROID
        }
        val fence = restartAndroidFence
        if (fence != null && !androidObserver.retirementFenceSatisfied(fence)) return PlatformRestartRetirement.Waiting
        val existingFence = androidFence
        if (route == Route.WAITING_ANDROID && fence == null && existingFence == null) return PlatformRestartRetirement.Waiting
        if (existingFence != null && !androidObserver.retirementFenceSatisfied(existingFence))
            return PlatformRestartRetirement.Waiting
        if (route == Route.WAITING_ANDROID && androidFence == null) androidFence = fence
        handBack.clear(); restartMarker = null; restartDrainStarted = false; restartAndroidFence = null
        return PlatformRestartRetirement.Retired
    }

    override fun stagePlatformOutput(protectedContent: Boolean, layout: PlatformProducerLayout?) {
        this.protectedContent = protectedContent
        producerLayout = layout
        permit = false
    }
    override fun armProtectedRollover(): Boolean {
        val output = protectedOutput ?: return false
        if (route != Route.DIRECT || !directEndRequested || !output.output.isDrained || pendingBuffer != null) return false
        rolloverArmed = true
        return true
    }
    override fun beginPlatformCapability(protectedContent: Boolean) { protectedCapability = protectedContent }
    override fun endPlatformCapability() { protectedCapability = false }
    override fun beginPlatformBuffer(protectedContent: Boolean, permitsDirect: Boolean, report: PlatformDrmReportContext?) {
        this.protectedContent = this.protectedContent || protectedContent
        val configured = configuredProtectedPolicy
        val mime = report?.mimeType
        val eligible = when (configured?.eligibility) {
            null -> true
            ProtectedPcmEligibility.ANDROID_ONLY -> false
            ProtectedPcmEligibility.READABLE_PLATFORM_AUDIO -> mime?.startsWith("audio/") == true
            ProtectedPcmEligibility.MIME_RESTRICTED -> mime != null && mime in configured.restrictedMimeTypes
        }
        permit = permitsDirect && eligible && (configured == null || protectedReadAuthority?.isCurrent() == true) &&
            (configured == null || configured.target == ConfiguredProtectedTarget.USB_PREFERRED ||
            configured.target == ConfiguredProtectedTarget.USB_REQUIRED)
        if (report != null && reportBinding !== report.binding) {
            if (initialAndroid && (route == Route.DRAINING_ANDROID || route == Route.WAITING_ANDROID) &&
                staged?.mediaPeriodId == report.binding.period) {
                stagedGeneration = Math.addExact(stagedGeneration, 1); stagedProtectedIdentity = null
            }
            reportBinding = report.binding
            acceptedFrames = 0
        }
        val selected = report?.selected
        if (selected != null && reportVisit != selected.visitId) {
            val priorVisit = reportVisit
            reportVisit = selected.visitId
            fallbackReason = null
            unplayedDirectFrames = null
            if (priorVisit != null && route == Route.ANDROID && permitsDirect && controller != null) {
                stickyAndroid = false
                route = Route.DRAINING_ANDROID
            }
        }
        reportContext = report
    }
    override fun endPlatformBuffer() { if (protectedContent) publishReport(); permit = false; reportContext = null }
    private fun publishReport() {
        val context = reportContext ?: return
        val selected = context.selected ?: return
        val format = staged?.format
        val androidEvidence = androidGeneration?.let { androidObserver.snapshot(it) }
        val routeEvidence = when {
            androidEvidence?.playbackAdvanced != true || androidEvidence.routedDeviceType == null -> "unknown"
            androidEvidence.routedDeviceType in setOf(AudioDeviceInfo.TYPE_USB_DEVICE, AudioDeviceInfo.TYPE_USB_HEADSET, AudioDeviceInfo.TYPE_USB_ACCESSORY) -> "unknown"
            else -> "other"
        }
        val output = when (route) {
            Route.DIRECT -> if (protectedOutput != null) PlatformDrmOutputRoute.DIRECT_USB else PlatformDrmOutputRoute.PENDING
            Route.ANDROID -> PlatformDrmOutputRoute.ANDROID
            Route.DRAINING, Route.WAITING, Route.DRAINING_ANDROID, Route.WAITING_ANDROID -> PlatformDrmOutputRoute.HANDING_BACK
            Route.STAGED, Route.RAW_CONTINUATION -> PlatformDrmOutputRoute.PENDING
        }
        val physicalKey = when {
            output == PlatformDrmOutputRoute.DIRECT_USB && protectedOutput != null && controller?.isProtectedOpened(checkNotNull(protectedOutput)) == true ->
                controller?.outputCommitGeneration()?.takeIf { it > 0 }?.let { 1 to it }
            output == PlatformDrmOutputRoute.ANDROID -> androidGeneration?.takeIf { it > 0 }?.let { 2 to it }
            else -> null
        }
        if (physicalKey != null && physicalKey != reportLegKey) {
            reportLegRevision = Math.addExact(reportLegRevision, 1); reportLegKey = physicalKey
        }
        if (physicalKey?.first == 1) lastDirectLegRevision = reportLegRevision
        val snapshot = PlatformDrmPlaybackReport(selected.visitId, selected.revision, context.scheme,
            context.mimeType, context.trust, output, acceptedFrames, fallbackReason = fallbackReason ?: if (handBackCloseFailed) "handback_close_failed" else null, decoderName = context.decoderName,
            pcmEncoding = format?.pcmEncoding, pcmRate = format?.sampleRate, pcmChannels = format?.channelCount,
            handBack = if (route == Route.WAITING) "pending" else null, observedAndroidRoute = if (route == Route.ANDROID) routeEvidence else null,
            volumeContinuity = if (route == Route.ANDROID && handBackMuteUnknown) "unknown" else if (route == Route.ANDROID && routeEvidence == "other") "best_effort_other_route" else if (route == Route.ANDROID) "unknown" else null,
            unplayedDirectFrames = unplayedDirectFrames, physicalLegRevision = if (physicalKey == null) null else reportLegRevision,
            unplayedDirectLegRevision = if (unplayedDirectFrames == null) null else lastDirectLegRevision)
        onReport(snapshot, context)
    }
    override val clearPcmCapabilityTarget: AudioSink?
        get() = if (!protectedContent && route in setOf(Route.DIRECT, Route.RAW_CONTINUATION) && protectedOutput == null) direct else null
    private fun androidSetting(name: String, apply: (AudioSink) -> Unit) {
        androidSettings[name] = apply
        if (fallback.isInitialized()) apply(android)
    }
    private var stockGuardIdentity: Any? = null
    override fun bindStockGuard(identity: Any, current: () -> Boolean) {
        stockGuardIdentity = identity
        androidSetting("stockGuard") { (it as? ConfiguredStockGuardBinding)?.bindStockGuard(identity, current) }
    }
    override fun confirmedStockEncoding(identity: Any): Int? =
        if (fallback.isInitialized() && stockGuardIdentity === identity) (android as? ConfiguredStockGuardBinding)?.confirmedStockEncoding(identity) else null
    override fun stockGuardInstalled(): Boolean = fallback.isInitialized() &&
        (android as? ConfiguredStockGuardBinding)?.stockGuardInstalled() == true
    override fun unbindStockGuard(identity: Any) {
        if (stockGuardIdentity !== identity) return
        stockGuardIdentity = null
        androidSettings.remove("stockGuard")
        if (fallback.isInitialized()) (android as? ConfiguredStockGuardBinding)?.unbindStockGuard(identity)
    }
    override fun setListener(listener: AudioSink.Listener) { direct.setListener(listener); androidSetting("listener") { it.setListener(listener) } }
    override fun setPlayerId(playerId: PlayerId?) { direct.setPlayerId(playerId); androidSetting("playerId") { it.setPlayerId(playerId) } }
    override fun setClock(clock: Clock) { direct.setClock(clock); androidSetting("clock") { it.setClock(clock) } }
    override fun getFormatSupport(format: Format): Int {
        if (format.sampleMimeType != androidx.media3.common.MimeTypes.AUDIO_RAW)
            return if (!protectedCapability && initialAndroid) android.getFormatSupport(format) else AudioSink.SINK_FORMAT_UNSUPPORTED
        if (!protectedCapability) return if (initialAndroid) android.getFormatSupport(format) else direct.getFormatSupport(format)
        if (configuredProtectedPolicy?.permitsAndroidFallback == false) return direct.getFormatSupport(format)
        val androidSupport = android.getFormatSupport(format)
        if (format.sampleMimeType == androidx.media3.common.MimeTypes.AUDIO_RAW &&
            format.pcmEncoding == androidx.media3.common.C.ENCODING_PCM_FLOAT && format.channelCount in 1..2 &&
            format.sampleRate > 0 && (configuredProtectedPolicy?.allowFloatTo24 ?: policy.allowFloatTo24) && controller != null &&
            androidSupport != AudioSink.SINK_FORMAT_UNSUPPORTED)
            return AudioSink.SINK_FORMAT_SUPPORTED_DIRECTLY
        return maxOf(direct.getFormatSupport(format), androidSupport)
    }
    override fun supportsFormat(format: Format): Boolean = getFormatSupport(format) != AudioSink.SINK_FORMAT_UNSUPPORTED
    override fun configure(audioSinkConfig: AudioSink.AudioSinkConfig) {
        if (playbackHandler == null) Looper.myLooper()?.let { playbackHandler = Handler(it) }
        if (activeRawPcm != null || pendingRawPcm != null) {
            if (staged === audioSinkConfig) return
            throw AudioSink.ConfigurationException("PCM continuation must retire before format change", audioSinkConfig.format)
        }
        check(pendingBuffer == null || staged == audioSinkConfig) { "Cannot replace a partially accepted PCM buffer" }
        check(clearAndroidIdentity == null || staged == audioSinkConfig) { "Cannot replace a pending clear handoff configuration" }
        if (route == Route.WAITING || route == Route.DRAINING) { stage(audioSinkConfig); return }
        if (initialAndroid && !protectedContent && route == Route.ANDROID) {
            stage(audioSinkConfig); android.configure(audioSinkConfig); return
        }
        if (route == Route.ANDROID && stickyAndroid && (protectedContent || controller?.wantsClearDirectReselection() != true)) {
            stage(audioSinkConfig)
            android.configure(audioSinkConfig)
            return
        }
        if (route == Route.ANDROID || route == Route.DRAINING_ANDROID || route == Route.WAITING_ANDROID) {
            stage(audioSinkConfig)
            if (route == Route.ANDROID) route = Route.DRAINING_ANDROID
            return
        }
        if (!protectedContent && initialAndroid && protectedOutput != null) {
            stage(audioSinkConfig); route = Route.DRAINING
        } else if (!protectedContent && controller?.wantsClearAndroidHandOff() == true) {
            stage(audioSinkConfig); route = Route.DRAINING
            handBackMuteUnknown = controller?.activeOpenedOutput()?.selected?.volume == null
            clearAndroidIdentity = Any(); clearAndroidRevision++; clearAndroidRetained = false; clearAndroidFinalizing = false; clearAndroidEndRequested = false
        } else if (protectedContent) { stage(audioSinkConfig); route = Route.STAGED }
        else { stage(audioSinkConfig); route = Route.DIRECT; direct.configure(audioSinkConfig) }
    }
    private fun announceRawIfObserved(raw: ActiveRawPcm) {
        if (raw.announced || !playing) return
        val evidence = raw.endpoint.currentEvidence() ?: return
        val progress = raw.trim.progress()
        if (evidence.actualOutput == ConfiguredActualOutput.ANDROID_SYSTEM && evidence.routeObserved && evidence.playbackHeadObserved &&
            (progress.acceptedWireFrames ?: 0L) > 0 && (progress.playedWireFrames ?: 0L) > 0) {
            raw.announced = true
            onAndroidFallback()
        }
    }

    private fun applyRawIntent() {
        val raw = activeRawPcm ?: return
        val gain = controller?.fallbackGain(false, null)?.gain ?: playerVolume
        rawIntentRevision = Math.addExact(rawIntentRevision, 1L)
        raw.endpoint.setIntent(PcmEndpointIntent(playing, gain.coerceIn(0f, 1f), rawIntentRevision))
    }

    private fun beginRawPcmHandoff(output: OpenedOutput, buffer: ByteBuffer, presentationUs: Long,
        policyTicket: PlayerOutputController.ClearFailurePolicyTicket): Boolean {
        val factory = pcmEndpointFactory ?: return false
        val sourceBinding = pcmPlaybackBinding ?: return false
        val outputController = controller ?: return false
        val rollover = direct as? dev.usbdac.media3.PlayerRolloverSink ?: return false
        if (!sourceBinding.isCurrent()) return false
        val snapshot = rollover.captureFailedPlayerTrim(buffer) ?: return false
        val wire = output.selected?.stream?.format ?: return false
        val format = dev.usbdac.WriteFormat(wire.sampleRate, wire.channels, wire.subslotBytes, wire.validBits, wire.counterRateHz, wire.encoding)
        val configuration = staged ?: return false
        val configurationGeneration = stagedGeneration
        val binding = sourceBinding.beginHandoff(policyTicket.revision) {
            staged === configuration && stagedGeneration == configurationGeneration && sourceBinding.systemAndroidAllowed() &&
                outputController.clearFailurePolicyCurrent(policyTicket)
        }
        val endpoint = factory.create(binding)
        val preparation = try {
            endpoint.prepareTarget(PcmTargetContract(format, snapshot.processedLayout?.takeIf { it.orderedChannels.size == format.channels }, snapshot.sourceNumeric,
                PcmTargetNumericDescriptor(format.encoding == dev.usbdac.StreamEncoding.PCM_FLOAT32,
                    format.subslotBytes * 8, if (format.encoding == dev.usbdac.StreamEncoding.PCM_FLOAT32) null else format.validBits),
                snapshot.presentationAnchorUs, 0L, PcmEndpointTrimAuthority.SINK, sourceBinding.currentNativeOccurrence()))
        } catch (failure: Throwable) {
            try { endpoint.close() } catch (cleanup: Throwable) { failure.addSuppressed(cleanup) }
            throw failure
        }
        val frozen = try { outputController.freezeFailedPcm(output, policyTicket, snapshot) { binding.isCurrent() } }
            catch (failure: Throwable) { endpoint.close(); throw failure }
        if (frozen == null) { endpoint.close(); return false }
        val detached = rollover.detachFrozenPlayerPcm(buffer, snapshot)
        if (detached !== output) {
            val cleanup = outputController.retireFrozenFailedPcm(frozen)
            cleanup.whenComplete { _, _ -> runCatching { frozen.transfer?.cancelAfterRetirement() } }
            endpoint.close()
            throw IllegalStateException("frozen PCM sink could not transfer its held input")
        }
        pendingRawPcm = PendingRawPcm(buffer, buffer.limit(), presentationUs, snapshot, frozen, sourceBinding, endpoint, preparation,
            outputController.retireFrozenFailedPcm(frozen))
        pendingBuffer = buffer; pendingPresentationUs = presentationUs
        stickyAndroid = true; enterWaiting()
        return true
    }

    private fun completeRawPcmHandoff(): Boolean {
        val pending = pendingRawPcm ?: return true
        if (!pending.retirement.isDone) { checkHandBackDeadline(); return false }
        val released = try { pending.retirement.join() } catch (failure: Exception) {
            pendingRawPcm = null
            try { pending.frozen.transfer?.cancelAfterRetirement() } catch (cleanup: Throwable) { failure.addSuppressed(cleanup) }
            try { pending.endpoint.close() } catch (cleanup: Throwable) { failure.addSuppressed(cleanup) }
            throw IllegalStateException("transferred USB retirement failed", failure)
        }
        val owner = checkNotNull(controller)
        var transform: dev.usbdac.PlayerPcmContinuation? = null
        var resource: PcmLeaseResource? = null
        try {
            check(owner.commitClearFailurePolicy(pending.frozen.policy)) { "PCM fallback policy changed during retirement" }
            val gain = owner.fallbackGain(false, null)?.gain ?: playerVolume
            rawIntentRevision = Math.addExact(rawIntentRevision, 1L)
            pending.endpoint.setIntent(PcmEndpointIntent(playing, gain.coerceIn(0f, 1f), rawIntentRevision))
            val reserved = checkNotNull(pending.binding.reservePhysicalResource()) { "PCM output lease expired" }
            resource = reserved
            owner.noteAndroidActive()
            val target = pending.endpoint.commitTarget(pending.preparation, released)
            transform = pending.frozen.transfer?.attach(target) ?: dev.usbdac.PlayerPcmContinuation.startFramewise(
                target, pending.frozen.predecessorAccepted, pending.frozen.predecessorPlayed)
            activeRawPcm = ActiveRawPcm(pending.endpoint, target, PlayerPcmTrimContinuation(pending.snapshot, transform), pending.frozen, pending.binding, reserved, pending.snapshot)
            pendingRawPcm = null
            route = Route.RAW_CONTINUATION
            return true
        } catch (failure: Throwable) {
            pendingRawPcm = null
            try { if (transform != null) transform.close() else pending.frozen.transfer?.cancelAfterRetirement() }
            catch (cleanup: Throwable) { failure.addSuppressed(cleanup) }
            try {
                pending.endpoint.close()
                resource?.let { owner.noteAndroidRetirement(it.after(pending.endpoint.retirement())) }
            } catch (cleanup: Throwable) { failure.addSuppressed(cleanup) }
            throw failure
        }
    }

    private fun releaseRawPcm(reason: dev.usbdac.media3.OriginCancellation = dev.usbdac.media3.OriginCancellation.RELEASE) {
        (direct as? dev.usbdac.media3.PlayerRolloverSink)?.cancelRetainedOrigins(reason)
        val pending = pendingRawPcm
        pendingRawPcm = null
        if (pending != null) {
            try { pending.endpoint.close() } finally {
                pending.retirement.whenComplete { _, _ -> runCatching { pending.frozen.transfer?.cancelAfterRetirement() } }
            }
        }
        val raw = activeRawPcm
        activeRawPcm = null
        if (raw != null) {
            try { raw.trim.close() } finally {
                try { raw.endpoint.close() } finally { controller?.noteAndroidRetirement(raw.resource.after(raw.endpoint.retirement())) }
            }
        }
        rawEnded = false; rawEndRequested = false
    }

    override fun play() {
        playing = true
        activeRawPcm?.let { applyRawIntent(); return }
        if (route == Route.ANDROID && fallback.isInitialized()) applyAndroidGain()
        if (protectedOutput != null && controller?.confirmPendingProtectedGain() == false) {
            protectedGainUnavailable = true
            terminateUnsafeGainTail()
            return
        }
        protectedOutput?.output?.play() ?: current.play()
    }
    override fun pause() { playing = false; activeRawPcm?.let { applyRawIntent(); return }; protectedOutput?.output?.pause() ?: current.pause() }
    override fun handleBuffer(buffer: ByteBuffer, presentationTimeUs: Long, encodedAccessUnitCount: Int): Boolean {
        pendingRawPcm?.let { pending ->
            check(pending.source === buffer && pending.sourceLimit == buffer.limit() && pending.presentationUs == presentationTimeUs)
            if (!completeRawPcmHandoff()) return false
        }
        activeRawPcm?.let { raw ->
            check(pcmPlaybackBinding === raw.binding && raw.binding.isCurrent() && pendingBuffer.let { it == null || it === buffer })
            var done = false
            try {
                val rollover = direct as? dev.usbdac.media3.PlayerRolloverSink
                check(rollover?.mayPumpRetainedOrigins() != false) { "PCM origin delivery authority expired" }
                if (rollover?.hasRetainedOriginInput(buffer) == true) {
                    if (!raw.trim.pumpOwned()) return false
                    rollover.advanceRetainedOrigins(raw.trim.frontier())
                    val mapping = dev.usbdac.media3.PlayerPcmFrameMapping(raw.snapshot.inputSampleBytes, raw.snapshot.outputSampleBytes,
                        raw.snapshot.channels, raw.snapshot.wireToInput)
                    done = rollover.writeRetainedOrigin(buffer, mapping, raw.trim::progress, raw.trim::processOwned)
                } else done = raw.trim.consume(buffer, retainedNativeBlock(), retainedDsdBlock())
            } finally { noteRetainedNativeInput(buffer, done) }
            pendingBuffer = if (done) null else buffer
            announceRawIfObserved(raw)
            return done
        }
        if (failedClearBufferPending && route == Route.WAITING)
            check(pendingBuffer === buffer && pendingPresentationUs == presentationTimeUs && buffer.limit() == failedClearBufferLimit &&
                buffer.position() == originalPosition) { "Clear PCM suffix changed during USB hand-back" }
        if (unsafeGainTailPending) {
            if (pendingBuffer !== buffer) { pendingBuffer = buffer; originalPosition = buffer.position(); pendingPresentationUs = presentationTimeUs }
            terminateUnsafeGainTail()
            if (unsafeGainTailPending) return false
        }
        if (route == Route.WAITING && freshFallbackTimestamp) {
            pendingBuffer = buffer; originalPosition = buffer.position(); pendingPresentationUs = presentationTimeUs
            fallbackTimestamp = presentationTimeUs; freshFallbackTimestamp = false
        }
        if (route == Route.DRAINING_ANDROID) {
            if (!playing) return false
            android.playToEndOfStream()
            if (!android.isEnded || android.hasPendingData()) return false
            android.flush(); androidFence = androidObserver.captureRetirementFence(); route = Route.WAITING_ANDROID
        }
        if (route == Route.WAITING_ANDROID) {
            val fence = androidFence ?: return false
            if (!androidObserver.retirementFenceSatisfied(fence)) return false
            val next = staged ?: return false
            if (initialAndroid && protectedContent && permit && !protectedStageCurrent()) return false
            androidFence = null
            if (initialAndroid && protectedContent && !permit) {
                fallbackReason = "session_unavailable"; selectAndroid(next)
            } else if (protectedContent) route = Route.STAGED
            else if (initialAndroid) { android.configure(next); route = Route.ANDROID; if (playing) android.play() }
            else { direct.configure(next); route = Route.DIRECT; if (playing) direct.play() }
        }
        if (route == Route.ANDROID && volumeDirty.get()) applyAndroidGain()
        if (route == Route.STAGED) {
            if (initialAndroid && !protectedStageCurrent()) return false
            val config = checkNotNull(staged)
            val decoded = config.format
            val sourceLayout = producerLayout
            if (decoded.channelCount !in 1..(if (configuredProtectedPolicy != null) 8 else 2) || decoded.sampleRate <= 0 || decoded.encoderDelay != 0 || decoded.encoderPadding != 0 ||
                sourceLayout == null || sourceLayout.channelCount != decoded.channelCount || sourceLayout.sampleRate != decoded.sampleRate ||
                sourceLayout.pcmEncoding != decoded.pcmEncoding ||
                config.outputChannelMapping != null ||
                decoded.pcmEncoding !in setOf(androidx.media3.common.C.ENCODING_PCM_FLOAT, androidx.media3.common.C.ENCODING_PCM_16BIT,
                    androidx.media3.common.C.ENCODING_PCM_24BIT, androidx.media3.common.C.ENCODING_PCM_32BIT)) {
                fallbackReason = "direct_format_unsupported"
                if (controller?.activeOpenedOutput() != null) {
                    pendingBuffer = buffer; originalPosition = buffer.position(); pendingPresentationUs = presentationTimeUs
                    stickyAndroid = true; route = Route.DRAINING
                } else selectAndroid(config)
            }
            if (route == Route.STAGED && controller != null && controller.activeOpenedOutput() == null &&
                !runCatching { controller?.directUsbAdmission() == dev.usbdac.OutputSelector.DirectUsbAdmission.PERMITTED_CANDIDATE }.getOrDefault(false)) {
                fallbackReason = "route_unavailable"
                selectAndroid(config)
            }
            if (route == Route.STAGED && !stickyAndroid && permit && controller != null) {
                try {
                    val retained = protectedOutput
                    val format = config.format
                    val bits = when (format.pcmEncoding) {
                        androidx.media3.common.C.ENCODING_PCM_FLOAT, androidx.media3.common.C.ENCODING_PCM_24BIT -> 24
                        androidx.media3.common.C.ENCODING_PCM_16BIT -> 16
                        androidx.media3.common.C.ENCODING_PCM_32BIT -> 32
                        else -> throw IllegalArgumentException("Unsupported protected PCM format")
                    }
                    if (retained != null && controller.isProtectedRetainedOutputEligible(retained) && retained.format.sampleRate == format.sampleRate &&
                        retained.format.channels == format.channelCount && retained.format.validBits == bits &&
                        protectedProducerLayout == sourceLayout && !directEndRequested) {
                        protectedWriter = AcknowledgedPcmWriter(retained, format.pcmEncoding, format.sampleRate,
                            format.channelCount, checkNotNull(protectedWireToSource), allowFloatTo24 = configuredProtectedPolicy?.allowFloatTo24 ?: policy.allowFloatTo24)
                        route = Route.DIRECT
                        onProtectedConfigure(format)
                    } else if (controller.activeOpenedOutput() != null) {
                        reopenAfterHandBack = retained != null
                        route = Route.DRAINING
                        if (pendingBuffer !== buffer) { pendingBuffer = buffer; originalPosition = buffer.position(); pendingPresentationUs = presentationTimeUs }
                    } else {
                        require(format.channelCount in 1..(if (configuredProtectedPolicy != null) 8 else 2) && format.encoderDelay == 0 && format.encoderPadding == 0 &&
                            config.outputChannelMapping == null)
                        val result = controller.openProtectedPcm(StreamRequest.pcm(format.sampleRate, format.channelCount, bits),
                            dev.usbdac.PcmChannelConstraint(checkNotNull(sourceLayout).positions), configuredProtectedPolicy)
                        val opened = when (result) {
                            is ProtectedPcmOpenOutcome.Opened -> {
                                protectedWireToSource = result.wireToSource.toIntArray()
                                protectedProducerLayout = sourceLayout
                                result.output
                            }
                            is ProtectedPcmOpenOutcome.CleanRefusal -> {
                                fallbackReason = "direct_open_failed"; selectAndroid(config); return false
                            }
                            is ProtectedPcmOpenOutcome.Retiring -> {
                                fallbackReason = "direct_open_failed"
                                handBack.add { result.handBack.value }
                                pendingBuffer = buffer; originalPosition = buffer.position(); pendingPresentationUs = presentationTimeUs
                                fallbackTimestamp = presentationTimeUs; enterWaiting(); stickyAndroid = true
                                return false
                            }
                            is ProtectedPcmOpenOutcome.Unresolved -> throw UnresolvedOpen(result.cause)
                        }
                        protectedOutput = opened
                        protectedWriter = AcknowledgedPcmWriter(opened, format.pcmEncoding, format.sampleRate,
                            format.channelCount, checkNotNull(protectedWireToSource), allowFloatTo24 = configuredProtectedPolicy?.allowFloatTo24 ?: policy.allowFloatTo24)
                        if (playing) opened.output.play()
                        route = Route.DIRECT
                        onProtectedConfigure(format)
                    }
                } catch (failure: Exception) {
                    if (failure is UnresolvedOpen) throw failure.failure
                    fallbackReason = "direct_open_failed"
                    if (controller.activeOpenedOutput() != null) {
                        if (pendingBuffer !== buffer) { pendingBuffer = buffer; originalPosition = buffer.position(); pendingPresentationUs = presentationTimeUs }
                        route = Route.DRAINING; stickyAndroid = true
                    } else {
                        collectHandBacks(failure)
                        if (handBack.isEmpty()) throw failure
                        pendingBuffer = buffer; originalPosition = buffer.position(); pendingPresentationUs = presentationTimeUs
                        fallbackTimestamp = presentationTimeUs; enterWaiting(); stickyAndroid = true
                    }
                }
            } else if (route == Route.STAGED && controller?.activeOpenedOutput() != null) {
                fallbackReason = if (reportContext?.trust == PlatformDrmTrust.SECURE_DECODER_REQUIRED) "secure_decoder_required" else "session_unavailable"
                if (pendingBuffer !== buffer) { pendingBuffer = buffer; originalPosition = buffer.position(); pendingPresentationUs = presentationTimeUs }
                stickyAndroid = true; route = Route.DRAINING
            } else if (route == Route.STAGED) {
                fallbackReason = if (reportContext?.trust == PlatformDrmTrust.SECURE_DECODER_REQUIRED) "secure_decoder_required" else "session_unavailable"
                selectAndroid(config)
            }
        }
        if (route == Route.DIRECT && protectedOutput != null &&
            (protectedGainUnavailable || controller?.confirmPendingProtectedGain() == false)) {
            if (pendingBuffer !== buffer) { pendingBuffer = buffer; originalPosition = buffer.position(); pendingPresentationUs = presentationTimeUs }
            terminateUnsafeGainTail()
            if (unsafeGainTailPending) return false
            if (freshFallbackTimestamp) { fallbackTimestamp = presentationTimeUs; freshFallbackTimestamp = false }
        }
        if (route == Route.DRAINING) {
            if (!playing) return false
            if (clearAndroidIdentity != null) {
                if (pendingBuffer == null) { pendingBuffer = buffer; originalPosition = buffer.position(); pendingPresentationUs = presentationTimeUs }
                else check(pendingBuffer === buffer && pendingPresentationUs == presentationTimeUs && buffer.position() == originalPosition) {
                    "Clear PCM successor buffer changed during handoff"
                }
                if (!clearAndroidRetained) {
                    direct.playToEndOfStream()
                    if (!direct.isEnded) return false
                    val target = direct as? dev.usbdac.media3.PlayerRolloverSink
                        ?: throw IllegalStateException("clear PCM output cannot prove its terminal boundary")
                    when (controller?.preparePlayerRollover(target, checkNotNull(clearAndroidIdentity), clearAndroidRevision, allowAndroidPolicy = true)) {
                        PlayerBoundaryResult.WAIT -> return false
                        PlayerBoundaryResult.RETAINED -> clearAndroidRetained = true
                        else -> throw IllegalStateException("clear PCM output retirement could not be proven")
                    }
                }
                if (controller?.playerPhysicalHandoffReady(checkNotNull(clearAndroidIdentity), clearAndroidRevision) != true) return false
                checkNotNull(controller).commitClearAndroidPolicy()
                direct.reset()
                fallbackTimestamp = presentationTimeUs
                clearAndroidIdentity = null; clearAndroidRetained = false
                selectAndroid(checkNotNull(staged))
            } else {
            val output = protectedOutput
            if (output != null) {
                output.output.drain()
                if (!output.output.isDrained) return false
            } else {
                direct.playToEndOfStream()
                if (direct.hasPendingData()) return false
            }
            if (controller?.directSession() == null) {
                direct.reset()
                check(controller?.activeOpenedOutput() == null) { "Previous PCM output remains active" }
                fallbackTimestamp = presentationTimeUs
                selectAndroid(checkNotNull(staged))
            } else {
            beginHandBack(buffer, presentationTimeUs)
            return false
            }
            }
        }
        if (route == Route.WAITING) {
            if (!pollFailedClearHandBack()) return false
            for (receipt in handBack) {
                when (val result = receipt()) {
                    UsbHostHandBack.Open, UsbHostHandBack.Pending -> { checkHandBackDeadline(); return false }
                    is UsbHostHandBack.Failed -> throw IllegalStateException("USB hand-back failed: ${result.detail}")
                    UsbHostHandBack.Released -> Unit
                    is UsbHostHandBack.Detached -> {
                        if (result.detail != null) throw IllegalStateException("USB detach cleanup failed: ${result.detail}")
                        fallbackReason = "usb_detached"
                    }
                }
            }
            if (failedClearPolicyTicket != null) {
                val outputController = checkNotNull(controller)
                if (!outputController.clearHandoffFinalized()) return false
                if (!outputController.commitClearFailurePolicy(checkNotNull(failedClearPolicyTicket)))
                    throw IllegalStateException("clear Android fallback policy changed during retirement")
                failedClearPolicyTicket = null
            }
            handBack.clear()
            failedClearCloseError?.let { failure -> failedClearCloseError = null; throw IllegalStateException("clear USB stream retirement is uncertain", failure) }
            if (reopenAfterHandBack && !stickyAndroid) {
                reopenAfterHandBack = false; route = Route.STAGED
                return false
            }
            selectAndroid(checkNotNull(staged))
        }
        if (route == Route.ANDROID) {
            val time = if (pendingBuffer === buffer) fallbackTimestamp else presentationTimeUs
            val before = buffer.position()
            val done = android.handleBuffer(buffer, time, encodedAccessUnitCount)
            val taken = buffer.position() - before
            if (taken > 0) {
                val format = checkNotNull(staged).format
                val bytes = when (format.pcmEncoding) {
                    androidx.media3.common.C.ENCODING_PCM_16BIT -> 2
                    androidx.media3.common.C.ENCODING_PCM_24BIT -> 3
                    androidx.media3.common.C.ENCODING_PCM_32BIT, androidx.media3.common.C.ENCODING_PCM_FLOAT -> 4
                    else -> 0
                }
                val frameBytes = bytes * format.channelCount
                val generation = androidObserver.currentGeneration()
                if (frameBytes > 0 && taken % frameBytes == 0 && generation != null) {
                    if (androidGeneration != generation && androidObserver.beginInterval(generation)) androidGeneration = generation
                    if (androidGeneration == generation) androidObserver.accepted(generation, (taken / frameBytes).toLong())
                }
            }
            if (done) { pendingBuffer = null; failedClearBufferPending = false; failedClearBufferLimit = -1 }
            return done
        }
        if (!protectedContent) {
            val before = buffer.position()
            try { return direct.handleBuffer(buffer, presentationTimeUs, encodedAccessUnitCount) }
            catch (failure: Exception) {
                val outputController = controller ?: throw failure
                val active = outputController.activeOpenedOutput()
                if (active == null) throw failure
                val policyTicket = outputController.clearFailurePolicyTicket(active) ?: throw failure
                if (pcmPlaybackBinding?.systemAndroidAllowed?.invoke() == false) throw failure
                if (beginRawPcmHandoff(active, buffer, presentationTimeUs, policyTicket)) return false
                val boundary = (direct as? dev.usbdac.media3.PlayerRolloverSink)?.detachFailedClearOutput(buffer, before)
                    ?: throw failure
                check(boundary.output === active && boundary.buffer === buffer && buffer.position() == boundary.suffixPosition)
                pendingBuffer = buffer; originalPosition = boundary.suffixPosition; pendingPresentationUs = presentationTimeUs
                failedClearBufferLimit = buffer.limit(); failedClearBufferPending = true
                failedClearPolicyTicket = policyTicket
                failedClearHandBack = outputController.beginFailedClearHandBack(boundary.output)
                fallbackTimestamp = Math.addExact(presentationTimeUs,
                    Math.multiplyExact(boundary.acceptedPrefixFrames, 1_000_000L) / boundary.sampleRate)
                handBackMuteUnknown = true; stickyAndroid = true; acceptanceCertain = false
                unplayedDirectFrames = null; fallbackReason = "clear_output_unplayed_unknown"
                enterWaiting()
                return false
            }
        }
        if (!playing) return false
        if (pendingBuffer == null) {
            val start = directStartUs
            val rate = staged?.format?.sampleRate ?: 0
            if (start != null && rate > 0) {
                val expected = java.math.BigInteger.valueOf(start).add(java.math.BigInteger.valueOf(directAcceptedFrames)
                    .multiply(java.math.BigInteger.valueOf(1_000_000)).divide(java.math.BigInteger.valueOf(rate.toLong())))
                val difference = expected.subtract(java.math.BigInteger.valueOf(presentationTimeUs)).abs()
                if (difference > java.math.BigInteger.valueOf((1_000_000L + rate - 1) / rate)) acceptanceCertain = false
            }
            pendingBuffer = buffer; originalPosition = buffer.position(); pendingPresentationUs = presentationTimeUs
        }
        else check(pendingBuffer === buffer && pendingPresentationUs == presentationTimeUs) { "Protected PCM buffer changed during partial write" }
        protectedOutput?.failure?.let { failure ->
            fallbackReason = if (failure.code == dev.usbdac.DacErrorCode.DEVICE_LOST) "usb_detached" else "direct_write_failed"
            beginHandBack(buffer, presentationTimeUs, failure)
            return false
        }
        if (!permit) {
            route = Route.DRAINING
            stickyAndroid = true
            return false
        }
        return try {
            if (configuredProtectedPolicy != null && protectedReadAuthority?.canCopy(buffer) != true)
                throw AudioSink.WriteException(dev.usbdac.DacErrorCode.INVALID_STATE.ordinal, checkNotNull(staged).format, false).also {
                    it.initCause(DacException(dev.usbdac.DacErrorCode.INVALID_STATE, "protected PCM read authority expired"))
                }
            val logical = controller?.logicalVolume?.current()
            val volume = protectedOutput?.selected?.volume
            val hardwareMute = volume?.hasMute == true && volume.state.value.muted == true
            val silentIntent = logical?.let { it.muted || it.playerGain == 0f || it.duck == 0f } == true
            val frames = checkNotNull(protectedWriter).write(buffer, muted = silentIntent && !hardwareMute)
            if (frames > 0) {
                if (directStartUs == null) directStartUs = presentationTimeUs
                acceptedFrames = Math.addExact(acceptedFrames, frames.toLong())
                directAcceptedFrames = Math.addExact(directAcceptedFrames, frames.toLong())
            }
            (!buffer.hasRemaining()).also { if (it) pendingBuffer = null }
        } catch (failure: AcknowledgedPcmWriteException) {
            if (!failure.acceptanceCertain) { acceptanceCertain = false; throw failure }
            fallbackReason = "direct_write_failed"
            beginHandBack(buffer, presentationTimeUs, failure); false
        }
    }
    private fun beginHandBack(buffer: ByteBuffer, presentationTimeUs: Long, failure: Exception? = null) {
        val config = checkNotNull(staged)
        val format = config.format
        val consumed = buffer.position() - originalPosition
        if (consumed < 0) throw failure ?: IllegalStateException("Uncertain direct PCM acceptance")
        val sampleBytes = when (format.pcmEncoding) {
            androidx.media3.common.C.ENCODING_PCM_16BIT -> 2
            androidx.media3.common.C.ENCODING_PCM_24BIT -> 3
            androidx.media3.common.C.ENCODING_PCM_32BIT, androidx.media3.common.C.ENCODING_PCM_FLOAT -> 4
            else -> 0
        }
        val frameBytes = Math.multiplyExact(sampleBytes, format.channelCount)
        if (consumed > 0 && (frameBytes <= 0 || consumed % frameBytes != 0 || format.sampleRate <= 0))
            throw failure ?: IllegalStateException("Uncertain direct PCM acceptance")
        if (failure == null) {
            when (controller?.normalizeTransientMuteForHandBack()) {
                PlayerOutputController.MuteNormalization.RETRY -> return
                PlayerOutputController.MuteNormalization.UNKNOWN, null -> handBackMuteUnknown = true
                PlayerOutputController.MuteNormalization.CONFIRMED -> Unit
            }
        } else {
            // A write failure does not establish that the accepted ring is stopped.
            handBackMuteUnknown = true
        }
        val result = controller?.beginTemporaryAndroidHandBack()
        when (result) {
            is TemporaryUsbHandBackOutcome.Retiring -> {
                handBack.add { result.handBack.value }
                handBackCloseFailed = result.closeFailure != null
            }
            is TemporaryUsbHandBackOutcome.Unresolved -> throw result.cause
            null -> Unit
        }
        if (failure != null) collectHandBacks(failure)
        if (handBack.isEmpty()) throw failure ?: IllegalStateException("Direct output retirement is unavailable")
        protectedOutput = null; protectedWriter = null
        direct.reset()
        fallbackTimestamp = if (consumed == 0) presentationTimeUs else
            Math.addExact(presentationTimeUs, consumed.toLong() / frameBytes * 1_000_000L / format.sampleRate)
        if (!reopenAfterHandBack) stickyAndroid = true
        enterWaiting()
    }
    /** Stop, do not replay, and record the accepted tail that cannot safely be played at this gain. */
    private fun terminateUnsafeGainTail() {
        val output = protectedOutput ?: return
        if (!unsafeGainTailPending) {
            // Pause/flush do not retire USB transfers. Only this exact physical stream's
            // synchronous close proves that previously submitted PCM can no longer play.
            unsafeStreamTerminationProven = false
            unsafeLostFrames = if (directAcceptedFrames == 0L) 0L else null
            unplayedDirectFrames = unsafeLostFrames
            val stream = output.selected?.stream
            if (stream != null) {
                try { stream.terminateForPlayerHandBack(); unsafeStreamTerminationProven = true }
                catch (_: Exception) { handBackMuteUnknown = true }
            } else handBackMuteUnknown = true
            acceptanceCertain = false
            unsafeGainTailPending = true; route = Route.DRAINING
        }
        val normalized = if (unsafeStreamTerminationProven) controller?.normalizeTransientMuteForHandBack()
            else PlayerOutputController.MuteNormalization.UNKNOWN
        if (normalized == PlayerOutputController.MuteNormalization.RETRY) return
        val lost = unsafeLostFrames
        fallbackReason = when {
            normalized != PlayerOutputController.MuteNormalization.CONFIRMED -> "direct_gain_discontinuity_mute_unknown"
            lost == null -> "direct_gain_discontinuity_unknown"
            lost > 0 -> "direct_gain_discontinuity"
            else -> "direct_gain_unavailable"
        }
        when (val result = controller?.beginTemporaryAndroidHandBack()) {
            is TemporaryUsbHandBackOutcome.Retiring -> handBack.add { result.handBack.value }
            is TemporaryUsbHandBackOutcome.Unresolved -> throw result.cause
            null -> throw IllegalStateException("USB hand-back owner unavailable")
        }
        protectedOutput = null; protectedWriter = null
        unsafeGainTailPending = false
        direct.reset()
        stickyAndroid = true; reopenAfterHandBack = false; enterWaiting()
        freshFallbackTimestamp = pendingBuffer == null
        if (!freshFallbackTimestamp) {
            val format = checkNotNull(staged).format
            val bytes = when (format.pcmEncoding) {
                androidx.media3.common.C.ENCODING_PCM_16BIT -> 2
                androidx.media3.common.C.ENCODING_PCM_24BIT -> 3
                androidx.media3.common.C.ENCODING_PCM_32BIT, androidx.media3.common.C.ENCODING_PCM_FLOAT -> 4
                else -> 0
            }
            val consumed = checkNotNull(pendingBuffer).position() - originalPosition
            val frameBytes = bytes * format.channelCount
            if (consumed < 0 || (consumed > 0 && (frameBytes <= 0 || consumed % frameBytes != 0 || format.sampleRate <= 0)))
                throw IllegalStateException("Uncertain direct PCM acceptance")
            fallbackTimestamp = if (consumed == 0) pendingPresentationUs else
                Math.addExact(pendingPresentationUs, consumed.toLong() / frameBytes * 1_000_000L / format.sampleRate)
        }
    }
    private fun collectHandBacks(failure: Throwable) {
        val seen = IdentityHashMap<Throwable, Boolean>()
        val pending = ArrayDeque<Throwable>()
        pending.add(failure)
        while (pending.isNotEmpty() && seen.size < 64) {
            val current = pending.removeFirst()
            if (seen.put(current, true) != null) continue
            when (current) {
                is UsbHostOpenHandBack -> handBack.add { current.state.value }
                is UsbHostSessionHandBack -> handBack.add { current.session.usbHandBack.value }
                is DacPlaybackOpenException -> handBack.add {
                    if (current.pendingCleanup.finish()) UsbHostHandBack.Released else UsbHostHandBack.Pending
                }
            }
            current.cause?.let(pending::addLast)
            current.suppressed.forEach(pending::addLast)
        }
        if (pending.isNotEmpty()) throw IllegalStateException("USB hand-back evidence exceeds limit", failure)
    }
    private fun enterWaiting() {
        if (route != Route.WAITING) handBackDeadlineNs = System.nanoTime() + 10_000_000_000L
        route = Route.WAITING
    }
    private fun checkHandBackDeadline() {
        if (handBackDeadlineNs != 0L && System.nanoTime() - handBackDeadlineNs >= 0)
            throw IllegalStateException("USB hand-back retirement timed out")
    }
    private fun selectAndroid(config: AudioSink.AudioSinkConfig) {
        if (protectedContent && configuredProtectedPolicy?.permitsAndroidFallback == false)
            throw dev.usbdac.DacException(dev.usbdac.DacErrorCode.UNSUPPORTED, "protected PCM policy forbids Android fallback")
        stickyAndroid = true; onAndroidFallback(); android.configure(config); route = Route.ANDROID; androidGeneration = null
        onProtectedConfigure(config.format)
        applyAndroidGain()
        if (playing) android.play()
    }
    private fun applyAndroidGain() {
        volumeDirty.getAndSet(false)
        val gain = controller?.fallbackGain(false, null)?.gain ?: playerVolume
        android.setVolume(gain.coerceIn(0f, 1f))
    }
    override fun handleDiscontinuity() = current.handleDiscontinuity()
    override fun getCurrentPositionUs(sourceEnded: Boolean): Long {
        activeRawPcm?.let { raw ->
            announceRawIfObserved(raw)
            val played = raw.target.output.playedFrames
            val frame = if (played > 0) Math.addExact(raw.frozen.predecessorAccepted, played)
                else raw.frozen.predecessorPlayed ?: return AudioSink.CURRENT_POSITION_NOT_SET
            return java.math.BigInteger.valueOf(raw.snapshot.presentationAnchorUs).add(java.math.BigInteger.valueOf(frame)
                .multiply(java.math.BigInteger.valueOf(1_000_000)).divide(java.math.BigInteger.valueOf(raw.target.format.sampleRate.toLong()))).longValueExact()
        }
        val output = protectedOutput
        val start = directStartUs
        if (output != null && start != null) return start + output.output.playedFrames * 1_000_000L / output.format.sampleRate
        return current.getCurrentPositionUs(sourceEnded)
    }
    override fun playToEndOfStream() {
        activeRawPcm?.let {
            check((direct as? dev.usbdac.media3.PlayerRolloverSink)?.mayPumpRetainedOrigins() != false) { "PCM origin delivery authority expired" }
            rawEndRequested = true; rawEnded = it.trim.finish()
            (direct as? dev.usbdac.media3.PlayerRolloverSink)?.advanceRetainedOrigins(it.trim.frontier())
            return
        }
        if (clearAndroidIdentity != null) { clearAndroidEndRequested = true; finishClearAndroidAtEnd(); return }
        if (route == Route.WAITING && !pollFailedClearHandBack()) return
        if (unsafeGainTailPending) { terminateUnsafeGainTail(); if (unsafeGainTailPending) return }
        if (route == Route.WAITING && pendingBuffer == null) {
            for (receipt in handBack) when (val result = receipt()) {
                UsbHostHandBack.Open, UsbHostHandBack.Pending -> { checkHandBackDeadline(); return }
                is UsbHostHandBack.Failed -> throw IllegalStateException("USB hand-back failed: ${result.detail}")
                is UsbHostHandBack.Detached -> if (result.detail != null) throw IllegalStateException("USB detach cleanup failed: ${result.detail}")
                UsbHostHandBack.Released -> Unit
            }
            handBack.clear(); freshFallbackTimestamp = false
            selectAndroid(checkNotNull(staged))
        }
        val output = protectedOutput
        if (output == null) current.playToEndOfStream() else if (!directEndRequested) {
            output.output.drain(); directEndRequested = true
        }
    }
    private fun pollFailedClearHandBack(): Boolean {
        val pending = failedClearHandBack ?: return true
        if (!pending.isDone) { checkHandBackDeadline(); return false }
        val outcome = try { pending.join() } catch (failure: Exception) { throw IllegalStateException("clear USB retirement failed", failure) }
        when (outcome) {
            is TemporaryUsbHandBackOutcome.Retiring -> { handBack.add { outcome.handBack.value }; failedClearCloseError = outcome.closeFailure }
            is TemporaryUsbHandBackOutcome.Unresolved -> throw outcome.cause
        }
        failedClearHandBack = null
        return true
    }
    private fun finishClearAndroidAtEnd(): Boolean {
        if (!clearAndroidRetained) {
            direct.playToEndOfStream()
            if (!direct.isEnded) return false
            val sink = direct as? dev.usbdac.media3.PlayerRolloverSink ?: return false
            when (controller?.preparePlayerRollover(sink, checkNotNull(clearAndroidIdentity), clearAndroidRevision, allowAndroidPolicy = true)) {
                PlayerBoundaryResult.WAIT -> return false
                PlayerBoundaryResult.RETAINED -> clearAndroidRetained = true
                else -> throw IllegalStateException("clear PCM terminal retirement could not be proven")
            }
        }
        if (!clearAndroidFinalizing) {
            clearAndroidFinalizing = true
            controller?.cancelPlayerRollover(finalize = true)
        }
        if (controller?.clearHandoffFinalized() != true) return false
        clearAndroidIdentity = null; clearAndroidRetained = false; clearAndroidFinalizing = false; clearAndroidEndRequested = false
        direct.reset()
        checkNotNull(controller).commitClearAndroidPolicy()
        selectAndroid(checkNotNull(staged))
        return true
    }
    override fun isEnded(): Boolean = if (activeRawPcm != null) {
        if (rawEndRequested && !rawEnded) {
            val raw = checkNotNull(activeRawPcm)
            check((direct as? dev.usbdac.media3.PlayerRolloverSink)?.mayPumpRetainedOrigins() != false) { "PCM origin delivery authority expired" }
            rawEnded = raw.trim.finish()
            (direct as? dev.usbdac.media3.PlayerRolloverSink)?.advanceRetainedOrigins(raw.trim.frontier())
        }
        rawEnded
    } else if (clearAndroidIdentity != null && clearAndroidEndRequested) finishClearAndroidAtEnd()
        else if (route == Route.WAITING || route == Route.DRAINING || route == Route.DRAINING_ANDROID || route == Route.WAITING_ANDROID) false
        else protectedOutput?.let { directEndRequested && it.output.isDrained } ?: current.isEnded
    override fun hasPendingData(): Boolean = if (activeRawPcm != null) !rawEnded else route == Route.WAITING || route == Route.DRAINING || route == Route.DRAINING_ANDROID || route == Route.WAITING_ANDROID ||
        (protectedOutput?.let { it.output.latencyFrames > 0 || directEndRequested && !it.output.isDrained } ?: current.hasPendingData())
    override fun setPlaybackParameters(playbackParameters: PlaybackParameters) { direct.setPlaybackParameters(playbackParameters); androidSetting("playbackParameters") { it.setPlaybackParameters(playbackParameters) } }
    override fun getPlaybackParameters(): PlaybackParameters = current.playbackParameters
    override fun setSkipSilenceEnabled(skipSilenceEnabled: Boolean) { direct.setSkipSilenceEnabled(skipSilenceEnabled); androidSetting("skipSilence") { it.setSkipSilenceEnabled(skipSilenceEnabled) } }
    override fun getSkipSilenceEnabled(): Boolean = current.skipSilenceEnabled
    override fun setAudioAttributes(audioAttributes: AudioAttributes) { direct.setAudioAttributes(audioAttributes); androidSetting("attributes") { it.setAudioAttributes(audioAttributes) } }
    override fun setAudioSessionId(audioSessionId: Int) { direct.setAudioSessionId(audioSessionId); androidSetting("session") { it.setAudioSessionId(audioSessionId) } }
    override fun setAuxEffectInfo(auxEffectInfo: AuxEffectInfo) { direct.setAuxEffectInfo(auxEffectInfo); androidSetting("effects") { it.setAuxEffectInfo(auxEffectInfo) } }
    override fun setPreferredDevice(audioDeviceInfo: AudioDeviceInfo?) { direct.setPreferredDevice(audioDeviceInfo); androidSetting("device") { it.setPreferredDevice(audioDeviceInfo) } }
    override fun setOutputStreamOffsetUs(outputStreamOffsetUs: Long) { direct.setOutputStreamOffsetUs(outputStreamOffsetUs); androidSetting("offset") { it.setOutputStreamOffsetUs(outputStreamOffsetUs) } }
    override fun setVolume(volume: Float) {
        if (playbackHandler == null) Looper.myLooper()?.let { playbackHandler = Handler(it) }
        playerVolume = volume.coerceIn(0f, 1f)
        if (protectedContent || protectedOutput != null || route != Route.DIRECT) {
            protectedGainUnavailable = controller?.setProtectedVolumeMultiplier(playerVolume) == false
        } else direct.setVolume(playerVolume)
        if (activeRawPcm != null) applyRawIntent()
        if (fallback.isInitialized()) applyAndroidGain()
    }
    override fun flush() {
        protectedReadAuthority = null
        if (pendingRawPcm != null || activeRawPcm != null) { releaseRawPcm(dev.usbdac.media3.OriginCancellation.SEEK); route = Route.DIRECT }
        if (failedClearBufferPending) abortFailedClearSuffix()
        if (clearAndroidIdentity != null) abortClearAndroidHandOff(finalize = false)
        if (route == Route.WAITING || route == Route.DRAINING || route == Route.DRAINING_ANDROID || route == Route.WAITING_ANDROID) { pendingBuffer = null; return }
        protectedOutput?.output?.flush() ?: current.flush()
        directStartUs = null; acceptedFrames = 0; directAcceptedFrames = 0; acceptanceCertain = true; directEndRequested = false; pendingBuffer = null
    }
    override fun reset() {
        protectedReadAuthority = null
        if (pendingRawPcm != null || activeRawPcm != null) { releaseRawPcm(); route = Route.DIRECT }
        if (failedClearBufferPending) abortFailedClearSuffix()
        if (clearAndroidIdentity != null) abortClearAndroidHandOff(finalize = false)
        restartMarker?.let { cancelPlatformRestartRetirement(it) }
        if (route == Route.WAITING || route == Route.DRAINING || route == Route.DRAINING_ANDROID || route == Route.WAITING_ANDROID) {
            pendingBuffer = null; staged = null; stagedProtectedIdentity = null; stagedGeneration = Math.addExact(stagedGeneration, 1)
            if (fallback.isInitialized()) {
                android.reset()
                if (route == Route.DRAINING_ANDROID || route == Route.WAITING_ANDROID) {
                    androidFence = androidObserver.captureRetirementFence(); route = Route.WAITING_ANDROID
                }
            }
            return
        }
        if (rolloverArmed && protectedOutput != null) {
            protectedOutput?.output?.flush()
            protectedWriter = null; rolloverArmed = false; directEndRequested = false
            directStartUs = null; acceptedFrames = 0; directAcceptedFrames = 0; acceptanceCertain = true; pendingBuffer = null; staged = null
            return
        }
        protectedOutput?.let { controller?.close(it) }
        protectedOutput = null; protectedWriter = null
        direct.reset(); if (fallback.isInitialized()) android.reset(); route = if (initialAndroid) Route.ANDROID else Route.DIRECT; staged = null; stagedProtectedIdentity = null; stagedGeneration = Math.addExact(stagedGeneration, 1); pendingBuffer = null
        directStartUs = null; acceptedFrames = 0; directAcceptedFrames = 0; acceptanceCertain = true; directEndRequested = false
    }
    override fun release() {
        protectedReadAuthority = null
        if (pendingRawPcm != null || activeRawPcm != null) { releaseRawPcm(); route = Route.DIRECT }
        if (failedClearBufferPending) abortFailedClearSuffix()
        if (clearAndroidIdentity != null) abortClearAndroidHandOff(finalize = true)
        logicalVolumeSubscription?.close()
        restartMarker?.let { cancelPlatformRestartRetirement(it) }
        var failure: Throwable? = null
        try { protectedOutput?.let { controller?.close(it) } } catch (error: Throwable) { failure = error }
        protectedOutput = null; protectedWriter = null
        try { direct.release() } catch (error: Throwable) { if (failure == null) failure = error else failure.addSuppressed(error) }
        try { if (fallback.isInitialized()) android.release() } catch (error: Throwable) { if (failure == null) failure = error else failure.addSuppressed(error) }
        failure?.let { throw it }
    }
    private fun abortClearAndroidHandOff(finalize: Boolean) {
        controller?.cancelPlayerRollover(finalize)
        clearAndroidIdentity = null; clearAndroidRetained = false; clearAndroidFinalizing = false; clearAndroidEndRequested = false
        pendingBuffer = null; staged = null; route = Route.DIRECT
    }
    private fun abortFailedClearSuffix() {
        failedClearBufferPending = false; failedClearBufferLimit = -1; failedClearHandBack = null; failedClearCloseError = null; failedClearPolicyTicket = null
        pendingBuffer = null; staged = null; route = Route.DIRECT
    }
}
