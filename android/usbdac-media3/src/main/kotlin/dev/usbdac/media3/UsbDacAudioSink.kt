package dev.usbdac.media3

import android.media.AudioDeviceInfo
import androidx.media3.common.AudioAttributes
import androidx.media3.common.AuxEffectInfo
import androidx.media3.common.C
import androidx.media3.common.Format
import androidx.media3.common.MimeTypes
import androidx.media3.common.PlaybackParameters
import androidx.annotation.OptIn
import androidx.media3.common.util.UnstableApi
import androidx.media3.exoplayer.audio.AudioSink
import dev.usbdac.DacException
import dev.usbdac.DacErrorCode
import dev.usbdac.StreamRequest
import dev.usbdac.PcmOutput
import dev.usbdac.StreamEncoding
import java.nio.ByteBuffer
import java.nio.ByteOrder

/** The output was lost after Media3 submitted audio. Seek the decoder before retrying. */
class OutputRecoveryRequiredException(val failure: DacException) : Exception(
    "Output failed; queued audio may be lost. Seek to a confirmed playback position before resuming.", failure
)

// region sink-layout
/**
 * How Media3's PCM maps onto what the output wants. Media3 hands over little-endian PCM in 1, 2, 3 or 4
 * bytes per sample. The output wants the layout of its [dev.usbdac.WriteFormat]: the same, or a wider
 * slot with the sample left-justified (24 bits in a 4-byte slot is the sample shifted left by 8).
 */
class SinkLayout(val inputBytes: Int, val outputBytes: Int, val channels: Int, val rateHz: Int, val counterRateHz: Int,
    val wireToInput: List<Int> = (0 until channels).toList()) {
    val inputFrameBytes: Int get() = inputBytes * channels
    val outputFrameBytes: Int get() = outputBytes * channels
    val needsRepack: Boolean get() = inputBytes != outputBytes || wireToInput.indices.any { wireToInput[it] != it }
}

/**
 * Copies little-endian left-aligned samples without changing source position. A wider slot receives
 * zero low bytes; a narrower slot drops low slot padding, which the caller must validate first.
 */
fun repack(source: ByteBuffer, inputBytes: Int, outputBytes: Int, samples: Int, target: ByteBuffer) {
    var read = source.position()
    val padding = outputBytes - inputBytes
    repeat(samples) {
        repeat(padding.coerceAtLeast(0)) { target.put(0) }
        read += (-padding).coerceAtLeast(0)
        repeat(minOf(inputBytes, outputBytes)) { target.put(source.get(read++)) }
    }
}
// endregion

/**
 * An [AudioSink] that plays Media3's decoded PCM through an [OutputSource]: direct USB when the DAC
 * allows it, otherwise whatever the library's selector chose. It does no processing: no gain, no speed
 * change, no silence skipping. Stereo and mono signed integer PCM, unsigned8 and IEEE float32.
 *
 * Media3 calls it from its playback thread, one call at a time.
 */
@OptIn(UnstableApi::class)
class UsbDacAudioSink(private val outputs: OutputSource) : AudioSink, NativePcmKeyedSink, NativeDrainOutputSource, NativePcmIntervalSink, PcmLayoutSink, PcmLayoutReportSource, SourcePcmPrecisionSink, PcmFrameProgressSource, DsdPcmProvenanceSink, PlayerRolloverSink, PlayerPcmPendingOwnership, PlayerPcmOriginSink, PlayerPcmOriginScopeSink {
    private data class OriginInput(val offer: PlayerPcmOriginOffer, val buffer: ByteBuffer, var trimRetired: Boolean = false)
    private data class OriginPhysicalPending(val segment: PlayerPcmSegment, val disposition: PlayerPcmDisposition,
        val transfer: PlayerPcmOriginTransfer, val offer: PlayerPcmOriginOffer)
    private var originScope: PlayerPcmOriginDeliveryScope? = null
    private var originInput: OriginInput? = null
    private var originLedger: PlayerPcmLedger? = null
    private var originTracker: PlayerPcmOriginTracker? = null
    private val originTransfers = ArrayList<PlayerPcmOriginTransfer>()
    private val originNotifications = ArrayList<() -> Unit>()
    private var originPhysicalPending: OriginPhysicalPending? = null
    private var originTransfersTaken = false
    private var originPhysicalEpoch: Long? = null

    override fun bindOriginDeliveryScope(scope: PlayerPcmOriginDeliveryScope?) {
        if (scope == null && (originLedger != null || originInput != null)) cancelAllOrigins(OriginCancellation.RELEASE)
        originScope = scope
    }
    override fun queryOriginAdmission(format: Format, layout: PcmLayoutDescriptor?, numericKind: NativePcmNumericKind,
        validBits: Int?): PlayerPcmOriginAdmission {
        if (format.sampleMimeType != MimeTypes.AUDIO_RAW || format.sampleRate <= 0 || format.channelCount !in 1..8 ||
            format.encoderDelay != 0 || format.encoderPadding != 0 ||
            (numericKind == NativePcmNumericKind.IEEE_FLOAT32 && (format.pcmEncoding != C.ENCODING_PCM_FLOAT || validBits != null)) ||
            (numericKind == NativePcmNumericKind.SIGNED_MSB_INT32 && (format.pcmEncoding != C.ENCODING_PCM_32BIT || validBits != null && validBits !in 1..32)) ||
            (format.channelCount > 2 && layout == null)) return PlayerPcmOriginAdmission.UNAVAILABLE
        val originOutput = outputs as? PlayerPcmOriginOutputCapability ?: return PlayerPcmOriginAdmission.UNAVAILABLE
        val originSupport = originOutput.queryOriginOutput(format, layout, numericKind, validBits)
        if (originSupport != PlayerPcmOriginAdmission.AVAILABLE) return originSupport
        if (layout != null) {
            val source = outputs as? LayoutAwareOutputSource ?: return PlayerPcmOriginAdmission.UNAVAILABLE
            if (layout.orderedChannels.size != format.channelCount || !formatMatchesNamedLayout(format, layout)) return PlayerPcmOriginAdmission.UNAVAILABLE
            val bits = if (numericKind == NativePcmNumericKind.IEEE_FLOAT32 || validBits == null) 32 else if (validBits <= 16) 16 else if (validBits <= 24) 24 else 32
            val request = if (numericKind == NativePcmNumericKind.IEEE_FLOAT32) StreamRequest.pcmFloat32(format.sampleRate, format.channelCount)
                else StreamRequest.pcm(format.sampleRate, format.channelCount, bits)
            return when (source.layoutSupportAtBoundary(PcmLayoutRequest(request, layout), true)) {
                PcmLayoutSupport.EXACT_CACHED -> PlayerPcmOriginAdmission.AVAILABLE
                PcmLayoutSupport.EXACT_PENDING_NEGOTIATION -> PlayerPcmOriginAdmission.AVAILABLE
                PcmLayoutSupport.UNSUPPORTED -> PlayerPcmOriginAdmission.UNAVAILABLE
            }
        }
        val request = if (numericKind == NativePcmNumericKind.IEEE_FLOAT32) StreamRequest.pcmFloat32(format.sampleRate, format.channelCount)
            else StreamRequest.pcm(format.sampleRate, format.channelCount, if (validBits == null) 32 else if (validBits <= 16) 16 else if (validBits <= 24) 24 else 32)
        return when (outputs.formatSupport(request).support) {
            OutputFormatSupport.DIRECT, OutputFormatSupport.WITH_TRANSCODING -> PlayerPcmOriginAdmission.AVAILABLE
            OutputFormatSupport.UNKNOWN -> PlayerPcmOriginAdmission.WAITING
            OutputFormatSupport.UNSUPPORTED -> PlayerPcmOriginAdmission.UNAVAILABLE
        }
    }

    override fun beginOrigin(offer: PlayerPcmOriginOffer, buffer: ByteBuffer): OriginOfferResult {
        check(playbackThread === Thread.currentThread())
        val numeric = wanted?.numeric ?: return OriginOfferResult.UNAVAILABLE
        val format = wanted?.format ?: return OriginOfferResult.UNAVAILABLE
        if ((nativeTag != null && (nativeTag?.key?.occurrence != offer.occurrence || nativeTag?.buffer !== buffer)) ||
            (dsdTag != null && dsdTag?.buffer !== buffer) || numeric.occurrence != offer.occurrence || format.encoderDelay != 0 || format.encoderPadding != 0 ||
            offer.frameBytes != format.channelCount * 4 || buffer.position() != offer.originalPosition || buffer.limit() != offer.originalLimit ||
            originScope?.admits(offer.occurrence, offer.sourceRange.epoch, numeric.occurrence.descriptorRevision) != true || !offer.permit.mayDeliver())
            return OriginOfferResult.UNAVAILABLE
        originInput?.let { return if (it.offer === offer && it.buffer === buffer) OriginOfferResult.BOUND else OriginOfferResult.BACKPRESSURE }
        var ledger = originLedger
        if (ledger == null) {
            if (transformDependencies.snapshot().isNotEmpty() || transformDependencies.summaries().isNotEmpty()) return OriginOfferResult.UNAVAILABLE
            transformDependencies.cancel(); transformLedgerEpoch = offer.sourceRange.epoch
            transformDependencies = PlayerPcmTransformDependencies(transformLedgerEpoch)
            ledger = PlayerPcmLedger(offer.sourceRange.epoch, offer.frameBytes, initialSourceFrame = offer.sourceRange.start)
            originLedger = ledger; originTracker = PlayerPcmOriginTracker(offer.sourceRange.epoch)
        }
        if (ledger.epoch != offer.sourceRange.epoch || ledger.frameBytes != offer.frameBytes ||
            ledger.sourceCapturedFrames != offer.sourceRange.start) return OriginOfferResult.UNAVAILABLE
        originInput = OriginInput(offer, buffer)
        return OriginOfferResult.BOUND
    }
    override fun retireOriginTrim(offer: PlayerPcmOriginOffer, buffer: ByteBuffer, trimmedFrames: Long): Boolean {
        val input = originInput ?: return false
        if (input.offer !== offer || input.buffer !== buffer || input.trimRetired || trimmedFrames <= 0 || !offer.permit.mayDeliver() ||
            originScope?.admits(offer.occurrence, offer.sourceRange.epoch, offer.occurrence.descriptorRevision) != true) return false
        val bytes = Math.multiplyExact(trimmedFrames, offer.frameBytes.toLong())
        if (bytes > Int.MAX_VALUE || buffer.position().toLong() != offer.originalPosition.toLong() + bytes) return false
        checkNotNull(originLedger).skipSourceFrames(trimmedFrames)
        input.trimRetired = true
        offer.permit.retired(PlayerPcmOriginRetirement(offer, offer.occurrence, offer.sourceRange.epoch,
            PcmFrameRange(offer.sourceRange.start, Math.addExact(offer.sourceRange.start, trimmedFrames), PcmFrameDomain.SOURCE, offer.sourceRange.epoch),
            PlayerPcmOriginDisposition.INTENTIONAL_TRIM, null))
        return true
    }
    override fun takeOriginTransfers(buffer: ByteBuffer): List<PlayerPcmOriginTransfer> {
        if (originInput?.buffer !== buffer) return emptyList()
        originTransfersTaken = true
        return originTransfers.toList().also { originTransfers.clear() }
    }
    private fun settleDeliveredOriginWork() {
        if (!originTransfersTaken) return
        originPhysicalPending?.let { pending ->
            val ledger = checkNotNull(originLedger)
            ledger.retireFirst(pending.segment, pending.disposition)
            val result = PlayerPcmOriginRetirement(pending.offer, pending.offer.occurrence, pending.offer.sourceRange.epoch,
                pending.transfer.sourceRange, PlayerPcmOriginDisposition.PHYSICALLY_ACCEPTED, null)
            pending.offer.permit.retired(result)
            originPhysicalPending = null
        }
        val notifications = originNotifications.toList(); originNotifications.clear(); originTransfersTaken = false
        notifications.forEach { it() }
    }
    override fun endOriginInput(buffer: ByteBuffer) {
        check(originInput?.buffer === buffer && !buffer.hasRemaining() && originTransfers.isEmpty())
        settleDeliveredOriginWork()
        originInput = null
    }
    override fun cancelOrigin(offer: PlayerPcmOriginOffer, reason: OriginCancellation) {
        if (originInput?.offer !== offer) return
        cancelAllOrigins(reason)
    }
    private fun cancelAllOrigins(reason: OriginCancellation) {
        val input = originInput
        originInput = null
        originScope = null
        val notifications = ArrayList<() -> Unit>()
        originPhysicalPending?.let { pending ->
            val result = PlayerPcmOriginRetirement(pending.offer, pending.offer.occurrence, pending.offer.sourceRange.epoch,
                pending.transfer.sourceRange, PlayerPcmOriginDisposition.PHYSICALLY_ACCEPTED, null)
            notifications.add { pending.offer.permit.retired(result) }
        }
        notifications.addAll(originNotifications)
        notifications.addAll(originTracker?.cancel(reason).orEmpty())
        if (input != null) {
            val offer = input.offer
            val bytes = input.buffer.position() - offer.originalPosition
            if (bytes >= 0 && bytes % offer.frameBytes == 0) {
                val start = Math.addExact(offer.sourceRange.start, (bytes / offer.frameBytes).toLong())
                if (start < offer.sourceRange.endExclusive) {
                    val disposition = when (reason) {
                        OriginCancellation.SEEK -> PlayerPcmOriginDisposition.SEEK_CANCELLED
                        OriginCancellation.RELEASE -> PlayerPcmOriginDisposition.RELEASE_CANCELLED
                        OriginCancellation.POLICY -> PlayerPcmOriginDisposition.POLICY_CANCELLED
                    }
                    val result = PlayerPcmOriginRetirement(offer, offer.occurrence, offer.sourceRange.epoch,
                        PcmFrameRange(start, offer.sourceRange.endExclusive, PcmFrameDomain.SOURCE, offer.sourceRange.epoch), disposition, null)
                    notifications.add { offer.permit.retired(result) }
                }
            }
        }
        originPhysicalPending = null; originNotifications.clear(); originTransfers.clear(); originTransfersTaken = false
        var failure: Throwable? = null
        for (notify in notifications) try { notify() } catch (error: Throwable) {
            if (failure == null) failure = error else failure.addSuppressed(error)
        }
        originLedger?.cancel(); originLedger = null; originTracker = null; originPhysicalEpoch = null
        failure?.let { throw it }
    }

