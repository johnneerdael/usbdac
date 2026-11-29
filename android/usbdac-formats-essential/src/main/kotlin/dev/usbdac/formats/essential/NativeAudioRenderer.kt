/*
 * GPL-3.0-only. Lifecycle concepts adapted from AndroidX Media3 DecoderAudioRenderer 1.11.1,
 * Copyright 2016 The Android Open Source Project, licensed under Apache-2.0.
 */
package dev.usbdac.formats.essential

import android.media.AudioDeviceInfo
import androidx.annotation.OptIn
import androidx.media3.common.AudioAttributes
import androidx.media3.common.AuxEffectInfo
import androidx.media3.common.C
import androidx.media3.common.Format
import androidx.media3.common.PlaybackException
import androidx.media3.common.PlaybackParameters
import androidx.media3.exoplayer.MediaClock
import androidx.media3.common.util.UnstableApi
import androidx.media3.decoder.DecoderInputBuffer
import androidx.media3.exoplayer.BaseRenderer
import androidx.media3.exoplayer.ExoPlaybackException
import androidx.media3.exoplayer.RendererCapabilities
import androidx.media3.exoplayer.audio.AudioOutputProvider
import androidx.media3.exoplayer.audio.AudioSink
import java.io.IOException
import java.math.BigInteger
import java.nio.ByteBuffer
import java.util.ArrayDeque

/** Own the PCM bytes in the byte order required by the stock and direct sinks. */
internal fun copyNativePcm(data: ByteBuffer): ByteBuffer =
    ByteBuffer.allocateDirect(data.remaining()).order(java.nio.ByteOrder.LITTLE_ENDIAN).put(data.duplicate()).apply { flip() }

