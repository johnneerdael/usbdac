package dev.usbdac.player

import android.content.Context
import android.media.MediaFormat
import android.media.MediaCrypto
import android.media.MediaCodec
import android.os.Handler
import androidx.annotation.OptIn
import androidx.media3.common.Format
import androidx.media3.common.util.UnstableApi
import androidx.media3.exoplayer.audio.AudioRendererEventListener
import androidx.media3.exoplayer.audio.AudioSink
import androidx.media3.exoplayer.audio.MediaCodecAudioRenderer
import androidx.media3.exoplayer.mediacodec.MediaCodecAdapter
import androidx.media3.exoplayer.mediacodec.MediaCodecSelector
import androidx.media3.exoplayer.mediacodec.MediaCodecInfo
import androidx.media3.exoplayer.DecoderReuseEvaluation
import androidx.media3.exoplayer.FormatHolder
import androidx.media3.exoplayer.ExoPlaybackException
import androidx.media3.exoplayer.drm.DrmSession
import androidx.media3.common.PlaybackException
import java.nio.ByteBuffer

/** Scoped actual codec output facts exist only during the synchronous sink configure. */
@OptIn(UnstableApi::class)
internal class LayoutMediaCodecAudioRenderer(private val appContext: Context, private val selector: MediaCodecSelector, fallback: Boolean,
    handler: Handler, listener: AudioRendererEventListener, private val sink: AudioSink,
    private val layouts: PcmSourceLayoutRegistry, private val widevinePolicy: PlatformWidevinePcmPolicy = PlatformWidevinePcmPolicy(),
    private val visitTracker: PlatformDrmSelectedVisitTracker? = null) : MediaCodecAudioRenderer(appContext, selector, fallback, handler, listener, sink) {
    private val currentPeriod get() = checkNotNull(mediaPeriodId) { "Renderer has no active period" }
    private data class PlatformPlan(val format: Format, val decoderName: String, val source: EncodedSourceReceipt,
        val route: PlaybackRouteSnapshot, val routes: PlaybackRouteProvider)
    private var platformPlan: PlatformPlan? = null
    private var unavailablePlatformFormat: Format? = null
    internal enum class EncodedPlatformAdmission { READY, NO_SUPPORTED_CODEC, UNAVAILABLE }

    override fun supportsFormat(selector: MediaCodecSelector, format: Format): Int {
        val target = sink as? PlatformDrmAudioSink
        target?.beginPlatformCapability(format.drmInitData != null || format.cryptoType != androidx.media3.common.C.CRYPTO_TYPE_NONE)
        return try { super.supportsFormat(selector, format) } finally { target?.endPlatformCapability() }
    }
    override fun getMediaCodecConfiguration(codecInfo: MediaCodecInfo, format: Format, crypto: MediaCrypto?, codecOperatingRate: Float): MediaCodecAdapter.Configuration {
        if (platformPlan != null && onEncodedPlatformAttempt?.invoke() != true) {
            onEncodedPlatformInitialized?.invoke()
            clearPlatformAttempt()
        }
        val target = sink as? PlatformDrmAudioSink
        target?.beginPlatformCapability(crypto != null && (format.drmInitData != null || format.cryptoType != androidx.media3.common.C.CRYPTO_TYPE_NONE))
        return try {
            super.getMediaCodecConfiguration(codecInfo, format, crypto, codecOperatingRate).also {
                drmOutput.onCodecConfiguration(format, currentPeriod, it)
            }
        } finally { target?.endPlatformCapability() }
    }

    /** Call only for an admitted, occurrence-owned clear PCM attempt on the playback thread. */
    fun preparePlatformAttempt(format: Format, admission: EncodedPcmAdmission.Accepted,
        route: PlaybackRouteSnapshot, routes: PlaybackRouteProvider): EncodedPlatformAdmission {
        return preparePlatformProspect(format, admission.source, route, routes,
            admission.routeRevision == route.revision && admission.intentGeneration == route.intentGeneration)
    }
    fun preparePlatformProspect(format: Format, receipt: EncodedSourceReceipt,
        route: PlaybackRouteSnapshot, routes: PlaybackRouteProvider, admissionMatches: Boolean = true): EncodedPlatformAdmission {
        check(platformPlan == null && unavailablePlatformFormat == null)
        if (!receipt.clear || !receipt.isCurrent() || !route.permitsEncodedPcmCandidate || !admissionMatches ||
            !routes.commitIfCurrent(route)) return EncodedPlatformAdmission.UNAVAILABLE
        val chosen = super.getDecoderInfos(selector, format, false)
            .firstOrNull { it.isFormatSupported(appContext, format) }
        if (chosen == null) {
            if (!routes.commitIfCurrent(route) || !receipt.isCurrent()) return EncodedPlatformAdmission.UNAVAILABLE
            unavailablePlatformFormat = format
            return EncodedPlatformAdmission.NO_SUPPORTED_CODEC
        }
        if (!routes.commitIfCurrent(route) || !receipt.isCurrent()) return EncodedPlatformAdmission.UNAVAILABLE
        platformPlan = PlatformPlan(format, chosen.name, receipt, route, routes)
        return EncodedPlatformAdmission.READY
    }
    fun clearPlatformAttempt() { platformPlan = null; unavailablePlatformFormat = null }

    override fun getDecoderInfos(selector: MediaCodecSelector, format: Format, requiresSecureDecoder: Boolean): List<MediaCodecInfo> {
        val infos = super.getDecoderInfos(selector, format, requiresSecureDecoder)
        if (!requiresSecureDecoder && format == unavailablePlatformFormat) return emptyList()
        val plan = platformPlan ?: return infos
        if (requiresSecureDecoder || format != plan.format || !plan.source.isCurrent() ||
            !plan.routes.commitIfCurrent(plan.route)) return emptyList()
        return infos.filter { it.name == plan.decoderName }
    }
    override fun shouldUseBypass(format: Format): Boolean =
        if (platformPlan != null || unavailablePlatformFormat != null) false else super.shouldUseBypass(format)
    private var decoderName: String? = null
    private data class FlacOutput(val index: Int, val buffer: ByteBuffer, val identity: Any,
        val span: RestartDecodedFrameSpan, val timeUs: Long, var sinkTimeUs: Long = timeUs)
    private var flacMapping: FlacRendererMapping? = null
    private var flacInputFormat: Format? = null
    private var flacOutput: FlacOutput? = null
    private var lastFlacOutputIdentity: Any? = null
    private var actualPcmLayout: PlatformProducerLayout? = null
    /** The source owner must install this exact indexed mapping before the first codec input. */
    internal fun installFlacMapping(mapping: FlacRendererMapping): Boolean {
        if (stream !== mapping.source || flacMapping != null || !mapping.isValid()) return false
        flacMapping = mapping
        return true
    }
    internal fun freezeFlacAcceptedFrontier(): FrozenFlacFrontier? {
        val mapping = flacMapping?.takeIf { it.isValid() && stream === it.source } ?: return null
        val output = lastFlacOutputIdentity ?: return null
        val frontier = mapping.freeze() ?: return null
        val time = mapping.sourceFrames.presentationTime(frontier.firstUnacceptedFrame) ?: return null
        return FrozenFlacFrontier(frontier, codecGeneration, output, currentPeriod, mapping.source, mapping.sourceEvidence,
            time, outputStreamOffsetUs)
    }
    internal var lookupDrmAttempt: ((DrmSession) -> PlatformDrmAttemptReceipt?)? = null
    internal var onPlatformFailure: ((PlatformRendererFailureEvidence) -> Boolean)? = null
    internal var onPlatformRendererReset: ((PlatformRendererResetEvidence) -> Unit)? = null
    internal var onPlatformRestartTick: ((PlatformRendererFailureEvidence) -> Unit)? = null
    internal var onEncodedPlatformInitialized: (() -> Unit)? = null
    internal var onEncodedPlatformAttempt: (() -> Boolean)? = null
    /** Bound by the actual router; absence is not proof that a predecessor settled. */
    internal var noPlatformPredecessor: ((PlatformRendererFailureEvidence) -> PlatformPredecessorWitness?)? = null
    internal var isPlatformPredecessorCurrent: ((PlatformPredecessorWitness) -> Boolean)? = null
    private val mutableResetEvidence = kotlinx.coroutines.flow.MutableStateFlow<PlatformRendererResetEvidence?>(null)
    internal val resetEvidence: kotlinx.coroutines.flow.StateFlow<PlatformRendererResetEvidence?> = mutableResetEvidence
    internal fun protectedAcceptance(): PlatformDrmPcmRoutingSink.Acceptance? = (sink as? PlatformDrmAudioSink)?.protectedAcceptance()
    internal fun confirmsNoProtectedDirectOutput(): Boolean = (sink as? PlatformDrmAudioSink)?.confirmsNoProtectedDirectOutput() == true
    internal fun requestPlatformRestartRetirement(marker: Any): Boolean = (sink as? PlatformDrmAudioSink)?.requestPlatformRestartRetirement(marker) == true
    internal fun cancelPlatformRestartRetirement(marker: Any): Boolean = (sink as? PlatformDrmAudioSink)?.cancelPlatformRestartRetirement(marker) == true
    internal fun advancePlatformRestartRetirement(marker: Any, shouldPlay: Boolean): PlatformRestartRetirement =
        (sink as? PlatformDrmAudioSink)?.advancePlatformRestartRetirement(marker, shouldPlay)
            ?: PlatformRestartRetirement.Unavailable("Platform sink unavailable")
    private var codecGeneration = 0L
    private var restartSuppressed = false
    private var frozenPlatformFailure: PlatformRendererFailureEvidence? = null
    private var cancelledPlatformFailure: Throwable? = null
    internal fun cancelPlatformRestart(expected: PlatformRendererFailureEvidence): Boolean {
        if (frozenPlatformFailure !== expected || !restartSuppressed) return false
        cancelledPlatformFailure = expected.original
        frozenPlatformFailure = null
        restartSuppressed = false
        return true
    }
    internal fun configuredDecoderName(): String? = decoderName
    private val drmOutput = PlatformDrmOutput(widevinePolicy)
    internal fun setConfiguredProtectedPolicy(policy: ConfiguredProtectedPcmPolicy) { drmOutput.setConfiguredPolicy(policy) }
    internal fun bindConfiguredRetirement(registry: PlaybackRetirementRegistry) { drmOutput.bindRetirement(registry) }
    override fun onInputFormatChanged(holder: FormatHolder): DecoderReuseEvaluation? {
        val source = stream as? AdmittedSampleStream
        drmOutput.onInput(holder, currentPeriod, source?.platformProtectedItem == true, source?.normalPlatformRestart() == true)
        val incoming = holder.format
        if (flacInputFormat != incoming) { flacMapping?.invalidate(); flacMapping = null; flacOutput = null; lastFlacOutputIdentity = null }
        flacInputFormat = incoming
        if (source != null && incoming != null && flacMapping == null) {
            runCatching { source.createProtectedFlacMapping(incoming, outputStreamOffsetUs, currentPeriod) }
                .getOrNull()?.let(::installFlacMapping)
        }
        return super.onInputFormatChanged(holder)
    }
    override fun onCodecInitialized(name: String, configuration: MediaCodecAdapter.Configuration, initializedTimestampMs: Long, initializationDurationMs: Long) {
        decoderName = name
        codecGeneration = Math.addExact(codecGeneration, 1)
        drmOutput.onCodecInitialized(configuration)
        super.onCodecInitialized(name, configuration, initializedTimestampMs, initializationDurationMs)
        if (platformPlan != null) onEncodedPlatformInitialized?.invoke()
    }
    override fun onCodecReleased(name: String) { layouts.clearDecoder(); decoderName = null; flacMapping?.invalidate(); flacMapping = null; flacInputFormat = null; flacOutput = null; lastFlacOutputIdentity = null; actualPcmLayout = null; drmOutput.onCodecReleased(); super.onCodecReleased(name) }
    override fun onQueueInputBuffer(buffer: androidx.media3.decoder.DecoderInputBuffer) {
        if (flacMapping == null) {
            val source = stream as? AdmittedSampleStream
            val format = flacInputFormat
            if (source != null && format != null) runCatching {
                source.createProtectedFlacMapping(format, outputStreamOffsetUs, currentPeriod)
            }.getOrNull()?.let(::installFlacMapping)
        }
        super.onQueueInputBuffer(buffer)
        flacMapping?.let {
            val codecConfig = getCodecBufferFlags(buffer) and MediaCodec.BUFFER_FLAG_CODEC_CONFIG != 0
            if (it.isFrozen() || stream !== it.source || buffer.hasSupplementalData() || buffer.waitingForKeys ||
                (!buffer.isEndOfStream && !codecConfig && !it.sourceFrames.queuedInput(buffer.timeUs))) it.invalidate()
        }
    }
    override fun onReset() {
        var success = false
        try { super.onReset(); success = true }
        finally {
            drmOutput.clear(); restartSuppressed = false; cancelledPlatformFailure = null
            val failure = frozenPlatformFailure; frozenPlatformFailure = null
            val evidence = PlatformRendererResetEvidence(this, codecGeneration, failure, success)
            mutableResetEvidence.value = evidence
            onPlatformRendererReset?.invoke(evidence)
        }
    }
    override fun render(positionUs: Long, elapsedRealtimeUs: Long) {
        if (restartSuppressed) { frozenPlatformFailure?.let { onPlatformRestartTick?.invoke(it) }; return }
        cancelledPlatformFailure?.let { failure ->
            if (failure is ExoPlaybackException) throw failure
            throw createRendererException(failure, null, PlaybackException.ERROR_CODE_DRM_SYSTEM_ERROR)
        }
        try { super.render(positionUs, elapsedRealtimeUs) }
        catch (error: ExoPlaybackException) {
            val source = stream as? AdmittedSampleStream
            val session = drmOutput.currentSession(currentPeriod)
            val attempt = session?.let { lookupDrmAttempt?.invoke(it) }
            val typed = findPlatformFailure(error)
            if (source == null || attempt == null || typed == null ||
                (typed is PlatformFallbackFailure.License && attempt.snapshot().preference != PlatformDrmAttemptReceipt.Preference.APPLIED)) throw error
            val inputFormat = drmOutput.currentInputFormat(currentPeriod) ?: throw error
            val evidence = PlatformRendererFailureEvidence(source, currentPeriod, attempt, typed, error, codecGeneration, inputFormat)
            frozenPlatformFailure = evidence
            if (onPlatformFailure?.invoke(evidence) != true) { frozenPlatformFailure = null; throw error }
            restartSuppressed = true
        }
    }
    /** BaseRenderer.maybeThrowStreamError is final; the router forwards its actual failure here. */
    internal fun acceptPlatformStreamFailure(error: java.io.IOException): Boolean {
        if (restartSuppressed) return true
        if (cancelledPlatformFailure != null) return false
        val source = stream as? AdmittedSampleStream ?: return false
        val session = drmOutput.currentSession(currentPeriod) ?: return false
        val attempt = lookupDrmAttempt?.invoke(session) ?: return false
        val typed = findPlatformFailure(error) ?: return false
        if (typed is PlatformFallbackFailure.License && attempt.snapshot().preference != PlatformDrmAttemptReceipt.Preference.APPLIED) return false
        val inputFormat = drmOutput.currentInputFormat(currentPeriod) ?: return false
        val evidence = PlatformRendererFailureEvidence(source, currentPeriod, attempt, typed, error, codecGeneration, inputFormat)
        frozenPlatformFailure = evidence
        if (onPlatformFailure?.invoke(evidence) != true) { frozenPlatformFailure = null; return false }
        restartSuppressed = true
        return true
    }
    private fun findPlatformFailure(error: Throwable): PlatformFallbackFailure? {
        val seen = java.util.IdentityHashMap<Throwable, Boolean>()
        var current: Throwable? = error
        while (current != null && seen.size < 32 && seen.put(current, true) == null) {
            when (current) {
                is MediaCodec.CryptoException -> return PlatformFallbackFailure.Crypto(current)
                is DrmSession.DrmSessionException -> return PlatformFallbackFailure.License(current)
            }
            current = current.cause
        }
        return null
    }
    override fun onOutputFormatChanged(format: Format, mediaFormat: MediaFormat?) {
        drmOutput.onOutputFormat(format, currentPeriod)
        val layout = mediaFormat?.let { actual ->
            runCatching {
                val channels = actual.getInteger(MediaFormat.KEY_CHANNEL_COUNT)
                val rate = actual.getInteger(MediaFormat.KEY_SAMPLE_RATE)
                val mask = actual.getInteger(MediaFormat.KEY_CHANNEL_MASK)
                if (!actual.containsKey(MediaFormat.KEY_PCM_ENCODING)) return@runCatching null
                val encoding = actual.getInteger(MediaFormat.KEY_PCM_ENCODING)
                val decoded = dev.usbdac.media3.PcmLayouts.fromAndroidMask(mask, dev.usbdac.media3.PcmLayoutEvidence.DECODER_CHANNEL_LAYOUT)
                    ?: return@runCatching null
                val positions = decoded.orderedChannels.map { it.position }
                if (positions.size != channels) return@runCatching null
                PlatformProducerLayout(rate, channels, encoding, positions)
            }.getOrNull()
        }
        actualPcmLayout = layout
        flacMapping?.let { mapping ->
            val bytes = when (layout?.pcmEncoding) {
                androidx.media3.common.C.ENCODING_PCM_16BIT -> 2
                androidx.media3.common.C.ENCODING_PCM_24BIT -> 3
                androidx.media3.common.C.ENCODING_PCM_32BIT, androidx.media3.common.C.ENCODING_PCM_FLOAT -> 4
                else -> null
            }
            if (layout == null || bytes == null || !mapping.bindOutput(layout.sampleRate, layout.channelCount, bytes)) mapping.invalidate()
        }
        (sink as? PlatformDrmAudioSink)?.stagePlatformOutput(drmOutput.isProtectedOutput(), layout)
        layouts.stageDecoder(currentPeriod, if (codec != null) decoderName else null, format, mediaFormat)
        try { super.onOutputFormatChanged(format, mediaFormat) } finally { layouts.clearDecoder() }
    }
    override fun processOutputBuffer(positionUs: Long, elapsedRealtimeUs: Long, codec: MediaCodecAdapter?, buffer: ByteBuffer?,
        bufferIndex: Int, bufferFlags: Int, sampleCount: Int, bufferPresentationTimeUs: Long,
        isDecodeOnlyBuffer: Boolean, isLastBuffer: Boolean, format: Format): Boolean {
        val period = currentPeriod
        val target = sink as? PlatformDrmAudioSink
        val selected = visitTracker?.selected?.value
        val binding = (stream as? AdmittedSampleStream)?.visitBinding(period)
        val matched = selected?.takeIf { binding != null && visitTracker?.matches(it.visitId, period, it.revision, binding) == true }
        val producer = actualPcmLayout
        val selectedSource = stream as? AdmittedSampleStream
        val permitted = drmOutput.permitsConfiguredPcm(format, period, codec, buffer, producer, matched != null, isDecodeOnlyBuffer)
        val sourceFence = if (permitted) selectedSource?.protectedReadFence(period) else null
        val readAuthority = if (permitted && sourceFence != null && binding != null && matched != null)
            drmOutput.readAuthority(format, period, codec, buffer, producer, matched, binding, sourceFence,
                { stream === selectedSource && visitTracker?.matches(matched.visitId, period, matched.revision, binding) == true },
                { actualPcmLayout === producer }) else null
        target?.bindPlatformReadAuthority(readAuthority)
        val trust = drmOutput.reportTrust(format, period).let {
            if (drmOutput.requiresReadAuthority() && readAuthority == null && it == PlatformDrmTrust.CLEAR_PCM) PlatformDrmTrust.UNKNOWN else it
        }
        val report = if (binding != null && drmOutput.hasDrmEvidence()) PlatformDrmReportContext(matched, binding, format.sampleMimeType, drmOutput.scheme(), decoderName, trust) else null
        target?.beginPlatformBuffer(drmOutput.isProtectedOutput(), permitted && (!drmOutput.requiresReadAuthority() || readAuthority != null), report)
        val mapping = flacMapping?.takeIf { it.isValid() && !it.isFrozen() && stream === it.source }
        if ((stream as? AdmittedSampleStream)?.requiresFlacDiscard() == true && mapping?.discardGate == null) {
            target?.endPlatformBuffer()
            throw IllegalStateException("source_continuation_unavailable")
        }
        var mapped = flacOutput
        if (mapping != null && buffer != null && (!isDecodeOnlyBuffer || mapping.discardGate != null)) {
            val layout = actualPcmLayout
            val sampleBytes = mapping.bytesPerSample
            val frameBytes = sampleBytes?.let { runCatching { Math.multiplyExact(mapping.channels, it) }.getOrNull() }
            val actualBytes = when (layout?.pcmEncoding) {
                androidx.media3.common.C.ENCODING_PCM_16BIT -> 2
                androidx.media3.common.C.ENCODING_PCM_24BIT -> 3
                androidx.media3.common.C.ENCODING_PCM_32BIT, androidx.media3.common.C.ENCODING_PCM_FLOAT -> 4
                else -> null
            }
            if (layout == null || frameBytes == null || frameBytes <= 0 || layout.sampleRate != mapping.sampleRate ||
                layout.channelCount != mapping.channels || actualBytes != sampleBytes || buffer.remaining() % frameBytes != 0 ||
                (mapped != null && (mapped.index != bufferIndex || mapped.buffer !== buffer || mapped.timeUs != bufferPresentationTimeUs))) {
                mapping.invalidate(); mapped = null
            } else if (mapped == null) {
                val identity = Any()
                val span = mapping.sourceFrames.output(identity, bufferPresentationTimeUs, buffer.remaining() / frameBytes,
                    mapping.channels, checkNotNull(sampleBytes), mapping.configurationIdentity, mapping.trimIdentity)
                    ?.let { if (isDecodeOnlyBuffer) it.copy(decodeOnly = true) else it }
                if (span == null || (mapping.discardGate == null && !mapping.acceptedPcm.begin(identity, span))) mapping.invalidate()
                else { mapped = FlacOutput(bufferIndex, buffer, identity, span, bufferPresentationTimeUs); flacOutput = mapped; lastFlacOutputIdentity = identity }
            }
        } else if (mapping != null && isDecodeOnlyBuffer) mapping.invalidate()
        val beforePosition = buffer?.position()
        val before = target?.protectedAcceptance()
        var completed = false
        return try {
            if (mapping?.discardGate != null) {
                val output = mapped ?: throw IllegalStateException("source_continuation_unavailable")
                val currentBuffer = buffer ?: throw IllegalStateException("source_continuation_unavailable")
                when (mapping.discardGate.accept(currentBuffer, output.identity, output.span)) {
                    RestartPcmDiscardGate.Result.UNAVAILABLE -> throw IllegalStateException("source_continuation_unavailable")
                    RestartPcmDiscardGate.Result.DISCARDED -> {
                        (codec ?: throw IllegalStateException("source_continuation_unavailable")).releaseOutputBuffer(bufferIndex, false)
                        completed = true
                        return true
                    }
                    RestartPcmDiscardGate.Result.READY -> {
                        val first = maxOf(output.span.firstSourceFrame, checkNotNull(mapping.firstUnacceptedFrame))
                        output.sinkTimeUs = mapping.sourceFrames.presentationTime(first)?.floorUs
                            ?: throw IllegalStateException("source_continuation_unavailable")
                    }
                }
            }
            super.processOutputBuffer(positionUs, elapsedRealtimeUs, codec, buffer, bufferIndex, bufferFlags,
                sampleCount, mapped?.sinkTimeUs ?: bufferPresentationTimeUs, isDecodeOnlyBuffer, isLastBuffer, format).also {
                    completed = it
                    if (it && mapping?.discardGate != null && mapped != null && !mapping.discardGate.acknowledgeConsumed(mapped.identity))
                        throw IllegalStateException("source_continuation_unavailable")
                }
        } finally {
            val after = target?.protectedAcceptance()
            if (mapping != null && mapping.discardGate == null && mapped != null && buffer != null && beforePosition != null && mapping.isValid()) {
                val consumed = buffer.position() - beforePosition
                val beforeFrames = before?.acceptedFrames ?: 0L
                val delta = if (before == null && after == null && consumed == 0) 0L
                    else if (after?.certain == true && (before == null || before.certain && before.sourceStartUs == after.sourceStartUs))
                        after.acceptedFrames - beforeFrames else -1L
                val frameBytes = mapping.channels * checkNotNull(mapping.bytesPerSample)
                if (delta < 0 || delta > Int.MAX_VALUE || consumed < 0 || delta * frameBytes != consumed.toLong() ||
                    !mapping.acceptedPcm.accepted(mapped.identity, delta.toInt())) mapping.invalidate()
            }
            if (completed) flacOutput = null
            target?.endPlatformBuffer()
        }
    }
}