    private data class DsdTag(val evidence: DsdConversionSpanEvidence, val buffer: ByteBuffer,
        val firstPcmFrame: Long, val frameCount: Int, val listener: DsdPcmAcceptanceListener,
        val initialPosition: Int = buffer.position(), var accepted: Int = 0, var certain: Boolean = true)
    private var dsdTag: DsdTag? = null
    override fun beginDsdPcmBlock(evidence: DsdConversionSpanEvidence, buffer: ByteBuffer,
        firstPcmFrame: Long, frameCount: Int, listener: DsdPcmAcceptanceListener): Boolean {
        dsdTag?.let { return it.evidence.key == evidence.key && it.buffer === buffer && it.firstPcmFrame == firstPcmFrame && it.frameCount == frameCount && it.listener === listener }
        val format = wanted?.format ?: return false
        if (format.encoderDelay != 0 || format.encoderPadding != 0 || format.pcmEncoding != C.ENCODING_PCM_32BIT ||
            format.sampleRate != evidence.pcmRateHz || format.channelCount !in 1..8 ||
            frameCount <= 0 || firstPcmFrame < evidence.pcmStartFrame || firstPcmFrame - evidence.pcmStartFrame > evidence.pcmFrameCount.toLong() - frameCount ||
            buffer.remaining().toLong() != frameCount.toLong() * format.channelCount * 4) return false
        dsdTag = DsdTag(evidence, buffer, firstPcmFrame, frameCount, listener); return true
    }
    override fun endDsdPcmBlock(key: DsdConversionSpanKey, discardedFrames: Int) {
        val tag = dsdTag ?: return
        require(tag.evidence.key == key && discardedFrames >= 0)
        if (tag.certain) require(tag.accepted + discardedFrames == tag.frameCount)
        dsdTag = null
    }
    override fun abandonDsdPcmBlock(key: DsdConversionSpanKey) {
        val tag = dsdTag ?: return
        if (tag.evidence.key != key) return
        dsdUnavailable(); dsdTag = null
    }
    private fun dsdAccepted(frames: Int) {
        val tag = dsdTag ?: return
        if (active?.selected?.decision?.conversion != null) { dsdUnavailable(); return }
        if (!tag.certain || frames <= 0) return
        if (tag.accepted > tag.frameCount - frames) { tag.certain = false; tag.listener.unavailable(tag.evidence.key); return }
        val start = Math.addExact(tag.firstPcmFrame, tag.accepted.toLong())
        tag.accepted += frames; tag.listener.accepted(tag.evidence.key, start, frames)
    }
    private fun dsdUnavailable() {
        dsdTag?.let { if (it.certain) { it.certain = false; it.listener.unavailable(it.evidence.key) } }
    }
    private data class NativeTag(val key: NativePcmBlockKey, val channel: NativePcmObservationChannel,
        val buffer: ByteBuffer, val initialPosition: Int = buffer.position(), var staged: Int = 0, var accepted: Int = 0,
        var ingested: Int = 0, var transformed: Boolean = false, var acceptanceCertain: Boolean = true)
    private var nativeTag: NativeTag? = null
    override fun supportsNativePcmKeys(): Boolean = true
    override fun beginNativePcmBlock(key: NativePcmBlockKey, channel: NativePcmObservationChannel, buffer: ByteBuffer): Boolean {
        channel.failure()?.let { throw DacException(DacErrorCode.INVALID_STATE, "Observation failed: $it") }
        nativeTag?.let { return it.key == key && it.channel === channel && it.buffer === buffer }
        require(key.occurrence.observerToken == channel.observerToken && key.frameCount > 0 && key.channels in 1..2 &&
            key.sourceValidBits in 1..32 && !key.occurrence.trackId.isNullOrBlank() && key.sampleRate > 0 && key.sourceFrameStart >= 0 &&
            buffer.remaining().toLong() == key.frameCount.toLong() * key.channels * 4)
        if (!channel.hasRetirement(key) && !channel.reserveRetirement(key)) return false
        nativeTag = NativeTag(key, channel, buffer)
        return true
    }
    private fun retireNativeTag(reason: String) {
        val tag = nativeTag ?: return
        nativeTag = null
        tag.channel.retire(tag.key, tag.staged, tag.accepted, reason, tag.acceptanceCertain && !tag.transformed)
    }
    private fun formatMatchesNamedLayout(format: Format, layout: PcmLayoutDescriptor): Boolean {
        if (layout.evidence == PcmLayoutEvidence.TRUSTED_CALLER) return true
        val androidMask = PcmLayouts.androidMask(layout)
        return if (androidMask != null) format.channelMask == androidMask
            else layout.evidence == PcmLayoutEvidence.EAC3_PRESENTATION && format.channelMask == Format.NO_VALUE
    }
    private class Wanted(val format: Format, val request: StreamRequest, val layout: PcmLayoutRequest? = null, val producerToInput: List<Int>? = null, val sourceLayout: PcmLayoutDescriptor? = null, val numeric: PcmNumericDescriptor? = null)
    override fun supportsSourcePcmPrecision(format: Format, layout: PcmLayoutDescriptor, kind: NativePcmNumericKind, validBits: Int?): Boolean {
        if (kind == NativePcmNumericKind.IEEE_FLOAT32) {
            if (validBits != null || layout.evidence !in setOf(PcmLayoutEvidence.DECODER_CHANNEL_LAYOUT, PcmLayoutEvidence.CAF_HEADER, PcmLayoutEvidence.EAC3_PRESENTATION) ||
                format.sampleMimeType != MimeTypes.AUDIO_RAW || format.pcmEncoding != C.ENCODING_PCM_FLOAT ||
                format.channelCount != layout.orderedChannels.size || format.channelCount !in 1..8 ||
                format.sampleRate !in 1..384000 || !formatMatchesNamedLayout(format, layout)) return false
            val source = outputs as? LayoutAwareOutputSource ?: return false
            return source.layoutSupportAtBoundary(PcmLayoutRequest(StreamRequest.pcmFloat32(format.sampleRate, format.channelCount), layout), true) != PcmLayoutSupport.UNSUPPORTED
        }
        if (kind != NativePcmNumericKind.SIGNED_MSB_INT32 || (validBits != null && validBits !in 1..32)) return false
        if (format.sampleMimeType != MimeTypes.AUDIO_RAW || format.pcmEncoding != C.ENCODING_PCM_32BIT ||
            format.channelCount != layout.orderedChannels.size || format.channelCount !in 1..8 ||
            format.sampleRate !in 1..384000 || !formatMatchesNamedLayout(format, layout)) return false
        val source = outputs as? LayoutAwareOutputSource ?: return false
        val containingBits = if (validBits == null) 32 else if (validBits <= 16) 16 else if (validBits <= 24) 24 else 32
        return source.layoutSupportAtBoundary(PcmLayoutRequest(StreamRequest.pcm(format.sampleRate, format.channelCount, containingBits), layout), true) != PcmLayoutSupport.UNSUPPORTED
    }
    private var sourcePrecision: PcmNumericDescriptor? = null
    override fun configureSourcePcmPrecision(evidence: PcmNumericDescriptor) {
        check(inputBuffer == null) { "Previous PCM block is still pending" }
        sourcePrecision = evidence
    }
    private var precisionBlock: Pair<NativePcmOccurrence, ByteBuffer>? = null
    override fun clearSourcePcmPrecision() { sourcePrecision = null; precisionBlock = null }
    override fun beginSourcePcmBlock(occurrence: NativePcmOccurrence, buffer: ByteBuffer) {
        val evidence = wanted?.numeric ?: throw PcmNumericContractException("Numeric evidence was not configured")
        if (evidence.occurrence != occurrence) throw PcmNumericContractException("PCM occurrence contradicts configured numeric evidence")
        val previous = precisionBlock
        if (previous != null && (previous.first != occurrence || previous.second !== buffer))
            throw PcmNumericContractException("PCM block changed before retirement")
        precisionBlock = occurrence to buffer
    }
    override fun finishSourcePcmBlock(buffer: ByteBuffer) {
        if (precisionBlock?.second !== buffer || buffer.hasRemaining()) throw PcmNumericContractException("PCM block retired before acceptance")
        precisionBlock = null
    }

    private var listener: AudioSink.Listener? = null
    private var attributes: AudioAttributes? = null

    // What the renderer asked for last. It becomes the output in use once the old one has played out.
    private var wanted: Wanted? = null
    private var activeOutputToken: Any? = null
    private var playerSuccessor: Any? = null
    private var playerSuccessorRevision = 0L
    private var playerSameSinkTransition = false
    override fun bindPlayerSuccessor(identity: Any?, revision: Long, sameSinkTransition: Boolean) {
        playerSuccessor = identity; playerSuccessorRevision = revision
        playerSameSinkTransition = sameSinkTransition
    }
    private var active: OpenedOutput? = null
        set(value) {
            field = value; activeOutputToken = if (value == null) null else Any()
            intervals.clear(); intervalInvalid = if (retainedNativeControl) false else (intervalPending?.accepted ?: 0) != 0L
        }
    private var activeFormat: Format? = null
    private var activeLayout: PcmLayoutRequest? = null
    private var activeNumeric: PcmNumericDescriptor? = null
    private var activeSourceLayout: PcmLayoutDescriptor? = null
    private var activeWireLayout: PcmLayoutDescriptor? = null
    private var activeSelectedReceipt: dev.usbdac.SelectedPcmLayout? = null
    private var activeProducerToInput: List<Int>? = null
    private var layoutRetirementFailure: Throwable? = null
    override fun pcmLayoutReport(): PcmLayoutReport? {
        val producer = activeLayout?.layout ?: return null
        val numeric = activeLayout?.numeric
        val source = if (numeric != null) numeric.decodedLayout ?: return null else activeSourceLayout ?: return null
        val wire = activeWireLayout ?: return null
        val order = layout?.wireToInput ?: return null
        val frames = layout ?: return null
        val output = active ?: return null
        val physical = output.selected?.decision?.wireFormat
        return PcmLayoutReport(source, producer, wire, java.util.Collections.unmodifiableList(order.toList()), output.output,
            activeLayout?.numeric, frames.inputFrameBytes, frames.outputFrameBytes,
            physical?.bytesPerFrame ?: (output.format.subslotBytes * output.format.channels),
            physical?.sampleRate ?: output.format.sampleRate, physical?.validBits ?: output.format.validBits,
            physical?.encoding ?: output.format.encoding, output.selected?.decision?.conversion, activeSelectedReceipt,
            order.map { checkNotNull(activeProducerToInput).indexOf(it).also { index -> check(index >= 0) } })
    }
    private var playbackThread: Thread? = null
    override fun pcmFrameProgress(): PcmFrameProgress? {
        check(playbackThread === Thread.currentThread()) { "PCM frame progress must be sampled on the playback thread" }
        val out = active ?: return null
        val frames = layout ?: return null
        val wire = out.selected?.decision?.wireFormat
        val wireAccepted = if (out.selected?.decision?.conversion != null) out.selected.wireAcceptedFrames
            else try { out.selected?.stream?.stats()?.framesWritten } catch (_: Exception) { null }
        val sourcePlayed = try { out.output.playedFrames } catch (_: Exception) { null }
        val wirePlayed = try { out.selected?.stream?.playedFrames } catch (_: Exception) { null }
        return PcmFrameProgress(submittedFrames, wireAccepted, frames.rateHz, wire?.sampleRate, sourcePlayed, wirePlayed)
    }
    private var layout: SinkLayout? = null
    private var staging: ByteBuffer? = null

    // Integer PCM is retained byte for byte, including the look-behind for encoder padding.
    private var trimStartBytes = 0L
    private var trimEndBytes = 0
    private var trimBuffer: ByteBuffer? = null
    private var failedTrimSnapshot: Pair<ByteBuffer, PlayerPcmTrimSnapshot>? = null
    private var pendingFormat: Format? = null
    private var receivedFrames = 0L
    private var trimmedStartFrames = 0L

    private var playing = false
    private var endOfStream = false
    private var drainingForSwitch = false