/** Private native-packet renderer; ExoPlayer sees only the enclosing audio router's clock. */
@OptIn(UnstableApi::class)
internal class NativeAudioRenderer(private val sink: AudioSink, private val onDecodedOutput: (String, String, Int) -> Unit,
    private val observation: dev.usbdac.media3.NativePcmObservationChannel?, private val backendAvailable: () -> Boolean, private val decoderFactory: ((ByteArray) -> DecoderBackend)? = null,
    private val retirementRegistry: dev.usbdac.player.PlaybackRetirementRegistry? = null) : BaseRenderer(C.TRACK_TYPE_AUDIO), MediaClock, dev.usbdac.media3.NativeTerminalClockSource, dev.usbdac.media3.NativeDrainHandoffSource, dev.usbdac.media3.NativeFiniteStartSource, dev.usbdac.media3.NativePcmLayoutSource, dev.usbdac.media3.NativeOriginalPrecisionSource, dev.usbdac.media3.NativeDecodedPcmEvidenceSource, dev.usbdac.media3.NativeCodecEvidenceSource, dev.usbdac.media3.DsdConvertedPcmEvidenceSource {
    private data class Source(val format: Format, val descriptor: NativeDescriptor?, val offsetUs: Long,
        val occurrence: dev.usbdac.media3.NativePcmOccurrence?, val backend: NativeBackendDescriptor? = null,
        val backendRetirement: dev.usbdac.media3.NativeBackendRetirementStream? = null,
        val terminalStream: dev.usbdac.media3.NativeTerminalPositionStream? = null,
        val dsdReport: dev.usbdac.media3.DsdReportSource? = null,
        val conversion: dev.usbdac.media3.DsdConversionEvidenceSource? = null,
        val dynamicConfirmed: Boolean = false,
        val backendOwnerOccurrence: dev.usbdac.media3.NativePcmOccurrence? = occurrence) {
        var verifiedStartFrame: Long? = null
        var verifiedNextFrame = 0L
        var verifiedContiguous = true
        val rate get() = backend?.sampleRate ?: checkNotNull(descriptor).sampleRate
        val channels get() = backend?.channels ?: checkNotNull(descriptor).channels
    }
    private data class PendingBlock(val key: dev.usbdac.media3.NativePcmBlockKey, val data: ByteBuffer, val ptsUs: Long,
        var reserved: Boolean = false, var normalized: dev.usbdac.media3.NativePcmObservationChannel.Lease? = null,
        var direct: ByteBuffer? = null)
    private data class DsdOutput(val evidence: dev.usbdac.media3.DsdConversionSpanEvidence,
        val source: dev.usbdac.media3.DsdConversionEvidenceSource, val original: dev.usbdac.media3.OriginalDsdReport,
        val reportSource: dev.usbdac.media3.DsdReportSource, val first: Long, val frames: Int,
        var started: Boolean = false, var tagged: Boolean = false)
    private var dsdOutput: DsdOutput? = null
    @Volatile private var latestDsdSnapshot: dev.usbdac.media3.DsdConvertedPcmSnapshot? = null
    override fun dsdConvertedPcmSnapshot(): dev.usbdac.media3.DsdConvertedPcmSnapshot? = latestDsdSnapshot
    private data class ObserverHold(val worker: NativeDecoderWorker, val output: NativeDecoderWorker.Output,
        val acknowledgements: List<dev.usbdac.media3.NativePcmObservationChannel.Lease>)
    private var source: Source? = null
    private var pendingSource: Source? = null
    private var pendingDynamicSource: Source? = null
    private var worker: NativeDecoderWorker? = null
    private var workerTicket: dev.usbdac.player.PlaybackRetirementTicket? = null
    private var retirementFailure: Throwable? = null
    private val retiring = ArrayDeque<NativeDecoderWorker>()
    private val retiringBackends = ArrayDeque<Pair<dev.usbdac.media3.NativeBackendRetirementStream, dev.usbdac.media3.NativePcmOccurrence>>()
    private var epoch = 0L
    private val input = DecoderInputBuffer(DecoderInputBuffer.BUFFER_REPLACEMENT_MODE_NORMAL)
    private var pendingPacket: ByteArray? = null
    private val decoded = ArrayDeque<DecodedFrame>()
    private var outputLease: NativeDecoderWorker.Output? = null
    private val observationLeases = mutableListOf<dev.usbdac.media3.NativePcmObservationChannel.Lease>()
    private val observerHolds = ArrayDeque<ObserverHold>()
    private val normalizedObserverHolds = ArrayDeque<dev.usbdac.media3.NativePcmObservationChannel.Lease>()
    private var pendingBlock: PendingBlock? = null
    private var blockSequence = 0L
    private var emittedFrames = 0L
    private var eosReported = false
    private var outputBuffer: ByteBuffer? = null
    private var outputOrigin: dev.usbdac.player.Eac3OwnedOrigin.Obligation? = null
    private var outputOriginOffer: dev.usbdac.media3.PlayerPcmOriginOffer? = null
    private var outputOriginTransferredFrames = 0L
    private fun cancelOutputOrigin(reason: dev.usbdac.media3.OriginCancellation) {
        val origin = outputOrigin ?: return
        val offer = outputOriginOffer
        if (offer == null) origin.cancelUntransferred()
        else (sink as? dev.usbdac.media3.PlayerPcmOriginSink)?.cancelOrigin(offer, reason)
            ?: throw NativeFormatException("E-AC-3 origin cancellation capability unavailable")
        outputOrigin = null; outputOriginOffer = null; outputOriginTransferredFrames = 0
    }
    private fun collectOriginTransfers(originSink: dev.usbdac.media3.PlayerPcmOriginSink, output: ByteBuffer,
        offer: dev.usbdac.media3.PlayerPcmOriginOffer) {
        for (transfer in originSink.takeOriginTransfers(output)) {
            val expectedStart = Math.addExact(offer.sourceRange.start, outputOriginTransferredFrames)
            val range = transfer.sourceRange
            val position = Math.addExact(offer.originalPosition, Math.multiplyExact(outputOriginTransferredFrames.toInt(), offer.frameBytes))
            val end = Math.addExact(position, Math.multiplyExact(range.frames.toInt(), offer.frameBytes))
            if (transfer.occurrence != offer.occurrence || range.domain != dev.usbdac.media3.PcmFrameDomain.SOURCE ||
                range.epoch != offer.sourceRange.epoch || range.start != expectedStart || range.endExclusive > offer.sourceRange.endExclusive ||
                !transfer.owned.matchesCopiedFrom(output, position, end)) throw NativeFormatException("E-AC-3 origin transfer mismatch")
            outputOriginTransferredFrames = Math.addExact(outputOriginTransferredFrames, range.frames)
        }
    }
    private var outputInterval: dev.usbdac.media3.NativePcmIntervalBlock? = null
    private var outputPtsUs = 0L
    private var endQueued = false
    // BaseRenderer can hide an EOS buffer as NOTHING_READ until this exact stream is final.
    private var observedEndStream: androidx.media3.exoplayer.source.SampleStream? = null
    private var observedEndSource: Source? = null
    private var decodedEos = false
    private var sinkEnded = false
    private var configured = false
    private var precisionOccurrence: dev.usbdac.media3.NativePcmOccurrence? = null
    private var precisionEvidence: dev.usbdac.media3.PcmNumericDescriptor? = null
    override fun decodedPcmEvidence(): dev.usbdac.media3.PcmNumericDescriptor? {
        val evidence = precisionEvidence ?: return null
        return evidence.takeIf {
            (stream as? dev.usbdac.media3.NativeOccurrenceStream)?.nativeOccurrence()
                ?.copy(descriptorRevision = it.occurrence.descriptorRevision) == it.occurrence
        }
    }
    override fun nativeCodecEvidence(): dev.usbdac.media3.NativeCodecEvidence? {
        val occurrence = precisionOccurrence ?: return null
        if ((stream as? dev.usbdac.media3.NativeOccurrenceStream)?.nativeOccurrence() != occurrence) return null
        val backend = source?.backend ?: return null
        return dev.usbdac.media3.NativeCodecEvidence(occurrence, backend.sourceMime, backend.backendId, backend.engineVersion, null)
    }
    override fun originalPcmPrecision(): dev.usbdac.media3.OriginalPcmPrecisionEvidence? {
        val occurrence = precisionOccurrence ?: return null
        if ((stream as? dev.usbdac.media3.NativeOccurrenceStream)?.nativeOccurrence()
                ?.copy(descriptorRevision = occurrence.descriptorRevision) != occurrence) return null
        val backend = source?.backend ?: return null
        val provenance = backend.originalPrecisionProvenance ?: return null
        val bits = backend.sourcePrecisionBits ?: return null
        return dev.usbdac.media3.OriginalPcmPrecisionEvidence(occurrence, bits, provenance)
    }
    private var reportedDecoder = false
    private var positionUs = 0L
    private var appliedAck: dev.usbdac.media3.NativeSeekPositionAck? = null
    private var trimUntilUs = 0L
    private var cafLedger: CafOutputLedger? = null
    private var awaitingResetFormat = false
    private var awaitingReselectionResetNs = 0L
    private var pendingReselection: Source? = null
    private var pendingAuthorizationNs = 0L
    private var waitingForPredecessorDrain = false

    override fun getName(): String = "usbdac-native-audio"
    override fun supportsFormat(format: Format): Int {
        if (format.sampleMimeType != NativeSampleStream.MIME && format.sampleMimeType != NormalizedPcmSampleStream.MIME) return RendererCapabilities.create(C.FORMAT_UNSUPPORTED_TYPE)
        if (format.drmInitData != null || format.cryptoType != C.CRYPTO_TYPE_NONE) return RendererCapabilities.create(C.FORMAT_UNSUPPORTED_DRM)
        if (format.sampleMimeType == NormalizedPcmSampleStream.MIME) {
            val descriptor = try { NormalizedDescriptorWire.decode(format.initializationData.single()) } catch (_: Exception) { return RendererCapabilities.create(C.FORMAT_UNSUPPORTED_SUBTYPE) }
            if (descriptor.deferredFormat) return RendererCapabilities.create(if (observation == null && backendAvailable()) C.FORMAT_HANDLED else C.FORMAT_UNSUPPORTED_SUBTYPE)
            if (descriptor.pcmLayout != null && observation != null) return RendererCapabilities.create(C.FORMAT_UNSUPPORTED_SUBTYPE)
            val encoding = if (descriptor.numericKind == dev.usbdac.media3.NativePcmNumericKind.IEEE_FLOAT32) C.ENCODING_PCM_FLOAT else C.ENCODING_PCM_32BIT
            val pcm = Format.Builder().setSampleMimeType("audio/raw").setSampleRate(descriptor.sampleRate).setChannelCount(descriptor.channels).setPcmEncoding(encoding)
                .apply { descriptor.pcmLayout?.let { dev.usbdac.media3.PcmLayouts.androidMask(it)?.let(::setChannelMask) } }.build()
            val supported = descriptor.pcmLayout?.let {
                val layout = canonicalLayout(it)
                val precision = sink as? dev.usbdac.media3.SourcePcmPrecisionSink
                precision?.supportsSourcePcmPrecision(pcm, layout, descriptor.numericKind,
                    if (descriptor.numericKind == dev.usbdac.media3.NativePcmNumericKind.SIGNED_MSB_INT32) descriptor.validBits else null)
                    ?: ((sink as? dev.usbdac.media3.PcmLayoutSink)?.supportsPcmLayout(pcm, layout) == true)
            } ?: sink.supportsFormat(pcm)
            return RendererCapabilities.create(if (supported) C.FORMAT_HANDLED else C.FORMAT_UNSUPPORTED_SUBTYPE)
        }
        val descriptor = try { NativeDescriptor.parse(format.initializationData.single()) } catch (_: Exception) {
            return RendererCapabilities.create(C.FORMAT_UNSUPPORTED_SUBTYPE)
        }
        if (descriptor.layout != null && observation != null) return RendererCapabilities.create(C.FORMAT_UNSUPPORTED_SUBTYPE)
        if (!backendAvailable()) return RendererCapabilities.create(C.FORMAT_UNSUPPORTED_SUBTYPE)
        val pcm = Format.Builder().setSampleMimeType("audio/raw").setSampleRate(descriptor.sampleRate)
            .setChannelCount(descriptor.channels).setPcmEncoding(C.ENCODING_PCM_32BIT)
            .apply { descriptor.layout?.let { dev.usbdac.media3.PcmLayouts.androidMask(it)?.let(::setChannelMask) } }.build()
        val supported = descriptor.layout?.let { (sink as? dev.usbdac.media3.PcmLayoutSink)?.supportsPcmLayout(pcm, it) == true } ?: sink.supportsFormat(pcm)
        return RendererCapabilities.create(if (supported) C.FORMAT_HANDLED else C.FORMAT_UNSUPPORTED_SUBTYPE)
    }
    override fun supportsMixedMimeTypeAdaptation(): Int = RendererCapabilities.ADAPTIVE_NOT_SUPPORTED
    override fun getMediaClock(): MediaClock = this
    override fun onEnabled(joining: Boolean, mayRenderStartOfStream: Boolean) {
        sink.setPlayerId(playerId); sink.setClock(clock)
        sink.setListener(object : AudioSink.Listener {
            override fun onPositionDiscontinuity() = Unit
            override fun onUnderrun(bufferSize: Int, bufferSizeMs: Long, elapsedSinceLastFeedMs: Long) = Unit
            override fun onSkipSilenceEnabledChanged(skipSilenceEnabled: Boolean) = Unit
        })
    }
    override fun onPositionReset(positionUs: Long, joining: Boolean, sampleStreamIsResetToKeyFrame: Boolean) {
        waitingForPredecessorDrain = false
        source?.let { it.verifiedStartFrame = null; it.verifiedNextFrame = 0; it.verifiedContiguous = true }
        awaitingReselectionResetNs = 0
        pendingReselection = null; pendingDynamicSource = null; pendingAuthorizationNs = 0
        val cleanup = CleanupAttempts { retirementFailure = retirementFailure ?: it }
        cleanup.run { abortDsdOutput() }; latestDsdSnapshot = null; cleanup.run { clearPrecision() }; cleanup.run { cancelOutputOrigin(dev.usbdac.media3.OriginCancellation.SEEK) }; cleanup.run { sink.flush() }; configured = false
        cleanup.throwIfFailed()
        reportInterrupted("seek"); this.positionUs = positionUs; trimUntilUs = positionUs
        appliedAck = null
        abortPendingBlock("seek")
        pendingPacket = null; pendingSource = null; decoded.clear(); outputBuffer = null; outputInterval = null
        holdOrReleaseOutput()
        blockSequence = 0; emittedFrames = 0; eosReported = false
        endQueued = false; decodedEos = false; sinkEnded = false; observedEndStream = null; observedEndSource = null
        awaitingResetFormat = source != null
        worker?.let { epoch = it.advanceGeneration() }
        cafLedger = source?.let { makeCafLedger(it, positionUs) }
    }
    override fun onStarted() = sink.play()
    override fun onStopped() { updatePosition(); sink.pause() }
    override fun onDisabled() {
        observedEndStream = null; observedEndSource = null
        val cleanup = CleanupAttempts { retirementFailure = retirementFailure ?: it }
        cleanup.run { cancelOutputOrigin(dev.usbdac.media3.OriginCancellation.RELEASE) }; cleanup.run { retireWorker() }; cleanup.run { sink.reset() }; configured = false
        cleanup.throwIfFailed()
    }
    override fun onReset() {
        val cleanup = CleanupAttempts { retirementFailure = retirementFailure ?: it }
        cleanup.run { abortDsdOutput() }; cleanup.run { clearPrecision() }; cleanup.run { cancelOutputOrigin(dev.usbdac.media3.OriginCancellation.RELEASE) }; cleanup.run { sink.reset() }; configured = false
        cleanup.throwIfFailed()
    }
    override fun onRelease() {
        val cleanup = CleanupAttempts { retirementFailure = retirementFailure ?: it }
        cleanup.run { cancelOutputOrigin(dev.usbdac.media3.OriginCancellation.RELEASE) }; cleanup.run { retireWorker() }; cleanup.run { sink.release() }; cleanup.throwIfFailed()
    }
    private fun clearPrecision() {
        (sink as? dev.usbdac.media3.SourcePcmPrecisionSink)?.clearSourcePcmPrecision()
        precisionOccurrence = null; precisionEvidence = null
    }
    private fun configurePrecision(value: Source, numeric: dev.usbdac.media3.NativePcmNumericKind,
        validBits: Int?, rate: Int, channels: Int, layout: dev.usbdac.media3.PcmLayoutDescriptor?,
        decodedLayout: dev.usbdac.media3.PcmLayoutDescriptor? = layout) {
        val target = sink as? dev.usbdac.media3.SourcePcmPrecisionSink ?: return
        val occurrence = value.occurrence ?: throw NativeFormatException("PCM precision occurrence unavailable")
        if (precisionOccurrence == occurrence) return
        target.clearSourcePcmPrecision()
        val integer = numeric == dev.usbdac.media3.NativePcmNumericKind.SIGNED_MSB_INT32
        val evidence = dev.usbdac.media3.PcmNumericDescriptor(occurrence, numeric, 4,
            if (integer) validBits else null, if (integer) dev.usbdac.media3.PcmIntegerAlignment.MSB_ALIGNED else null,
            rate, channels, layout, decodedLayout)
        target.configureSourcePcmPrecision(evidence)
        precisionEvidence = evidence; precisionOccurrence = occurrence; configured = false
    }
    private fun reportInterrupted(reason: String) {
        val channel = observation ?: return
        val occurrence = source?.occurrence ?: return
        if (!eosReported && !channel.offerSource(occurrence, "epoch_interrupted", "$reason emittedFrames=$emittedFrames"))
            channel.fail("Interrupted epoch event queue full")
    }
    private fun retireWorker() {
        val cleanup = CleanupAttempts { retirementFailure = retirementFailure ?: it }
        cleanup.run { abortDsdOutput() }; cleanup.run { clearPrecision() }; cleanup.run { reportInterrupted("release") }
        cleanup.run { abortPendingBlock("release") }; cleanup.run { holdOrReleaseOutput() }
        cleanup.run { worker?.let { workerTicket?.releaseRequested(); it.close(); retiring.addLast(it) } }
        cleanup.run {
            source?.takeIf { it.backend != null }?.let { previous ->
                val owner = previous.backendRetirement ?: throw NativeFormatException("Native backend retirement capability unavailable")
                val occurrence = previous.backendOwnerOccurrence ?: throw NativeFormatException("Native backend occurrence unavailable")
                if (!owner.backendRetired(occurrence) && !owner.requestBackendRetirement(occurrence)) throw NativeFormatException("Native backend retirement refused")
                retiringBackends.addLast(owner to occurrence)
            }
        }
        worker = null; workerTicket = null; source = null; pendingDynamicSource = null; pendingReselection = null; pendingAuthorizationNs = 0
        decoded.clear(); cleanup.run { cancelOutputOrigin(dev.usbdac.media3.OriginCancellation.RELEASE) }; outputBuffer = null; outputInterval = null; pendingPacket = null
        cleanup.throwIfFailed()
    }
    private fun retireDsdOutput(pending: DsdOutput) {
        val key = pending.evidence.key
        val progress = pending.source.dsdConversionProgress(key) ?: throw NativeFormatException("DSD conversion progress unavailable")
        val original = pending.reportSource.originalDsd(key.occurrence) ?: pending.original
        if (!pending.source.retireDsdConversionSpan(key)) throw NativeFormatException("DSD conversion span retirement unresolved")
        latestDsdSnapshot = dev.usbdac.media3.DsdConvertedPcmSnapshot(original, pending.evidence, progress.copy(retired = true))
    }
    private fun abortDsdOutput() {
        val pending = dsdOutput ?: return
        val key = pending.evidence.key
        if (pending.tagged) {
            val accepted = pending.source.dsdConversionProgress(key)?.acceptedProducerPcmFrames
            if (accepted == null) {
                pending.source.unavailable(key)
                (sink as? dev.usbdac.media3.DsdPcmProvenanceSink)?.abandonDsdPcmBlock(key)
            } else {
                val remaining = (pending.frames - accepted).coerceIn(0, pending.frames)
                if (remaining > 0) pending.source.discarded(key, pending.first + accepted, remaining)
                (sink as? dev.usbdac.media3.DsdPcmProvenanceSink)?.endDsdPcmBlock(key, remaining)
            }
        } else if (!pending.started) pending.source.discarded(key, pending.first, pending.frames)
        else pending.source.unavailable(key)
        retireDsdOutput(pending)
        dsdOutput = null
    }
    private fun abortPendingBlock(reason: String) {
        pendingBlock?.let { pending -> if (pending.reserved) observation?.retire(pending.key, 0, 0, reason) }
        pendingBlock = null
    }
    private fun holdOrReleaseOutput() {
        val current = worker
        val output = outputLease
        if (current != null && output != null) {
            if (observationLeases.all { it.isAcknowledged() }) current.release(output)
            else observerHolds.addLast(ObserverHold(current, output, observationLeases.toList()))
        } else observationLeases.filterNot { it.isAcknowledged() }.forEach(normalizedObserverHolds::addLast)
        observationLeases.clear(); outputLease = null
    }
    private fun reapObserverHolds() {
        val iterator = observerHolds.iterator()
        while (iterator.hasNext()) {
            val hold = iterator.next()
            if (hold.acknowledgements.all { it.isAcknowledged() }) { hold.worker.release(hold.output); iterator.remove() }
        }
        val normalized = normalizedObserverHolds.iterator()
        while (normalized.hasNext()) if (normalized.next().isAcknowledged()) normalized.remove()
    }
    fun isDecoderRetired(): Boolean {
        if (retirementFailure != null) return false
        reapObserverHolds()
        while (retiring.isNotEmpty() && retiring.first().awaitClosed(0)) retiring.removeFirst()
        while (retiringBackends.isNotEmpty() && retiringBackends.first().let {
                it.first.claimBackendHandoff(it.second) == dev.usbdac.media3.NativeBackendHandoff.CLAIMED
            }) retiringBackends.removeFirst()
        return retiring.isEmpty() && retiringBackends.isEmpty() && observerHolds.isEmpty() && normalizedObserverHolds.isEmpty()
    }
    private fun startSource(value: Source): Boolean {
        check(isDecoderRetired()) { "Previous native decoder has not retired" }
        if (value.backend != null && (value.backendRetirement?.authorizeBackendReselection(checkNotNull(value.backendOwnerOccurrence)) != true)) return false
        if (value.backend?.requiresActivation == true && value.backendRetirement?.activateBackend(checkNotNull(value.backendOwnerOccurrence)) != true) return false
        source = value; waitingForPredecessorDrain = false; endQueued = false; decodedEos = false; reportedDecoder = false; awaitingResetFormat = false
        blockSequence = 0; emittedFrames = 0; eosReported = false
        cafLedger = makeCafLedger(value, trimUntilUs)
        if (value.backend != null) { worker = null; return true }
        val observed = value.occurrence
        val encoded = checkNotNull(value.descriptor)
        if (observation != null && observed != null && !observation.offerSource(observed, "decoder_requested", "${encoded.codec.name} decoder worker"))
            throw NativeFormatException("Decoder request observation unavailable")
        val ticket = retirementRegistry?.register("NATIVE_DECODER_WORKER", observed?.seekGeneration ?: 0)
        try {
            worker = NativeDecoderWorker({ decoderFactory?.invoke(value.format.initializationData.single()) ?: NativeDecoder.create(value.format.initializationData.single(), retirementRegistry) }, encoded.channels, encoded.sampleRate, encoded.waveMask) { error ->
                ticket?.releaseRequested()
                if (error == null) ticket?.quiescent() else ticket?.failed("native decoder close failed")
                if (observation != null && observed != null) {
                    val state = if (error == null) "decoder_retired" else "decoder_retirement_failed"
                    if (!observation.offerSource(observed, state, error?.message?.take(1024) ?: "decoder worker retired")) observation.fail("Decoder retirement event queue full")
                    if (error != null) observation.fail("Decoder retirement failed: ${error.message}")
                }
            }
            workerTicket = ticket
        } catch (failure: Throwable) { ticket?.failed("native decoder worker construction failed"); throw failure }
        epoch = checkNotNull(worker).currentGeneration()
        return true
    }
    override fun render(positionUs: Long, elapsedRealtimeUs: Long) {
        try {
            observation?.failure()?.let { throw NativeFormatException("Observation failed: $it") }
            reapObserverHolds()
            pendingDynamicSource?.let { next ->
                sink.playToEndOfStream()
                if (!sink.isEnded) return
                sink.flush(); clearPrecision(); configured = false
                source = next; pendingDynamicSource = null
            }
            if (awaitingReselectionResetNs != 0L) {
                if (System.nanoTime() - awaitingReselectionResetNs > 2_000_000_000L) throw NativeFormatException("Backend reselection reset timed out")
                return
            }
            pendingReselection?.let { candidate ->
                val authorized = candidate.backendRetirement?.authorizeBackendReselection(checkNotNull(candidate.backendOwnerOccurrence)) == true
                val activated = authorized && (!candidate.backend!!.requiresActivation || candidate.backendRetirement?.activateBackend(checkNotNull(candidate.backendOwnerOccurrence)) == true)
                if (authorized && activated) {
                    source = candidate; pendingReselection = null; pendingAuthorizationNs = 0
                } else {
                    if (pendingAuthorizationNs == 0L) pendingAuthorizationNs = System.nanoTime()
                    if (System.nanoTime() - pendingAuthorizationNs > 2_000_000_000L) throw NativeFormatException("Backend reselection authorization timed out")
                    return
                }
            }
            if (worker == null && pendingSource != null && source?.backend == null) {
                if (!isDecoderRetired()) return
                val next = checkNotNull(pendingSource)
                if (startSource(next)) { pendingSource = null; pendingAuthorizationNs = 0 }
                else {
                    if (pendingAuthorizationNs == 0L) pendingAuthorizationNs = System.nanoTime()
                    if (System.nanoTime() - pendingAuthorizationNs > 2_000_000_000L) throw NativeFormatException("Backend selection authorization timed out")
                    return
                }
            }
            val currentWorker = worker
            pendingBlock?.let { pending ->
                val channel = checkNotNull(observation)
                if (!pending.reserved) { if (!channel.reserveRetirement(pending.key)) return; pending.reserved = true }
                if (pending.normalized == null) {
                    val lease = channel.offerNormalized(pending.key, pending.data.duplicate()) ?: return
                    pending.normalized = lease; observationLeases.add(lease)
                    emittedFrames = Math.addExact(emittedFrames, pending.key.frameCount.toLong())
                }
                val keyed = sink as? dev.usbdac.media3.NativePcmKeyedSink ?: throw NativeFormatException("Keyed PCM sink unavailable")
                if (!keyed.supportsNativePcmKeys()) throw NativeFormatException("Keyed PCM sink unavailable")
                val direct = pending.direct ?: copyNativePcm(pending.data).also { pending.direct = it }
                if (!keyed.beginNativePcmBlock(pending.key, channel, direct)) return
                outputBuffer = direct; outputPtsUs = pending.ptsUs; pendingBlock = null
            }
            if (outputBuffer != null) {
                val output = checkNotNull(outputBuffer)
                val intervalSink = sink as? dev.usbdac.media3.NativePcmIntervalSink
                outputInterval?.let { intervalSink?.beginNativeInterval(it, output) }
                val precisionSink = sink as? dev.usbdac.media3.SourcePcmPrecisionSink
                if (precisionSink != null) precisionSink.beginSourcePcmBlock(
                    precisionOccurrence ?: throw NativeFormatException("PCM precision occurrence unavailable"), output)
                val dsd = dsdOutput
                if (dsd != null && !dsd.started) {
                    dsd.tagged = (sink as? dev.usbdac.media3.DsdPcmProvenanceSink)?.beginDsdPcmBlock(
                        dsd.evidence, output, dsd.first, dsd.frames, dsd.source) == true
                    if (!dsd.tagged) dsd.source.unavailable(dsd.evidence.key)
                    dsd.started = true
                }
                val origin = outputOrigin
                val originSink = if (origin != null) sink as? dev.usbdac.media3.PlayerPcmOriginSink
                    ?: throw NativeFormatException("E-AC-3 origin sink unavailable") else null
                if (origin != null && outputOriginOffer == null) {
                    val occurrence = precisionOccurrence ?: throw NativeFormatException("E-AC-3 origin occurrence unavailable")
                    if (!origin.bind(occurrence)) throw NativeFormatException("E-AC-3 origin occurrence changed")
                    val range = dev.usbdac.media3.PcmFrameRange(origin.start, Math.addExact(origin.start, origin.frames),
                        dev.usbdac.media3.PcmFrameDomain.SOURCE, origin.epoch)
                    val offer = dev.usbdac.media3.PlayerPcmOriginOffer(occurrence, range,
                        output.remaining() / origin.frames.toInt(), output.position(), output.limit(), origin)
                    when (originSink!!.beginOrigin(offer, output)) {
                        dev.usbdac.media3.OriginOfferResult.BACKPRESSURE -> return
                        dev.usbdac.media3.OriginOfferResult.UNAVAILABLE -> throw NativeFormatException("E-AC-3 origin sink unavailable")
                        dev.usbdac.media3.OriginOfferResult.BOUND -> {
                            if (!origin.markOffered(offer)) { originSink.cancelOrigin(offer, dev.usbdac.media3.OriginCancellation.POLICY); throw NativeFormatException("E-AC-3 origin revoked") }
                            outputOriginOffer = offer
                        }
                    }
                }
                if (origin?.mayDeliver() == false) throw NativeFormatException("E-AC-3 owned origin revoked")
                val before = output.position()
                val consumed = try { sink.handleBuffer(output, outputPtsUs, 1) } catch (failure: Throwable) {
                    if (originSink != null) try { collectOriginTransfers(originSink, output, checkNotNull(outputOriginOffer)) }
                    catch (transferFailure: Throwable) { failure.addSuppressed(transferFailure) }
                    throw failure
                }
                if (originSink != null) {
                    val offer = checkNotNull(outputOriginOffer)
                    collectOriginTransfers(originSink, output, offer)
                    val transferredBytes = Math.multiplyExact(outputOriginTransferredFrames, offer.frameBytes.toLong())
                    if (output.position().toLong() - offer.originalPosition > transferredBytes || output.position() < before)
                        throw NativeFormatException("E-AC-3 source consumed without owned transfer")
                    if (consumed) {
                        if (outputOriginTransferredFrames != offer.sourceRange.frames || output.hasRemaining())
                            throw NativeFormatException("E-AC-3 origin transfer incomplete")
                        originSink.endOriginInput(output)
                        outputOrigin = null; outputOriginOffer = null; outputOriginTransferredFrames = 0
                    }
                }
                if (!consumed) return
                if (dsd != null) {
                    if (dsd.tagged) (sink as? dev.usbdac.media3.DsdPcmProvenanceSink)?.endDsdPcmBlock(dsd.evidence.key, 0)
                    retireDsdOutput(dsd)
                    dsdOutput = null
                }
                precisionSink?.finishSourcePcmBlock(output)
                if (outputInterval != null) intervalSink?.finishNativeIntervalBlock(output)
                if (!reportedDecoder) {
                    val active = checkNotNull(source); val descriptor = active.descriptor
                    onDecodedOutput(if (active.backend == null) "FFmpeg 9.1 ${checkNotNull(descriptor).codec.label}" else active.backend.backendId,
                        active.backend?.sourceMime ?: checkNotNull(descriptor).codec.sourceMime,
                        if (active.backend != null) active.backend.sourcePrecisionBits ?: 0 else checkNotNull(descriptor).validBits)
                    reportedDecoder = true
                }
                outputBuffer = null; outputInterval = null
            }
            if (decoded.isNotEmpty()) {
                val value = checkNotNull(source)
                val encoded = checkNotNull(value.descriptor)
                val original = decoded.removeFirst()
                val frame = if (cafLedger != null) cafLedger!!.clip(original) ?: return else original
                if (frame.pts == Long.MIN_VALUE) throw NativeFormatException("Decoder frame has no timestamp")
                val trimmed = if (cafLedger != null || trimUntilUs == Long.MIN_VALUE) {
                    val pts = Math.addExact(rescale(frame.pts, encoded), value.offsetUs)
                    TrimmedPcm(pts, frame.pcm.duplicate())
                } else trimPreroll(frame, encoded.timeBaseNumerator, encoded.timeBaseDenominator,
                    value.offsetUs, trimUntilUs, encoded.sampleRate, encoded.channels) ?: return
                val data = trimmed.data
                outputPtsUs = trimmed.ptsUs
                trimUntilUs = Long.MIN_VALUE
                configurePrecision(value, dev.usbdac.media3.NativePcmNumericKind.SIGNED_MSB_INT32,
                    encoded.validBits, encoded.sampleRate, encoded.channels, encoded.layout)
                if (!configured) {
                    val pcm = Format.Builder().setSampleMimeType("audio/raw").setSampleRate(encoded.sampleRate)
                        .setChannelCount(encoded.channels).setPcmEncoding(C.ENCODING_PCM_32BIT)
                        .apply { encoded.layout?.let { dev.usbdac.media3.PcmLayouts.androidMask(it)?.let(::setChannelMask) } }.build()
                    val config = AudioSink.AudioSinkConfig.Builder(pcm).setTimeline(timeline).setMediaPeriodId(mediaPeriodId).build()
                    if (encoded.layout != null) checkNotNull(sink as? dev.usbdac.media3.PcmLayoutSink).configurePcmLayout(config, encoded.layout)
                    else sink.configure(config)
                    configured = true
                }
                if (observation == null) outputBuffer = copyNativePcm(data)
                else {
                    val occurrence = value.occurrence ?: throw NativeFormatException("Admitted native occurrence is unavailable")
                    val frameBytes = encoded.channels * 4
                    val skipped = (data.position() - frame.pcm.position()) / frameBytes
                    val frameStart = Math.addExact(sourceFrame(frame.pts, encoded), skipped.toLong())
                    val count = data.remaining() / frameBytes
                    val key = dev.usbdac.media3.NativePcmBlockKey(occurrence, blockSequence++, frameStart, count,
                        encoded.validBits, encoded.sampleRate, encoded.channels,
                        frame.pts, encoded.timeBaseNumerator, encoded.timeBaseDenominator)
                    pendingBlock = PendingBlock(key, data.asReadOnlyBuffer(), outputPtsUs)
                }
                return
            }
            if (observationLeases.any { !it.isAcknowledged() }) return
            holdOrReleaseOutput()
            if (decodedEos) {
                val completeSource = source
                if (completeSource?.backend?.origin == "DSD_CONVERTED_PCM" && completeSource.terminalStream?.nativeTerminalPosition()?.sourceEnded == true && dsdOutput == null) {
                    val previous = latestDsdSnapshot
                    if (previous != null && previous.original.key.occurrence == completeSource.occurrence) {
                        val original = completeSource.dsdReport?.originalDsd(previous.original.key) ?: previous.original
                        latestDsdSnapshot = previous.copy(original = original, conversionEnded = true)
                    }
                }
                cafLedger?.finish()
                if (observation != null && !eosReported) {
                    val occurrence = checkNotNull(source?.occurrence)
                    if (!observation.offerEos(occurrence, emittedFrames)) return
                    eosReported = true
                }
                val next = pendingSource
                if (next != null) {
                    source?.takeIf { it.backend != null }?.let { previous ->
                        val retirement = previous.backendRetirement ?: throw NativeFormatException("Native backend retirement capability unavailable")
                        val occurrence = previous.backendOwnerOccurrence ?: throw NativeFormatException("Native backend occurrence unavailable")
                        when (retirement.claimBackendHandoff(occurrence)) {
                            dev.usbdac.media3.NativeBackendHandoff.CLAIMED -> {
                                val end = previous.terminalStream?.nativeTerminalPosition()
                                val length = previous.backend?.length as? NativeBackendLength.ExactKnown
                                if (end?.identity == occurrence && end.sourceEnded && length != null && end.endpoint?.frame == length.frames &&
                                    previous.verifiedContiguous && previous.verifiedNextFrame == length.frames)
                                    (sink as? dev.usbdac.media3.NativePcmIntervalSink)?.sealNativeInterval(occurrence)
                            }
                            dev.usbdac.media3.NativeBackendHandoff.WAITING -> return
                            dev.usbdac.media3.NativeBackendHandoff.RESELECTED -> {
                                pendingSource = null; decodedEos = false; awaitingReselectionResetNs = System.nanoTime(); return
                            }
                            dev.usbdac.media3.NativeBackendHandoff.STALE -> {
                                if (!retirement.requestBackendRetirement(occurrence)) throw NativeFormatException("Native backend retirement refused")
                                return
                            }
                        }
                    }
                    if (currentWorker != null) { workerTicket?.releaseRequested(); currentWorker.close() }
                    if (currentWorker != null && !currentWorker.awaitClosed(0)) return
                    if (source?.rate != next.rate || source?.channels != next.channels ||
                        source?.backend?.numericKind != next.backend?.numericKind || source?.descriptor?.layout != next.descriptor?.layout ||
                        source?.backend?.pcmLayout != next.backend?.pcmLayout) {
                        sink.playToEndOfStream()
                        if (!sink.isEnded) { waitingForPredecessorDrain = true; return }
                        waitingForPredecessorDrain = false
                        sink.flush(); configured = false
                    }
                    if (!isDecoderRetired()) return
                    worker = null; workerTicket = null; source = null
                    if (startSource(next)) pendingSource = null
                } else {
                    sink.playToEndOfStream(); sinkEnded = sink.isEnded
                }
                return
            }
            currentWorker?.poll(epoch)?.let { out -> outputLease = out; decoded.addAll(out.frames); decodedEos = out.endOfStream; return }
            if (pendingSource != null) {
                if (!endQueued && currentWorker?.offer(epoch, null, 0) == true) endQueued = true
                return
            }
            if (pendingPacket != null) {
                val packet = checkNotNull(pendingPacket)
                val duration = ByteBuffer.wrap(packet).order(java.nio.ByteOrder.LITTLE_ENDIAN).getLong(20)
                val durationUs = rescale(duration, checkNotNull(checkNotNull(source).descriptor))
                if (currentWorker?.offer(epoch, packet, durationUs) == true) pendingPacket = null
                return
            }
            val currentStream = stream
            if (observedEndStream != null && (observedEndStream !== currentStream || observedEndSource !== source)) {
                observedEndStream = null; observedEndSource = null
            }
            if (observedEndStream === currentStream && currentStream != null) {
                if (isCurrentStreamFinal) {
                    if (source?.backend != null) decodedEos = true
                    else if (!endQueued && worker?.offer(epoch, null, 0) == true) endQueued = true
                }
                return
            }
            input.clear()
            val holder = formatHolder
            val readResult = readSource(holder, input, 0)
            if (input.isEndOfStream && (readResult == C.RESULT_NOTHING_READ || readResult == C.RESULT_BUFFER_READ)) {
                observedEndStream = currentStream
                observedEndSource = source
                if (isCurrentStreamFinal) {
                    if (source?.backend != null) decodedEos = true
                    else if (!endQueued && worker?.offer(epoch, null, 0) == true) endQueued = true
                }
                return
            }
            when (readResult) {
                C.RESULT_FORMAT_READ -> {
                    val format = checkNotNull(holder.format)
                    val normalized = if (format.sampleMimeType == NormalizedPcmSampleStream.MIME) NormalizedDescriptorWire.decode(format.initializationData.single()) else null
                    val confirmed = normalized != null && NormalizedDescriptorWire.isDynamicConfirmed(format.initializationData.single())
                    val parsed = if (normalized == null) NativeDescriptor.parse(format.initializationData.single()) else null
                    val occurrence = (stream as? dev.usbdac.media3.NativeOccurrenceStream)?.nativeOccurrence()
                    if (observation != null && (occurrence == null || !observation.isRegistered(occurrence)))
                        throw NativeFormatException("Admitted native occurrence is unavailable")
                    val retirement = if (normalized != null) stream as? dev.usbdac.media3.NativeBackendRetirementStream else null
                    if (normalized != null && (occurrence == null || retirement == null)) throw NativeFormatException("Native backend retirement identity unavailable")
                    val pcmOccurrence = if (confirmed) occurrence?.copy(descriptorRevision = checkNotNull(normalized?.pcmLayout).descriptorRevision) else occurrence
                    val candidate = Source(format, parsed, streamOffsetUs, pcmOccurrence, normalized, retirement,
                        stream as? dev.usbdac.media3.NativeTerminalPositionStream, stream as? dev.usbdac.media3.DsdReportSource,
                        stream as? dev.usbdac.media3.DsdConversionEvidenceSource, confirmed, occurrence)
                    if (source == null) { if (!startSource(candidate)) pendingSource = candidate }
                    else if (normalized?.deferredFormat == true && awaitingResetFormat &&
                        (source?.dynamicConfirmed == true || source?.backend?.deferredFormat == true) &&
                        source?.backendOwnerOccurrence?.occurrenceToken == occurrence?.occurrenceToken) {
                        val authorized = retirement?.authorizeBackendReselection(checkNotNull(occurrence)) == true
                        val activated = authorized && retirement?.activateBackend(checkNotNull(occurrence)) == true
                        if (activated) source = candidate else pendingReselection = candidate
                        awaitingResetFormat = false
                    }
                    else if (confirmed && source?.backend?.backendId == candidate.backend?.backendId &&
                        source?.backendOwnerOccurrence == candidate.backendOwnerOccurrence &&
                        (source?.backend?.deferredFormat == true || source?.dynamicConfirmed == true)) {
                        if (configured) pendingDynamicSource = candidate else { source = candidate; clearPrecision() }
                    }
                    else if (awaitingResetFormat) {
                        val old = checkNotNull(source)
                        val sameOccurrence = old.occurrence == null || candidate.occurrence == null ||
                            old.occurrence.occurrenceToken == candidate.occurrence.occurrenceToken
                        val sameDescriptor = old.offsetUs == candidate.offsetUs &&
                            old.format.initializationData.single().contentEquals(format.initializationData.single())
                        if (sameOccurrence && sameDescriptor) {
                            val authorized = candidate.backend == null || candidate.backendRetirement?.authorizeBackendReselection(checkNotNull(candidate.backendOwnerOccurrence)) == true
                            val activated = authorized && (candidate.backend?.requiresActivation != true || candidate.backendRetirement?.activateBackend(checkNotNull(candidate.backendOwnerOccurrence)) == true)
                            if (authorized && activated)
                                source = candidate
                            else pendingReselection = candidate
                            awaitingResetFormat = false
                        } else { retireWorker(); pendingSource = candidate; awaitingResetFormat = false; configured = false }
                    } else { pendingSource = candidate; endQueued = false; if (source?.backend != null) decodedEos = true }
                }
                C.RESULT_BUFFER_READ -> {
                    run {
                        input.flip()
                        val data = checkNotNull(input.data)
                        if (source?.backend != null) {
                            val origin = (currentStream as? NormalizedPcmSampleStream)?.takeDeliveredOrigin()
                            try {
                                if (outputOrigin != null || origin?.mayDeliver() == false) throw NativeFormatException("E-AC-3 source origin unavailable")
                                acceptNormalized(data, checkNotNull(source), input.timeUs)
                                if (outputBuffer != null || pendingBlock != null) outputOrigin = origin else origin?.cancelUntransferred()
                            } catch (failure: Throwable) { origin?.cancelUntransferred(); throw failure }
                        } else pendingPacket = ByteArray(data.remaining()).also(data::get)
                    }
                }
            }
        } catch (error: AudioSink.InitializationException) {
            throw createRendererException(error, error.format, error.isRecoverable, PlaybackException.ERROR_CODE_AUDIO_TRACK_INIT_FAILED)
        } catch (error: AudioSink.ConfigurationException) {
            throw createRendererException(error, error.format, PlaybackException.ERROR_CODE_AUDIO_TRACK_INIT_FAILED)
        } catch (error: AudioSink.WriteException) {
            throw createRendererException(error, error.format, error.isRecoverable, PlaybackException.ERROR_CODE_AUDIO_TRACK_WRITE_FAILED)
        } catch (error: Exception) {
            throw createRendererException(error, source?.format, PlaybackException.ERROR_CODE_DECODING_FAILED)
        }
    }
    private fun acceptNormalized(wire: ByteBuffer, value: Source, bufferTimeUs: Long) {
        val backend = checkNotNull(value.backend)
        val b = wire.slice().order(java.nio.ByteOrder.LITTLE_ENDIAN)
        if (b.remaining() < 4) throw NativeFormatException("Normalized block version")
        val magic = b.int
        if (magic == 0x31455657) {
            if (b.remaining() != 12 || b.long != value.occurrence?.seekGeneration) throw NativeFormatException("Stale normalized terminal marker")
            val reason = when (b.int) { 1 -> "source_io"; 2 -> "integrity_failure"; else -> throw NativeFormatException("Normalized terminal reason") }
            throw NativeBackendFailure(reason, true)
        }
        val typed = backend.pcmLayout != null
        val converted = backend.origin == "DSD_CONVERTED_PCM"
        val expectedMagic = if (value.dynamicConfirmed) 0x3650534e else if (converted) { if (typed) 0x3550534e else 0x3450534e } else { if (typed) 0x3350534e else 0x3250534e }
        if (magic != expectedMagic || b.remaining() < (if (typed) 52 else 44) + (if (converted) 16 else 0)) throw NativeFormatException("Normalized block version")
        val epoch = b.long; val start = b.long; val frames = b.int; val numeric = b.int
        val spanKind = b.int; val spanStart = b.long; val spanFrames = b.int; val bytes = b.int
        if (typed && b.long != backend.pcmLayout?.descriptorRevision) throw NativeFormatException("Normalized PCM layout revision changed")
        val spanIdentity = if (converted) dev.usbdac.media3.DsdConversionSpanIdentity(b.long, b.long) else null
        val occurrence = value.occurrence ?: throw NativeFormatException("Normalized occurrence unavailable")
        val maxFrames = when (val length = backend.length) { is NativeBackendLength.ExactKnown -> length.frames; is NativeBackendLength.RenderBounded -> length.maxFrames }
        val expectedNumeric = if (backend.numericKind == dev.usbdac.media3.NativePcmNumericKind.SIGNED_MSB_INT32) 1 else 2
        val expectedSpan = if (backend.origin in setOf("WAVPACK", "TTA", "TAK", "APE")) 1 else 2
        if (epoch != occurrence.seekGeneration || numeric != expectedNumeric || spanKind != expectedSpan || start < 0 || frames <= 0 ||
            start > maxFrames || frames.toLong() > maxFrames - start || bytes != b.remaining() || bytes > 65536 ||
            bytes.toLong() != frames.toLong() * backend.channels * 4 || spanStart < 0 || spanFrames <= 0 ||
            start < spanStart || start - spanStart > spanFrames.toLong() - frames)
            throw NativeFormatException("Invalid normalized block")
        val conversion = if (spanIdentity != null) {
            val report = value.dsdReport ?: throw NativeFormatException("DSD source report unavailable")
            val binding = report.dsdSourceBinding() ?: throw NativeFormatException("DSD source binding unavailable")
            val key = dev.usbdac.media3.DsdOccurrenceKey(occurrence, binding.sourceIdentity, binding.sourceEpoch, binding.planRevision)
            val original = report.originalDsd(key)
            if (spanIdentity.sourceEpoch != key.sourceEpoch || original == null) throw NativeFormatException("DSD source metadata unavailable")
            val source = value.conversion ?: throw NativeFormatException("DSD conversion evidence unavailable")
            val span = source.dsdConversionSpan(dev.usbdac.media3.DsdConversionSpanKey(key, spanIdentity)) ?: throw NativeFormatException("DSD conversion span unavailable")
            if (span.pcmStartFrame != start || span.pcmFrameCount != frames || span.pcmRateHz != backend.sampleRate ||
                span.exactness != dev.usbdac.media3.DsdConversionExactness.UNAVAILABLE) throw NativeFormatException("DSD conversion span disagrees with PCM")
            Triple(source, span, original)
        } else null
        var skip = 0L
        if (trimUntilUs != Long.MIN_VALUE) {
            // Dynamic sources already return the exact sample selected by their
            // rational seek ledger. Re-trimming its rounded timestamp can drop a sample.
            if (!value.dynamicConfirmed) {
                val relativeUs = BigInteger.valueOf(trimUntilUs).subtract(BigInteger.valueOf(value.offsetUs)).max(BigInteger.ZERO)
                val target = relativeUs.multiply(BigInteger.valueOf(backend.sampleRate.toLong())).add(BigInteger.valueOf(999999)).divide(BigInteger.valueOf(1_000_000))
                val desired = try { target.longValueExact() } catch (_: ArithmeticException) { throw NativeFormatException("Normalized seek target overflow") }
                if (desired < start) throw NativeFormatException("Normalized seek landed after target")
                skip = desired - start
            }
            if (skip >= frames) {
                conversion?.let { (source, span, original) ->
                    source.discarded(span.key, start, frames)
                    retireDsdOutput(DsdOutput(span, source, original, checkNotNull(value.dsdReport), start + frames, 0))
                }
                return
            }
        }
        conversion?.let { (source, span, _) -> if (skip > 0) source.discarded(span.key, start, skip.toInt()) }
        val first = Math.addExact(start, skip); val count = frames - skip.toInt()
        conversion?.let { (source, span, original) ->
            if (dsdOutput != null) throw NativeFormatException("DSD output span overlap")
            dsdOutput = DsdOutput(span, source, original, checkNotNull(value.dsdReport), first, count)
        }
        if (value.verifiedStartFrame == null) {
            val seek = value.terminalStream?.nativeTerminalPosition()?.seek
            val provedStart = when {
                first == 0L -> 0L
                seek != null && !seek.atEnd && seek.identity == value.backendOwnerOccurrence &&
                    seek.sampleRate == backend.sampleRate && seek.actualFrame == first -> first
                else -> null
            }
            if (provedStart == null) value.verifiedContiguous = false
            else { value.verifiedStartFrame = provedStart; value.verifiedNextFrame = provedStart }
        }
        if (first != value.verifiedNextFrame) value.verifiedContiguous = false
        value.verifiedNextFrame = Math.addExact(first, count.toLong())
        outputInterval = (backend.length as? NativeBackendLength.ExactKnown)?.let {
            dev.usbdac.media3.NativePcmIntervalBlock(occurrence, first, count, it.frames, value.offsetUs, backend.sampleRate, backend.numericKind,
                backend.origin != "WAVPACK" && backend.drainRole != dev.usbdac.media3.NativeDrainRole.VERIFIED_INTEGER_PREDECESSOR)
        }
        b.position(Math.addExact(b.position(), Math.multiplyExact(skip.toInt(), backend.channels * 4)))
        val clockFrame = if (value.dynamicConfirmed) skip else first
        val time = BigInteger.valueOf(clockFrame).multiply(BigInteger.valueOf(1_000_000)).divide(BigInteger.valueOf(backend.sampleRate.toLong()))
        val origin = if (value.dynamicConfirmed) bufferTimeUs else value.offsetUs
        outputPtsUs = try { time.add(BigInteger.valueOf(origin)).longValueExact() } catch (_: ArithmeticException) { throw NativeFormatException("Normalized timestamp overflow") }
        trimUntilUs = Long.MIN_VALUE
        val precisionLayout = backend.pcmLayout?.let(::canonicalLayout)
        configurePrecision(value, backend.numericKind, if (backend.numericKind == dev.usbdac.media3.NativePcmNumericKind.SIGNED_MSB_INT32) backend.validBits else null,
            backend.sampleRate, backend.channels, precisionLayout, backend.pcmLayout)
        if (!configured) {
            val encoding = if (backend.numericKind == dev.usbdac.media3.NativePcmNumericKind.IEEE_FLOAT32) C.ENCODING_PCM_FLOAT else C.ENCODING_PCM_32BIT
            val pcm = Format.Builder().setSampleMimeType("audio/raw").setSampleRate(backend.sampleRate).setChannelCount(backend.channels).setPcmEncoding(encoding).build()
            val layout = backend.pcmLayout?.let(::canonicalLayout)
            val mappedPcm = layout?.let { dev.usbdac.media3.PcmLayouts.androidMask(it) }?.let { pcm.buildUpon().setChannelMask(it).build() } ?: pcm
            val config = AudioSink.AudioSinkConfig.Builder(mappedPcm).setTimeline(timeline).setMediaPeriodId(mediaPeriodId).build()
            if (layout == null) sink.configure(config) else checkNotNull(sink as? dev.usbdac.media3.PcmLayoutSink).configurePcmLayout(config, layout)
            configured = true
        }
        var data = b.slice().asReadOnlyBuffer()
        backend.pcmLayout?.let { producer ->
            val canonical = canonicalLayout(producer)
            val source = producer.orderedChannels.map { it.position }
            val order = canonical.orderedChannels.map { source.indexOf(it.position) }
            if (order.indices.any { order[it] != it }) {
                val copy = ByteBuffer.allocate(data.remaining()); val base = data.position()
                repeat(count) { frame -> for (lane in order) repeat(4) { byte -> copy.put(data.get(base + (frame * backend.channels + lane) * 4 + byte)) } }
                copy.flip(); data = copy.asReadOnlyBuffer()
            }
        }
        if (observation == null) outputBuffer = copyNativePcm(data)
        else {
            val key = dev.usbdac.media3.NativePcmBlockKey(occurrence, blockSequence++, first, count, backend.validBits,
                backend.sampleRate, backend.channels, first, 1, backend.sampleRate, backend.numericKind,
                if (spanKind == 1) spanStart else null, if (spanKind == 1) spanFrames else null,
                if (spanKind == 1) dev.usbdac.media3.NativePcmSpanKind.VERIFIED_CODING_GROUP else dev.usbdac.media3.NativePcmSpanKind.RENDERED_ENGINE_SPAN,
                if (spanKind == 2) spanStart else null, if (spanKind == 2) spanFrames else null)
            pendingBlock = PendingBlock(key, data, outputPtsUs)
        }
    }
    private fun canonicalLayout(layout: dev.usbdac.media3.PcmLayoutDescriptor): dev.usbdac.media3.PcmLayoutDescriptor =
        dev.usbdac.media3.PcmLayouts.androidMask(layout)?.let {
            dev.usbdac.media3.PcmLayouts.fromAndroidMask(it, layout.evidence, layout.descriptorRevision)
        } ?: layout
    private fun sourceFrame(pts: Long, descriptor: NativeDescriptor): Long {
        val scaled = BigInteger.valueOf(pts).multiply(BigInteger.valueOf(descriptor.timeBaseNumerator.toLong()))
            .multiply(BigInteger.valueOf(descriptor.sampleRate.toLong()))
        val parts = scaled.divideAndRemainder(BigInteger.valueOf(descriptor.timeBaseDenominator.toLong()))
        if (parts[1] != BigInteger.ZERO) throw NativeFormatException("Non-integral source-frame timestamp")
        return try { parts[0].longValueExact() } catch (_: ArithmeticException) { throw NativeFormatException("Source-frame timestamp overflow") }
    }
    private fun makeCafLedger(value: Source, targetUs: Long): CafOutputLedger? {
        val descriptor = value.descriptor ?: return null
        if (descriptor.container != NativeContainer.CAF) return null
        val start = if (targetUs == Long.MIN_VALUE || targetUs <= value.offsetUs) 0L else {
            val delta = BigInteger.valueOf(targetUs).subtract(BigInteger.valueOf(value.offsetUs))
            val samples = delta.multiply(BigInteger.valueOf(descriptor.sampleRate.toLong())).add(BigInteger.valueOf(999999)).divide(BigInteger.valueOf(1_000_000))
            try { samples.longValueExact().coerceAtMost(descriptor.validFrames) } catch (_: ArithmeticException) { throw NativeFormatException("CAF seek sample overflow") }
        }
        return CafOutputLedger(descriptor.validFrames, descriptor.remainder, start, descriptor.channels)
    }
    private fun rescale(value: Long, descriptor: NativeDescriptor): Long = try {
        BigInteger.valueOf(value).multiply(BigInteger.valueOf(descriptor.timeBaseNumerator.toLong()))
            .multiply(BigInteger.valueOf(1_000_000)).divide(BigInteger.valueOf(descriptor.timeBaseDenominator.toLong())).longValueExact()
    } catch (error: ArithmeticException) { throw NativeFormatException("Frame timestamp overflow") }
    private fun updatePosition() {
        val terminal = nativeTerminalPosition()
        val ack = terminal?.position?.seek
        if (ack != null && ack != appliedAck) {
            val result = NativeSeekResult(ack.identity.seekGeneration, ack.actualFrame, ack.atEnd, ack.method)
            NativeSeekClock.discontinuityUs(ack.requestedFrame, result, ack.sampleRate, ack.rawTargetUs)?.let {
                positionUs = Math.addExact(it, terminal.rendererOffsetUs)
            }
            appliedAck = ack
        }
        val current = sink.getCurrentPositionUs(isEnded)
        if (current != AudioSink.CURRENT_POSITION_NOT_SET) positionUs = maxOf(positionUs, current)
        terminal?.position?.endpoint?.let { positionUs = minOf(positionUs, Math.addExact(it.positionUs(), terminal.rendererOffsetUs)) }
    }
    override fun nativeTerminalPosition(): dev.usbdac.media3.NativeTerminalClockPosition? {
        val selected = source ?: return null
        val position = (stream as? dev.usbdac.media3.NativeTerminalPositionStream)?.nativeTerminalPosition() ?: return null
        if (selected.backend == null || selected.backendOwnerOccurrence != position.identity) return null
        val drained = sinkEnded && decodedEos && outputBuffer == null && pendingBlock == null && decoded.isEmpty() &&
            observationLeases.all { it.isAcknowledged() } && observerHolds.isEmpty() && normalizedObserverHolds.isEmpty()
        return dev.usbdac.media3.NativeTerminalClockPosition(position.copy(presentationEnded = drained && position.sourceEnded), selected.offsetUs)
    }
    override fun nativeFiniteStartProof(): dev.usbdac.media3.NativeFiniteStartProof? {
        val current = source ?: return null
        val descriptor = current.backend ?: return null
        val exact = descriptor.length as? NativeBackendLength.ExactKnown ?: return null
        val occurrence = current.backendOwnerOccurrence ?: return null
        val terminal = current.terminalStream?.nativeTerminalPosition() ?: return null
        val endpoint = terminal.endpoint ?: return null
        val retirement = current.backendRetirement ?: return null
        if (!configured || awaitingResetFormat || pendingReselection != null || outputBuffer != null || pendingBlock != null ||
            decoded.isNotEmpty() || observationLeases.any { !it.isAcknowledged() } || observerHolds.isNotEmpty() ||
            normalizedObserverHolds.isNotEmpty() || !current.verifiedContiguous || current.verifiedNextFrame != exact.frames ||
            retirement.backendRetired(occurrence) || retirement.backendRetirementPending(occurrence) ||
            !terminal.sourceEnded || terminal.identity != occurrence || endpoint.identity != occurrence ||
            endpoint.authority != dev.usbdac.media3.NativeEndpointAuthority.EXACT_SOURCE_LENGTH ||
            endpoint.frame != exact.frames || endpoint.sampleRate != descriptor.sampleRate) return null
        val start = current.verifiedStartFrame ?: return null
        return dev.usbdac.media3.NativeFiniteStartProof(occurrence, endpoint, current.offsetUs,
            current.verifiedNextFrame - start, start)
    }
    override fun nativeRequiresPresentationRetention(): Boolean = source?.backend?.let {
        it.length is NativeBackendLength.ExactKnown && it.origin != "WAVPACK" &&
            it.drainRole != dev.usbdac.media3.NativeDrainRole.VERIFIED_INTEGER_PREDECESSOR
    } == true
    override fun nativeDrainHandoff(): dev.usbdac.media3.NativeDrainHandoff? {
        if (!waitingForPredecessorDrain || !decodedEos || pendingBlock != null || outputBuffer != null || decoded.isNotEmpty() ||
            awaitingResetFormat || pendingReselection != null || observationLeases.any { !it.isAcknowledged() } ||
            observerHolds.isNotEmpty() || normalizedObserverHolds.isNotEmpty()) return null
        val old = source ?: return null
        val next = pendingSource ?: return null
        val oldBackend = old.backend ?: return null
        val nextBackend = next.backend ?: return null
        val oldId = old.backendOwnerOccurrence ?: return null
        val nextId = next.backendOwnerOccurrence ?: return null
        val end = old.terminalStream?.nativeTerminalPosition() ?: return null
        val length = oldBackend.length as? NativeBackendLength.ExactKnown ?: return null
        if (end.identity != oldId || !end.sourceEnded || end.endpoint?.frame != length.frames ||
            !old.verifiedContiguous || old.verifiedNextFrame != length.frames ||
            oldBackend.drainRole != dev.usbdac.media3.NativeDrainRole.VERIFIED_INTEGER_PREDECESSOR ||
            nextBackend.drainRole != dev.usbdac.media3.NativeDrainRole.DEFERRED_PLAIN_TRACKER ||
            oldBackend.numericKind != dev.usbdac.media3.NativePcmNumericKind.SIGNED_MSB_INT32 ||
            nextBackend.numericKind != dev.usbdac.media3.NativePcmNumericKind.IEEE_FLOAT32 ||
            nextBackend.length !is NativeBackendLength.RenderBounded || !nextBackend.requiresActivation ||
            old.backendRetirement?.backendRetired(oldId) != true) return null
        return dev.usbdac.media3.NativeDrainHandoff(oldId, nextId, oldBackend.sampleRate)
    }
    override fun nativePcmLayout(): dev.usbdac.media3.NativePcmLayoutSnapshot? {
        val value = source ?: return null
        val identity = value.occurrence ?: return null
        val layout = value.descriptor?.layout ?: value.backend?.pcmLayout ?: return null
        return dev.usbdac.media3.NativePcmLayoutSnapshot(identity, layout)
    }
    override fun getPositionUs(): Long { updatePosition(); return positionUs }
    override fun hasSkippedSilenceSinceLastCall(): Boolean = false
    override fun setPlaybackParameters(playbackParameters: PlaybackParameters) = sink.setPlaybackParameters(playbackParameters)
    override fun getPlaybackParameters(): PlaybackParameters = sink.playbackParameters
    override fun isReady(): Boolean = sink.hasPendingData() || isSourceReady
    override fun isEnded(): Boolean {
        reapObserverHolds()
        return sinkEnded && observationLeases.all { it.isAcknowledged() } && observerHolds.isEmpty() && normalizedObserverHolds.isEmpty()
    }
    override fun handleMessage(messageType: Int, message: Any?) {
        when (messageType) {
            MSG_SET_VOLUME -> sink.setVolume(message as Float)
            MSG_SET_AUDIO_ATTRIBUTES -> sink.setAudioAttributes(message as AudioAttributes)
            MSG_SET_AUX_EFFECT_INFO -> sink.setAuxEffectInfo(message as AuxEffectInfo)
            MSG_SET_SKIP_SILENCE_ENABLED -> sink.setSkipSilenceEnabled(message as Boolean)
            MSG_SET_AUDIO_SESSION_ID -> sink.setAudioSessionId(message as Int)
            MSG_SET_PREFERRED_AUDIO_DEVICE -> sink.setPreferredDevice(message as AudioDeviceInfo?)
            MSG_SET_VIRTUAL_DEVICE_ID -> sink.setVirtualDeviceId(message as Int)
            MSG_SET_AUDIO_OUTPUT_PROVIDER -> sink.setAudioOutputProvider(message as AudioOutputProvider)
            else -> super.handleMessage(messageType, message)
        }
    }
}
