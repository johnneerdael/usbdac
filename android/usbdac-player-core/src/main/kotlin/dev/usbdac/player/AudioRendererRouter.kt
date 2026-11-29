package dev.usbdac.player

import androidx.annotation.OptIn
import androidx.media3.common.C
import androidx.media3.common.Format
import androidx.media3.common.PlaybackParameters
import androidx.media3.common.Timeline
import androidx.media3.common.util.Clock
import androidx.media3.common.util.UnstableApi
import androidx.media3.exoplayer.MediaClock
import androidx.media3.exoplayer.Renderer
import androidx.media3.exoplayer.RendererCapabilities
import androidx.media3.exoplayer.RendererConfiguration
import androidx.media3.exoplayer.analytics.PlayerId
import androidx.media3.exoplayer.source.MediaSource
import androidx.media3.exoplayer.source.SampleStream

/** One registered audio renderer and clock; children never own output concurrently. */
@OptIn(UnstableApi::class)
internal class AudioRendererRouter(
    private val stock: Renderer, private val native: Renderer?,
    private val stockSink: LeaseAudioSink, private val nativeSink: LeaseAudioSink?,
    private val lease: SinkLease, private val isNative: (Format) -> Boolean,
    private val terminalTracker: NativeTerminalPositionTracker? = null,
    private val drainStartGate: NativeDrainStartGate? = null,
    private val preparation: dev.usbdac.media3.NativePreparationEvidenceSource? = null,
    private val sourceLayouts: PcmSourceLayoutRegistry? = null,
    private val onNativeLayout: ((dev.usbdac.media3.NativePcmLayoutSnapshot?) -> Unit)? = null,
    private val digital: Renderer? = null,
    private val digitalSink: LeaseAudioSink? = null,
    private val isDigital: (Format) -> Boolean = { false },
    private val dsd: Renderer? = null,
    private val dsdOutput: RouterDsdOutput? = null,
    private val isDsd: (Format) -> Boolean = { false },
    private val dsdRetired: () -> Boolean = { true },
    private val onDsdEvidence: ((dev.usbdac.media3.DsdOccurrenceKey, DsdPlaybackEvidence?) -> Unit)? = null,
    private val onDsdConversion: ((dev.usbdac.media3.DsdOccurrenceKey, dev.usbdac.media3.DsdConvertedPcmSnapshot?) -> Unit)? = null,
    private val boundaryPlayIntent: () -> Boolean = { false },
    private val encodedProvider: EncodedPcmCandidateProvider? = null,
    private val encodedRoutes: PlaybackRouteProvider? = null,
    private val encodedRetirement: PlaybackRetirementRegistry? = null,
    private val encodedVisits: PlatformDrmSelectedVisitTracker? = null,
    private val encodedRendererRetired: (Renderer) -> Boolean = { false },
    private val releaseEncodedOwner: () -> Unit = {},
    private val rolloverController: PlayerOutputController? = null,
    private val configured: ConfiguredOutputCoordinator? = null,
    private val onConfiguredCheckpoint: ((Long, Long, ConfiguredSignalPhysicalFacts?, Boolean) -> Unit)? = null,
    private val onConfiguredLegChanged: (Boolean) -> Unit = {},
    private val onConfiguredEncodedPeriod: (ConfiguredEncodedOccurrence?) -> Unit = {},
    private val configuredRenderer: ConfiguredRendererFactory? = null,
    private val initialAudioAttributes: androidx.media3.common.AudioAttributes = androidx.media3.common.AudioAttributes.DEFAULT,
    private val configuredProtectedPolicy: ConfiguredProtectedPcmPolicy? = null,
    private val nativeRetired: () -> Boolean,
) : Renderer, RendererCapabilities, MediaClock {
    private data class Binding(val formats: Array<Format>, val stream: SampleStream, var positionUs: Long,
        val joining: Boolean, val mayRenderStart: Boolean, val startUs: Long, val offsetUs: Long,
        val periodId: MediaSource.MediaPeriodId, val native: Boolean, val digital: Boolean, val dsd: Boolean = false, val configuredPcm: Boolean = false)
    private class OutputAcceptance(private val leaseToken: Long, private val replay: ReplaySampleStream?,
        private val source: AdmittedSampleStream?, private val history: PlatformDrmSelectedVisitTracker.OutputHistory?) {
        private var attributionCertain = true
        var accepted = false
            private set
        fun onAccepted(token: Long, bytes: Long) {
            if (token != leaseToken || bytes <= 0) return
            if (attributionCertain && source != null && history != null) source.recordOutput(history, bytes)
            if (!accepted) { accepted = true; replay?.outputAccepted() }
        }
        fun addUncertain(source: AdmittedSampleStream, history: PlatformDrmSelectedVisitTracker.OutputHistory) {
            attributionCertain = false
            if (this.source != null && this.history != null) this.source.markOutputHistoryUnknown(this.history)
            source.markOutputHistoryUnknown(history)
            source.retireOutputHistory(history)
        }
        fun onUncertain(token: Long) {
            if (token == leaseToken && source != null && history != null) source.markOutputHistoryUnknown(history)
        }
        fun resealStock() { if (source != null && history != null) source.sealStockOutputEnrollment(history) }
        fun retire() {
            if (source != null && history != null) source.retireOutputHistory(history)
        }
    }
    private data class Slot(val renderer: Renderer, val sink: LeaseAudioSink, val token: Long, val native: Boolean, val digital: Boolean, val dsd: Boolean, var binding: Binding,
        val outputAcceptance: OutputAcceptance,
        var presentedBinding: Binding = binding, var transitionOutput: dev.usbdac.media3.NativeDrainOutput? = null,
        var encodedAttempt: EncodedAttempt? = null, var rendererStream: SampleStream = binding.stream,
        val alternateFailure: Throwable? = null, val configuredLeg: ConfiguredOutputLeg? = null, val configuredTicket: PlaybackRetirementTicket? = null,
        var admittedPcmOccurrence: dev.usbdac.media3.NativePcmOccurrence? = null,
        var actualTrackConfig: androidx.media3.exoplayer.audio.AudioSink.AudioTrackConfig? = null,
        var pendingTrackConfig: androidx.media3.exoplayer.audio.AudioSink.AudioTrackConfig? = null,
        var actualSinkFormat: Format? = null, var diagnosticTrackEpoch: Long? = null)
    private data class EncodedAttempt(val lifecycle: EncodedPcmCandidateLifecycle, val replay: ReplaySampleStream,
        val source: AdmittedSampleStream, val binding: PlatformDrmSelectedVisitTracker.StreamBinding, val format: Format,
        val noSupportedPlatformCodec: Boolean)
    private data class PendingEncoded(val attempt: EncodedAttempt, val token: Long, val failure: Throwable,
        val visitId: Long, val revision: Long)
    private enum class ConfiguredStagePhase { AWAITING_CANDIDATE, ADMITTING, SINK_PREPARED, WAITING_SOURCE_OR_OUTPUT, COMMITTING, ACTIVE_TRANSFERRED, ABANDONING, UNRESOLVED }
    private class StagedConfiguredPcm(val binding: Binding, val attempt: PendingEncoded, val token: Long,
        val fence: Long, val candidate: ProspectiveOutputCandidate,
        val visit: PlatformDrmSelectedVisitTracker.Selected,
        val sourceBinding: PlatformDrmSelectedVisitTracker.StreamBinding) {
        val handler = android.os.Handler(checkNotNull(android.os.Looper.myLooper()))
        var phase = ConfiguredStagePhase.AWAITING_CANDIDATE
        lateinit var admission: ConfiguredOutputAdmission
        var leg: ConfiguredOutputLeg? = null
        var ticket: PlaybackRetirementTicket? = null
        var stageTicket: PlaybackRetirementTicket? = null
        var prepared: PreparedConfiguredSink? = null
        var activation: Slot? = null
        var candidateWaitNs: Long? = null
        var createdRenderer: Renderer? = null
        @Volatile var abandoning = false
        @Volatile var cleanupRequested = false
        @Volatile var unresolved = false
        @Volatile var retiredAtNs = 0L
        val settled = java.util.concurrent.atomic.AtomicBoolean(false)
    }
    private var stagedConfigured: StagedConfiguredPcm? = null
    private fun stageCurrent(stage: StagedConfiguredPcm): Boolean {
        val source = stage.binding.stream as? AdmittedSampleStream ?: return false
        val exactOwner = if (stage.activation == null) stagedConfigured === stage && pending === stage.binding && lease.ownsStaged(stage.token)
            else active === stage.activation && stage.activation?.binding === stage.binding && lease.mayWrite(stage.token)
        val selected = bindingFence == stage.fence &&
            encodedVisits?.matches(stage.visit.visitId, stage.binding.periodId, stage.visit.revision, stage.sourceBinding) == true
        val successor = pending
        val predecessor = stage.activation != null && stage.fence != Long.MAX_VALUE && bindingFence == stage.fence + 1 &&
            successor != null && successor.stream !== stage.binding.stream && successor.periodId != stage.binding.periodId &&
            encodedVisits?.isBindingLive(stage.sourceBinding) == true
        return !stage.abandoning && exactOwner && source.visitBinding(stage.binding.periodId) === stage.sourceBinding && (selected || predecessor) &&
            configured?.isCurrent(stage.candidate.policyRevision, stage.candidate.routeGeneration) == true &&
            (source.configuredClearCurrent(stage.binding.periodId) ||
                stage.activation != null && source.configuredClearBoundaryCurrent(stage.binding.periodId))
    }
    private fun settleStage(stage: StagedConfiguredPcm) {
        if (!stage.abandoning || !stage.cleanupRequested || stage.unresolved) return
        val proved = try { stage.leg?.retirementProved() != false && stage.prepared?.retirementProved() != false }
        catch (_: Throwable) {
            stage.unresolved = true; stage.phase = ConfiguredStagePhase.UNRESOLVED; stage.ticket?.unknown("configured PCM retirement proof failed")
            stage.stageTicket?.unknown("configured PCM retirement proof failed"); return
        }
        if (!proved) return
        if (!stage.settled.compareAndSet(false, true)) return
        stage.ticket?.quiescent()
        stage.stageTicket?.quiescent()
        lease.resourceReleased(stage.token)
        lease.ownerRetired(stage.token)
    }
    private fun abandonStage(stage: StagedConfiguredPcm) {
        if (stage.abandoning) return
        stage.abandoning = true
        stage.phase = if (stage.unresolved) ConfiguredStagePhase.UNRESOLVED else ConfiguredStagePhase.ABANDONING
        stage.retiredAtNs = System.nanoTime()
        lease.beginRetirement(stage.token)
        stage.ticket?.releaseRequested()
        stage.stageTicket?.releaseRequested()
        var failed: Throwable? = null
        stage.createdRenderer?.let { renderer ->
            try { if (renderer.state == Renderer.STATE_STARTED) renderer.stop() } catch (t: Throwable) { failed = t }
            try { if (renderer.state == Renderer.STATE_ENABLED) renderer.disable() } catch (t: Throwable) { if (failed == null) failed = t else failed?.addSuppressed(t) }
            try { renderer.reset() } catch (t: Throwable) { if (failed == null) failed = t else failed?.addSuppressed(t) }
            try { renderer.release() } catch (t: Throwable) { if (failed == null) failed = t else failed?.addSuppressed(t) }
        }
        try { stage.prepared?.close() } catch (t: Throwable) { failed = t }
        try { stage.leg?.close() } catch (t: Throwable) { if (failed == null) failed = t else failed?.addSuppressed(t) }
        if (failed != null) { stage.unresolved = true; stage.phase = ConfiguredStagePhase.UNRESOLVED; stage.ticket?.unknown("configured PCM stage cleanup unresolved"); stage.stageTicket?.unknown("configured PCM stage cleanup unresolved"); return }
        stage.cleanupRequested = true
        settleStage(stage)
        if (!stage.settled.get()) {
            val poll = object : Runnable {
                override fun run() {
                    if (stage.settled.get() || stage.unresolved) return
                    settleStage(stage)
                    if (stage.settled.get()) return
                    if (System.nanoTime() - stage.retiredAtNs >= RETIRE_TIMEOUT_NS) {
                        stage.unresolved = true
                        stage.phase = ConfiguredStagePhase.UNRESOLVED
                        stage.ticket?.unknown("configured PCM stage retirement unresolved")
                        stage.stageTicket?.unknown("configured PCM stage retirement unresolved")
                    } else if (!stage.handler.postDelayed(this, 250)) {
                        stage.unresolved = true; stage.phase = ConfiguredStagePhase.UNRESOLVED; stage.stageTicket?.unknown("configured PCM retirement poll rejected")
                    }
                }
            }
            if (!stage.handler.post(poll)) { stage.unresolved = true; stage.stageTicket?.unknown("configured PCM retirement poll rejected") }
        }
    }
    private fun prepareConfiguredStage(next: Binding, attempt: PendingEncoded): StagedConfiguredPcm? {
        var stage = stagedConfigured
        val marker = attempt.attempt.source.latePlatformHandoff()
        if (marker != null) {
            if (!attempt.attempt.replay.prepareProtectedHandoff()) {
                stage?.let(::abandonStage)
                throw IllegalStateException("clear_prefix_finalization_unavailable")
            }
            pendingProtectedReplay = attempt.attempt.replay
            lateClaim = attempt.attempt.source to marker
            pending = next.copy(native = false, digital = false, dsd = false, configuredPcm = false)
            attempt.attempt.lifecycle.discard()
            pendingEncoded = null
            stage?.let(::abandonStage)
            return null
        }
        if (stage != null && (stage.binding !== next || stage.attempt !== attempt || !stageCurrent(stage))) {
            abandonStage(stage)
        }
        if (stage?.abandoning == true) {
            settleStage(stage)
            if (!lease.isRetired(stage.token)) return null
            stagedConfigured = null; stage = null
        }
        if (stage == null) {
            val format = next.formats.singleOrNull() ?: throw IllegalStateException("configured_pcm_format_ambiguous")
            val candidate = configured?.pcmCandidate() ?: throw IllegalStateException("configured_pcm_staging_unavailable")
            val source = next.stream as? AdmittedSampleStream ?: throw IllegalStateException("configured_pcm_source_unavailable")
            val visit = encodedVisits?.selected?.value ?: return null
            val visitBinding = source.visitBinding(next.periodId) ?: return null
            val token = lease.reserveStaged() ?: return null
            check(lease.resourceOpened(token))
            stage = StagedConfiguredPcm(next, attempt, token, bindingFence, candidate, visit, visitBinding)
            val owner = stage
            stagedConfigured = owner
            try { owner.stageTicket = encodedRetirement?.register("CONFIGURED_PCM_STAGE") }
            catch (failure: Throwable) { owner.unresolved = true; abandonStage(owner); throw failure }
            try {
                owner.admission = ConfiguredOutputAdmission(format, next.stream, next.periodId,
                    candidate.policyRevision, candidate.routeGeneration) { stageCurrent(owner) }
            } catch (failure: Throwable) { abandonStage(owner); throw failure }
        }
        val readyStage = checkNotNull(stage)
        if (!stageCurrent(readyStage)) { abandonStage(readyStage); return null }
        if (readyStage.leg == null) {
            readyStage.phase = ConfiguredStagePhase.ADMITTING
            val decision = try { checkNotNull(configured).admitPcm(readyStage.admission) }
            catch (failure: Throwable) { readyStage.unresolved = true; readyStage.stageTicket?.unknown("configured PCM admission disposition unknown"); abandonStage(readyStage); throw failure }
            when (val result = decision) {
                ConfiguredOutputDecision.Pending -> {
                    val now = System.nanoTime(); val start = readyStage.candidateWaitNs ?: now.also { readyStage.candidateWaitNs = it }
                    readyStage.phase = ConfiguredStagePhase.AWAITING_CANDIDATE
                    if (now - start >= CONFIGURED_ADMISSION_TIMEOUT_NS) { abandonStage(readyStage); throw IllegalStateException("configured_pcm_admission_deadline") }
                    return null
                }
                is ConfiguredOutputDecision.Prepared -> {
                    readyStage.leg = result.leg
                    try { readyStage.ticket = encodedRetirement?.register("CONFIGURED_DIGITAL_LEG") }
                    catch (failure: Throwable) { readyStage.unresolved = true; readyStage.stageTicket?.unknown("configured PCM leg registration unresolved"); abandonStage(readyStage); throw failure }
                    val owner = readyStage
                    val playbackHandler = owner.handler
                    try { result.leg.onRetirementProved {
                        if (!playbackHandler.post {
                            if (owner.abandoning) settleStage(owner) else if (owner.activation != null) owner.ticket?.quiescent()
                        }) { owner.unresolved = true; owner.ticket?.unknown("configured PCM retirement callback rejected"); owner.stageTicket?.unknown("configured PCM retirement callback rejected") }
                    } } catch (failure: Throwable) { owner.unresolved = true; owner.stageTicket?.unknown("configured PCM retirement registration unresolved"); abandonStage(owner); throw failure }
                    if (result.leg.carriesEncoded || result.leg.isIec) { abandonStage(readyStage); throw IllegalStateException("configured_pcm_leg_mismatch") }
                }
                ConfiguredOutputDecision.Pcm -> {
                    abandonStage(readyStage)
                    attempt.failure.addSuppressed(java.io.IOException("configured_pcm_endpoint_unavailable"))
                    throw attempt.failure
                }
                is ConfiguredOutputDecision.Unavailable -> {
                    abandonStage(readyStage)
                    attempt.failure.addSuppressed(java.io.IOException(result.reasonCode))
                    throw attempt.failure
                }
            }
        }
        if (readyStage.prepared == null) {
            val leg = checkNotNull(readyStage.leg)
            if (leg.component !is ConfiguredPcmContinuationEndpointProvider) {
                abandonStage(readyStage); throw IllegalStateException("configured_pcm_staging_unavailable")
            }
            val owner = readyStage
            val endpointBinding = PcmEndpointBinding(checkNotNull(playerIdentity), readyStage.sourceBinding, next.stream,
                next.periodId, readyStage.fence, readyStage.fence, readyStage.candidate.policyRevision, readyStage.token,
                preparation = { stageCurrent(owner) }) { stageCurrent(owner) && owner.activation != null }
            try { readyStage.prepared = checkNotNull(configuredRenderer).prepareSink(leg, lease, endpointBinding) }
            catch (failure: Throwable) { readyStage.unresolved = true; readyStage.ticket?.unknown("configured PCM sink construction unresolved"); readyStage.stageTicket?.unknown("configured PCM sink construction unresolved"); abandonStage(readyStage); throw failure }
        }
        readyStage.phase = ConfiguredStagePhase.SINK_PREPARED
        return readyStage
    }
    private var pendingEncoded: PendingEncoded? = null
    private var pendingProtectedReplay: ReplaySampleStream? = null
    private fun cancelEncodedAttempt() {
        stagedConfigured?.let(::abandonStage)
        pendingProtectedReplay?.invalidate(); pendingProtectedReplay = null
        pendingEncoded?.attempt?.let { it.lifecycle.discard(); it.replay.invalidate() }
        pendingEncoded = null
        active?.encodedAttempt?.let { it.lifecycle.discard(); it.replay.invalidate() }
        active?.encodedAttempt = null
        (stock as? LayoutMediaCodecAudioRenderer)?.clearPlatformAttempt()
    }
    private data class Retained(val binding: Binding, val occurrence: dev.usbdac.media3.NativePcmOccurrence, val outputIdentity: Any, val leaseToken: Long)
    private data class FiniteDelivered(val binding: Binding, val proof: dev.usbdac.media3.NativeFiniteStartProof,
        val leaseToken: Long, val outputRevision: Long, val sinkConsumedBytes: Long)
    private val retained = java.util.ArrayDeque<Retained>()
    private var retainedOverflow = false
    private val finiteDelivered = java.util.ArrayDeque<FiniteDelivered>()
    private var finiteOverflow = false
    private var finiteGateIntent: Long? = null
    @Volatile private var active: Slot? = null
    private var retiring: Slot? = null
    private var pending: Binding? = null
    private var lateBoundary: Pair<Slot, PlatformHandoffPending>? = null
    private var lateClaim: Pair<AdmittedSampleStream, PlatformHandoffPending>? = null
    private var lateSuccessor: Binding? = null
    private data class AdmissionReset(val stream: AdmittedSampleStream, val period: MediaSource.MediaPeriodId,
        val positionUs: Long, val offsetUs: Long, val fence: Long)
    private var admissionReset: AdmissionReset? = null
    private var encodedSeekReset: AdmissionReset? = null
    private var configuration: RendererConfiguration? = null
    private var state = Renderer.STATE_DISABLED
    private var currentFinal = false
    private var clockPositionUs = 0L
    private var bindingFence = 0L
    private var requireSeekAck = false
    private var appliedAck: dev.usbdac.media3.NativeSeekPositionAck? = null
    private var lastEndedIdentity: dev.usbdac.media3.NativePcmOccurrence? = null
    private var playerIdentity: PlayerId? = null
    private var rendererIndex: Int? = null
    private var rendererClock: Clock? = null
    private var currentTimeline: Timeline? = null
    private var convertedKey: dev.usbdac.media3.DsdOccurrenceKey? = null
    private var convertedSpan: Long = -1
    private var convertedEnded = false
    private var convertedTimeNs: Long = 0
    private fun clearDsdConversion() { convertedKey?.let { onDsdConversion?.invoke(it, null) }; convertedKey = null; convertedSpan = -1; convertedEnded = false; convertedTimeNs = 0 }
    private var reportedDsdKey: dev.usbdac.media3.DsdOccurrenceKey? = null
    private var reportedDsdTarget: String? = null
    private var reportedDsdEnded = false
    private var reportedDsdPresented = false
    private var reportedDsdTimeNs = 0L
    private fun clearDsdEvidence() {
        reportedDsdKey?.let { onDsdEvidence?.invoke(it, null) }
        reportedDsdKey = null; reportedDsdTarget = null; reportedDsdEnded = false; reportedDsdPresented = false; reportedDsdTimeNs = 0
    }
    private var reportedNativeLayout: dev.usbdac.media3.NativePcmLayoutSnapshot? = null
    private var parameters = PlaybackParameters.DEFAULT
    private var retirementStartedNs = 0L
    private val messages = linkedMapOf<Int, Any?>()

    init {
        val renderer = stock as? LayoutMediaCodecAudioRenderer
        renderer?.onEncodedPlatformAttempt = {
            val slot = active
            val attempt = slot?.encodedAttempt
            slot != null && attempt != null && attempt.source.consumeEncodedAttempt(slot.binding.periodId, attempt.format, native = false)
        }
        renderer?.onEncodedPlatformInitialized = {
            active?.encodedAttempt?.let { it.lifecycle.discard(); active?.encodedAttempt = null }
            renderer?.clearPlatformAttempt()
        }
        renderer?.noPlatformPredecessor = { failure ->
            val slot = active
            if (slot != null && slot.renderer === stock && slot.binding.stream === failure.stream &&
                slot.binding.periodId == failure.period && slot.presentedBinding === slot.binding &&
                pending == null && retiring == null && lateBoundary == null && lateClaim == null && lateSuccessor == null &&
                retained.isEmpty() && !retainedOverflow && slot.transitionOutput == null)
                PlatformPredecessorWitness(failure, this, slot.token) else null
        }
        renderer?.isPlatformPredecessorCurrent = { witness ->
            val slot = active
            witness.routerIdentity === this && slot != null && slot.token == witness.leaseToken &&
                slot.renderer === stock && slot.binding.stream === witness.failure.stream &&
                slot.binding.periodId == witness.failure.period && slot.presentedBinding === slot.binding &&
                pending == null && retiring == null && lateBoundary == null && lateClaim == null && lateSuccessor == null &&
                retained.isEmpty() && !retainedOverflow && slot.transitionOutput == null
        }
    }

    /** Captured together on the playback worker after exact active source/visit validation. */
    internal fun captureConfiguredPhysicalFacts(): ConfiguredSignalPhysicalFacts? {
        val slot = active ?: return null
        val visits = encodedVisits ?: return null
        val selected = visits.selected.value ?: return null
        val source = slot.binding.stream as? AdmittedSampleStream ?: return null
        val visit = source.visitBinding(slot.binding.periodId) ?: return null
        if (!lease.mayWrite(slot.token) || !visits.matches(selected.visitId, slot.binding.periodId, selected.revision, visit)) return null
        val numeric = (slot.renderer as? dev.usbdac.media3.NativeDecodedPcmEvidenceSource)?.decodedPcmEvidence()
        val facts = slot.sink.captureConfiguredPhysicalFacts(selected.visitId, selected.revision)
            ?: ConfiguredSignalPhysicalFacts(selected.visitId, selected.revision, 0, numeric, null,
                null, null, null, null, null, null, null, emptyList(), emptyList(), null, null)
        val decoded = facts.decodedNumeric ?: numeric
        val original = (slot.renderer as? dev.usbdac.media3.NativeOriginalPrecisionSource)?.originalPcmPrecision()
        val codec = (slot.renderer as? dev.usbdac.media3.NativeCodecEvidenceSource)?.nativeCodecEvidence()
            ?.takeIf { decoded?.occurrence == it.occurrence }
        val mime = (codec?.inputMime ?: slot.binding.formats.singleOrNull()?.sampleMimeType)?.takeIf { it.startsWith("audio/") && it.length <= 96 &&
            it.all { ch -> ch in 'a'..'z' || ch in '0'..'9' || ch in "/._+-" } }
        val actualTrack = slot.actualTrackConfig
        val track = actualTrack?.takeIf { !androidx.media3.common.util.Util.isEncodingLinearPcm(it.encoding) }
        val stockPcm = if (slot.configuredLeg == null && actualTrack != null && track == null) {
            val channels = dev.usbdac.media3.PcmLayouts.fromAndroidMask(actualTrack.channelConfig, dev.usbdac.media3.PcmLayoutEvidence.DECODER_CHANNEL_LAYOUT)?.orderedChannels?.size
            val bytes = when (actualTrack.encoding) { C.ENCODING_PCM_16BIT -> 2; C.ENCODING_PCM_24BIT -> 3
                C.ENCODING_PCM_32BIT, C.ENCODING_PCM_FLOAT -> 4; else -> null }
            if (channels == null || bytes == null || actualTrack.sampleRate <= 0) null else dev.usbdac.WriteFormat(actualTrack.sampleRate,
                channels, bytes, bytes * 8, actualTrack.sampleRate,
                if (actualTrack.encoding == C.ENCODING_PCM_FLOAT) dev.usbdac.StreamEncoding.PCM_FLOAT32 else dev.usbdac.StreamEncoding.PCM)
        } else null
        return facts.copy(decodedNumeric = decoded,
            decodedFormat = facts.decodedFormat ?: slot.actualSinkFormat?.takeIf { it.sampleMimeType == androidx.media3.common.MimeTypes.AUDIO_RAW },
            physicalFormat = facts.physicalFormat ?: stockPcm,
            actualOutput = facts.actualOutput ?: if (stockPcm != null) ConfiguredActualOutput.ANDROID_SYSTEM else null,
            physicalDomain = facts.physicalDomain ?: if (stockPcm != null) ConfiguredFrameDomain.ANDROID else null,
            physicalOutputEpoch = facts.physicalOutputEpoch ?: if (stockPcm != null) slot.diagnosticTrackEpoch else null,
            encodedTrackConfig = track,
            originalSourcePrecisionBits = if (original != null && decoded?.occurrence == original.occurrence) original.bits else null,
            inputMime = mime, decoder = codec?.decoder ?: (slot.renderer as? LayoutMediaCodecAudioRenderer)?.configuredDecoderName(),
            engineVersion = codec?.engineVersion, settings = codec?.settings,
            payload = facts.payload ?: if (slot.configuredLeg?.isIec == true) ConfiguredPayload.CUSTOM_IEC
                else if (slot.configuredLeg?.carriesEncoded == true || track != null) ConfiguredPayload.PLATFORM_ENCODED_ORIGINAL
                else if (decoded != null || facts.decodedFormat != null || slot.actualSinkFormat?.sampleMimeType == androidx.media3.common.MimeTypes.AUDIO_RAW)
                    ConfiguredPayload.DECODED_CHANNEL_PCM else null)
    }

    private var nextTrackDiagnosticEpoch = 0L
    private var lastSignalCaptureMs = 0L
    private var lastSignalVisit = -1L
    private var lastSignalSelection = -1L
    private var lastSignalSlot: Long? = null
    private var lastSignalBinding: Binding? = null
    private fun signalCheckpoint(terminal: Boolean, force: Boolean = false) {
        val callback = onConfiguredCheckpoint ?: return
        val slot = active ?: return
        val tracker = encodedVisits ?: return
        val selected = tracker.selected.value ?: return
        val source = slot.binding.stream as? AdmittedSampleStream ?: return
        val binding = source.visitBinding(slot.binding.periodId) ?: return
        if (!tracker.matches(selected.visitId, slot.binding.periodId, selected.revision, binding) ||
            slot.presentedBinding !== slot.binding || slot.transitionOutput != null || retainedOverflow) return
        if (lastSignalSlot == slot.token && lastSignalBinding !== slot.binding && lastSignalBinding != null) {
            // Same-renderer read-ahead does not move the report to its successor
            // until the exact predecessor interval has physically passed.
            val predecessor = retained.singleOrNull { it.binding === lastSignalBinding && it.leaseToken == slot.token } ?: return
            val interval = slot.sink.acceptedNativeInterval(predecessor.occurrence) ?: return
            val output = slot.sink.nativeDrainOutput() ?: return
            if (output.identity !== predecessor.outputIdentity || interval.outputIdentity !== output.identity ||
                output.playedFrames < interval.outputEnd) return
            try { callback(lastSignalVisit, lastSignalSelection, null, true) }
            catch (failure: RuntimeException) { android.util.Log.w("UsbDacPlayer", "Configured boundary unavailable", failure); return }
        }
        val now = android.os.SystemClock.elapsedRealtime()
        if (!terminal && !force && selected.visitId == lastSignalVisit && selected.revision == lastSignalSelection &&
            now - lastSignalCaptureMs < 250) return
        lastSignalCaptureMs = now; lastSignalVisit = selected.visitId; lastSignalSelection = selected.revision
        lastSignalSlot = slot.token; lastSignalBinding = slot.binding
        try { callback(selected.visitId, selected.revision, captureConfiguredPhysicalFacts(), terminal) }
        catch (failure: RuntimeException) { android.util.Log.w("UsbDacPlayer", "Configured checkpoint unavailable", failure) }
    }
    override fun getName(): String = "usbdac-audio-router"
    override fun getTrackType(): Int = C.TRACK_TYPE_AUDIO
    override fun getCapabilities(): RendererCapabilities = this
    private fun isProtected(format: Format): Boolean = format.drmInitData != null || format.cryptoType != C.CRYPTO_TYPE_NONE
    private fun configuredConfig(format: Format): androidx.media3.exoplayer.audio.AudioOutputProvider.FormatConfig {
        val builder = androidx.media3.exoplayer.audio.AudioOutputProvider.FormatConfig.Builder(format)
            .setAudioAttributes(messages[Renderer.MSG_SET_AUDIO_ATTRIBUTES] as? androidx.media3.common.AudioAttributes ?: initialAudioAttributes)
            .setEnableOffload(false).setEnableTunneling(false)
        (messages[Renderer.MSG_SET_PREFERRED_AUDIO_DEVICE] as? android.media.AudioDeviceInfo)?.let(builder::setPreferredDevice)
        (messages[Renderer.MSG_SET_AUDIO_SESSION_ID] as? Int)?.let(builder::setAudioSessionId)
        (messages[Renderer.MSG_SET_VIRTUAL_DEVICE_ID] as? Int)?.let(builder::setVirtualDeviceId)
        return builder.build()
    }
    private fun configuredCandidate(format: Format) = if (isProtected(format)) null else
        runCatching { configured?.query(configuredConfig(format)) }.getOrNull()
    override fun supportsFormat(format: Format): Int { return when {
        isProtected(format) -> stock.capabilities.supportsFormat(format)
        isDsd(format) && dsd != null -> dsd.capabilities.supportsFormat(format)
        isNative(format) && native != null -> native.capabilities.supportsFormat(format)
        isDigital(format) && digital != null -> digital.capabilities.supportsFormat(format)
        else -> {
            val configuredSupport = configuredCandidate(format)
            if (configuredSupport != null) return configuredSupport.rendererCapabilities
            if (configured?.claims(format) == true) return RendererCapabilities.create(C.FORMAT_UNSUPPORTED_SUBTYPE)
            val stockSupport = stock.capabilities.supportsFormat(format)
            val route = runCatching { encodedRoutes?.appliedRoute() }.getOrNull()
            val candidate = if (RendererCapabilities.getFormatSupport(stockSupport) != C.FORMAT_HANDLED &&
                route?.permitsEncodedPcmCandidate == true)
                runCatching { encodedProvider?.queryEncodedPcm(format, route) }.getOrNull() else null
            if (candidate != null) RendererCapabilities.create(C.FORMAT_HANDLED) else stockSupport
        }
    }
    }
    override fun supportsMixedMimeTypeAdaptation(): Int = RendererCapabilities.ADAPTIVE_NOT_SUPPORTED
    override fun init(index: Int, playerId: PlayerId, clock: Clock) { playerIdentity = playerId; rendererIndex = index; rendererClock = clock; stock.init(index, playerId, clock); native?.init(index, playerId, clock); digital?.init(index, playerId, clock); dsd?.init(index, playerId, clock) }
    override fun getMediaClock(): MediaClock = this
    override fun getState(): Int = state
    override fun enable(configuration: RendererConfiguration, formats: Array<out Format>, stream: SampleStream,
        positionUs: Long, joining: Boolean, mayRenderStartOfStream: Boolean, startPositionUs: Long, offsetUs: Long,
        mediaPeriodId: MediaSource.MediaPeriodId) {
        check(state == Renderer.STATE_DISABLED && pending == null)
        drainStartGate?.clear(); retained.clear(); retainedOverflow = false; finiteDelivered.clear(); finiteOverflow = false; terminalTracker?.unbind(); bindingFence++; requireSeekAck = false; appliedAck = null
        this.configuration = configuration; state = Renderer.STATE_ENABLED; currentFinal = false; clockPositionUs = positionUs
        (stream as? AdmittedSampleStream)?.bindVisitPeriod(mediaPeriodId)
        val admitted = stream as? AdmittedSampleStream
        val protectedContent = admitted?.normalPlatformRestart() == true || admitted?.platformProtectedItem == true || admitted?.requiresPlatformBinding() == true || formats.any(::isProtected)
        val useDsd = !protectedContent && dsd != null && formats.any(isDsd)
        val useNative=!protectedContent && !useDsd && native != null && formats.any(isNative)
        val useDigital = !protectedContent && !useDsd && !useNative && (digital != null && formats.any(isDigital) || formats.any { configuredCandidate(it) != null || configured?.claims(it) == true })
        val useConfiguredPcm = !useDsd && !useDigital && configured?.wantsPcm() == true &&
            (!protectedContent || configuredProtectedPolicy?.target == ConfiguredProtectedTarget.SELECTED_DIGITAL)
        pending = Binding(formats.map { it }.toTypedArray(), stream, positionUs, joining, mayRenderStartOfStream, startPositionUs, offsetUs,
            mediaPeriodId, useNative, useDigital, useDsd, useConfiguredPcm)
        tryActivate()
    }
    override fun start() { check(state == Renderer.STATE_ENABLED); state = Renderer.STATE_STARTED; active?.configuredLeg?.component?.setPlayWhenReady(true); active?.renderer?.start() }
    override fun replaceStream(formats: Array<out Format>, stream: SampleStream, startPositionUs: Long, offsetUs: Long,
        mediaPeriodId: MediaSource.MediaPeriodId) {
        check(!currentFinal && pending == null) { "Unexpected pending stream replacement" }
        cancelEncodedAttempt()
        val old = checkNotNull(active)
        (stream as? AdmittedSampleStream)?.bindVisitPeriod(mediaPeriodId)
        drainStartGate?.clear()
        terminalTracker?.unbind(); bindingFence++; appliedAck = null
        val admitted = stream as? AdmittedSampleStream
        val protectedContent = admitted?.normalPlatformRestart() == true || admitted?.platformProtectedItem == true || admitted?.requiresPlatformBinding() == true || formats.any(::isProtected)
        val useDsd = !protectedContent && dsd != null && formats.any(isDsd)
        val useNative = !protectedContent && !useDsd && native != null && formats.any(isNative)
        val useDigital = !protectedContent && !useDsd && !useNative && (digital != null && formats.any(isDigital) || formats.any { configuredCandidate(it) != null || configured?.claims(it) == true })
        val useConfiguredPcm = !useDsd && !useDigital && configured?.wantsPcm() == true &&
            (!protectedContent || configuredProtectedPolicy?.target == ConfiguredProtectedTarget.SELECTED_DIGITAL)
        val keepUnstarted = (old.renderer as? dev.usbdac.media3.NativeFiniteStartSource)?.nativeRequiresPresentationRetention() == true
        if (old.native && useNative && keepUnstarted &&
            (lease.outputSnapshot(old.token)?.started != true || old.sink.hasPendingData())) {
            // Do not let same-renderer read-ahead retire a finite predecessor
            // before its output has actually started and drained.
            pending = Binding(formats.map { it }.toTypedArray(), stream, startPositionUs, false, false,
                startPositionUs, offsetUs, mediaPeriodId, true, false, false, useConfiguredPcm)
            old.renderer.setCurrentStreamFinal()
            installFiniteStart(old)
            return
        }
        if (!useConfiguredPcm && old.native == useNative && old.digital == useDigital && old.native && old.renderer === native && !old.sink.hasDigitalBridge) {
            if (useNative) {
                val terminal = terminalFor(old)
                val currentPresented = terminal != null
                if (currentPresented) old.presentedBinding = old.binding
                old.transitionOutput = if (currentPresented) old.sink.nativeDrainOutput() else null
                if (terminal != null && old.transitionOutput != null) {
                    val output = checkNotNull(old.transitionOutput)
                    retained.removeIf { it.outputIdentity !== output.identity || it.leaseToken != old.token ||
                        old.sink.acceptedNativeInterval(it.occurrence)?.let { interval -> output.playedFrames >= interval.outputEnd } == true }
                    if (retained.size >= 8) { retained.clear(); retainedOverflow = true }
                    else if (retained.none { it.occurrence == terminal.position.identity })
                        retained.addLast(Retained(old.binding, terminal.position.identity, output.identity, old.token))
                }
            }
            (stream as? AdmittedSampleStream)?.let { nextSource ->
                nextSource.bindVisitPeriod(mediaPeriodId)
                nextSource.beginOutputHistory(mediaPeriodId, PlatformDrmSelectedVisitTracker.OutputLeg.NATIVE_PCM)?.let {
                    old.outputAcceptance.addUncertain(nextSource, it)
                }
            }
            old.binding = Binding(formats.map { it }.toTypedArray(), stream, startPositionUs, false, false, startPositionUs, offsetUs, mediaPeriodId, useNative, useDigital)
            old.sink.bindPlayerSuccessor(old.binding, bindingFence, sameSinkTransition = old.transitionOutput != null)
            old.rendererStream = stream
            requireSeekAck = false
            (stream as? AdmittedSampleStream)?.bindPlatformRenderer(!useNative && !useDigital && !useDsd)
            old.renderer.replaceStream(formats, stream, startPositionUs, offsetUs, mediaPeriodId)
            if (useNative && old.transitionOutput != null) {
                val intent = terminalTracker?.intent?.get()
                val fence = bindingFence
                if (intent != null) { finiteGateIntent = intent; drainStartGate?.install { parameters ->
                    try { bindingFence == fence && terminalTracker?.intent?.get() == intent && (mayStartToDrain(old, parameters) || mayStartForSaturation(old, parameters) || mayStartForFiniteCapacity(old, parameters)) } catch (_: Exception) { false }
                } }
            } else installFiniteStart(old)
        } else {
            pending = Binding(formats.map { it }.toTypedArray(), stream, startPositionUs, false, false, startPositionUs, offsetUs, mediaPeriodId, useNative, useDigital, useDsd, useConfiguredPcm)
            old.renderer.setCurrentStreamFinal()
            installFiniteStart(old)
        }
    }
    override fun getStream(): SampleStream? = pending?.stream ?: active?.binding?.stream
    override fun hasReadStreamToEnd(): Boolean = if (pending != null) false else active?.renderer?.hasReadStreamToEnd() ?: false
    override fun getReadingPositionUs(): Long = pending?.startUs ?: active?.renderer?.readingPositionUs ?: C.TIME_END_OF_SOURCE
    override fun setCurrentStreamFinal() { currentFinal = true; if (pending == null) active?.renderer?.setCurrentStreamFinal() }
    override fun isCurrentStreamFinal(): Boolean = currentFinal
    override fun maybeThrowStreamError() {
        try { if (pending == null) active?.renderer?.maybeThrowStreamError() }
        catch (failure: Throwable) {
            val accepted = failure is java.io.IOException && (active?.renderer as? LayoutMediaCodecAudioRenderer)?.acceptPlatformStreamFailure(failure) == true
            if (!accepted) { drainStartGate?.clear(); finiteDelivered.clear(); throw failure }
        }
    }
    override fun resetPosition(positionUs: Long, sampleStreamIsResetToKeyFrame: Boolean) {
        rolloverController?.cancelPlayerRollover(finalize = false)
        active?.takeIf { it.configuredLeg != null }?.sink?.configuredOutputUncertain()
        cancelEncodedAttempt()
        encodedSeekReset = null
        admissionReset = null
        lateBoundary?.first?.binding?.stream?.let { (it as? AdmittedSampleStream)?.cancelLatePlatformHandoff() }
        lateClaim?.first?.cancelLatePlatformHandoff()
        lateBoundary = null; lateClaim = null; lateSuccessor = null
        sourceLayouts?.clearDecoder()
        clearDsdEvidence(); clearDsdConversion()
        drainStartGate?.clear()
        retained.clear(); retainedOverflow = false; finiteDelivered.clear(); finiteOverflow = false
        terminalTracker?.unbind(); bindingFence++; requireSeekAck = true; appliedAck = null
        clockPositionUs = positionUs
        if (pending != null) {
            pending?.positionUs = positionUs
            if (active != null) beginRetirement(advanceClock = false)
        } else active?.let {
            if (it.sink.stockGuardInstalled()) {
                val source = it.binding.stream as? AdmittedSampleStream
                encodedSeekReset = source?.let { stream -> AdmissionReset(stream, it.binding.periodId, positionUs, it.binding.offsetUs, bindingFence) }
                pending = it.binding.copy(positionUs = positionUs)
                beginRetirement(advanceClock = false)
                return
            }
            if (it.configuredLeg != null) {
                pending = it.binding.copy(positionUs = positionUs)
                beginRetirement(advanceClock = false)
                return
            }
            if (it.native && it.renderer !== native) {
                val source = it.binding.stream as? AdmittedSampleStream
                encodedSeekReset = source?.let { stream -> AdmissionReset(stream, it.binding.periodId, positionUs, it.binding.offsetUs, bindingFence) }
                pending = it.binding.copy(positionUs = positionUs, native = false, digital = false, dsd = false, configuredPcm = false)
                beginRetirement(advanceClock = false)
                return
            }
            it.renderer.resetPosition(positionUs, sampleStreamIsResetToKeyFrame)
            val source = it.binding.stream as? AdmittedSampleStream
            admissionReset = source?.let { stream -> AdmissionReset(stream, it.binding.periodId, positionUs, it.binding.offsetUs, bindingFence) }
            finishAdmissionReset(it)
            installFiniteStart(it)
        }
    }
    override fun setTimeline(timeline: Timeline) { currentTimeline = timeline; stock.setTimeline(timeline); native?.setTimeline(timeline); digital?.setTimeline(timeline); dsd?.setTimeline(timeline); active?.renderer?.takeIf { it !== stock && it !== native && it !== digital && it !== dsd }?.setTimeline(timeline) }
    override fun render(positionUs: Long, elapsedRealtimeUs: Long) {
        try {
          val current = active
          if (current != null) {
            finishAdmissionReset(current)
            try { current.renderer.render(positionUs, elapsedRealtimeUs); publishTrackReceipt(current) }
            catch (failure: androidx.media3.exoplayer.ExoPlaybackException) {
                current.alternateFailure?.let { original -> original.addSuppressed(failure); throw original }
                val attempt = current.encodedAttempt
                val tracker = encodedVisits
                val selected = tracker?.selected?.value
                val seen = java.util.IdentityHashMap<Throwable, Boolean>()
                var cause: Throwable? = failure
                var initFailure = false
                while (cause != null && seen.size < 32 && seen.put(cause, true) == null) {
                    if (cause is androidx.media3.exoplayer.mediacodec.MediaCodecRenderer.DecoderInitializationException) { initFailure = true; break }
                    cause = cause.cause
                }
                if (!initFailure || attempt == null || tracker == null || selected == null || current.renderer !is LayoutMediaCodecAudioRenderer ||
                    pending != null || retiring != null || current.presentedBinding !== current.binding || retained.isNotEmpty() || retainedOverflow ||
                    !tracker.matches(selected.visitId, current.binding.periodId, selected.revision, attempt.binding) ||
                    tracker.outputHistory(selected.visitId) != PlatformDrmSelectedVisitTracker.OutputHistoryState.PROVEN_ZERO) throw failure
                pendingEncoded = PendingEncoded(attempt, current.token, failure, selected.visitId, selected.revision)
                pending = current.binding
                beginRetirement()
                return
            }
            val source = current.binding.stream as? AdmittedSampleStream
            val marker = source?.latePlatformHandoff()
            if (marker != null && (current.native || current.digital || current.dsd || current.configuredLeg != null)) {
                val finalizer = current.renderer as? ClearLegBoundaryFinalizer
                if (finalizer != null) {
                    if (lateBoundary == null) {
                        if (current.renderer.stream !== current.binding.stream || !finalizer.requestClearBoundary(current.binding.stream, marker))
                            throw IllegalStateException("clear_prefix_finalization_unavailable: boundary refused")
                        lateBoundary = current to marker
                    }
                    if (lateBoundary?.first === current && lateBoundary?.second === marker) {
                        finalizer.setBoundaryPlayIntent(marker, boundaryPlayIntent())
                        when (val state = finalizer.advanceClearBoundary(marker)) {
                            is ClearLegBoundaryProgress.Drained -> {
                                if (state.receipt.stream !== current.renderer.stream || state.receipt.marker !== marker)
                                    throw IllegalStateException("Clear output boundary receipt changed")
                                lateSuccessor = pending
                                val boundaryTime = marker.nextSampleTimeUs ?: marker.lastClearSampleTimeUs
                                val nextPosition = boundaryTime?.let { Math.addExact(it, current.binding.offsetUs) } ?: current.binding.startUs
                                pending = current.binding.copy(positionUs = nextPosition, native = false, digital = false, dsd = false, configuredPcm = false)
                                lateClaim = checkNotNull(source) to marker
                                lateBoundary = null
                                beginRetirement()
                                tryActivate()
                                return
                            }
                            is ClearLegBoundaryProgress.Unavailable -> throw IllegalStateException("clear_prefix_finalization_unavailable: ${state.reason}")
                            else -> Unit
                        }
                    }
                } else throw IllegalStateException("clear_prefix_finalization_unavailable")
            }
            if (current.dsd) {
                val evidence = (current.renderer as? DsdEvidenceRenderer)?.dsdEvidence()
                if (evidence != null) {
                    if (reportedDsdKey != null && reportedDsdKey != evidence.key) clearDsdEvidence()
                    val now = System.nanoTime()
                    val target = evidence.transport?.target
                    val ended = evidence.original.sourceEnded
                    if (reportedDsdKey != evidence.key || reportedDsdTarget != target || reportedDsdEnded != ended || reportedDsdPresented != evidence.presentationEnded ||
                        now - reportedDsdTimeNs >= 250_000_000L) {
                        reportedDsdKey = evidence.key; reportedDsdTarget = target; reportedDsdEnded = ended; reportedDsdPresented = evidence.presentationEnded; reportedDsdTimeNs = now
                        onDsdEvidence?.invoke(evidence.key, evidence)
                    }
                }
            }
            if (current.native) {
                val conversion = (current.renderer as? dev.usbdac.media3.DsdConvertedPcmEvidenceSource)?.dsdConvertedPcmSnapshot()
                val occurrence = (current.binding.stream as? dev.usbdac.media3.NativeOccurrenceStream)?.nativeOccurrence()
                if (conversion != null && conversion.original.key.occurrence == occurrence) {
                    val key = conversion.original.key; val id = conversion.span.key.identity.spanId; val now = System.nanoTime()
                    if (convertedKey != null && convertedKey != key) clearDsdConversion()
                    if (convertedKey != key || convertedEnded != conversion.conversionEnded || now - convertedTimeNs >= 250_000_000L || (current.renderer.isEnded && convertedSpan != id)) {
                        convertedKey = key; convertedSpan = id; convertedEnded = conversion.conversionEnded; convertedTimeNs = now; onDsdConversion?.invoke(key, conversion)
                    }
                } else if (convertedKey != null && convertedKey?.occurrence != occurrence) clearDsdConversion()
            }
            rememberFiniteDelivery(current)
            val nativeLayout = if (current.native) (current.renderer as? dev.usbdac.media3.NativePcmLayoutSource)?.nativePcmLayout() else null
            if (nativeLayout != reportedNativeLayout) { reportedNativeLayout = nativeLayout; onNativeLayout?.invoke(nativeLayout) }
            terminalFor(current)?.let { value ->
                preparation?.bindPreparationOwner(value.position.identity, current.binding.periodId)
                bindTerminal(current, value)
            }
            refreshFiniteAfterNoOp(current)
            if (current.native && current.presentedBinding !== current.binding && terminalFor(current) != null) {
                current.presentedBinding = current.binding; current.transitionOutput = null
            }
            if (pending != null && current.renderer.isEnded) {
                val guarded = current.native &&
                    (current.renderer as? dev.usbdac.media3.NativeFiniteStartSource)?.nativeRequiresPresentationRetention() == true
                val started = !guarded || lease.mayRetireNaturally(current.token)
                val pendingData = guarded && current.sink.hasPendingData()
                if (!started || pendingData) startDiagnostic(current, "handoff_wait", "started=$started pending=$pendingData")
                else {
                    val successor = pending
                    val sourceTerminal = if (current.native) terminalFor(current)?.position?.let {
                        it.presentationEnded && it.sourceEnded && it.endpoint != null
                    } == true else current.renderer.hasReadStreamToEnd() && current.renderer.isCurrentStreamFinal
                    if (successor != null && sourceTerminal && !current.digital && !current.dsd && !successor.digital &&
                        (successor.stream as? AdmittedSampleStream)?.platformProtectedItem != true && successor.formats.none(::isProtected)) {
                        when (rolloverController?.preparePlayerRollover(current.sink, successor, bindingFence)) {
                            PlayerBoundaryResult.WAIT -> return
                            PlayerBoundaryResult.RETAINED, PlayerBoundaryResult.UNAVAILABLE, null -> Unit
                        }
                    }
                    if (!current.native && !current.digital && !current.dsd && successor != null &&
                        !successor.native && !successor.digital && !successor.dsd &&
                        ((successor.stream as? AdmittedSampleStream)?.platformProtectedItem == true || successor.formats.any(::isProtected))) {
                        current.sink.armProtectedRollover()
                    }
                    startDiagnostic(current, "handoff_drained", "pending=false"); beginRetirement()
                }
            }
          }
          if (active == null && pending != null) tryActivate()
          signalCheckpoint(false)
        } catch (failure: Throwable) {
            signalCheckpoint(true)
            drainStartGate?.clear(); finiteDelivered.clear(); throw failure
        }
    }
    private fun finishAdmissionReset(slot: Slot) {
        val reset = admissionReset ?: return
        if (reset.fence != bindingFence || slot.binding.stream !== reset.stream || slot.binding.periodId != reset.period ||
            slot.renderer.stream !== slot.rendererStream) {
            admissionReset = null
            return
        }
        val receipt = reset.stream.pendingAdmissionRebind() ?: return
        if (!runCatching { Math.addExact(receipt.sourcePositionUs, reset.offsetUs) == reset.positionUs }.getOrDefault(false)) return
        if (reset.stream.commitAdmissionRebind(receipt)) {
            reset.stream.acknowledgeVisitSeek(reset.period, receipt)
            if (!slot.native && !slot.digital && !slot.dsd) slot.outputAcceptance.resealStock()
            admissionReset = null
            bindStockGuard(slot)
        }
    }
    private fun bindStockGuard(slot: Slot) {
        if (configuredProtectedPolicy == null) return
        val next = slot.binding
        val fence = bindingFence
        val source = next.stream as? AdmittedSampleStream
        val sourceFence = source?.protectedReadFence(next.periodId)
        val visit = encodedVisits?.selected?.value
        val visitBinding = source?.visitBinding(next.periodId)
        slot.sink.bindStockGuard(slot) {
            val selectedBinding = bindingFence == fence && visit != null && visitBinding != null &&
                encodedVisits?.matches(visit.visitId, next.periodId, visit.revision, visitBinding) == true
            val successor = pending
            val predecessor = fence != Long.MAX_VALUE && bindingFence == fence + 1 &&
                successor != null && successor.stream !== next.stream && successor.periodId != next.periodId &&
                slot.presentedBinding === next && slot.renderer.isCurrentStreamFinal
            active === slot && slot.binding === next && lease.mayWrite(slot.token) &&
                sourceFence?.invoke() == true && (selectedBinding || predecessor)
        }
    }
    private fun publishTrackReceipt(slot: Slot) {
        val track = slot.pendingTrackConfig ?: return
        if (active !== slot || !lease.mayWrite(slot.token) ||
            slot.sink.stockGuardInstalled() && slot.sink.confirmedStockEncoding(slot) != track.encoding) return
        val tracker = encodedVisits ?: return
        val selected = tracker.selected.value ?: return
        val sourceBinding = (slot.binding.stream as? AdmittedSampleStream)?.visitBinding(slot.binding.periodId) ?: return
        if (!tracker.matches(selected.visitId, slot.binding.periodId, selected.revision, sourceBinding)) return
        slot.pendingTrackConfig = null
        slot.actualTrackConfig = track
        slot.diagnosticTrackEpoch = if (nextTrackDiagnosticEpoch == Long.MAX_VALUE) null else ++nextTrackDiagnosticEpoch
        val encoded = !androidx.media3.common.util.Util.isEncodingLinearPcm(track.encoding)
        onConfiguredLegChanged(encoded)
        onConfiguredEncodedPeriod(if (encoded) ConfiguredEncodedOccurrence(slot.binding.periodId.periodUid, selected.visitId, selected.revision) else null)
        signalCheckpoint(false, force = true)
    }
    private fun beginRetirement(advanceClock: Boolean = true) {
        drainStartGate?.clear()
        val old = active ?: return
        if (lastSignalSlot == old.token && lastSignalBinding != null && lastSignalVisit > 0 && lastSignalSelection > 0) {
            try { onConfiguredCheckpoint?.invoke(lastSignalVisit, lastSignalSelection, null, true) }
            catch (failure: RuntimeException) { android.util.Log.w("UsbDacPlayer", "Configured retirement boundary unavailable", failure) }
        }
        retained.clear(); retainedOverflow = false; finiteDelivered.clear(); finiteOverflow = false
        if (pendingEncoded?.attempt !== old.encodedAttempt) old.encodedAttempt?.let {
            it.lifecycle.discard()
            it.replay.invalidate()
        }
        if (old.encodedAttempt == null) (old.rendererStream as? ReplaySampleStream)?.invalidate()
        old.encodedAttempt = null
        (old.renderer as? LayoutMediaCodecAudioRenderer)?.clearPlatformAttempt()
        if (old.dsd) clearDsdEvidence()
        if (old.native) clearDsdConversion()
        if (advanceClock) clockPositionUs = maxOf(clockPositionUs, old.renderer.mediaClock?.positionUs ?: clockPositionUs)
        lease.beginRetirement(old.token)
        if (configuredProtectedPolicy != null || old.configuredLeg?.carriesEncoded == true) { onConfiguredLegChanged(false); onConfiguredEncodedPeriod(null) }
        active = null; retiring = old; retirementStartedNs = System.nanoTime()
        if (old.renderer.state == Renderer.STATE_STARTED) old.renderer.stop()
        if (old.renderer.state == Renderer.STATE_ENABLED) old.renderer.disable()
        old.renderer.reset()
        (old.binding.stream as? AdmittedSampleStream)?.bindPlatformRenderer(false)
        old.configuredTicket?.releaseRequested()
        old.configuredLeg?.close()
    }
    private fun tryActivate() {
        val next = pending ?: return
        stagedConfigured?.takeIf { it.abandoning }?.let { stage ->
            settleStage(stage)
            if (!lease.isRetired(stage.token)) {
                if (System.nanoTime() - stage.retiredAtNs >= RETIRE_TIMEOUT_NS) {
                    stage.unresolved = true; stage.ticket?.unknown("configured PCM stage retirement unresolved"); stage.stageTicket?.unknown("configured PCM stage retirement unresolved")
                    throw IllegalStateException("configured_pcm_stage_retirement_unresolved")
                }
                return
            }
            stagedConfigured = null
        }
        val old = retiring
        if (old != null) {
            if (!lease.isRetired(old.token) || (old.native && !(if (old.renderer === native) nativeRetired() else encodedRendererRetired(old.renderer))) || (old.dsd && !dsdRetired()) || (old.configuredLeg != null && !old.configuredLeg.retirementProved())) {
                check(System.nanoTime() - retirementStartedNs < RETIRE_TIMEOUT_NS) { "Output retirement timed out" }
                return
            }
            if (old.dsd) dsdOutput?.unbind(old.token) else old.sink.unbind()
            old.outputAcceptance.retire()
            if (old.configuredLeg != null) (old.binding.stream as? AdmittedSampleStream)?.bindConfiguredPrefix(null)
            old.configuredTicket?.quiescent()
            if ((old.native && old.renderer !== native) || old.configuredLeg != null) old.renderer.release()
            val retainedSeek = encodedSeekReset?.let { it.stream === old.binding.stream && it.period == old.binding.periodId &&
                it.fence == bindingFence && next.stream === it.stream && next.periodId == it.period } == true
            if (pendingEncoded?.attempt?.source !== old.binding.stream && !retainedSeek)
                (old.binding.stream as? AdmittedSampleStream)?.releaseVisitAlias(old.binding.periodId)
            retiring = null
        }
        lateClaim?.let { (source, marker) ->
            if (next.stream !== source || !source.claimPlatformHandoff(marker)) {
                pendingProtectedReplay?.invalidate(); pendingProtectedReplay = null
                throw IllegalStateException("Protected platform handoff changed")
            }
            lateClaim = null
        }
        val restored = next.stream as? AdmittedSampleStream
        restored?.bindVisitPeriod(next.periodId)
        when (restored?.normalPlatformTrackGate()?.state()) {
            RestartTrackGate.State.PENDING -> return
            RestartTrackGate.State.UNAVAILABLE -> throw IllegalStateException("Original platform track selection could not be restored")
            else -> Unit
        }
        if (next.dsd && rolloverController?.playerPhysicalHandoffReady(next, bindingFence) == false) return
        val alternate = pendingEncoded
        val stage = if (alternate != null && next.configuredPcm) prepareConfiguredStage(next, alternate) ?: return else null
        val token = stage?.token ?: lease.acquire() ?: return
        val alternateSink = if (alternate != null) stage?.prepared?.sink ?: nativeSink else null
        val alternateRenderer = if (alternate != null && alternateSink != null) {
            val tracker = encodedVisits
                val result = try { alternate.attempt.lifecycle.createAlternate(alternateSink, encodedRetirement, alternate.attempt.noSupportedPlatformCodec,
                {
                    val selected = tracker?.selected?.value
                    if ((stage == null || stageCurrent(stage)) && tracker != null && selected != null && selected.visitId == alternate.visitId && selected.revision == alternate.revision &&
                        tracker.matches(selected.visitId, next.periodId, selected.revision, alternate.attempt.binding) &&
                        tracker.outputHistory(selected.visitId) == PlatformDrmSelectedVisitTracker.OutputHistoryState.PROVEN_ZERO)
                        EncodedPcmCandidateLifecycle.Evidence.READY else EncodedPcmCandidateLifecycle.Evidence.UNAVAILABLE
                }, { if (lease.isRetired(alternate.token)) EncodedPcmCandidateLifecycle.Evidence.READY else EncodedPcmCandidateLifecycle.Evidence.WAITING },
                { (stage == null || stageCurrent(stage)) && alternate.attempt.source.consumeEncodedAttempt(next.periodId, alternate.attempt.format, native = true) },
                configuredOutputDeadline = stage != null)
            } catch (failure: Throwable) {
                alternate.failure.addSuppressed(failure); alternate.attempt.replay.invalidate()
                if (stage != null) {
                    stage.unresolved = true; stage.ticket?.unknown("adaptive renderer construction disposition unknown"); stage.stageTicket?.unknown("adaptive renderer construction disposition unknown")
                    abandonStage(stage)
                } else { lease.beginRetirement(token); lease.ownerRetired(token) }
                pendingEncoded = null
                throw alternate.failure
            }
            when (result) {
                is EncodedPcmCandidateLifecycle.Result.Created -> result.renderer.also { if (stage != null) stage.createdRenderer = it }
                EncodedPcmCandidateLifecycle.Result.Waiting -> { if (stage == null) { lease.beginRetirement(token); lease.ownerRetired(token) } else stage.phase = ConfiguredStagePhase.WAITING_SOURCE_OR_OUTPUT; return }
                EncodedPcmCandidateLifecycle.Result.Unavailable -> {
                    val marker = alternate.attempt.source.latePlatformHandoff()
                    if (marker != null && alternate.attempt.replay.prepareProtectedHandoff()) {
                        pendingProtectedReplay = alternate.attempt.replay
                        lateClaim = alternate.attempt.source to marker
                        pending = next.copy(native = false, digital = false, dsd = false, configuredPcm = false)
                        alternate.attempt.lifecycle.discard(); pendingEncoded = null
                        if (stage != null) abandonStage(stage) else { lease.beginRetirement(token); lease.ownerRetired(token) }
                        return
                    }
                    if (marker != null) alternate.failure.addSuppressed(java.io.IOException("eac3_clear_prefix_requires_delivery_before_protected_handoff"))
                    alternate.attempt.lifecycle.unavailableReason?.let { alternate.failure.addSuppressed(java.io.IOException(it)) }
                    alternate.attempt.lifecycle.discard(); alternate.attempt.replay.invalidate(); pendingEncoded = null
                    if (stage != null) abandonStage(stage) else { lease.beginRetirement(token); lease.ownerRetired(token) }
                    throw alternate.failure
                }
            }
        } else null
        if (alternate != null && alternateRenderer == null) { alternate.attempt.lifecycle.discard(); pendingEncoded = null; lease.beginRetirement(token); lease.ownerRetired(token); throw alternate.failure }
        var stageTransferred = false
        try {
        val configuredFence = bindingFence
        val selectedFormat = next.formats.singleOrNull()
        val candidate = if (next.configuredPcm) configured?.pcmCandidate() else if (next.digital && digital == null && selectedFormat != null) configuredCandidate(selectedFormat) else null
        val admittedSource = next.stream as? AdmittedSampleStream
        val visit = encodedVisits?.selected?.value
        val visitBinding = admittedSource?.visitBinding(next.periodId)
        val protectedConfigured = next.configuredPcm && configuredProtectedPolicy?.target == ConfiguredProtectedTarget.SELECTED_DIGITAL &&
            (next.formats.any(::isProtected) || admittedSource?.platformProtectedItem == true || admittedSource?.requiresPlatformBinding() == true)
        if (stage != null && !stageCurrent(stage)) {
            abandonStage(stage)
            throw IllegalStateException("configured_pcm_stage_expired")
        }
        if (stage == null && candidate != null && (visit == null || visitBinding == null)) {
            lease.beginRetirement(token); lease.ownerRetired(token); return
        }
        var configuredAdmission: ConfiguredOutputAdmission? = null
        val configuredLeg = if (stage != null) stage.leg else if (candidate != null && selectedFormat != null) {
            val admission = ConfiguredOutputAdmission(selectedFormat, next.stream, next.periodId, candidate.policyRevision, candidate.routeGeneration) {
                val ownedPredecessor = active?.let { slot ->
                    val successor = pending
                    slot.binding === next && slot.configuredLeg != null && lease.mayWrite(slot.token) &&
                        successor != null && successor.stream !== next.stream && successor.periodId != next.periodId &&
                        configuredFence != Long.MAX_VALUE && bindingFence == configuredFence + 1
                } == true
                val selectedBinding = bindingFence == configuredFence && visit != null && visitBinding != null &&
                    encodedVisits?.matches(visit.visitId, next.periodId, visit.revision, visitBinding) == true
                (pending === next || active?.binding === next) && (selectedBinding || ownedPredecessor) &&
                    configured?.isCurrent(candidate.policyRevision, candidate.routeGeneration) == true &&
                    (if (protectedConfigured) admittedSource?.configuredProtectedCurrent(next.periodId, next.formats.any(::isProtected)) == true
                    else admittedSource?.configuredClearCurrent(next.periodId) == true ||
                        active?.binding === next && admittedSource?.configuredClearBoundaryCurrent(next.periodId) == true)
            }
            configuredAdmission = admission
            when (val result = if (next.configuredPcm) checkNotNull(configured).admitPcm(admission) else checkNotNull(configured).admit(admission, configuredConfig(selectedFormat))) {
                is ConfiguredOutputDecision.Prepared -> result.leg
                ConfiguredOutputDecision.Pending -> { lease.beginRetirement(token); lease.ownerRetired(token); return }
                ConfiguredOutputDecision.Pcm -> { lease.beginRetirement(token); lease.ownerRetired(token); if (next.configuredPcm) throw IllegalStateException("Selected PCM endpoint unavailable"); pending = next.copy(digital = false); tryActivate(); return }
                is ConfiguredOutputDecision.Unavailable -> { lease.beginRetirement(token); lease.ownerRetired(token); throw IllegalStateException("Configured digital admission unavailable: ${result.reasonCode}") }
            }
        } else null
        if ((next.configuredPcm || next.digital && digital == null) && configuredLeg == null) {
            lease.beginRetirement(token); lease.ownerRetired(token); throw IllegalStateException("Configured digital candidate expired")
        }
        val configuredTicket = try { if (stage != null) stage.ticket else configuredLeg?.let { encodedRetirement?.register("CONFIGURED_DIGITAL_LEG") } }
        catch (failure: Throwable) {
            try { configuredLeg?.close() } catch (cleanup: Throwable) { failure.addSuppressed(cleanup) }
            lease.beginRetirement(token); lease.ownerRetired(token)
            throw failure
        }
        val configuredBinding = if (stage == null && configuredLeg != null && !configuredLeg.carriesEncoded && candidate != null) {
            val actualVisit: Any = visitBinding ?: next.periodId
            PcmEndpointBinding(checkNotNull(playerIdentity), actualVisit, next.stream, next.periodId,
                configuredFence, configuredFence, candidate.policyRevision, token) {
                lease.mayWrite(token) && configuredAdmission?.isCurrent() == true &&
                    (pending === next || active?.let { it.binding === next && it.configuredLeg === configuredLeg } == true)
            }
        } else null
        val configuredPrepared = try { stage?.prepared ?: configuredLeg?.let { checkNotNull(configuredRenderer).prepareSink(it, lease, configuredBinding) } }
        catch (failure: Throwable) {
            configuredTicket?.unknown("configured digital construction disposition unknown")
            try { configuredLeg?.close() } catch (cleanup: Throwable) { failure.addSuppressed(cleanup) }
            // A failed constructor can hide an allocated track. Keep the token unresolved.
            lease.trackOpened(token); lease.beginRetirement(token)
            throw failure
        }
        if (configuredTicket != null && stage == null) configuredLeg?.onRetirementProved { configuredTicket.quiescent() }
        val renderer = try {
            alternateRenderer ?: configuredPrepared?.let {
                if (next.native) checkNotNull(configuredRenderer).createNativeRenderer(it) else checkNotNull(configuredRenderer).createStockRenderer(it)
            } ?: if (next.dsd) checkNotNull(dsd) else if (next.native) checkNotNull(native) else if(next.digital)checkNotNull(digital) else stock
        } catch (failure: Throwable) {
            configuredTicket?.unknown("configured renderer construction disposition unknown")
            try { configuredPrepared?.close() } catch (cleanup: Throwable) { failure.addSuppressed(cleanup) }
            try { configuredLeg?.close() } catch (cleanup: Throwable) { failure.addSuppressed(cleanup) }
            lease.trackOpened(token); lease.beginRetirement(token)
            throw failure
        }
        val actualNative = next.native || alternateRenderer != null
        (next.stream as? AdmittedSampleStream)?.bindVisitPeriod(next.periodId)
        // A configured PCM decoder is a MediaCodec renderer, but its clear-only sink
        // is not authorized to read protected samples. The source gate retains the
        // protected boundary for a later stock-platform binding.
        (next.stream as? AdmittedSampleStream)?.bindPlatformRenderer(!actualNative && !next.digital && !next.dsd && (!next.configuredPcm || protectedConfigured))
        val sink = configuredPrepared?.sink ?: if (actualNative) checkNotNull(nativeSink) else if(next.digital)checkNotNull(digitalSink) else stockSink
        val source = next.stream as? AdmittedSampleStream
        if (configuredLeg?.carriesEncoded == true && source != null) {
            val prefix = ConfiguredClearPrefix(source)
            source.bindConfiguredPrefix(prefix)
            sink.bindConfiguredPrefix(prefix)
        }
        val leg = when { next.dsd -> PlatformDrmSelectedVisitTracker.OutputLeg.DSD
            actualNative -> PlatformDrmSelectedVisitTracker.OutputLeg.NATIVE_PCM
            configuredLeg?.isIec == true -> PlatformDrmSelectedVisitTracker.OutputLeg.IEC
            configuredLeg?.carriesEncoded == true -> PlatformDrmSelectedVisitTracker.OutputLeg.STOCK_ENCODED
            next.digital -> PlatformDrmSelectedVisitTracker.OutputLeg.IEC
            else -> PlatformDrmSelectedVisitTracker.OutputLeg.STOCK_PCM }
        val history = source?.beginOutputHistory(next.periodId, leg)
        // External DSD components need not report writes through our activation.
        if (next.dsd && source != null && history != null) source.markOutputHistoryUnknown(history)
        val tracker = encodedVisits
        val stockVisitBinding = source?.visitBinding(next.periodId)
        val format = next.formats.singleOrNull()
        val platform = renderer as? LayoutMediaCodecAudioRenderer
        val attempt = if (leg == PlatformDrmSelectedVisitTracker.OutputLeg.STOCK_PCM && source != null && history != null &&
            tracker != null && stockVisitBinding != null && format != null && platform != null &&
            source.hasTrustedStockAdmission() && source.hasCertifiedEncodedAuthority() &&
            encodedProvider != null && encodedRoutes != null) {
            val replay = ReplaySampleStream(source)
            val lifecycle = runCatching { EncodedPcmCandidateLifecycle.prepare(checkNotNull(encodedProvider), checkNotNull(encodedRoutes), format, replay, next.periodId, bindingFence) }.getOrNull()
            val admission = lifecycle?.let { runCatching { it.armPlatform(platform) }.getOrNull() }
            if (lifecycle != null && admission != null && admission != LayoutMediaCodecAudioRenderer.EncodedPlatformAdmission.UNAVAILABLE)
                EncodedAttempt(lifecycle, replay, source, stockVisitBinding, format,
                    admission == LayoutMediaCodecAudioRenderer.EncodedPlatformAdmission.NO_SUPPORTED_CODEC)
            else { lifecycle?.discard(); platform.clearPlatformAttempt(); null }
        } else null
        val acceptance = OutputAcceptance(token, attempt?.replay ?: alternate?.attempt?.replay ?: pendingProtectedReplay ?: next.stream as? ReplaySampleStream, source, history)
        var actualPcmBinding: PcmPlaybackBinding? = null
        if (next.dsd) checkNotNull(dsdOutput).bind(token, accepted = { acceptance.onAccepted(token, it) }, hasSuccessor = { pending != null }) else {
            val encodedLiveness: (() -> Boolean)? = if (alternate != null && alternateRenderer != null) {
                val expected = alternate.attempt
                val authority = expected.replay.encodedAuthority
                val receipt = expected.lifecycle.admission.source
                val check: () -> Boolean = {
                    val slot = active
                    val eac3Origin = expected.format.sampleMimeType in setOf("audio/eac3", "audio/eac3-joc")
                    if (eac3Origin) {
                        slot != null && slot.token == token && slot.renderer === alternateRenderer && next.stream === expected.source &&
                            authority.receipt === receipt && receipt.clear && expected.lifecycle.routeIsCurrent() &&
                            actualPcmBinding?.isCurrent() == true &&
                            (slot.binding !== next || encodedVisits?.isBindingLive(expected.binding) == true)
                    } else {
                        slot != null && slot.token == token && slot.renderer === alternateRenderer && slot.binding.stream === next.stream &&
                            slot.binding.periodId == next.periodId && next.stream === expected.source &&
                            encodedVisits?.isBindingLive(expected.binding) == true &&
                            authority.receipt === receipt && receipt.clear && receipt.isCurrent() && authority.ownsStream(expected.replay)
                    }
                }
                check
            } else null
            sink.bind(token, next.stream, next.periodId, acceptance::onAccepted, acceptance::onUncertain, encodedLiveness)
            sink.bindPlayerSuccessor(next, bindingFence)
        }
        if (leg == PlatformDrmSelectedVisitTracker.OutputLeg.STOCK_PCM && source != null && history != null) {
            source.sealStockOutputEnrollment(history)
            if (attempt != null) source.sealEncodedStockOutputEnrollment(history)
        }
        if (!actualNative && !next.digital && !next.dsd) sourceLayouts?.activate(next.periodId, next.stream, token)
        val rendererStream = attempt?.replay ?: alternate?.attempt?.replay ?: pendingProtectedReplay ?: next.stream
        if (rendererStream === pendingProtectedReplay) pendingProtectedReplay = null
        val slot = Slot(renderer, sink, token, actualNative, next.digital, next.dsd, next, acceptance, encodedAttempt = attempt,
            rendererStream = rendererStream, alternateFailure = alternate?.failure, configuredLeg = configuredLeg, configuredTicket = configuredTicket)
        pendingEncoded = null
        if (stage != null) {
            stage.phase = ConfiguredStagePhase.COMMITTING
            if (!stageCurrent(stage) || !lease.commitStaged(token)) { abandonStage(stage); throw IllegalStateException("configured_pcm_stage_expired") }
            stage.activation = slot
        }
        bindStockGuard(slot)
        if (configuredProtectedPolicy != null) sink.setConfigurationObserver { config ->
            if (active === slot && lease.mayWrite(slot.token)) {
                slot.actualSinkFormat = config.format
                signalCheckpoint(false, force = true)
            }
        }
        if (configuredProtectedPolicy != null) sink.setTrackEncodingObserver { track ->
            if (active === slot && lease.mayWrite(slot.token)) {
                slot.pendingTrackConfig = track
                publishTrackReceipt(slot)
            }
        }
        if (!next.dsd && configuredLeg?.carriesEncoded != true && !next.digital) {
            val fence = bindingFence
            val policyRevision = encodedRoutes?.appliedRoute()?.revision ?: 0L
            val actualVisit: Any = visitBinding ?: next.periodId
            val issuedPcmBinding = PcmPlaybackBinding(checkNotNull(playerIdentity), actualVisit, next.stream,
                next.periodId, token, fence, fence, policyRevision,
                nativeOccurrence = { (slot.renderer as? dev.usbdac.media3.NativeDecodedPcmEvidenceSource)?.decodedPcmEvidence()?.occurrence
                    ?: (next.stream as? dev.usbdac.media3.NativeOccurrenceStream)?.nativeOccurrence() },
                onNativeOccurrenceAdmitted = { occurrence -> slot.admittedPcmOccurrence = occurrence },
                systemAndroidAllowed = { configured?.wantsPcm() != true },
                reserveResource = { lease.resourceOpened(token) }, releaseResource = { lease.resourceReleased(token) },
                current = {
                    val sameBinding = slot.binding === next && slot.binding.stream === next.stream &&
                        slot.binding.periodId == next.periodId && bindingFence == fence
                    val predecessor = if (actualNative && fence != Long.MAX_VALUE && bindingFence == fence + 1 &&
                        slot.presentedBinding === next && slot.binding !== next) {
                        val occurrence = slot.admittedPcmOccurrence ?: (next.stream as? dev.usbdac.media3.NativeOccurrenceStream)?.nativeOccurrence()
                        val output = slot.transitionOutput
                        occurrence != null && output != null && retained.any { witness ->
                            witness.binding === next && witness.occurrence == occurrence &&
                                witness.outputIdentity === output.identity && witness.leaseToken == token &&
                                slot.sink.acceptedNativeInterval(occurrence)?.let { interval ->
                                    interval.occurrence == occurrence && interval.outputIdentity === output.identity
                                } == true
                        }
                    } else false
                    active === slot && lease.mayWrite(token) && (sameBinding || predecessor)
                })
            actualPcmBinding = issuedPcmBinding
            if (stage != null) checkNotNull(configuredPrepared).commitActivation(issuedPcmBinding)
            else sink.bindPcmPlayback(issuedPcmBinding)
        }
        active = slot; pending = null
        if (stage != null) {
            stageTransferred = true; stage.phase = ConfiguredStagePhase.ACTIVE_TRANSFERRED; stagedConfigured = null; stage.stageTicket?.releaseRequested(); stage.stageTicket?.quiescent()
            lease.resourceReleased(token)
        }
        try {
            if (configuredLeg?.carriesEncoded == true) { onConfiguredLegChanged(true); onConfiguredEncodedPeriod(visit?.let { ConfiguredEncodedOccurrence(next.periodId.periodUid, it.visitId, it.revision) }) }
            if (alternateRenderer != null || configuredLeg != null) {
                renderer.init(checkNotNull(rendererIndex), checkNotNull(playerIdentity), checkNotNull(rendererClock))
                currentTimeline?.let(renderer::setTimeline)
            }
            renderer.enable(checkNotNull(configuration), next.formats, rendererStream, next.positionUs, next.joining,
                next.mayRenderStart, next.startUs, next.offsetUs, next.periodId)
            // BaseRenderer.enable resets to startUs, independently of positionUs.
            if (next.positionUs != next.startUs) renderer.resetPosition(next.positionUs, true)
            encodedSeekReset?.let { reset ->
                if (slot.binding.stream === reset.stream && slot.binding.periodId == reset.period && reset.fence == bindingFence) {
                    admissionReset = reset
                    finishAdmissionReset(slot)
                }
                encodedSeekReset = null
            }
            messages.forEach { (type, value) -> renderer.handleMessage(type, value) }
            renderer.mediaClock?.setPlaybackParameters(parameters)
            if (currentFinal) renderer.setCurrentStreamFinal()
            if (state == Renderer.STATE_STARTED) { configuredLeg?.component?.setPlayWhenReady(true); renderer.start() }
            lateSuccessor?.let { successor ->
                pending = successor
                lateSuccessor = null
                renderer.setCurrentStreamFinal()
            }
            installFiniteStart(slot)
        } catch (error: Throwable) {
            slot.encodedAttempt?.lifecycle?.discard()
            slot.encodedAttempt = null
            (renderer as? LayoutMediaCodecAudioRenderer)?.clearPlatformAttempt()
            lease.beginRetirement(token)
            if (active === slot && configuredLeg?.carriesEncoded == true) { onConfiguredLegChanged(false); onConfiguredEncodedPeriod(null) }
            active = null; retiring = slot; retirementStartedNs = System.nanoTime()
            try {
                configuredTicket?.releaseRequested()
                configuredLeg?.close()
                if (renderer.state == Renderer.STATE_STARTED) renderer.stop()
                if (renderer.state == Renderer.STATE_ENABLED) renderer.disable()
                renderer.reset()
            } catch (cleanup: Throwable) { error.addSuppressed(cleanup) }
            if (alternate != null) { alternate.failure.addSuppressed(error); throw alternate.failure }
            throw error
        }
        } catch (failure: Throwable) {
            if (stage != null && !stageTransferred) abandonStage(stage)
            throw failure
        }
    }
    override fun isReady(): Boolean = active?.renderer?.isReady ?: false
    private fun startDiagnostic(slot: Slot, event: String, detail: String,
                                sequence: Long = slot.presentedBinding.periodId.windowSequenceNumber) =
        lease.diagnostic(slot.token, "$event:$sequence", "sequence=$sequence $detail")
    private fun installFiniteStart(slot: Slot) {
        val tracker = terminalTracker ?: return
        val intent = tracker.intent.get()
        val fence = bindingFence
        finiteGateIntent = intent
        drainStartGate?.install { parameters ->
            try {
                active === slot && bindingFence == fence && tracker.intent.get() == intent &&
                    mayStartForFiniteCapacity(slot, parameters)
            } catch (_: Exception) { false }
        }
    }
    private fun refreshFiniteAfterNoOp(slot: Slot) {
        val tracker = terminalTracker ?: return
        if (finiteGateIntent == tracker.intent.get() || !slot.native || slot.presentedBinding !== slot.binding) return
        val terminal = terminalFor(slot) ?: return
        if (!tracker.isSettledNoOp(terminal.position.identity, slot.binding.periodId, bindingFence)) return
        finiteDelivered.clear(); finiteOverflow = false
        rememberFiniteDelivery(slot)
        installFiniteStart(slot)
    }
    /** Remember only a fully delivered exact producer interval on this output generation. */
    private fun rememberFiniteDelivery(slot: Slot) {
        if (!slot.native || finiteOverflow || !lease.mayWrite(slot.token)) return
        val proof = (slot.renderer as? dev.usbdac.media3.NativeFiniteStartSource)?.nativeFiniteStartProof() ?: return
        val output = lease.outputSnapshot(slot.token) ?: return
        if (output.liveTracks != 1 || output.sinkConsumedBytes <= 0) return
        val binding = listOf(slot.presentedBinding, slot.binding).firstOrNull { candidate ->
            val terminal = (candidate.stream as? dev.usbdac.media3.NativeTerminalPositionStream)?.nativeTerminalPosition()
            terminal != null && terminal.identity == proof.occurrence && terminal.endpoint == proof.endpoint && terminal.sourceEnded
        } ?: return
        if (finiteDelivered.any { it.proof.occurrence == proof.occurrence && it.leaseToken == slot.token && it.outputRevision == output.revision }) return
        if (finiteDelivered.size >= 8) { finiteDelivered.clear(); finiteOverflow = true; return }
        finiteDelivered.addLast(FiniteDelivered(binding, proof, slot.token, output.revision, output.sinkConsumedBytes))
        startDiagnostic(slot, "finite_delivered", "frames=${proof.deliveredFrames} sinkConsumedBytes=${output.sinkConsumedBytes} playForwarded=${output.started}", binding.periodId.windowSequenceNumber)
    }
    private fun mayStartForFiniteCapacity(slot: Slot, parameters: androidx.media3.exoplayer.LoadControl.Parameters): Boolean {
        if (finiteOverflow || active !== slot || retiring != null || state != Renderer.STATE_ENABLED || !slot.native ||
            parameters.playerId != playerIdentity || parameters.mediaPeriodId.isAd ||
            parameters.mediaPeriodId.nextAdGroupIndex != C.INDEX_UNSET || parameters.playbackSpeed != 1f ||
            this.parameters.speed != 1f || this.parameters.pitch != 1f || !lease.mayWrite(slot.token)) return false
        val evidence = preparation ?: return false
        val first = evidence.preparationSnapshot() ?: return false
        val waiting = first.waiting ?: run {
            startDiagnostic(slot, "capacity_no_waiter:${first.opened.size}", "opened=${first.opened.size} capacity=${first.capacity} revision=${first.revision}", parameters.mediaPeriodId.windowSequenceNumber)
            return false
        }
        val selected = terminalTracker?.isSelected(parameters.mediaPeriodId) == true
        startDiagnostic(slot, "capacity_observed:$selected:${parameters.playWhenReady}:${pending != null}:${finiteDelivered.size}",
            "held=${first.opened.map { it.registrationOrder }} waiting=${waiting.registrationOrder} selected=$selected intent=${parameters.playWhenReady} pending=${pending != null} finiteProofs=${finiteDelivered.size}", parameters.mediaPeriodId.windowSequenceNumber)
        if (!parameters.playWhenReady || !selected) return false
        if (first.capacity != 2 || first.opened.size != 2 ||
            first.opened.any { it.registrationOrder <= 0 } || waiting.registrationOrder <= 0 ||
            first.opened[0].registrationOrder >= first.opened[1].registrationOrder ||
            first.opened[1].registrationOrder >= waiting.registrationOrder) return false
        val owners = first.opened + waiting
        if (owners.map { it.occurrence.occurrenceToken }.toSet().size != 3 ||
            owners.map { it.occurrence.periodId }.toSet().size != 3 ||
            owners.any { it.occurrence.periodId.isAd || it.occurrence.periodId.nextAdGroupIndex != C.INDEX_UNSET }) return false
        val held = first.opened.first()
        if (held.outerPeriodId != parameters.mediaPeriodId) return false
        val output = lease.outputSnapshot(slot.token) ?: return false
        val candidate = finiteDelivered.singleOrNull { value ->
            value.binding.periodId == parameters.mediaPeriodId && value.leaseToken == slot.token &&
                value.outputRevision == output.revision &&
                value.proof.occurrence.observerToken == held.occurrence.observerToken &&
                value.proof.occurrence.occurrenceToken == held.occurrence.occurrenceToken &&
                value.proof.occurrence.queueOccurrenceToken == held.occurrence.queueOccurrenceToken &&
                value.proof.occurrence.periodId == held.occurrence.periodId
        } ?: return false
        val index = parameters.timeline.getIndexOfPeriod(parameters.mediaPeriodId.periodUid)
        if (index == C.INDEX_UNSET) return false
        val period = parameters.timeline.getPeriod(index, Timeline.Period(), true)
        val window = parameters.timeline.getWindow(period.windowIndex, Timeline.Window())
        if (window.isPlaceholder || period.isPlaceholder || window.isDynamic || window.isLive || period.durationUs == C.TIME_UNSET ||
            window.durationUs == C.TIME_UNSET || period.positionInWindowUs != 0L || window.durationUs != period.durationUs ||
            window.firstPeriodIndex != index || window.lastPeriodIndex != index || parameters.playbackPositionUs < 0 ||
            parameters.playbackPositionUs >= period.durationUs) return false
        val proof = candidate.proof
        if (proof.endpoint.identity != proof.occurrence || proof.endpoint.authority != dev.usbdac.media3.NativeEndpointAuthority.EXACT_SOURCE_LENGTH ||
            proof.endpoint.positionUs() != period.durationUs ||
            proof.deliveredFrames != proof.endpoint.frame - proof.deliveredStartFrame ||
            proof.rendererOffsetUs != candidate.binding.offsetUs) return false
        val terminal = (candidate.binding.stream as? dev.usbdac.media3.NativeTerminalPositionStream)?.nativeTerminalPosition() ?: return false
        if (!terminal.sourceEnded || terminal.identity != proof.occurrence || terminal.endpoint != proof.endpoint) return false
        val retirement = candidate.binding.stream as? dev.usbdac.media3.NativeBackendRetirementStream ?: return false
        if (retirement.backendRetired(proof.occurrence) || retirement.backendRetirementPending(proof.occurrence)) return false
        if (output.revision != candidate.outputRevision || output.liveTracks != 1 || output.sinkConsumedBytes < candidate.sinkConsumedBytes ||
            candidate.sinkConsumedBytes <= 0) return false
        val nativeBefore = if (output.nativeIdentity != null) slot.sink.nativeDrainOutput() else null
        val transformedBefore = if (output.nativeIdentity != null && nativeBefore == null)
            slot.sink.playerTransformedNativeTerminal(proof.occurrence) else null
        if (output.nativeIdentity != null) {
            if (nativeBefore != null) {
                if (nativeBefore.identity !== output.nativeIdentity || nativeBefore.sampleRate != proof.endpoint.sampleRate ||
                    nativeBefore.playedFrames < 0 || nativeBefore.playedFrames >= nativeBefore.acceptedFrames || nativeBefore.latencyFrames <= 0) return false
            } else {
                val transformed = transformedBefore ?: return false
                if (transformed.outputIdentity !== output.nativeIdentity || transformed.sourceFrames != proof.endpoint.frame ||
                    transformed.sourceStartFrame != proof.deliveredStartFrame || transformed.sourceEndFrame != proof.endpoint.frame ||
                    transformed.sourceRate != proof.endpoint.sampleRate || transformed.rendererOffsetUs != proof.rendererOffsetUs ||
                    transformed.wireRate <= 0 || transformed.playedWireFrames < 0 ||
                    transformed.playedWireFrames >= transformed.acceptedWireFrames) return false
            }
        }
        // A track already started must still hold pending audio; otherwise this
        // exception could restart an interval that has already presented.
        if (output.started && !slot.sink.hasPendingData()) return false
        val again = evidence.preparationSnapshot() ?: return false
        val finalOutput = lease.outputSnapshot(slot.token) ?: return false
        val finalNative = if (output.nativeIdentity != null && nativeBefore != null) slot.sink.nativeDrainOutput() else null
        val finalTransformed = if (transformedBefore != null) slot.sink.playerTransformedNativeTerminal(proof.occurrence) else null
        val finalTerminal = (candidate.binding.stream as? dev.usbdac.media3.NativeTerminalPositionStream)?.nativeTerminalPosition() ?: return false
        val accepted = again.scope === first.scope && again.revision == first.revision && again.opened == first.opened &&
            again.waiting == first.waiting && finalOutput == output && finalTerminal == terminal &&
            (output.nativeIdentity == null || (finalNative != null && finalNative.identity === output.nativeIdentity &&
                nativeBefore != null && finalNative.sampleRate == nativeBefore.sampleRate &&
                finalNative.numericKind == nativeBefore.numericKind && finalNative.acceptedFrames == nativeBefore.acceptedFrames &&
                finalNative.playedFrames < finalNative.acceptedFrames && finalNative.latencyFrames > 0) ||
                (transformedBefore != null && finalTransformed != null && finalTransformed.outputIdentity === output.nativeIdentity &&
                    finalTransformed.occurrence == transformedBefore.occurrence && finalTransformed.sourceFrames == transformedBefore.sourceFrames &&
                    finalTransformed.wireFrames == transformedBefore.wireFrames && finalTransformed.wireRate == transformedBefore.wireRate &&
                    finalTransformed.outputEpoch == transformedBefore.outputEpoch && finalTransformed.acceptedWireFrames == transformedBefore.acceptedWireFrames &&
                    finalTransformed.playedWireFrames < finalTransformed.acceptedWireFrames)) &&
            !retirement.backendRetired(proof.occurrence) && !retirement.backendRetirementPending(proof.occurrence) && lease.mayWrite(slot.token)
        if (accepted) startDiagnostic(slot, "finite_capacity_start", "held=${first.opened.map { it.registrationOrder }} waiting=${waiting.registrationOrder} frames=${proof.deliveredFrames} outputRevision=${output.revision}", parameters.mediaPeriodId.windowSequenceNumber)
        return accepted
    }
    private fun mayStartToDrain(slot: Slot, parameters: androidx.media3.exoplayer.LoadControl.Parameters): Boolean {
        if (active !== slot || state != Renderer.STATE_ENABLED || !slot.native || pending != null ||
            slot.presentedBinding === slot.binding || parameters.playerId != playerIdentity ||
            parameters.mediaPeriodId != slot.presentedBinding.periodId || parameters.mediaPeriodId.isAd || parameters.mediaPeriodId.nextAdGroupIndex != C.INDEX_UNSET ||
            slot.binding.periodId.isAd || slot.binding.periodId.nextAdGroupIndex != C.INDEX_UNSET ||
            parameters.playbackSpeed != 1f || this.parameters.speed != 1f || !lease.mayWrite(slot.token)) return false
        val timeline = parameters.timeline
        val index = timeline.getIndexOfPeriod(parameters.mediaPeriodId.periodUid)
        if (index == C.INDEX_UNSET) return false
        val period = timeline.getPeriod(index, Timeline.Period(), true)
        val window = timeline.getWindow(period.windowIndex, Timeline.Window())
        if (window.isPlaceholder || period.isPlaceholder || window.isDynamic || window.isLive || period.durationUs == C.TIME_UNSET || window.durationUs == C.TIME_UNSET ||
            window.firstPeriodIndex != index || window.lastPeriodIndex != index || period.positionInWindowUs != 0L || window.durationUs != period.durationUs) return false
        val handoff = (slot.renderer as? dev.usbdac.media3.NativeDrainHandoffSource)?.nativeDrainHandoff() ?: return false
        val predecessor = (slot.presentedBinding.stream as? dev.usbdac.media3.NativeTerminalPositionStream)?.nativeTerminalPosition() ?: return false
        val successor = (slot.binding.stream as? dev.usbdac.media3.NativeTerminalPositionStream)?.nativeTerminalPosition() ?: return false
        val endpoint = predecessor.endpoint ?: return false
        if (predecessor.identity != handoff.predecessor || successor.identity != handoff.successor || !predecessor.sourceEnded ||
            endpoint.identity != predecessor.identity || endpoint.positionUs() != period.durationUs) return false
        val original = slot.transitionOutput ?: return false
        val now = slot.sink.nativeDrainOutput() ?: return false
        return original.identity === now.identity && original.numericKind == dev.usbdac.media3.NativePcmNumericKind.SIGNED_MSB_INT32 &&
            now.numericKind == original.numericKind && now.sampleRate == handoff.sampleRate && now.latencyFrames > 0 && now.acceptedFrames >= original.acceptedFrames
    }
    private fun mayStartForSaturation(slot: Slot, parameters: androidx.media3.exoplayer.LoadControl.Parameters): Boolean {
        if (retainedOverflow || active !== slot || state != Renderer.STATE_ENABLED || !slot.native || pending != null || currentFinal ||
            parameters.playerId != playerIdentity || parameters.mediaPeriodId.isAd || parameters.mediaPeriodId.nextAdGroupIndex != C.INDEX_UNSET ||
            parameters.playbackSpeed != 1f || this.parameters.speed != 1f || this.parameters.pitch != 1f || !lease.mayWrite(slot.token)) return false
        val evidence = preparation ?: return false
        val first = evidence.preparationSnapshot() ?: return false
        val waiting = first.waiting ?: return false
        val waitingId = waiting.outerPeriodId ?: return false
        val openedIds = first.opened.map { it.outerPeriodId ?: return false }
        if (first.capacity != 2 || first.opened.size != first.capacity ||
            openedIds.any { it.isAd || it.nextAdGroupIndex != C.INDEX_UNSET } ||
            waitingId.isAd || waitingId.nextAdGroupIndex != C.INDEX_UNSET ||
            (first.opened.map { it.occurrence.occurrenceToken } + waiting.occurrence.occurrenceToken).toSet().size != 3 ||
            (openedIds + waitingId).toSet().size != 3) return false
        val held = first.opened.singleOrNull { it.outerPeriodId == parameters.mediaPeriodId } ?: return false
        val presented = retained.singleOrNull { it.binding.periodId == parameters.mediaPeriodId &&
            it.occurrence.observerToken == held.occurrence.observerToken && it.occurrence.periodId == held.occurrence.periodId &&
            it.occurrence.occurrenceToken == held.occurrence.occurrenceToken && it.occurrence.queueOccurrenceToken == held.occurrence.queueOccurrenceToken } ?: return false
        if (presented.leaseToken != slot.token) return false
        val index = parameters.timeline.getIndexOfPeriod(parameters.mediaPeriodId.periodUid)
        if (index == C.INDEX_UNSET) return false
        val period = parameters.timeline.getPeriod(index, Timeline.Period(), true)
        val window = parameters.timeline.getWindow(period.windowIndex, Timeline.Window())
        if (window.isPlaceholder || period.isPlaceholder || window.isDynamic || window.isLive || period.durationUs == C.TIME_UNSET ||
            window.durationUs == C.TIME_UNSET || period.positionInWindowUs != 0L || window.durationUs != period.durationUs ||
            window.firstPeriodIndex != index || window.lastPeriodIndex != index) return false
        val source = (presented.binding.stream as? dev.usbdac.media3.NativeTerminalPositionStream)?.nativeTerminalPosition() ?: return false
        val endpoint = source.endpoint ?: return false
        if (source.identity != presented.occurrence || !source.sourceEnded || endpoint.identity != source.identity || endpoint.positionUs() != period.durationUs) return false
        val interval = slot.sink.acceptedNativeInterval(presented.occurrence) ?: return false
        val output = slot.sink.nativeDrainOutput() ?: return false
        if (interval.outputIdentity !== presented.outputIdentity || output.identity !== presented.outputIdentity ||
            interval.sourceTotal != endpoint.frame || Math.subtractExact(interval.outputEnd, interval.outputStart) != interval.sourceTotal ||
            interval.rendererOffsetUs != presented.binding.offsetUs || interval.sampleRate != output.sampleRate ||
            interval.numericKind != output.numericKind || interval.acceptedThrough != output.acceptedFrames ||
            output.playedFrames >= interval.outputEnd || output.playedFrames < 0 || output.latencyFrames <= 0) return false
        val again = evidence.preparationSnapshot() ?: return false
        val finalOutput = slot.sink.nativeDrainOutput() ?: return false
        val finalSource = (presented.binding.stream as? dev.usbdac.media3.NativeTerminalPositionStream)?.nativeTerminalPosition() ?: return false
        val finalInterval = slot.sink.acceptedNativeInterval(presented.occurrence) ?: return false
        return again.scope === first.scope && again.revision == first.revision && lease.mayWrite(slot.token) &&
            finalSource == source && finalInterval == interval && finalOutput.identity === output.identity && finalOutput.playedFrames < interval.outputEnd &&
            finalOutput.acceptedFrames == output.acceptedFrames && finalOutput.latencyFrames > 0
    }
    private fun terminalFor(slot: Slot): dev.usbdac.media3.NativeTerminalClockPosition? {
        if (!slot.native) return null
        val value = (slot.renderer as? dev.usbdac.media3.NativeTerminalClockSource)?.nativeTerminalPosition() ?: return null
        val bound = (slot.binding.stream as? dev.usbdac.media3.NativeTerminalPositionStream)?.nativeTerminalPosition() ?: return null
        return value.takeIf { it.rendererOffsetUs == slot.binding.offsetUs && bound.identity == it.position.identity && bound == it.position.copy(presentationEnded = false) }
    }
    private fun bindTerminal(slot: Slot, value: dev.usbdac.media3.NativeTerminalClockPosition) {
        val expectedBinding = slot.binding
        val expectedRevision = bindingFence
        terminalTracker?.bind(value.position.identity, expectedBinding.periodId, expectedRevision) {
            active === slot && slot.binding === expectedBinding && bindingFence == expectedRevision &&
                (expectedBinding.stream as? dev.usbdac.media3.NativeTerminalPositionStream)?.nativeTerminalPosition()?.identity == value.position.identity
        }
    }
    override fun isEnded(): Boolean {
        val slot = active ?: return false
        val ended = pending == null && currentFinal && slot.renderer.isEnded
        if (ended && slot.native) {
            val value = terminalFor(slot)
            if (value != null) bindTerminal(slot, value)
            val eligible = value?.let { terminalTracker?.eligibleFence(it.position.identity, slot.binding.periodId, bindingFence, it.position.seek) } ?: -1
            if (value != null && value.position.presentationEnded && value.position.sourceEnded && value.position.endpoint != null && eligible >= 0 &&
                (!requireSeekAck || (value.position.seek?.identity == value.position.identity && value.position.identity != lastEndedIdentity))) {
                if (terminalTracker?.publish(dev.usbdac.media3.NativePresentedTerminal(value.position, slot.binding.periodId,
                    value.rendererOffsetUs, bindingFence, eligible)) == true) lastEndedIdentity = value.position.identity
            }
        }
        return ended
    }
    override fun stop() { check(state == Renderer.STATE_STARTED); active?.configuredLeg?.component?.setPlayWhenReady(false); active?.renderer?.stop(); state = Renderer.STATE_ENABLED }
    override fun disable() {
        rolloverController?.cancelPlayerRollover(finalize = false)
        cancelEncodedAttempt()
        encodedSeekReset = null
        admissionReset = null
        lateBoundary?.first?.binding?.stream?.let { (it as? AdmittedSampleStream)?.cancelLatePlatformHandoff() }
        lateClaim?.first?.cancelLatePlatformHandoff()
        lateBoundary = null; lateClaim = null; lateSuccessor = null
        sourceLayouts?.clear()
        if (reportedNativeLayout != null) { reportedNativeLayout = null; onNativeLayout?.invoke(null) }
        drainStartGate?.clear()
        retained.clear(); retainedOverflow = false; finiteDelivered.clear(); finiteOverflow = false
        terminalTracker?.unbind(); bindingFence++
        check(state == Renderer.STATE_ENABLED)
        signalCheckpoint(true)
        if (active != null) beginRetirement()
        pending = null; state = Renderer.STATE_DISABLED; currentFinal = false
    }
    override fun reset() { check(state == Renderer.STATE_DISABLED); if (retiring == null) { stock.reset(); native?.reset(); digital?.reset(); dsd?.reset() } }
    override fun release() {
        rolloverController?.cancelPlayerRollover(finalize = true)
        cancelEncodedAttempt(); clearDsdEvidence(); clearDsdConversion(); drainStartGate?.clear()
        retained.clear(); retainedOverflow = false; finiteDelivered.clear(); finiteOverflow = false; terminalTracker?.unbind(); bindingFence++
        var first: Throwable? = null
        fun close(action: () -> Unit) { try { action() } catch (failure: Throwable) {
            if (first == null) first = failure else first?.addSuppressed(failure)
        } }
        val dynamic = java.util.Collections.newSetFromMap(java.util.IdentityHashMap<Renderer, Boolean>())
        listOfNotNull(active?.renderer, retiring?.renderer).filterTo(dynamic) { it !== stock && it !== native && it !== digital && it !== dsd }
        dynamic.forEach { renderer -> close { renderer.release() } }
        close { stock.release() }; close { native?.release() }; close { digital?.release() }; close { dsd?.release() }
        listOfNotNull(active, retiring).filter { it.configuredLeg != null }.distinct().forEach { slot ->
            close { slot.configuredTicket?.releaseRequested(); slot.configuredLeg?.close()
                if (slot.configuredLeg?.retirementProved() == true) slot.configuredTicket?.quiescent()
                else slot.configuredTicket?.unknown("configured digital output retirement unresolved") }
        }
        close { configured?.close() }
        close { releaseEncodedOwner() }
        first?.let { throw it }
    }
    override fun handleMessage(messageType: Int, message: Any?) {
        if (messageType in persistentMessages) messages[messageType] = message
        if (messageType == Renderer.MSG_SET_AUDIO_ATTRIBUTES || messageType == Renderer.MSG_SET_AUDIO_SESSION_ID ||
            messageType == Renderer.MSG_SET_PREFERRED_AUDIO_DEVICE || messageType == Renderer.MSG_SET_VIRTUAL_DEVICE_ID) configured?.invalidate()
        active?.renderer?.handleMessage(messageType, message)
        if (messageType == Renderer.MSG_SET_AUDIO_ATTRIBUTES || messageType == Renderer.MSG_SET_AUDIO_SESSION_ID ||
            messageType == Renderer.MSG_SET_PREFERRED_AUDIO_DEVICE || messageType == Renderer.MSG_SET_VOLUME) signalCheckpoint(false, force = true)
    }
    override fun getPositionUs(): Long {
        val value = active?.let(::terminalFor)
        val ack = value?.position?.seek
        if (ack != null && ack != appliedAck && ack.identity == value.position.identity) {
            val actual = value.position.endpoint?.takeIf { it.frame == ack.actualFrame }?.positionUs()
            if (actual != null && ack.atEnd && ack.rawTargetUs != actual) clockPositionUs = Math.addExact(actual, value.rendererOffsetUs)
            appliedAck = ack
        }
        val childPosition = active?.renderer?.mediaClock?.positionUs
        if (childPosition != null) clockPositionUs = maxOf(clockPositionUs, childPosition)
        value?.position?.endpoint?.let { clockPositionUs = minOf(clockPositionUs, Math.addExact(it.positionUs(), value.rendererOffsetUs)) }
        return clockPositionUs
    }
    override fun hasSkippedSilenceSinceLastCall(): Boolean = active?.renderer?.mediaClock?.hasSkippedSilenceSinceLastCall() ?: false
    override fun setPlaybackParameters(playbackParameters: PlaybackParameters) {
        parameters = playbackParameters
        active?.renderer?.mediaClock?.setPlaybackParameters(playbackParameters)
        parameters = active?.renderer?.mediaClock?.playbackParameters ?: parameters
    }
    override fun getPlaybackParameters(): PlaybackParameters = active?.renderer?.mediaClock?.playbackParameters ?: parameters
    companion object {
        private const val RETIRE_TIMEOUT_NS = 5_000_000_000L
        private const val CONFIGURED_ADMISSION_TIMEOUT_NS = 5_000_000_000L
        private val persistentMessages = setOf(Renderer.MSG_SET_VOLUME, Renderer.MSG_SET_AUDIO_ATTRIBUTES,
            Renderer.MSG_SET_AUX_EFFECT_INFO, Renderer.MSG_SET_SKIP_SILENCE_ENABLED, Renderer.MSG_SET_AUDIO_SESSION_ID,
            Renderer.MSG_SET_PREFERRED_AUDIO_DEVICE, Renderer.MSG_SET_VIRTUAL_DEVICE_ID,
            Renderer.MSG_SET_AUDIO_OUTPUT_PROVIDER, Renderer.MSG_SET_WAKEUP_LISTENER, Renderer.MSG_SET_PRIORITY)
    }
}