    // Position: where the first frame since the last flush sits on the media timeline.
    private var startMediaTimeUsNeedsInit = true
    private var startMediaTimeUsNeedsSync = false
    private var startMediaTimeUs = 0L
    private var submittedFrames = 0L
    private data class IntervalRecord(val block: NativePcmIntervalBlock, val outputIdentity: Any,
        val outputStart: Long, var outputEnd: Long, var sourceNext: Long, var sealed: Boolean = false)
    private data class IntervalPending(val block: NativePcmIntervalBlock, val buffer: ByteBuffer,
        val initialPosition: Int = buffer.position(), var accepted: Long = 0, var ingested: Long = 0, var captured: Long = 0)
    private data class TransformedInterval(val block: NativePcmIntervalBlock, val outputIdentity: Any,
        val sourceBase: Long, val converterInputBase: Long, val generatedBase: Long,
        var sourceNext: Long, var capturedNext: Long, var sealed: Boolean = false)
    private var transformedInterval: TransformedInterval? = null
    private var retainedNativeControl = false
    private val intervals = LinkedHashMap<NativePcmOccurrence, IntervalRecord>()
    private var intervalPending: IntervalPending? = null
    private var intervalInvalid = false
    private var transformLedgerEpoch = 0L
    private var transformDependencies = PlayerPcmTransformDependencies(transformLedgerEpoch)
    override fun playerTransformDependencies(): List<PlayerPcmTransformDependency> = transformDependencies.snapshot()
    private fun pendingIntervalIsStagedSuccessor(): Boolean {
        val pending = intervalPending ?: return true
        if (!drainingForSwitch || pending.accepted != 0L) return false
        val precision = precisionBlock
        val keyed = nativeTag
        return precision?.let { it.first == pending.block.occurrence && it.second === pending.buffer } == true ||
            keyed?.let { it.key.occurrence == pending.block.occurrence && it.buffer === pending.buffer && it.accepted == 0 } == true
    }
    override fun beginNativeInterval(block: NativePcmIntervalBlock, buffer: ByteBuffer) {
        wanted?.numeric?.let { evidence ->
            if (block.occurrence != evidence.occurrence || block.sampleRate != evidence.sampleRate || block.numericKind != evidence.kind)
                throw PcmNumericContractException("Native interval contradicts configured numeric evidence")
        }
        val pending = intervalPending
        if (pending != null) { if (pending.block != block || pending.buffer !== buffer) intervalInvalid = true; return }
        if (block.sourceStart < 0 || block.frames <= 0 || block.sourceTotal <= 0 || block.sourceStart > block.sourceTotal ||
            block.frames.toLong() > block.sourceTotal - block.sourceStart || block.sampleRate <= 0 || buffer.remaining() <= 0) {
            intervalInvalid = true; return
        }
        intervalPending = IntervalPending(block, buffer)
    }
    private fun recordNativeAcceptance(out: OpenedOutput, frames: SinkLayout, taken: Long, consumedBytes: Int) {
        val pending = intervalPending ?: return
        val block = pending.block
        if (out.selected?.hasPlayerPcmProfile() == true) { intervalInvalid = true; return }
        if (out.selected?.decision?.conversion != null) {
            if (consumedBytes < 0 || consumedBytes % frames.inputFrameBytes != 0) { intervalInvalid = true; return }
            val count = consumedBytes / frames.inputFrameBytes
            val start = Math.addExact(block.sourceStart, pending.ingested)
            val progress = out.selected?.playerPcmTransformProgress()
            if (progress == null || progress.sourceFrames < count) { intervalInvalid = true; return }
            var record = transformedInterval
            if (record == null) {
                val generatedBase = transformDependencies.snapshot().lastOrNull()?.generated?.start ?: progress.generatedFrames
                record = TransformedInterval(block, activeOutputToken ?: run { intervalInvalid = true; return },
                    sourceBase = start, converterInputBase = progress.sourceFrames - count, generatedBase = generatedBase,
                    sourceNext = start, capturedNext = start)
                transformedInterval = record
            }
            if (record.block.occurrence != block.occurrence || record.block.sourceTotal != block.sourceTotal ||
                record.block.sampleRate != block.sampleRate || record.block.rendererOffsetUs != block.rendererOffsetUs || record.sourceNext != start ||
                progress.sourceFrames - count != Math.addExact(record.converterInputBase, start - record.sourceBase)) {
                intervalInvalid = true; return
            }
            pending.ingested = Math.addExact(pending.ingested, count.toLong())
            record.sourceNext = Math.addExact(record.sourceNext, count.toLong())
            if (pending.ingested > block.frames || record.sourceNext > block.sourceTotal) intervalInvalid = true
            return
        }
        if (intervalInvalid || taken < 0 || consumedBytes < 0 || frames.inputBytes != 4 ||
            frames.rateHz != block.sampleRate || frames.counterRateHz != block.sampleRate ||
            consumedBytes.toLong() != taken * frames.inputFrameBytes || pending.accepted + taken > block.frames) { intervalInvalid = true; return }
        if (taken == 0L) return
        val identity = activeOutputToken ?: run { intervalInvalid = true; return }
        if (active !== out) { intervalInvalid = true; return }
        val existing = intervals[block.occurrence]
        val record = if (existing != null) existing else {
            val played = try { out.output.playedFrames } catch (_: Exception) { intervalInvalid = true; return }
            intervals.entries.removeAll { it.value.sealed && it.value.outputEnd <= played }
            if (intervals.size >= 8 || pending.accepted != 0L) { intervalInvalid = true; return }
            val previous = intervals.values.lastOrNull()
            if (previous != null && (!previous.sealed || previous.outputEnd != submittedFrames - taken ||
                    previous.block.sampleRate != block.sampleRate || previous.block.numericKind != block.numericKind)) {
                intervalInvalid = true; return
            }
            IntervalRecord(block, identity, submittedFrames - taken, submittedFrames - taken, block.sourceStart).also { intervals[block.occurrence] = it }
        }
        if (record.sealed || record.outputIdentity !== identity || record.block.sourceTotal != block.sourceTotal ||
            record.block.rendererOffsetUs != block.rendererOffsetUs || record.block.sampleRate != block.sampleRate ||
            record.block.numericKind != block.numericKind || record.sourceNext != block.sourceStart + pending.accepted ||
            record.outputEnd != submittedFrames - taken) { intervalInvalid = true; return }
        if (taken > record.block.sourceTotal - record.sourceNext) { intervalInvalid = true; return }
        try {
            record.sourceNext = Math.addExact(record.sourceNext, taken)
            record.outputEnd = Math.addExact(record.outputEnd, taken)
            pending.accepted = Math.addExact(pending.accepted, taken)
        } catch (_: ArithmeticException) { intervalInvalid = true }
    }
    override fun finishNativeIntervalBlock(buffer: ByteBuffer) {
        val pending = intervalPending ?: return
        val converted = active?.selected?.decision?.conversion != null || retainedNativeControl
        val accounted = if (retainedNativeControl) pending.captured else if (converted) pending.ingested else pending.accepted
        if (pending.buffer !== buffer || accounted != pending.block.frames.toLong()) intervalInvalid = true
        if (converted && !intervalInvalid) transformedInterval?.let { record ->
            if (record.block.occurrence != pending.block.occurrence || record.capturedNext != pending.block.sourceStart) intervalInvalid = true
            else record.capturedNext = Math.addExact(record.capturedNext, pending.block.frames.toLong())
        }
        intervalPending = null
    }
    override fun sealNativeInterval(occurrence: NativePcmOccurrence) {
        transformedInterval?.let { transformed ->
            if (!intervalInvalid && intervalPending == null && transformed.block.occurrence == occurrence &&
                (retainedNativeControl || transformed.outputIdentity === activeOutputToken) &&
                transformed.capturedNext == transformed.block.sourceTotal) transformed.sealed = true
        }
        val record = intervals[occurrence] ?: return
        if (!intervalInvalid && intervalPending == null && record.outputIdentity === activeOutputToken && record.sourceNext == record.block.sourceTotal)
            record.sealed = true
    }
    override fun acceptedNativeInterval(occurrence: NativePcmOccurrence): NativeAcceptedInterval? {
        val record = intervals[occurrence] ?: return null
        if (intervalInvalid || !record.sealed || record.block.sourceStart != 0L || active?.failure != null || record.outputIdentity !== activeOutputToken) return null
        return NativeAcceptedInterval(occurrence, record.outputIdentity, record.outputStart, record.outputEnd,
            record.block.sourceTotal, intervals.values.lastOrNull()?.outputEnd ?: return null,
            record.block.rendererOffsetUs, record.block.sampleRate, record.block.numericKind)
    }
    override fun retainedDsdBlock(): PlayerRetainedDsdBlock? = dsdTag?.takeIf { retainedNativeControl }
        ?.let { PlayerRetainedDsdBlock(it.evidence, it.firstPcmFrame, it.initialPosition) }
    override fun retainedNativeBlock(): PlayerRetainedNativeBlock? = nativeTag?.takeIf { retainedNativeControl && it.transformed }
        ?.let { PlayerRetainedNativeBlock(it.key, it.initialPosition) }
    override fun hasRetainedOriginInput(buffer: ByteBuffer): Boolean = retainedNativeControl && originInput?.buffer === buffer
    override fun advanceRetainedOrigins(frontier: dev.usbdac.PlayerPcmTransformFrontier) {
        transformDependencies.compactFrontier(frontier)
        val ready = originTracker?.advance(frontier).orEmpty()
        if (originTransfers.isEmpty() && originPhysicalPending == null) ready.forEach { it() } else originNotifications.addAll(ready)
    }
    override fun cancelRetainedOrigins(reason: OriginCancellation) { if (originLedger != null || originInput != null) cancelAllOrigins(reason) }
    override fun writeRetainedOrigin(buffer: ByteBuffer, mapping: PlayerPcmFrameMapping, progress: () -> dev.usbdac.PlayerPcmProgress,
        process: (ByteBuffer) -> dev.usbdac.PlayerPcmProcessResult): Boolean {
        val input = checkNotNull(originInput)
        val offer = input.offer
        val ledger = checkNotNull(originLedger)
        val tracker = checkNotNull(originTracker)
        check(retainedNativeControl && input.buffer === buffer && buffer.limit() == offer.originalLimit && offer.permit.mayDeliver() &&
            originScope?.admits(offer.occurrence, offer.sourceRange.epoch, offer.occurrence.descriptorRevision) == true)
        if (originPhysicalPending != null) {
            if (!originTransfersTaken) return false
            settleDeliveredOriginWork()
        } else if (originTransfersTaken) settleDeliveredOriginWork()
        if (originTransfers.isNotEmpty()) return false
        if (!buffer.hasRemaining()) return true
        var segment = ledger.pending().firstOrNull()
        if (segment == null) segment = ledger.capture(PlayerPcmOccurrenceBinding.Native(offer.occurrence), buffer.duplicate(), buffer) ?: return false
        check(segment.originalBuffer === buffer && segment.originalPosition == buffer.position())
        if (!tracker.reserve(offer)) return false
        val operation = try {
            if (mapping.inputSampleBytes != mapping.outputSampleBytes || mapping.wireToInput.indices.any { mapping.wireToInput[it] != it })
                ledger.processMappedIntoTransform(segment, transformDependencies, mapping, currentProgress = progress, nativeBlock = nativeTag?.key, dsdSpan = dsdTag?.evidence?.key, process = process)
            else ledger.processIntoTransform(segment, transformDependencies, currentProgress = progress, nativeBlock = nativeTag?.key, dsdSpan = dsdTag?.evidence?.key, process = process)
        }
            catch (failure: Throwable) { tracker.cancelReservation(); throw failure }
        if (operation == null) { tracker.cancelReservation(); return false }
        val witness = ledger.retainTransformedRange(operation)
        val transfer = PlayerPcmOriginTransfer(witness, offer.occurrence, witness.source)
        check(tracker.register(offer, transfer, operation.receipt) { ledger.settleTransformedRange(witness) })
        ledger.retireFirst(segment, PlayerPcmDisposition.TransformIngestion(transfer.sourceRange, operation))
        buffer.position(Math.addExact(buffer.position(), operation.sourceBytes))
        nativeTag?.let { tag -> tag.transformed = true; tag.ingested = Math.addExact(tag.ingested, operation.sourceBytes / offer.frameBytes) }
        originTransfers.add(transfer); originTransfersTaken = false
        operation.failure?.let { throw it }
        return !buffer.hasRemaining()
    }
    override fun noteRetainedNativeInput(buffer: ByteBuffer, completed: Boolean) {
        if (!retainedNativeControl) return
        nativeTag?.let { tag ->
            if (tag.buffer !== buffer || buffer.position() < tag.initialPosition) { intervalInvalid = true; return }
            val bytes = buffer.position() - tag.initialPosition
            val frame = tag.key.channels * 4
            if (bytes % frame != 0 || bytes / frame > tag.key.frameCount) { intervalInvalid = true; return }
            tag.staged = bytes / frame
            if (completed) { if (tag.staged != tag.key.frameCount) intervalInvalid = true else retireNativeTag("retained_transform") }
        }
        val pending = intervalPending ?: return
        if (pending.buffer !== buffer || buffer.position() < pending.initialPosition) { intervalInvalid = true; return }
        val bytes = buffer.position() - pending.initialPosition
        val frameBytes = (wanted?.format?.channelCount ?: 0) * 4
        if (frameBytes <= 0 || bytes % frameBytes != 0 || bytes / frameBytes > pending.block.frames) { intervalInvalid = true; return }
        pending.captured = (bytes / frameBytes).toLong()
    }
    override fun retainedNativeSourceTerminal(occurrence: NativePcmOccurrence): NativeRetainedSourceTerminal? {
        val record = transformedInterval ?: return null
        if (!retainedNativeControl || intervalInvalid || !record.sealed || record.block.occurrence != occurrence ||
            record.capturedNext != record.block.sourceTotal) return null
        return NativeRetainedSourceTerminal(occurrence, record.block.sourceTotal, record.sourceBase,
            record.block.sourceTotal - record.sourceBase, record.block.sampleRate, record.block.rendererOffsetUs)
    }

    override fun playerTransformedNativeProgress(): NativeTransformedPcmProgress? {
        val record = transformedInterval ?: return null
        val out = active ?: return null
        val progress = out.selected?.playerPcmTransformProgress() ?: return null
        val accepted = progress.acceptedWireFrames ?: return null
        val played = progress.playedWireFrames ?: return null
        if (intervalInvalid || out.failure != null || record.outputIdentity !== activeOutputToken ||
            progress.transformPoisoned || played > accepted) return null
        return NativeTransformedPcmProgress(record.block.occurrence, record.outputIdentity, progress.sourceFrames,
            progress.generatedFrames, accepted, played, progress.wireRate, progress.outputEpoch)
    }

    override fun playerTransformedNativeTerminal(occurrence: NativePcmOccurrence): NativeTransformedPcmTerminal? {
        val record = transformedInterval ?: return null
        val out = active ?: return null
        val progress = out.selected?.playerPcmTransformProgress() ?: return null
        val accepted = progress.acceptedWireFrames ?: return null
        val played = progress.playedWireFrames ?: return null
        if (intervalInvalid || out.failure != null || !record.sealed || record.block.occurrence != occurrence ||
            record.outputIdentity !== activeOutputToken || progress.outputEpoch != 0L || record.converterInputBase != 0L || record.generatedBase != 0L ||
            progress.sourceFrames != record.block.sourceTotal - record.sourceBase ||
            !progress.tailComplete || !progress.targetDrainRequested || progress.pendingWireFrames != 0 ||
            progress.globalAcceptedWireFrames != progress.generatedFrames || accepted != progress.generatedFrames || played > accepted) return null
        return NativeTransformedPcmTerminal(occurrence, record.outputIdentity, record.sourceNext, record.block.sampleRate,
            progress.generatedFrames, progress.wireRate, accepted, played, progress.outputEpoch, record.block.rendererOffsetUs,
            sourceStartFrame = record.sourceBase, sourceEndFrame = record.block.sourceTotal,
            playableFrames = record.block.sourceTotal - record.sourceBase)
    }

    override fun nativeDrainOutput(): NativeDrainOutput? {
        val out = active ?: return null
        if (out.selected?.decision?.conversion != null) return null
        val frames = layout ?: return null
        val configured = activeFormat ?: return null
        val exactInteger = activeLayout?.numeric?.let { numeric ->
            numeric.kind == NativePcmNumericKind.SIGNED_MSB_INT32 && out.request.bitDepth == numeric.containingBits &&
                out.format.validBits >= numeric.containingBits && frames.outputBytes in 2..4
        } == true
        if (out.failure != null || submittedFrames <= 0 || frames.inputBytes != 4 ||
            (!exactInteger && (frames.outputBytes != 4 || out.format.validBits != 32)) || frames.rateHz != frames.counterRateHz ||
            configured.encoderDelay != 0 || configured.encoderPadding != 0 ||
            out.format.encoding != out.request.encoding ||
            (out.selected?.decision?.processing != null && out.selected?.decision?.conversion == null)) return null
        val kind = when (out.request.encoding) {
            StreamEncoding.PCM -> NativePcmNumericKind.SIGNED_MSB_INT32
            StreamEncoding.PCM_FLOAT32 -> NativePcmNumericKind.IEEE_FLOAT32
            else -> return null
        }
        val latency: Long; val played: Long
        try { latency = out.output.latencyFrames; played = out.output.playedFrames } catch (_: Exception) { return null }
        if (latency <= 0 || latency > submittedFrames || played < 0 || played > submittedFrames) return null
        return NativeDrainOutput(checkNotNull(activeOutputToken), submittedFrames, latency, frames.rateHz, kind, played)
    }
    private var inputBuffer: ByteBuffer? = null
    private var plainInputStart = 0
    private var plainInputStartSubmitted = 0L
    private var plainAcceptanceUncertain = false

    // region sink-support
    override fun supportsFormat(format: Format): Boolean = getFormatSupport(format) != AudioSink.SINK_FORMAT_UNSUPPORTED

    override fun getFormatSupport(format: Format): Int {
        val bits = bitDepthOf(format.pcmEncoding)
        if (format.sampleMimeType != MimeTypes.AUDIO_RAW || bits == null ||
            format.channelCount !in 1..2 || format.sampleRate <= 0) return AudioSink.SINK_FORMAT_UNSUPPORTED
        val request = requestOf(format, bits)
        return when (outputs.formatSupport(request).support) {
            OutputFormatSupport.UNSUPPORTED -> AudioSink.SINK_FORMAT_UNSUPPORTED
            OutputFormatSupport.DIRECT -> AudioSink.SINK_FORMAT_SUPPORTED_DIRECTLY
            OutputFormatSupport.WITH_TRANSCODING, OutputFormatSupport.UNKNOWN -> AudioSink.SINK_FORMAT_SUPPORTED_WITH_TRANSCODING
        }
    }
    override fun supportsPcmLayout(format: Format, layout: PcmLayoutDescriptor): Boolean {
        if (format.sampleMimeType != MimeTypes.AUDIO_RAW || format.channelCount != layout.orderedChannels.size ||
            format.channelCount !in 1..8 || format.sampleRate !in 1..384000 ||
            layout.evidence !in setOf(PcmLayoutEvidence.WAVE_HEADER, PcmLayoutEvidence.CAF_HEADER, PcmLayoutEvidence.DECODER_CHANNEL_LAYOUT, PcmLayoutEvidence.TRUSTED_CALLER, PcmLayoutEvidence.EAC3_PRESENTATION) ||
            !formatMatchesNamedLayout(format, layout) ||
            format.pcmEncoding !in setOf(C.ENCODING_PCM_16BIT, C.ENCODING_PCM_24BIT, C.ENCODING_PCM_32BIT)) return false
        val source = outputs as? LayoutAwareOutputSource ?: return false
        val bits = bitDepthOf(format.pcmEncoding) ?: return false
        return source.layoutSupportAtBoundary(PcmLayoutRequest(requestOf(format, bits), layout), false) != PcmLayoutSupport.UNSUPPORTED
    }

    private fun requestOf(format: Format, bits: Int): StreamRequest = when (format.pcmEncoding) {
        C.ENCODING_PCM_8BIT -> StreamRequest.pcmU8(format.sampleRate, format.channelCount)
        C.ENCODING_PCM_FLOAT -> StreamRequest.pcmFloat32(format.sampleRate, format.channelCount)
        else -> StreamRequest.pcm(format.sampleRate, format.channelCount, bits)
    }

    private fun bitDepthOf(pcmEncoding: Int): Int? = when (pcmEncoding) {
        C.ENCODING_PCM_8BIT -> 8
        C.ENCODING_PCM_FLOAT -> 32
        C.ENCODING_PCM_16BIT -> 16
        C.ENCODING_PCM_24BIT -> 24
        C.ENCODING_PCM_32BIT -> 32
        else -> null
    }
    // endregion

    // region sink-configure
    override fun configure(audioSinkConfig: AudioSink.AudioSinkConfig) = configureInternal(audioSinkConfig, null)
    override fun configurePcmLayout(config: AudioSink.AudioSinkConfig, layout: PcmLayoutDescriptor) = configureInternal(config, layout)
    private fun configureInternal(audioSinkConfig: AudioSink.AudioSinkConfig, sourceLayout: PcmLayoutDescriptor?) {
        val owner = playbackThread
        check(owner == null || owner === Thread.currentThread()) { "PCM sink moved between playback threads" }
        playbackThread = Thread.currentThread()
        val format = audioSinkConfig.format
        if (nativeTag != null) throw AudioSink.ConfigurationException("Pending keyed PCM block", format)
        if ((sourceLayout != null || activeLayout != null) && (inputBuffer != null || (trimBuffer?.position() ?: 0) > trimEndBytes))
            throw AudioSink.ConfigurationException("Previous mapped PCM is still pending", format)
        val mapping = audioSinkConfig.outputChannelMapping?.let { value -> List(value.length()) { value[it] } }
        if (sourceLayout == null) {
            if (mapping != null && (mapping.size != format.channelCount || mapping.indices.any { mapping[it] != it })) {
                throw AudioSink.ConfigurationException("channel remapping is not supported", format)
            }
        }
        val bits = bitDepthOf(format.pcmEncoding)
        if (format.sampleMimeType != MimeTypes.AUDIO_RAW || bits == null || (sourceLayout == null && format.channelCount !in 1..2)) {
            throw AudioSink.ConfigurationException("not supported Type I PCM in one or two channels", format)
        }
        val numeric = sourcePrecision
        sourcePrecision = null // Evidence is single-use for this configuration.
        if (numeric != null && (numeric.sampleRate != format.sampleRate || numeric.channels != format.channelCount ||
            numeric.layout != sourceLayout || format.pcmEncoding != (if (numeric.kind == NativePcmNumericKind.IEEE_FLOAT32) C.ENCODING_PCM_FLOAT else C.ENCODING_PCM_32BIT)))
            throw AudioSink.ConfigurationException("PCM numeric evidence disagrees with format or layout", format)
        val producerToInput = if (sourceLayout != null) mapping ?: (0 until format.channelCount).toList() else null
        if (sourceLayout != null && sourceLayout.orderedChannels.size != format.channelCount)
            throw AudioSink.ConfigurationException("PCM layout channel count mismatch", format)
        if (producerToInput != null && (producerToInput.size != format.channelCount || producerToInput.toSet() != (0 until format.channelCount).toSet()))
            throw AudioSink.ConfigurationException("PCM mapping must be a full permutation", format)
        val producerLayout = if (sourceLayout != null) PcmLayoutDescriptor(checkNotNull(producerToInput).mapIndexed { index, source ->
            sourceLayout.orderedChannels[source].copy(index = index)
        }, sourceLayout.evidence, sourceLayout.descriptorRevision) else null
        val selectedRequest = if (producerLayout != null && numeric?.kind == NativePcmNumericKind.SIGNED_MSB_INT32)
            StreamRequest.pcm(format.sampleRate, format.channelCount, numeric.containingBits)
        else requestOf(format, bits)
        if (producerLayout != null) {
            if (format.sampleMimeType != MimeTypes.AUDIO_RAW || format.channelCount !in 1..8 ||
                !formatMatchesNamedLayout(format, producerLayout) ||
                (outputs as? LayoutAwareOutputSource)?.layoutSupportAtBoundary(PcmLayoutRequest(selectedRequest, producerLayout, numeric), numeric != null) == PcmLayoutSupport.UNSUPPORTED ||
                outputs !is LayoutAwareOutputSource)
                throw AudioSink.ConfigurationException("PCM layout unsupported", format)
        }
        if (format.sampleRate <= 0 || format.encoderDelay < 0 || format.encoderPadding < 0 ||
            format.encoderPadding.toLong() * format.channelCount * (bits / 8) > MAX_PADDING_BYTES) {
            throw AudioSink.ConfigurationException("invalid sample rate or encoder trim", format)
        }
        val paddingBytes = format.encoderPadding.toLong() * format.channelCount * (bits / 8)
        if ((outputs is PlayerRolloverOutputSource || outputs is PlayerPcmOutputConfiguration) && paddingBytes > 8L * 1024 * 1024)
            throw AudioSink.ConfigurationException("pcmContinuityCapacityUnavailable: end padding", format)
        (outputs as? PlayerPcmOutputConfiguration)?.stage(audioSinkConfig, producerLayout, numeric)
        // Renderer output-format changes configure every stream, including decoder reuse.
        layout?.let { old -> receivedFrames -= (trimBuffer?.position() ?: 0) / old.inputFrameBytes }
        trimBuffer = null
        pendingFormat = format
        // Nothing is opened here. The output opens in handleBuffer, after the one in use has played out.
        wanted = Wanted(format, selectedRequest, producerLayout?.let { PcmLayoutRequest(selectedRequest, it, numeric) }, producerToInput, sourceLayout, numeric)
    }
    // endregion

    // region sink-handle-buffer
    override fun handleBuffer(buffer: ByteBuffer, presentationTimeUs: Long, encodedAccessUnitCount: Int): Boolean = try {
        handleBufferInternal(buffer, presentationTimeUs, encodedAccessUnitCount)
    } catch (error: Throwable) {
        val failed = active
        val progress = failed?.selected?.playerPcmTransformProgress()
        val convertedTransfer = failed?.selected?.decision?.conversion != null && progress != null &&
            !progress.transformPoisoned && progress.acceptedWireFrames != null
        val framewiseTransfer = failed?.selected?.decision?.conversion == null && !plainAcceptanceUncertain && nativeTag?.acceptanceCertain != false
        val transferable = failed?.failure != null && (convertedTransfer || framewiseTransfer)
        if (!transferable) {
            intervalInvalid = true
            dsdUnavailable()
            try { retireNativeTag("error") } catch (retirement: Throwable) { error.addSuppressed(retirement) }
        }
        throw error
    }
    private fun handleBufferInternal(buffer: ByteBuffer, presentationTimeUs: Long, encodedAccessUnitCount: Int): Boolean {
        check(playbackThread === Thread.currentThread()) { "PCM sink writes must run on the playback thread" }
        require(inputBuffer == null || buffer === inputBuffer)
        dsdTag?.let { require(it.buffer === buffer) { "DSD PCM buffer changed during retry" } }
        wanted?.numeric?.let { evidence ->
            val binding = precisionBlock
            if (binding == null || binding.first != evidence.occurrence || binding.second !== buffer)
                throw PcmNumericContractException("Missing or stale PCM block binding")
        }
        nativeTag?.let { tag ->
            require(buffer === tag.buffer) { "Keyed PCM buffer changed during a retry" }
            wanted?.numeric?.let { evidence ->
                if (evidence.occurrence != tag.key.occurrence || evidence.kind != tag.key.numericKind ||
                    evidence.sampleRate != tag.key.sampleRate || evidence.channels != tag.key.channels ||
                    (evidence.validBits != null && evidence.validBits != tag.key.sourceValidBits))
                    throw PcmNumericContractException("PCM block key contradicts numeric evidence")
            }
            val format = checkNotNull(wanted).format
            val expectedEncoding = if (tag.key.numericKind == NativePcmNumericKind.IEEE_FLOAT32) C.ENCODING_PCM_FLOAT else C.ENCODING_PCM_32BIT
            if (format.sampleMimeType != MimeTypes.AUDIO_RAW || format.pcmEncoding != expectedEncoding ||
                format.encoderDelay != 0 || format.encoderPadding != 0 || format.sampleRate != tag.key.sampleRate ||
                format.channelCount != tag.key.channels)
                throw AudioSink.ConfigurationException("Keyed attribution requires matching 32-bit PCM without sink trim", format)
        }
        if (inputBuffer == null && buffer.hasRemaining()) wanted?.numeric?.let { evidence ->
            val frameBytes = evidence.storageBytes * evidence.channels
            if (buffer.remaining() % frameBytes != 0)
                throw PcmNumericContractException("PCM block geometry contradicts its descriptor")
            validatePcmNumericBlock(evidence, buffer, buffer.remaining() / frameBytes)
        }
        if (!applyPendingConfiguration()) return false
        if (active == null && wanted?.let { next ->
                (outputs as? PlayerRolloverOutputSource)?.playerOutputReady(next.request, next.layout, playerSuccessor, playerSuccessorRevision) == false
            } == true) return false
        val out = active ?: openOutput()
        if ((outputs as? PlayerRolloverOutputSource)?.playerGainReady(out) == false) return false
        val frames = layout!!
        nativeTag?.let { tag ->
            val format = checkNotNull(wanted).format
            val float = tag.key.numericKind == NativePcmNumericKind.IEEE_FLOAT32
            val expectedEncoding = if (float) C.ENCODING_PCM_FLOAT else C.ENCODING_PCM_32BIT
            val wireEncoding = if (float) StreamEncoding.PCM_FLOAT32 else StreamEncoding.PCM
            if (format.pcmEncoding != expectedEncoding || format.encoderDelay != 0 || format.encoderPadding != 0 ||
                frames.inputBytes != 4 || frames.channels != tag.key.channels ||
                frames.rateHz != tag.key.sampleRate || frames.counterRateHz != frames.rateHz ||
                out.request.encoding != wireEncoding || out.format.encoding != wireEncoding ||
                (out.format.validBits != 32 && !(activeLayout?.numeric?.let { numeric ->
                    numeric.kind == NativePcmNumericKind.SIGNED_MSB_INT32 && out.format.validBits >= numeric.containingBits &&
                        out.request.bitDepth == numeric.containingBits && frames.outputBytes in 2..4
                } == true)) ||
                (out.selected?.decision?.processing != null && out.selected?.decision?.conversion == null))
                throw AudioSink.ConfigurationException("Keyed attribution requires unchanged numeric encoding and producer geometry", format)
        }
        pendingFormat?.let { format ->
            // The previous handleBuffer returned true only after all non-padding bytes were written.
            trimStartBytes = format.encoderDelay.toLong() * frames.inputFrameBytes
            trimEndBytes = Math.multiplyExact(format.encoderPadding, frames.inputFrameBytes)
            trimBuffer = ByteBuffer.allocateDirect(maxOf(STAGING_BYTES, trimEndBytes + STAGING_BYTES))
                .order(ByteOrder.LITTLE_ENDIAN)
            pendingFormat = null
            endOfStream = false
        }

        if (startMediaTimeUsNeedsInit) {
            startMediaTimeUs = maxOf(0L, presentationTimeUs)
            startMediaTimeUsNeedsSync = false
            startMediaTimeUsNeedsInit = false
        }
        if (inputBuffer == null) {
            // The first time this buffer is offered. Check that it follows the audio written so far.
            if (!buffer.hasRemaining()) return true
            val expectedUs = startMediaTimeUs + durationUs(receivedFrames - trimmedStartFrames, frames.rateHz)
            if (!startMediaTimeUsNeedsSync && Math.abs(expectedUs - presentationTimeUs) > 200_000) {
                listener?.onAudioSinkError(AudioSink.UnexpectedDiscontinuityException(presentationTimeUs, expectedUs))
                startMediaTimeUsNeedsSync = true
            }
            if (startMediaTimeUsNeedsSync) {
                startMediaTimeUs += presentationTimeUs - expectedUs
                startMediaTimeUsNeedsSync = false
                if (presentationTimeUs != expectedUs) listener?.onPositionDiscontinuity()
            }
            inputBuffer = buffer
            plainInputStart = buffer.position()
            plainInputStartSubmitted = submittedFrames
            plainAcceptanceUncertain = false
        }

        out.failure?.let { failure ->
            // The DAC went away or the stream failed. While playing that is an error; while paused, wait for the
            // host's seek/flush, which discards the failed output and rebases the decoder.
            if (playing) throw writeFailure(failure)
            return false
        }
        val done = try {
            pumpPlayerOutput(out)
            advanceOriginFrontiers(out)
            if (originInput != null) writeOrigin(out, frames, buffer) else writeTrimmed(out, frames, buffer)
        } catch (error: DacException) {
            out.failure = error
            throw writeFailure(error)
        }
        if (done) {
            nativeTag?.let { tag ->
                check(tag.staged == tag.key.frameCount && (if (tag.transformed) tag.ingested == tag.staged else tag.accepted == tag.staged)) {
                    "Keyed PCM retired before full ownership settlement"
                }
                retireNativeTag(if (tag.transformed) "transform_ingested" else "consumed")
            }
            inputBuffer = null
        }
        return done
    }
    // endregion

    /** Holds the track's final padding without rounding, gain, or float conversion. */
    private fun writeTrimmed(out: OpenedOutput, frames: SinkLayout, buffer: ByteBuffer): Boolean {
        require(buffer.remaining() % frames.inputFrameBytes == 0) { "partial PCM frame" }
        if (trimStartBytes > 0) {
            val skipped = minOf(trimStartBytes, buffer.remaining().toLong()).toInt()
            buffer.position(buffer.position() + skipped)
            trimStartBytes -= skipped
            receivedFrames += skipped / frames.inputFrameBytes
            trimmedStartFrames += skipped / frames.inputFrameBytes
        }
        val held = checkNotNull(trimBuffer)
        fun pump(): Boolean {
            held.flip()
            val fullLimit = held.limit()
            val playable = (held.remaining() - trimEndBytes).coerceAtLeast(0)
            held.limit(held.position() + playable)
            val beforePosition = held.position()
            val beforeFrames = submittedFrames
            var blocked = false
            try {
                if (playable > 0) write(out, frames, held)
                blocked = held.hasRemaining()
                return !blocked
            } finally {
                // Preserve unconsumed playable bytes followed by padding even if
                // a write throws after advancing the converter's input position.
                val consumed = held.position() - beforePosition
                val accepted = submittedFrames - beforeFrames
                held.limit(fullLimit)
                held.compact()
                if (playable > 0) recordNativeAcceptance(out, frames, accepted, consumed)
            }
        }
        if (!pump()) return false
        if (!buffer.hasRemaining()) return true
        val targetFrames = out.output.writableBytes / frames.outputFrameBytes
        var budget = (targetFrames.toLong() * frames.inputFrameBytes + trimEndBytes - held.position()).coerceAtLeast(0)
        while (buffer.hasRemaining() && budget > 0) {
            val count = minOf(buffer.remaining().toLong(), held.remaining().toLong(), budget)
                .toInt() / frames.inputFrameBytes * frames.inputFrameBytes
            if (count == 0) break
            val oldLimit = buffer.limit()
            buffer.limit(buffer.position() + count)
            held.put(buffer)
            buffer.limit(oldLimit)
            nativeTag?.let { it.staged += count / frames.inputFrameBytes }
            receivedFrames += count / frames.inputFrameBytes
            budget -= count
            if (!pump()) return false
        }
        return !buffer.hasRemaining()
    }

    private fun advanceOriginFrontiers(out: OpenedOutput) {
        val frontier = out.selected?.playerPcmTransformFrontier()
            ?: (out.output as? dev.usbdac.PlayerPcmOriginProcessor)?.originTransformFrontier() ?: return
        transformDependencies.compactFrontier(frontier)
        val ready = originTracker?.advance(frontier).orEmpty()
        if (originTransfers.isEmpty() && originPhysicalPending == null) ready.forEach { it() }
        else originNotifications.addAll(ready)
    }

    /** Native origin ingestion reads only ledger-owned source slots, never a copied alias in trim storage. */
    private fun writeOrigin(out: OpenedOutput, frames: SinkLayout, buffer: ByteBuffer): Boolean {
        val input = checkNotNull(originInput)
        val offer = input.offer
        val ledger = checkNotNull(originLedger)
        val selected = out.selected
        val endpointProcessor = out.output as? dev.usbdac.PlayerPcmOriginProcessor
        val contextual = out.output as? PlayerPcmOutputWriteContext
        check(input.buffer === buffer && buffer.limit() == offer.originalLimit && offer.permit.mayDeliver() &&
            originScope?.admits(offer.occurrence, offer.sourceRange.epoch, offer.occurrence.descriptorRevision) == true)
        if (originPhysicalPending != null) {
            if (!originTransfersTaken) return false
            settleDeliveredOriginWork()
        } else if (originTransfersTaken) settleDeliveredOriginWork()
        if (originTransfers.isNotEmpty()) return false
        if (!buffer.hasRemaining()) return true
        var segment = ledger.pending().firstOrNull()
        if (segment == null) {
            segment = ledger.capture(PlayerPcmOccurrenceBinding.Native(offer.occurrence), buffer.duplicate(), buffer) ?: return false
            nativeTag?.let { tag -> tag.staged = Math.addExact(tag.staged, segment.sizeBytes / frames.inputFrameBytes) }
        }
        check(segment.originalBuffer === buffer && segment.originalPosition == buffer.position())
        val converter = selected?.playerPcmTransformProgress() ?: endpointProcessor?.originTransformProgress()
        if (converter != null) {
            val tracker = checkNotNull(originTracker)
            if (!tracker.reserve(offer)) return false
            val mapping = PlayerPcmFrameMapping(frames.inputBytes, frames.outputBytes, frames.channels, frames.wireToInput.toList())
            val process: (ByteBuffer) -> dev.usbdac.PlayerPcmProcessResult = { bytes ->
                if (selected != null) selected.playerProcessPcm(bytes) else {
                    val contextTarget = checkNotNull(contextual)
                    physicalWriteSequence = Math.addExact(physicalWriteSequence, 1L)
                    val pts = PlayerPcmLedger.timestampUs(startMediaTimeUs, submittedFrames, frames.rateHz)
                    contextTarget.bindPlayerPcmWrite(PcmTargetWriteContext(bytes, checkNotNull(activeOutputToken), segment.slot,
                        Math.multiplyExact(segment.slotOffset / frames.inputFrameBytes, frames.outputFrameBytes), physicalWriteSequence,
                        submittedFrames, bytes.remaining() / frames.outputFrameBytes, frames.outputFrameBytes, frames.rateHz,
                        startMediaTimeUs, pts, PcmWriteStorageAuthority.LEDGER_OWNED, activeNumeric?.occurrence, activeNumeric, activeWireLayout))
                    checkNotNull(endpointProcessor).processOwnedPcm(bytes)
                }
            }
            val operation = try {
                if (frames.needsRepack) ledger.processMappedIntoTransform(segment, transformDependencies, mapping,
                    currentProgress = { selected?.playerPcmTransformProgress() ?: checkNotNull(endpointProcessor).originTransformProgress() }, nativeBlock = nativeTag?.key,
                    dsdSpan = dsdTag?.evidence?.key, process = process)
                else ledger.processIntoTransform(segment, transformDependencies,
                    currentProgress = { selected?.playerPcmTransformProgress() ?: checkNotNull(endpointProcessor).originTransformProgress() }, nativeBlock = nativeTag?.key,
                    dsdSpan = dsdTag?.evidence?.key, process = process)
            } catch (failure: Throwable) {
                tracker.cancelReservation(); throw failure
            }
            if (operation == null) { tracker.cancelReservation(); return false }
            val witness = ledger.retainTransformedRange(operation)
            val transfer = PlayerPcmOriginTransfer(witness, offer.occurrence, witness.source)
            check(tracker.register(offer, transfer, operation.receipt) { ledger.settleTransformedRange(witness) })
            ledger.retireFirst(segment, PlayerPcmDisposition.TransformIngestion(transfer.sourceRange, operation))
            val consumed = operation.sourceBytes
            nativeTag?.let { tag -> tag.transformed = true; tag.ingested = Math.addExact(tag.ingested, consumed / frames.inputFrameBytes) }
            if (dsdTag != null) dsdUnavailable()
            buffer.position(Math.addExact(buffer.position(), consumed))
            submittedFrames = Math.addExact(submittedFrames, (consumed / frames.inputFrameBytes).toLong())
            recordNativeAcceptance(out, frames, (consumed / frames.inputFrameBytes).toLong(), consumed)
            originTransfers.add(transfer); originTransfersTaken = false
            operation.failure?.let { throw it }
        } else {
            if (selected == null) {
                val contextTarget = contextual ?: throw DacException(DacErrorCode.UNSUPPORTED, "PCM origin physical receipt unavailable")
                val mapping = PlayerPcmFrameMapping(frames.inputBytes, frames.outputBytes, frames.channels, frames.wireToInput.toList())
                val tag = nativeTag
                val reservation = tag?.channel?.reserveAccepted(tag.key, Math.addExact(tag.key.sourceFrameStart, tag.accepted.toLong()),
                    segment.sizeBytes / frames.inputFrameBytes, frames.inputFrameBytes,
                    buffer.duplicate().apply { limit(position() + segment.sizeBytes) })
                if (tag != null && reservation == null) return false
                val operation = try { ledger.writeContextual(segment, mapping, out.output, contextTarget, checkNotNull(activeOutputToken),
                    submittedFrames, startMediaTimeUs, frames.rateHz, activeNumeric, activeWireLayout) } catch (failure: Throwable) {
                    if (reservation != null && !reservation.completed.get()) { tag!!.channel.cancel(reservation); tag.acceptanceCertain = false }
                    throw failure
                }
                if (operation == null) { if (reservation != null) tag!!.channel.cancel(reservation); return false }
                val bytes = operation.sourceBytes
                if (reservation != null) { tag!!.channel.commit(reservation, bytes / frames.inputFrameBytes); tag.accepted += bytes / frames.inputFrameBytes }
                val witness = ledger.ownedPrefix(segment, bytes)
                val transfer = PlayerPcmOriginTransfer(witness, offer.occurrence, witness.source)
                buffer.position(Math.addExact(buffer.position(), bytes))
                submittedFrames = Math.addExact(submittedFrames, (bytes / frames.inputFrameBytes).toLong())
                dsdAccepted(bytes / frames.inputFrameBytes)
                recordNativeAcceptance(out, frames, (bytes / frames.inputFrameBytes).toLong(), bytes)
                originPhysicalPending = OriginPhysicalPending(segment, PlayerPcmDisposition.ContextualPhysicalAcceptance(transfer.sourceRange, operation), transfer, offer)
                originTransfers.add(transfer); originTransfersTaken = false
                operation.failure?.let { throw it }
                return !buffer.hasRemaining()
            }
            val stream = selected.stream ?: throw DacException(DacErrorCode.UNSUPPORTED, "PCM origin physical receipt unavailable")
            val epoch = stream.playerPhysicalEpoch()
            if (originPhysicalEpoch == null) { ledger.bindPhysicalEpoch(epoch); originPhysicalEpoch = epoch }
            check(originPhysicalEpoch == epoch)
            val tag = nativeTag
            val reservation = tag?.channel?.reserveAccepted(tag.key, Math.addExact(tag.key.sourceFrameStart, tag.accepted.toLong()),
                segment.sizeBytes / frames.inputFrameBytes, frames.inputFrameBytes,
                buffer.duplicate().apply { limit(position() + segment.sizeBytes) })
            if (tag != null && reservation == null) return false
            val operation = try {
                if (frames.needsRepack) ledger.writeMappedFramePreserving(segment, frames.inputBytes,
                    frames.outputBytes, frames.channels, frames.wireToInput.toList(), selected::playerPhysicalWrite)
                else ledger.writeFramePreserving(segment, selected::playerPhysicalWrite)
            } catch (failure: Throwable) {
                if (reservation != null && !reservation.completed.get()) { tag!!.channel.cancel(reservation); tag.acceptanceCertain = false }
                throw failure
            }
            if (operation == null) { if (reservation != null) tag!!.channel.cancel(reservation); return false }
            val bytes = operation.sourceBytes
            if (reservation != null) { tag!!.channel.commit(reservation, bytes / frames.inputFrameBytes); tag.accepted += bytes / frames.inputFrameBytes }
            val witness = ledger.ownedPrefix(segment, bytes)
            val transfer = PlayerPcmOriginTransfer(witness, offer.occurrence, witness.source)
            buffer.position(Math.addExact(buffer.position(), bytes))
            submittedFrames = Math.addExact(submittedFrames, (bytes / frames.inputFrameBytes).toLong())
            dsdAccepted(bytes / frames.inputFrameBytes)
            recordNativeAcceptance(out, frames, (bytes / frames.inputFrameBytes).toLong(), bytes)
            originPhysicalPending = OriginPhysicalPending(segment, PlayerPcmDisposition.FramePreservingAcceptance(transfer.sourceRange, operation), transfer, offer)
            originTransfers.add(transfer); originTransfersTaken = false
            operation.receipt.failure?.let { throw it }
        }
        return !buffer.hasRemaining()
    }

    // region sink-write
    override fun hasUnacceptedOwnedPcm(): Boolean {
        val out = active
        if (sealedPhysical?.hasRemaining() == true || (trimBuffer?.position() ?: 0) > trimEndBytes) return true
        if (out == null) return false
        val pump = out.output as? dev.usbdac.PlayerPcmPump
        if (pump != null && pump.hasUnacceptedPlayerPcm()) return true
        val contextual = out.output as? PlayerPcmOutputWriteContext
        if (contextual != null) return contextual.pendingUnacceptedBytes()?.let { it > 0 } ?: true
        val selected = out.selected ?: return false
        if (selected.hasPlayerPcmProfile() && (selected.playerProfileProgress()?.pendingFrames?.let { it > 0 } ?: true)) return true
        if (selected.decision.conversion == null) return false
        return selected.playerPcmTransformProgress()?.let {
            it.pendingWireFrames > 0 || it.sourceFrames > 0 && it.historyFrames > 0 && !it.tailComplete
        } ?: true
    }
    override fun mayPumpRetainedOrigins(): Boolean {
        val input = originInput
        if (input != null && (!input.offer.permit.mayDeliver() ||
            originScope?.admits(input.offer.occurrence, input.offer.sourceRange.epoch, input.offer.occurrence.descriptorRevision) != true)) return false
        return originTracker?.mayPump(originScope) ?: true
    }
    private fun pumpPlayerOutput(out: OpenedOutput) {
        if (!mayPumpRetainedOrigins()) throw DacException(DacErrorCode.INVALID_STATE, "PCM origin delivery authority expired")
        (outputs as? PlayerRolloverOutputSource)?.pumpPlayerOutput(out, 1024)
        (out.output as? dev.usbdac.PlayerPcmPump)?.pumpPlayerPcm(1024)
    }
    private var physicalWriteSequence = 0L
    private var sealedPhysical: ByteBuffer? = null
    private var sealedPhysicalTarget: PcmOutput? = null
    private var sealedPhysicalSlot: ByteBuffer? = null
    private var sealedPhysicalIdentity: Any? = null
    private var knownPhysicalFailureBytes = 0
    private fun writePhysical(out: OpenedOutput, source: ByteBuffer, frames: SinkLayout): Int {
        knownPhysicalFailureBytes = 0
        val target = out.output as? PlayerPcmOutputWriteContext ?: return out.output.write(source)
        val epoch = checkNotNull(activeOutputToken) { "PCM output epoch unavailable" }
        var sealed = sealedPhysical
        if (sealed == null) {
            val bytes = minOf(source.remaining(), STAGING_BYTES) / frames.outputFrameBytes * frames.outputFrameBytes
            if (bytes == 0) return 0
            sealed = sealedPhysicalSlot ?: ByteBuffer.allocateDirect(STAGING_BYTES).order(ByteOrder.LITTLE_ENDIAN)
                .also { sealedPhysicalSlot = it }
            sealed.clear(); sealed.limit(bytes)
            sealed.put(source.duplicate().apply { limit(position() + bytes) }).flip()
            sealedPhysical = sealed
            sealedPhysicalIdentity = Any()
            sealedPhysicalTarget = out.output
        } else {
            check(sealedPhysicalTarget === out.output && source.remaining() >= sealed.remaining())
            val original = source.duplicate()
            val saved = sealed.asReadOnlyBuffer()
            while (saved.hasRemaining()) check(original.get() == saved.get()) { "PCM retry bytes changed" }
        }
        val offered = checkNotNull(sealed)
        val before = offered.position()
        val offeredFrames = offered.remaining() / frames.outputFrameBytes
        physicalWriteSequence = Math.addExact(physicalWriteSequence, 1L)
        val pts = PlayerPcmLedger.timestampUs(startMediaTimeUs, submittedFrames, frames.rateHz)
        target.bindPlayerPcmWrite(PcmTargetWriteContext(offered, epoch, checkNotNull(sealedPhysicalIdentity), before, physicalWriteSequence,
            submittedFrames, offeredFrames, frames.outputFrameBytes, frames.rateHz, startMediaTimeUs, pts,
            PcmWriteStorageAuthority.LEDGER_OWNED, activeNumeric?.occurrence,
            activeNumeric, activeWireLayout))
        try {
            val accepted = out.output.write(offered)
            val delta = offered.position() - before
            check(accepted == delta && delta >= 0 && delta <= source.remaining() && delta % frames.outputFrameBytes == 0)
            source.position(source.position() + delta)
            if (!offered.hasRemaining()) { sealedPhysical = null; sealedPhysicalTarget = null; sealedPhysicalIdentity = null }
            return delta
        } catch (failure: Throwable) {
            val delta = offered.position() - before
            val receipt = target.lastPlayerPhysicalWrite()
            if (receipt != null && receipt.acceptanceCertain && receipt.failed && receipt.acceptedBytes == delta &&
                delta >= 0 && delta <= source.remaining() && delta % frames.outputFrameBytes == 0) {
                source.position(source.position() + delta)
                knownPhysicalFailureBytes = delta
                if (!offered.hasRemaining()) { sealedPhysical = null; sealedPhysicalTarget = null; sealedPhysicalIdentity = null }
            } else plainAcceptanceUncertain = true
            throw failure
        }
    }
    private fun writePhysicalTracked(out: OpenedOutput, source: ByteBuffer, frames: SinkLayout): Int {
        // Profile ingestion may be buffered ahead of the physical output; do not
        // attribute that ingestion directly to a converter or USB receipt.
        if (out.selected?.hasPlayerPcmProfile() == true) return writePhysical(out, source, frames)
        val occurrence = nativeTag?.key?.occurrence ?: intervalPending?.block?.occurrence
        val dsd = dsdTag?.evidence?.key
        if (out.selected?.decision?.conversion == null || occurrence == null && dsd == null)
            return writePhysical(out, source, frames)
        val selected = checkNotNull(out.selected)
        val before = selected.playerPcmTransformProgress()
            ?: throw DacException(DacErrorCode.INVALID_STATE, "converted PCM transform receipt unavailable")
        transformDependencies.compact(before)
        if (!transformDependencies.reserve()) return 0
        try { return writePhysical(out, source, frames) }
        finally {
            val after = selected.playerPcmTransformProgress()
            val beforeAccepted = before.acceptedWireFrames
            val afterAccepted = after?.acceptedWireFrames
            if (after != null && after.outputEpoch == before.outputEpoch && after.sourceFrames >= before.sourceFrames &&
                (after.sourceFrames != before.sourceFrames || after.generatedFrames != before.generatedFrames ||
                    after.globalAcceptedWireFrames != before.globalAcceptedWireFrames) && after.generatedFrames >= before.generatedFrames &&
                (beforeAccepted == null || afterAccepted == null || afterAccepted >= beforeAccepted)) {
                transformDependencies.commit(occurrence, nativeTag?.key, dsd, before, after,
                    frontier = selected.playerPcmTransformFrontier())
            } else transformDependencies.cancelReservation()
        }
    }
    /** Writes as many whole frames as the output wants now. Returns true when [buffer] is used up. */
    private fun write(out: OpenedOutput, frames: SinkLayout, buffer: ByteBuffer): Boolean {
        if (buffer.remaining() < frames.inputFrameBytes) {
            require(!buffer.hasRemaining()) { "partial PCM frame" }
            return true
        }
        val wanted = out.output.writableBytes / frames.outputFrameBytes
        var count = minOf(buffer.remaining() / frames.inputFrameBytes, wanted)
        if (out.output is PlayerPcmOutputWriteContext) count = minOf(count, STAGING_BYTES / frames.outputFrameBytes)
        if (count == 0) return false // the output is as full as it wants to be: try again on the next call
        if (!frames.needsRepack) {
            val tag = nativeTag
            if (tag == null) {
                val limit = buffer.limit()
                buffer.limit(buffer.position() + count * frames.inputFrameBytes)
                val before = buffer.position()
                try {
                    val offered = buffer.remaining(); val accepted = writePhysicalTracked(out, buffer, frames)
                    if (accepted < 0 || accepted > offered || accepted % frames.inputFrameBytes != 0 || buffer.position() - before != accepted) {
                        plainAcceptanceUncertain = true
                        throw DacException(DacErrorCode.INVALID_STATE, "invalid mapped PCM acceptance")
                    }
                    submittedFrames += accepted / frames.inputFrameBytes
                    if (out.selected?.hasPlayerPcmProfile() == true) dsdUnavailable() else dsdAccepted(accepted / frames.inputFrameBytes)
                }
                catch (error: Throwable) {
                    val delta = buffer.position() - before
                    if (knownPhysicalFailureBytes > 0 && delta == knownPhysicalFailureBytes) {
                        val acceptedFrames = delta / frames.inputFrameBytes
                        submittedFrames = Math.addExact(submittedFrames, acceptedFrames.toLong())
                        dsdAccepted(acceptedFrames)
                    } else if (delta != 0) {
                        plainAcceptanceUncertain = true
                        // Preserve the legacy output clock estimate without treating a
                        // moved cursor as authority for a Player hand-off.
                        if (out.selected == null && out.output !is PlayerPcmOutputWriteContext &&
                            delta > 0 && delta <= count * frames.inputFrameBytes && delta % frames.inputFrameBytes == 0) {
                            submittedFrames = Math.addExact(submittedFrames, (delta / frames.inputFrameBytes).toLong())
                        }
                    }
                    dsdUnavailable(); throw error
                }
                finally { buffer.limit(limit) }
            } else if (out.selected?.decision?.conversion != null || out.selected?.hasPlayerPcmProfile() == true) {
                tag.channel.failure()?.let { throw DacException(DacErrorCode.INVALID_STATE, "Observation failed: $it") }
                tag.transformed = true
                val limit = buffer.limit()
                buffer.limit(buffer.position() + count * frames.inputFrameBytes)
                val before = buffer.position()
                try {
                    val ingested = writePhysicalTracked(out, buffer, frames)
                    if (ingested < 0 || ingested != buffer.position() - before || ingested % frames.inputFrameBytes != 0)
                        throw DacException(DacErrorCode.INVALID_STATE, "invalid transformed PCM ingestion")
                    val acceptedInput = ingested / frames.inputFrameBytes
                    tag.ingested = Math.addExact(tag.ingested, acceptedInput)
                    submittedFrames = Math.addExact(submittedFrames, acceptedInput.toLong())
                } catch (failure: Throwable) {
                    val ingested = buffer.position() - before
                    if (ingested >= 0 && ingested % frames.inputFrameBytes == 0) {
                        tag.ingested = Math.addExact(tag.ingested, ingested / frames.inputFrameBytes)
                        submittedFrames = Math.addExact(submittedFrames, (ingested / frames.inputFrameBytes).toLong())
                    } else tag.acceptanceCertain = false
                    throw failure
                } finally { buffer.limit(limit) }
            } else {
                tag.channel.failure()?.let { throw DacException(DacErrorCode.INVALID_STATE, "Observation failed: $it") }
                count = minOf(count, 65536 / frames.outputFrameBytes)
                val limit = buffer.limit()
                buffer.limit(buffer.position() + count * frames.inputFrameBytes)
                val before = buffer.position()
                val reservation = tag.channel.reserveAccepted(tag.key, Math.addExact(tag.key.sourceFrameStart, tag.accepted.toLong()),
                    count, frames.outputFrameBytes, buffer.duplicate())
                if (reservation == null) { buffer.limit(limit); return false }
                try {
                    val taken = writePhysicalTracked(out, buffer, frames)
                    val delta = buffer.position() - before
                    if (taken != delta || taken < 0 || taken > count * frames.outputFrameBytes || taken % frames.outputFrameBytes != 0) {
                        tag.channel.cancel(reservation)
                        tag.acceptanceCertain = false
                        tag.channel.fail("Output returned inconsistent accepted-byte count; acceptance uncertain")
                        throw DacException(DacErrorCode.INVALID_STATE, "Output returned inconsistent accepted-byte count")
                    }
                    tag.channel.commit(reservation, taken / frames.outputFrameBytes)
                    submittedFrames += taken / frames.inputFrameBytes
                    tag.accepted += taken / frames.outputFrameBytes
                    dsdAccepted(taken / frames.outputFrameBytes)
                } catch (error: Throwable) {
                    if (!reservation.completed.get()) {
                        val delta = buffer.position() - before
                        if (knownPhysicalFailureBytes > 0 && delta == knownPhysicalFailureBytes) {
                            val acceptedFrames = delta / frames.outputFrameBytes
                            tag.channel.commit(reservation, acceptedFrames)
                            tag.accepted += acceptedFrames
                            submittedFrames = Math.addExact(submittedFrames, acceptedFrames.toLong())
                            dsdAccepted(acceptedFrames)
                        } else {
                            tag.channel.cancel(reservation)
                            if (delta != 0 || plainAcceptanceUncertain) {
                                tag.acceptanceCertain = false
                                tag.channel.fail("Output threw after advancing; acceptance uncertain")
                            }
                        }
                    }
                    throw error
                } finally { buffer.limit(limit) }
            }
        } else {
            val stage = staging ?: ByteBuffer.allocateDirect(STAGING_BYTES).order(ByteOrder.LITTLE_ENDIAN).also { staging = it }
            count = minOf(count, stage.capacity() / frames.outputFrameBytes)
            if (nativeTag != null) count = minOf(count, 65536 / frames.inputFrameBytes)
            stage.clear()
            if (frames.wireToInput.indices.all { frames.wireToInput[it] == it }) repack(buffer, frames.inputBytes, frames.outputBytes, count * frames.channels, stage)
            else {
                val base = buffer.position()
                repeat(count) { frame ->
                    for (lane in frames.wireToInput) {
                        repeat((frames.outputBytes - frames.inputBytes).coerceAtLeast(0)) { stage.put(0) }
                        val source = base + frame * frames.inputFrameBytes + lane * frames.inputBytes + (frames.inputBytes - frames.outputBytes).coerceAtLeast(0)
                        repeat(minOf(frames.inputBytes, frames.outputBytes)) { stage.put(buffer.get(source + it)) }
                    }
                }
            }
            stage.flip()
            val tag = nativeTag
            if (tag != null && (out.selected?.decision?.conversion != null || out.selected?.hasPlayerPcmProfile() == true)) {
                tag.transformed = true
                val before = stage.position()
                try {
                    val taken = writePhysicalTracked(out, stage, frames)
                    if (taken < 0 || taken != stage.position() - before || taken % frames.outputFrameBytes != 0)
                        throw DacException(DacErrorCode.INVALID_STATE, "invalid mapped transform ingestion")
                    val countFrames = taken / frames.outputFrameBytes
                    buffer.position(Math.addExact(buffer.position(), Math.multiplyExact(countFrames, frames.inputFrameBytes)))
                    tag.ingested = Math.addExact(tag.ingested, countFrames)
                    submittedFrames = Math.addExact(submittedFrames, countFrames.toLong())
                } catch (failure: Throwable) {
                    val delta = stage.position() - before
                    if (delta >= 0 && delta % frames.outputFrameBytes == 0) {
                        val countFrames = delta / frames.outputFrameBytes
                        buffer.position(Math.addExact(buffer.position(), Math.multiplyExact(countFrames, frames.inputFrameBytes)))
                        tag.ingested = Math.addExact(tag.ingested, countFrames)
                        submittedFrames = Math.addExact(submittedFrames, countFrames.toLong())
                    } else tag.acceptanceCertain = false
                    throw failure
                }
                return !buffer.hasRemaining()
            }
            val sourceView = buffer.duplicate().apply { limit(position() + count * frames.inputFrameBytes) }
            val reservation = tag?.channel?.reserveAccepted(tag.key, Math.addExact(tag.key.sourceFrameStart, tag.accepted.toLong()),
                count, frames.inputFrameBytes, sourceView)
            if (tag != null && reservation == null) return false
            val offered = stage.remaining(); val before = stage.position()
            try {
                val accepted = writePhysicalTracked(out, stage, frames)
                if (accepted < 0 || accepted > offered || accepted % frames.outputFrameBytes != 0 || stage.position() - before != accepted) {
                    if (reservation != null) tag!!.channel.cancel(reservation)
                    plainAcceptanceUncertain = true
                    if (tag != null) { tag.acceptanceCertain = false; tag.channel.fail("Output returned inconsistent accepted-byte count; acceptance uncertain") }
                    throw DacException(DacErrorCode.INVALID_STATE, "invalid mapped PCM acceptance")
                }
                val taken = accepted / frames.outputFrameBytes
                if (reservation != null) { tag!!.channel.commit(reservation, taken); tag.accepted += taken }
                if (out.selected?.hasPlayerPcmProfile() == true) dsdUnavailable() else dsdAccepted(taken)
                buffer.position(buffer.position() + taken * frames.inputFrameBytes)
                submittedFrames += taken
            } catch (error: Throwable) {
                val delta = stage.position() - before
                if (knownPhysicalFailureBytes > 0 && delta == knownPhysicalFailureBytes) {
                    val acceptedFrames = delta / frames.outputFrameBytes
                    if (reservation != null && !reservation.completed.get()) {
                        tag!!.channel.commit(reservation, acceptedFrames)
                        tag.accepted += acceptedFrames
                    }
                    buffer.position(buffer.position() + acceptedFrames * frames.inputFrameBytes)
                    submittedFrames = Math.addExact(submittedFrames, acceptedFrames.toLong())
                    dsdAccepted(acceptedFrames)
                } else {
                    if (delta != 0) plainAcceptanceUncertain = true
                    if (tag == null && out.selected == null && out.output !is PlayerPcmOutputWriteContext &&
                        delta > 0 && delta <= offered && delta % frames.outputFrameBytes == 0) {
                        val estimate = delta / frames.outputFrameBytes
                        buffer.position(buffer.position() + estimate * frames.inputFrameBytes)
                        submittedFrames = Math.addExact(submittedFrames, estimate.toLong())
                    }
                    if (reservation != null && !reservation.completed.get()) {
                        tag!!.channel.cancel(reservation)
                        if (delta != 0 || plainAcceptanceUncertain) { tag.acceptanceCertain = false; tag.channel.fail("Output threw after advancing; acceptance uncertain") }
                    }
                }
                dsdUnavailable()
                throw error
            }
        }
        return !buffer.hasRemaining()
    }

    private fun writeFailure(error: DacException): AudioSink.WriteException {
        val format = activeFormat ?: wanted?.format ?: Format.Builder().build()
        var recoverable = activeLayout == null && wanted?.layout == null && outputs.canRecover(error)
        if (recoverable) {
            val out = active
            val frames = layout
            if (out != null && frames != null && !startMediaTimeUsNeedsInit) {
                try {
                    val played = out.output.playedFrames.coerceAtLeast(0)
                    val position = startMediaTimeUs + minOf(
                        durationUs(played, frames.counterRateHz), durationUs(submittedFrames, frames.rateHz),
                    )
                    outputs.onRecoveryPosition(out, position)
                } catch (positionError: DacException) {
                    error.addSuppressed(positionError)
                }
            }
            try {
                closeActive()
            } catch (closeError: Throwable) {
                error.addSuppressed(closeError)
                recoverable = false
            }
        }
        return AudioSink.WriteException(error.code.ordinal, format, recoverable).also {
            it.initCause(OutputRecoveryRequiredException(error))
        }
    }
    // endregion

    // region sink-switch
    /**
     * Applies what configure() asked for. The same format keeps the output (the gapless case). A different
     * one lets the old output play out first, then closes it and opens a new one. Returns false while the
     * old output is still playing.
     */
    private fun applyPendingConfiguration(): Boolean {
        val next = wanted ?: return true
        val out = active ?: return true // handleBuffer opens one
        // A failed output is retained until a seek/flush so queued audio cannot be silently skipped.
        if (out.failure != null) return true
        if (!drainingForSwitch && sameFormat(out.request, next.request) && sameMappedGeometry(activeLayout, next.layout) &&
            activeProducerToInput == next.producerToInput && !outputs.takeLookAgain()) {
            // A new occurrence may reuse this exact stream only after its own block binding was checked.
            if (next.numeric != null) {
                val binding = precisionBlock
                if (binding == null || binding.first != next.numeric.occurrence)
                    throw PcmNumericContractException("PCM successor lacks an authorized block binding")
                activeLayout = next.layout
                activeNumeric = next.numeric
                activeSourceLayout = next.sourceLayout
                activeWireLayout = next.layout?.let { layout -> activeWireLayout?.let { PcmLayoutDescriptor(it.orderedChannels, it.evidence, layout.layout.descriptorRevision) } }
                activeFormat = next.format
            }
            return true
        }
        try {
            if (!drainingForSwitch) {
                out.output.drain()
                drainingForSwitch = true
            }
            pumpPlayerOutput(out)
            if (!out.output.isDrained) return false
        } catch (error: DacException) {
            out.failure = error
            throw writeFailure(error)
        }
        val successor = playerSuccessor
        if (successor != null && playerSameSinkTransition && outputs is PlayerRolloverOutputSource) {
            when (outputs.preparePlayerTransition(this, successor, playerSuccessorRevision)) {
                PlayerTransitionResult.WAIT -> return false
                PlayerTransitionResult.RETAINED -> { playerSameSinkTransition = false; return true }
                PlayerTransitionResult.UNAVAILABLE -> Unit
            }
        }
        val replacement = try { if (activeLayout != null || next.layout != null) null else outputs.reconfigure(out, next.request) } catch (error: DacException) {
            throw AudioSink.InitializationException("USB reconfiguration failed: ${error.detail}", 0, next.format, false, error)
        }
        if (replacement != null) {
            outputs.onRecoveryPosition(null, null)
            val candidate = replacement.opened
            val candidateLayout = try {
                outputLayout(candidate, if (replacement.rollbackCause == null) next.request else out.request, next.format)
            } catch (error: AudioSink.InitializationException) {
                // A returned replacement is authoritative; the previous wrapper may be retired.
                active = null
                activeFormat = null
                layout = null
                try { outputs.close(candidate) } catch (closeError: Throwable) { error.addSuppressed(closeError) }
                throw error
            }
            active = candidate
            layout = candidateLayout
            if (replacement.rollbackCause == null) activeFormat = next.format
            drainingForSwitch = false
            startMediaTimeUsNeedsInit = true
            submittedFrames = 0
            receivedFrames = 0
            trimmedStartFrames = 0
            replacement.rollbackCause?.let { error ->
                throw AudioSink.InitializationException("requested USB format failed; old format restored paused: ${error.detail}",
                    0, next.format, false, error)
            }
            if (playing) replacement.opened.output.play() else replacement.opened.output.pause()
            return true
        }
        outputs.onRecoveryPosition(null, null)
        val mappedTransition = activeLayout != null || next.layout != null
        try { closeActive() } catch (error: Throwable) { if (mappedTransition) layoutRetirementFailure = error; throw error }
        startMediaTimeUsNeedsInit = true
        submittedFrames = 0
        receivedFrames = 0
        trimmedStartFrames = 0
        return true // handleBuffer opens the new one
    }

    private fun sameMappedGeometry(a: PcmLayoutRequest?, b: PcmLayoutRequest?): Boolean {
        if (a == b) return true
        if (a == null || b == null || a.request != b.request ||
            a.layout.orderedChannels != b.layout.orderedChannels || a.layout.evidence != b.layout.evidence) return false
        val x = a.numeric ?: return false
        val y = b.numeric ?: return false
        return x.kind == y.kind && x.storageBytes == y.storageBytes && x.validBits == y.validBits &&
            x.alignment == y.alignment && x.sampleRate == y.sampleRate && x.channels == y.channels &&
            x.layout?.orderedChannels == y.layout?.orderedChannels && x.layout?.evidence == y.layout?.evidence
    }

    private fun sameFormat(a: StreamRequest, b: StreamRequest) =
        a.sampleRate == b.sampleRate && a.channels == b.channels && a.bitDepth == b.bitDepth && a.encoding == b.encoding

    private fun openOutput(): OpenedOutput {
        val next = checkNotNull(wanted) { "configure() comes before the first buffer" }
        layoutRetirementFailure?.let { throw AudioSink.InitializationException("Previous mapped output retirement failed", 0, next.format, false, it) }
        var mapped: LayoutOpenedOutput? = null
        val out = try {
            if (next.layout != null) {
                mapped = (outputs as LayoutAwareOutputSource).openLayout(next.layout)
                checkNotNull(mapped).output
            } else outputs.open(next.request) // blocks for 100 ms or more
        } catch (error: Exception) {
            if (error is LayoutOpenException && error.retirementUnresolved) layoutRetirementFailure = error
            throw AudioSink.InitializationException("no output can play ${next.request}: ${error.message}", 0, next.format, false, error)
        }
        val candidateLayout = try {
            val basic = outputLayout(out, next.request, next.format)
            if (next.layout == null) basic else {
                val actual = checkNotNull(mapped); val producer = next.layout.layout.orderedChannels
                val conversion = out.selected?.decision?.conversion
                val physical = actual.selectedReceipt?.wireFormat
                val androidReceipt = actual.androidReceipt?.proves(out, next.layout, actual.wireLayout, actual.wireToProducer) == true
                check(out.request.ratePolicy == dev.usbdac.RatePolicy.EXACT && out.request.dsdBitRate == null &&
                    out.format.validBits >= next.request.bitDepth &&
                    (out.format.validBits == next.request.bitDepth || (next.layout.numeric != null && (actual.selectedReceipt != null || androidReceipt))) &&
                    (conversion == null || (next.layout.numeric != null && conversion.sourceSampleRate == next.request.sampleRate &&
                        conversion.sourceChannels == next.request.channels && conversion.sourceFrameBytes == next.request.channels * 4 &&
                        physical != null && conversion.targetSampleRate == physical.sampleRate && conversion.targetChannels == physical.channels &&
                        conversion.targetFrameBytes == physical.bytesPerFrame)) && actual.wireLayout.descriptorRevision == next.layout.layout.descriptorRevision &&
                    actual.wireLayout.evidence in setOf(PcmLayoutEvidence.USB_CONSTRAINED_RECEIPT, PcmLayoutEvidence.SUPPLIED_OUTPUT) &&
                    ((actual.selectedReceipt == null && (actual.wireLayout.evidence == PcmLayoutEvidence.SUPPLIED_OUTPUT ||
                        (outputs is DacSessionOutputSource && out.output is dev.usbdac.DacStream))) ||
                        actual.selectedReceipt?.let { receipt -> receipt.belongsTo(out.output) && receipt.request.channels == next.request.channels &&
                            (next.layout.numeric == null || (receipt.sourceRequest == next.request && receipt.sourceLayout == next.layout.numeric.sdkSourceLayout &&
                                receipt.decodedValidBits == next.layout.numeric.validBits && receipt.descriptorRevision == next.layout.numeric.occurrence.descriptorRevision)) &&
                            (conversion != null || (receipt.request.sampleRate == next.request.sampleRate && receipt.request.encoding == next.request.encoding &&
                                receipt.request.bitDepth == out.format.validBits && receipt.request.bitDepth >= next.request.bitDepth)) &&
                            receipt.constraint.positions == producer.map { it.position } && receipt.wireChannels == actual.wireLayout.orderedChannels &&
                            receipt.wireToSource == actual.wireToProducer && receipt.wireFormat.channels == next.request.channels &&
                            (conversion != null || (receipt.wireFormat.sampleRate == out.format.sampleRate && receipt.wireFormat.validBits == out.format.validBits &&
                            receipt.wireFormat.subslotBytes == out.format.subslotBytes && receipt.wireFormat.encoding == out.format.encoding)) &&
                            (out.selected?.decision?.wireFormat == receipt.wireFormat) &&
                            (actual.wireLayout.evidence != PcmLayoutEvidence.USB_CONSTRAINED_RECEIPT || (out.output as? dev.usbdac.SelectedOutput)?.session != null) } == true) &&
                    actual.wireLayout.orderedChannels.size == producer.size && actual.wireToProducer.indices.all { index ->
                    actual.wireLayout.orderedChannels[index].position == producer[actual.wireToProducer[index]].position
                }) { "Mapped output disagrees with producer layout" }
                val permutation = actual.wireToProducer.map { checkNotNull(next.producerToInput)[it] }
                SinkLayout(basic.inputBytes, basic.outputBytes, basic.channels, basic.rateHz, basic.counterRateHz, permutation)
            }
        } catch (error: Throwable) {
            try { outputs.close(out) } catch (closeError: Throwable) { error.addSuppressed(closeError); if (next.layout != null) layoutRetirementFailure = closeError }
            if (error is Error || error is AudioSink.InitializationException) throw error
            throw AudioSink.InitializationException("Invalid mapped output: ${error.message}", 0, next.format, false, error)
        }
        active = out
        activeFormat = next.format
        activeLayout = next.layout
        activeNumeric = next.numeric
        activeSourceLayout = next.sourceLayout
        activeWireLayout = mapped?.wireLayout
        activeSelectedReceipt = mapped?.selectedReceipt
        activeProducerToInput = next.producerToInput
        layout = candidateLayout
        drainingForSwitch = false
        if (!playing) out.output.pause()
        return out
    }

    private fun outputLayout(out: OpenedOutput, request: StreamRequest, format: Format): SinkLayout {
        val write = out.format
        if (!sameFormat(out.request, request) || write.encoding != request.encoding ||
            (write.encoding == StreamEncoding.PCM_U8 && write.subslotBytes != 1) ||
            (write.encoding == StreamEncoding.PCM_FLOAT32 && write.subslotBytes != 4) ||
            write.subslotBytes !in 1..4 || write.subslotBytes < request.bitDepth / 8 ||
            write.validBits !in request.bitDepth..(write.subslotBytes * 8) ||
            write.channels != request.channels || write.sampleRate != request.sampleRate ||
            write.counterRateHz != request.sampleRate) {
            val message = "the output wants ${write}, which is not a widening of ${request}"
            val cause = IllegalArgumentException(message)
            throw AudioSink.InitializationException(message, 0, format, false, cause)
        }
        return SinkLayout(checkNotNull(bitDepthOf(format.pcmEncoding)) / 8, write.subslotBytes, write.channels, write.sampleRate, write.counterRateHz)
    }

    private fun closeActive() {
        val out = active
        val mapped = activeLayout != null
        active = null
        activeFormat = null
        activeLayout = null
        activeNumeric = null
        activeSourceLayout = null
        activeWireLayout = null
        activeSelectedReceipt = null
        activeProducerToInput = null
        layout = null
        drainingForSwitch = false
        out?.let { try { outputs.close(it) } catch (error: Throwable) { if (mapped) layoutRetirementFailure = error; throw error } }
    }
    // endregion

    // region sink-position
    override fun getCurrentPositionUs(sourceEnded: Boolean): Long {
        val out = active ?: return AudioSink.CURRENT_POSITION_NOT_SET
        val frames = layout ?: return AudioSink.CURRENT_POSITION_NOT_SET
        if (startMediaTimeUsNeedsInit) return AudioSink.CURRENT_POSITION_NOT_SET
        // What the DAC has played since the last flush, never more than what was written.
        val playedUs = out.output.playedFrames * 1_000_000L / frames.counterRateHz
        return (startMediaTimeUs + minOf(playedUs, durationUs(submittedFrames, frames.rateHz))).also {
            if (out.failure == null) outputs.onRecoveryPosition(out, it)
        }
    }

    private fun durationUs(frames: Long, rateHz: Int): Long = frames * 1_000_000L / rateHz

    override fun handleDiscontinuity() {
        startMediaTimeUsNeedsSync = true
    }

    override fun hasPendingData(): Boolean =
        (active?.output?.latencyFrames ?: 0L) > 0L || (trimBuffer?.position() ?: 0) > trimEndBytes
    // endregion

    // region sink-transport
    override fun play() {
        playing = true
        val out = active ?: return
        // Keep the failed output and its position until the host seeks and flushes. Reopening here
        // loses queued PCM that Media3 has already consumed and silently advances the decoder.
        if (out.failure == null) out.output.play()
    }

    override fun pause() {
        playing = false
        active?.takeIf { it.failure == null }?.output?.pause()
    }

    override fun playToEndOfStream() {
        val out = active
        out?.failure?.let { throw writeFailure(it) }
        if (endOfStream) return
        if (out != null) {
            try {
                out.output.drain()
            } catch (error: DacException) {
                out.failure = error
                throw writeFailure(error)
            }
        }
        endOfStream = true
    }

    override fun isEnded(): Boolean {
        val out = active ?: return true
        if (!endOfStream) return false
        out.failure?.let { failure -> if (playing) throw writeFailure(failure) else return false }
        return try {
            pumpPlayerOutput(out)
            advanceOriginFrontiers(out)
            out.output.isDrained
        } catch (error: DacException) {
            out.failure = error
            false
        }
    }

    /** Capture a real terminal boundary on the playback thread; never infer it from reset. */
    @androidx.annotation.RestrictTo(androidx.annotation.RestrictTo.Scope.LIBRARY_GROUP)
    fun captureTerminalBoundary(token: Any, revision: Long): dev.usbdac.PlayerTerminalBoundary? {
        check(playbackThread === Thread.currentThread()) { "terminal boundary must be captured on the playback thread" }
        val out = active ?: return null
        val selected = out.selected ?: return null
        pumpPlayerOutput(out)
        if (out.output !== selected || activeOutputToken !== token || (!endOfStream && !drainingForSwitch) || out.failure != null ||
            inputBuffer != null || !pendingIntervalIsStagedSuccessor() || intervalInvalid ||
            (trimBuffer?.position() ?: 0) > trimEndBytes || !out.output.isDrained) return null
        val epoch = selected.playerDrainedMutationEpoch() ?: return null
        val wireAccepted = if (selected.decision.conversion != null) selected.wireAcceptedFrames
            else try { selected.stream?.stats()?.framesWritten } catch (_: Exception) { null }
        if (selected.decision.conversion != null && wireAccepted == null) return null
        return dev.usbdac.PlayerTerminalBoundary(selected, token, revision, epoch, submittedFrames, wireAccepted)
    }

    override fun capturePlayerTerminalBoundary(revision: Long): dev.usbdac.PlayerTerminalBoundary? =
        activeOutputToken?.let { captureTerminalBoundary(it, revision) }

    override fun detachPlayerRetainedLeg(boundary: dev.usbdac.PlayerTerminalBoundary): OpenedOutput = detachRetainedLeg(boundary)

    override fun captureFailedPlayerTrim(buffer: ByteBuffer): PlayerPcmTrimSnapshot? {
        check(playbackThread === Thread.currentThread())
        val out = active ?: return null
        val frames = layout ?: return null
        val held = trimBuffer ?: return null
        failedTrimSnapshot?.let { return if (it.first === buffer) it.second else null }
        if (out.failure == null || inputBuffer !== buffer || frames.inputFrameBytes <= 0 || frames.rateHz <= 0 ||
            held.position() % frames.inputFrameBytes != 0 || trimStartBytes % frames.inputFrameBytes != 0L ||
            trimEndBytes % frames.inputFrameBytes != 0 || held.position() > 8 * 1024 * 1024 + STAGING_BYTES) return null
        return PlayerPcmTrimSnapshot(held, held.position(), held.limit(), trimStartBytes / frames.inputFrameBytes,
            trimEndBytes / frames.inputFrameBytes, receivedFrames, trimmedStartFrames, submittedFrames,
            !plainAcceptanceUncertain && nativeTag?.acceptanceCertain != false, startMediaTimeUs,
            frames.inputFrameBytes, frames.inputBytes, frames.outputBytes, frames.channels, frames.wireToInput.toList(),
            activeWireLayout, activeNumeric, nativeTag?.key,
            dsdTag?.let { PlayerRetainedDsdBlock(it.evidence, it.firstPcmFrame, it.initialPosition) }, transformLedgerEpoch, transformDependencies.snapshot(), transformDependencies.summaries(), frames.rateHz, buffer.position(), buffer.limit()).also {
            failedTrimSnapshot = buffer to it
        }
    }

    override fun detachFrozenPlayerPcm(buffer: ByteBuffer, snapshot: PlayerPcmTrimSnapshot): OpenedOutput? {
        check(playbackThread === Thread.currentThread())
        val out = active ?: return null
        val selected = out.selected ?: return null
        val frames = layout ?: return null
        if (out.failure == null || out.output !== selected || !selected.isPlayerLegRevoked() ||
            failedTrimSnapshot?.let { it.first === buffer && it.second === snapshot } != true ||
            inputBuffer !== buffer || buffer.position() != snapshot.sourcePosition || buffer.limit() != snapshot.sourceLimit ||
            (nativeTag != null && (nativeTag?.acceptanceCertain != true || nativeTag?.buffer !== buffer)) ||
            (dsdTag != null && dsdTag?.buffer !== buffer) || intervalInvalid ||
            (activeNumeric != null && intervalPending?.block?.occurrence != activeNumeric?.occurrence)) return null
        val nativePending = intervalPending
        val nativeConsumed = nativePending?.let { buffer.position() - it.initialPosition }
        if (nativeConsumed != null && (nativeConsumed < 0 || nativeConsumed % frames.inputFrameBytes != 0)) return null
        if (nativePending != null && transformedInterval == null && nativePending.block.sourceStart != 0L) {
            val previous = intervals[nativePending.block.occurrence]
            if (previous == null && snapshot.sourceFedFrames != 0L || previous != null &&
                previous.sourceNext != Math.addExact(nativePending.block.sourceStart, nativePending.accepted)) return null
        }
        if (!snapshot.seal(checkNotNull(trimBuffer))) return null
        if (nativePending != null || nativeTag != null || dsdTag != null || originInput != null) retainedNativeControl = true
        nativeTag?.let { if (!it.transformed) { it.ingested = it.accepted; it.transformed = true } }
        if (dsdTag != null) dsdUnavailable()
        if (nativePending != null) {
            nativePending.captured = (checkNotNull(nativeConsumed) / frames.inputFrameBytes).toLong()
            if (transformedInterval == null) {
                val sourceStart = nativePending.block.sourceStart
                val originalBase = intervals[nativePending.block.occurrence]?.block?.sourceStart ?: sourceStart
                transformedInterval = TransformedInterval(nativePending.block, checkNotNull(activeOutputToken),
                    sourceBase = originalBase, converterInputBase = 0L, generatedBase = 0L,
                    sourceNext = Math.addExact(sourceStart, nativePending.accepted), capturedNext = sourceStart)
            }
        }
        active = null; activeFormat = null; activeLayout = null; activeSourceLayout = null; activeWireLayout = null
        activeSelectedReceipt = null; activeProducerToInput = null; layout = null
        inputBuffer = null; trimBuffer = null; staging = null; pendingFormat = null
        if (!retainedNativeControl) wanted = null
        failedTrimSnapshot = null
        submittedFrames = 0; receivedFrames = 0; trimmedStartFrames = 0; endOfStream = false; drainingForSwitch = false
        outputs.onRecoveryPosition(null, null)
        return out
    }

    override fun detachFailedClearOutput(buffer: ByteBuffer, originalPosition: Int): PlayerClearPcmFailureReceipt? {
        check(playbackThread === Thread.currentThread())
        val out = active ?: return null
        val selected = out.selected ?: return null
        val frames = layout ?: return null
        if (out.failure == null || out.output !== selected || selected.session == null ||
            selected.decision.conversion != null || selected.decision.processing != null || activeLayout != null ||
            frames.needsRepack || trimStartBytes != 0L || trimEndBytes != 0 || intervalPending != null || nativeTag != null || dsdTag != null ||
            plainAcceptanceUncertain || inputBuffer != null && inputBuffer !== buffer) return null
        val start = if (inputBuffer === buffer) plainInputStart else originalPosition
        val accepted = if (inputBuffer === buffer) submittedFrames - plainInputStartSubmitted else 0L
        if (accepted < 0 || frames.inputFrameBytes <= 0 || frames.rateHz <= 0) return null
        val suffix = try { Math.addExact(start.toLong(), Math.multiplyExact(accepted, frames.inputFrameBytes.toLong())) }
            catch (_: ArithmeticException) { return null }
        if (suffix !in start.toLong()..buffer.position().toLong() || suffix > buffer.limit()) return null
        // Bytes staged into the local trim buffer are backed by the same source buffer. Rewind
        // only to the exact prefix acknowledged by the plain output; the suffix is not replayed.
        buffer.position(suffix.toInt())
        active = null; activeFormat = null; activeLayout = null; activeNumeric = null; activeSourceLayout = null; activeWireLayout = null
        activeSelectedReceipt = null; activeProducerToInput = null; layout = null
        sourcePrecision = null; precisionBlock = null; intervals.clear(); intervalPending = null; intervalInvalid = false
        failedTrimSnapshot = null
        inputBuffer = null; trimBuffer = null; staging = null; pendingFormat = null; wanted = null
        submittedFrames = 0; receivedFrames = 0; trimmedStartFrames = 0; endOfStream = false; drainingForSwitch = false
        playbackThread = null; outputs.onRecoveryPosition(null, null)
        return PlayerClearPcmFailureReceipt(out, buffer, start, suffix.toInt(), accepted, frames.rateHz)
    }

    /** Detach a leg only after the Player owner has revoked it; no output operation occurs here. */
    @androidx.annotation.RestrictTo(androidx.annotation.RestrictTo.Scope.LIBRARY_GROUP)
    fun detachRetainedLeg(boundary: dev.usbdac.PlayerTerminalBoundary): OpenedOutput {
        check(playbackThread === Thread.currentThread())
        val out = checkNotNull(active)
        check(out.selected === boundary.output && boundary.output.isPlayerLegRevoked() && activeOutputToken === boundary.outputToken && (endOfStream || drainingForSwitch) &&
            out.failure == null && inputBuffer == null && pendingIntervalIsStagedSuccessor() && !intervalInvalid &&
            (trimBuffer?.position() ?: 0) <= trimEndBytes)
        val sameSinkTransition = drainingForSwitch
        active = null
        activeFormat = null; activeLayout = null; activeNumeric = null; activeSourceLayout = null; activeWireLayout = null
        activeSelectedReceipt = null; activeProducerToInput = null; layout = null
        if (!sameSinkTransition) { sourcePrecision = null; precisionBlock = null }
        intervals.clear(); if (!sameSinkTransition) intervalPending = null; intervalInvalid = false
        if (!sameSinkTransition) { dsdUnavailable(); dsdTag = null; retireNativeTag("player rollover") }
        outputs.onRecoveryPosition(null, null)
        inputBuffer = null; trimBuffer = null; staging = null
        if (!sameSinkTransition) pendingFormat = null
        trimStartBytes = 0; trimEndBytes = 0; receivedFrames = 0; trimmedStartFrames = 0
        submittedFrames = 0; startMediaTimeUsNeedsInit = true; startMediaTimeUsNeedsSync = false
        endOfStream = false; drainingForSwitch = false
        if (!sameSinkTransition) { wanted = null; playbackThread = null }
        return out
    }

    override fun flush() {
        if (originLedger != null || originInput != null) cancelAllOrigins(OriginCancellation.SEEK)
        transformedInterval = null
        retainedNativeControl = false
        transformDependencies.cancel()
        transformLedgerEpoch = Math.addExact(transformLedgerEpoch, 1L)
        transformDependencies = PlayerPcmTransformDependencies(transformLedgerEpoch)
        failedTrimSnapshot = null
        sealedPhysical = null; sealedPhysicalTarget = null; sealedPhysicalIdentity = null
        knownPhysicalFailureBytes = 0
        sourcePrecision = null; precisionBlock = null
        intervals.clear(); intervalPending = null; intervalInvalid = false
        if (active != null) activeOutputToken = Any()
        dsdUnavailable()
        dsdTag = null
        retireNativeTag("flush")
        outputs.onRecoveryPosition(null, null)
        startMediaTimeUsNeedsInit = true
        startMediaTimeUsNeedsSync = false
        submittedFrames = 0
        receivedFrames = 0
        trimmedStartFrames = 0
        trimBuffer?.clear()
        // A seek must not apply the track's encoder delay again. A pending configure still applies it.
        trimStartBytes = 0
        inputBuffer = null
        endOfStream = false
        drainingForSwitch = false
        val out = active ?: return
        // A seek or a skip is where a changed setting or a newly attached DAC takes effect.
        val reopen = out.failure != null || outputs.takeLookAgain() || wanted?.let { !sameFormat(out.request, it.request) } == true
        if (reopen) closeActive() else out.output.flush()
    }

    override fun reset() {
        if (originLedger != null || originInput != null) cancelAllOrigins(OriginCancellation.RELEASE)
        flush()
        closeActive()
        wanted = null
        playbackThread = null
    }

    override fun release() = reset()
    // endregion

    // region sink-ignored
    // A direct stream has no AudioTrack: ducking becomes the DAC's volume, the rest is not applied.
    override fun setVolume(volume: Float) = outputs.setVolumeMultiplier(volume)

    // Speed and silence skipping change the samples, so they are refused: the parameters stay at their defaults.
    override fun setPlaybackParameters(playbackParameters: PlaybackParameters) = Unit
    override fun getPlaybackParameters(): PlaybackParameters = PlaybackParameters.DEFAULT
    override fun setSkipSilenceEnabled(skipSilenceEnabled: Boolean) = Unit
    override fun getSkipSilenceEnabled(): Boolean = false

    override fun setListener(listener: AudioSink.Listener) {
        this.listener = listener
        (outputs as? PlayerPcmOutputConfiguration)?.setListener(listener)
    }

    override fun setAudioAttributes(audioAttributes: AudioAttributes) {
        attributes = audioAttributes
        (outputs as? PlayerPcmOutputConfiguration)?.setAudioAttributes(audioAttributes)
    }

    override fun getAudioAttributes(): AudioAttributes? = attributes
    override fun getAudioTrackBufferSizeUs(): Long = C.TIME_UNSET
    override fun setAudioSessionId(audioSessionId: Int) { (outputs as? PlayerPcmOutputConfiguration)?.setAudioSessionId(audioSessionId) }
    override fun setAuxEffectInfo(auxEffectInfo: AuxEffectInfo) { (outputs as? PlayerPcmOutputConfiguration)?.setAuxEffectInfo(auxEffectInfo) }
    override fun setPreferredDevice(audioDeviceInfo: AudioDeviceInfo?) { (outputs as? PlayerPcmOutputConfiguration)?.setPreferredDevice(audioDeviceInfo) }
    override fun setPlayerId(playerId: androidx.media3.exoplayer.analytics.PlayerId?) { if (playerId != null) (outputs as? PlayerPcmOutputConfiguration)?.setPlayerId(playerId) }
    override fun enableTunnelingV21() = Unit
    override fun disableTunneling() = Unit
    // endregion

    private companion object {
        const val STAGING_BYTES = 64 * 1024
        const val MAX_PADDING_BYTES = 16 * 1024 * 1024
    }
}
