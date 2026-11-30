package dev.usbdac.formats.archive.dsd

import androidx.annotation.OptIn
import androidx.media3.common.C
import androidx.media3.common.util.UnstableApi
import dev.usbdac.*
import dev.usbdac.formats.essential.*
import dev.usbdac.media3.DsdOccurrenceKey
import dev.usbdac.media3.DsdConversionSpanIdentity
import dev.usbdac.media3.DsdConversionSpanKey
import dev.usbdac.media3.DsdConversionSpanEvidence
import dev.usbdac.media3.DsdConversionSpanProgress
import dev.usbdac.media3.DsdConversionSpanPhase
import dev.usbdac.media3.DsdConversionExactness
import dev.usbdac.media3.DsdConversionEvidenceSource
import dev.usbdac.media3.DsdReportSource
import dev.usbdac.media3.DsdSourceBinding
import dev.usbdac.media3.OriginalDsdReport
import dev.usbdac.media3.NativePcmNumericKind
import dev.usbdac.media3.PcmLayoutDescriptor
import dev.usbdac.media3.PcmLayoutEvidence
import dev.usbdac.sourceio.OwnedLocalInputLease
import java.io.ByteArrayOutputStream
import java.nio.ByteBuffer
import kotlinx.coroutines.flow.MutableStateFlow
import kotlinx.coroutines.flow.StateFlow

/** Explicit lossy conversion; no native DSD/DoP transport permission is implied. */
enum class SacdArea { STEREO, MULTICHANNEL }
class DsdPcmConversionPolicy(val outputSampleRate: Int = 176400, val headroomDb: Double = 0.0,
    val sacdArea: SacdArea = SacdArea.STEREO, sacdMultichannelOrder: List<CaptureChannelPosition>? = null,
    val sacdTrack: Int? = null, val narrowing: NarrowingMode = NarrowingMode.TRUNCATE,
    val quality: ResampleQuality = ResampleQuality.HIGH, val ditherSeed: Long? = null, val planRevision: Long = 0) {
    val sacdMultichannelOrder: List<CaptureChannelPosition>? = sacdMultichannelOrder?.let { java.util.Collections.unmodifiableList(it.toList()) }
    init {
        require(planRevision >= 0 && outputSampleRate in 8000..384000 && headroomDb.isFinite() && headroomDb in -60.0..0.0 && (sacdTrack == null || sacdTrack in 1..255) && (ditherSeed == null || ditherSeed >= 0))
        require(this.sacdMultichannelOrder == null || (sacdArea == SacdArea.MULTICHANNEL && this.sacdMultichannelOrder.size in setOf(5, 6) && this.sacdMultichannelOrder.distinct().size == this.sacdMultichannelOrder.size))
    }
}

/** Source-side bit ledger; byte padding is never credited as valid source bits. */
internal data class DsdPcmLedger(val sourceIdentity: String, val epoch: Long, val firstBit: Long,
    val consumedValidBits: Long, val paddedTailBitsPerChannel: Int, val emittedPcmFrames: Long,
    val filterDelayByteFrames: Int, val drained: Boolean)

@OptIn(UnstableApi::class)
internal class DsdPcmBackend(private val policy: DsdPcmConversionPolicy?, override val id: String = "archive-dsd-to-pcm") : NativeAudioBackendRegistration, NativeFixedProbeBackend {
    override fun recognizes(prefix: ByteArray): Boolean = prefix.size >= 4 &&
        (prefix.copyOfRange(0, 4).contentEquals("DSD ".toByteArray()) ||
            (prefix.size >= 16 && prefix.copyOfRange(0, 4).contentEquals("FRM8".toByteArray()) &&
                prefix.copyOfRange(12, 16).contentEquals("DSD ".toByteArray())))
    override fun fixedProbeWindows(prefix: ByteArray): List<NativeProbeWindow> = if (recognizes(prefix)) emptyList() else
        listOf(NativeProbeWindow(1_044_480, 8), NativeProbeWindow(1_052_652, 8))
    override fun classifyFixedProbe(results: List<NativeProbeResult>): NativeBackendProbe {
        if (results.isEmpty()) return NativeBackendProbe.NOT_CANDIDATE
        if (results.size != 2 || results[0].window != NativeProbeWindow(1_044_480, 8) || results[1].window != NativeProbeWindow(1_052_652, 8))
            throw DsdSourceFailure("invalid_sacd_probe")
        val matches = results.count { it.status == NativeProbeStatus.BYTES && it.bytes()!!.contentEquals("SACDMTOC".toByteArray()) }
        if (matches > 1) throw DsdSourceFailure("ambiguous_sacd_geometry")
        return if (matches == 1) NativeBackendProbe.CANDIDATE else NativeBackendProbe.NOT_CANDIDATE
    }
    override fun prepare(request: NativeBackendRequest): PreparedNativeAudioInput {
        val allowed = policy ?: throw DsdSourceFailure("explicit_pcm_conversion_required")
        fun create(): DsdSource {
            val prefix = ByteArray(4)
            if (request.input.readAt(0, prefix, 0, 4) != 4) throw DsdSourceFailure("truncated")
            return when (String(prefix, Charsets.US_ASCII)) {
                "DSD " -> DsfSource.prepare(request.input, request.cancelled)
                "FRM8" -> try { DffRawSource.prepare(request.input, request.cancelled) }
                    catch (error: DsdSourceFailure) { if (error.reason == "dst_requires_decoder") DffDstSource.prepare(request.input, request.cancelled, request.retirementRegistry) else throw error }
                else -> SacdSource.prepare(request.input, request.cancelled, if (allowed.sacdArea == SacdArea.STEREO) 2 else 1,
                    allowed.sacdMultichannelOrder, allowed.sacdTrack)
            }
        }
        return prepareSource(request, ::create)
    }
    internal fun prepareSource(request: NativeBackendRequest, create: () -> DsdSource): PreparedNativeAudioInput {
        val allowed = policy ?: throw DsdSourceFailure("explicit_pcm_conversion_required")
        fun tracked() = trackedDsdSource(request, create)
        val source = tracked()
        return try { Prepared(source, request.input, request.cancelled, allowed, ::tracked, id, request.retirementRegistry) } catch (failure: Throwable) {
            try { source.close() } catch (close: Throwable) { failure.addSuppressed(close) }; throw failure
        }
    }
    private class Prepared(initial: DsdSource, private val owner: OwnedLocalInputLease,
        private val cancelled: () -> Boolean, private val policy: DsdPcmConversionPolicy, private val reopen: () -> DsdSource, private val backendId: String,
        private val retirement: dev.usbdac.player.PlaybackRetirementRegistry?) : PreparedNativeAudioInput, DsdReportSource, DsdConversionEvidenceSource {
        private var source: DsdSource? = initial
        private val info = initial.descriptor
        private val channels = info.channels
        private val layout = if (channels in setOf(3, 4, 5, 6, 8)) PcmLayoutDescriptor(info.positions.mapIndexed { index, position -> CaptureChannel(index, position) }, if (info.layoutFromCaller) PcmLayoutEvidence.TRUSTED_CALLER else PcmLayoutEvidence.DECODER_CHANNEL_LAYOUT, 0) else null
        private val maxFrames: Long = Math.addExact(Math.floorDiv(Math.addExact(Math.multiplyExact(info.validBitsPerChannel, policy.outputSampleRate.toLong()), info.bitRate - 1L), info.bitRate.toLong()), policy.outputSampleRate.toLong() * 2)
        override val descriptor = NativeBackendDescriptor(backendId, info.codec, "audio/x-dsd", policy.outputSampleRate,
            channels, 32, C.TIME_UNSET, NativePcmNumericKind.SIGNED_MSB_INT32, null, false,
            if (info.validBitsPerChannel % 8L == 0L) "explicit_lossy_dsd_to_pcm" else "explicit_lossy_dsd_to_pcm_idle_padded_tail", if (info.layoutFromCaller) "caller_declared_sacd_order" else "dsd_source_named_positions", 0,
            if (channels <= 2) info.positions.map { it.ordinal } else emptyList(),
            length = NativeBackendLength.RenderBounded(maxFrames, Math.multiplyExact(info.validBitsPerChannel / info.bitRate, 1_000_000L) + (info.validBitsPerChannel % info.bitRate) * 1_000_000L / info.bitRate),
            origin = "DSD_CONVERTED_PCM", sourcePrecisionBits = 1, seekMethod = "DSD_REPLAY", requiresActivation = true,
            settingsIdentity = "rate=${policy.outputSampleRate};gain=${policy.headroomDb};quality=${policy.quality};narrow=${policy.narrowing};seed=${policy.ditherSeed ?: "default"}",
            pcmLayout = layout)
        private var converter: DsdPcmOutput? = null
        private var converterTicket: dev.usbdac.player.PlaybackRetirementTicket? = null
        private fun newConverter(collector: CollectOutput): DsdPcmOutput {
            val ticket = retirement?.register("DSD_PCM_CONVERTER")
            return try {
                DsdPcmOutput(collector, info.bitRate, channels, policy.outputSampleRate, channels, PcmLayout.PCM_32,
                    ConversionOptions(narrowing = policy.narrowing, quality = policy.quality, headroomDb = policy.headroomDb, ditherSeed = policy.ditherSeed))
                    .also { converterTicket = ticket }
            } catch (error: Throwable) {
                ticket?.unknown("converter construction disposition unknown: ${error.javaClass.simpleName}"); throw error
            }
        }
        private fun closeConverter(value: DsdPcmOutput?) {
            val ticket = converterTicket; converterTicket = null
            ticket?.releaseRequested()
            try { value?.close(); ticket?.quiescent() }
            catch (error: Throwable) { ticket?.failed("converter close failed: ${error.javaClass.simpleName}"); throw error }
        }
        private var output: CollectOutput? = null
        private var pending: ByteBuffer? = null
        private var replayPcm: ByteArray? = null
        private var pendingValidBits = 0L
        private var epoch = 0L
        private var emitted = 0L
        private var consumedBits = 0L
        private var firstBit = 0L
        private var inputEnded = false
        private var drained = false
        private var delay = 0
        private var replaying = false
        private var discardedPcmPrefix = 0L
        @Volatile private var conversionMap: DsdConversionMap? = null
        private val retiredMaps = linkedMapOf<DsdOccurrenceKey, DsdConversionMap>()
        private val reportLock = Any()
        private val reportCancelled = java.util.concurrent.atomic.AtomicBoolean(false)
        private data class Progress(val binding: DsdSourceBinding?, val firstBit: Long, val consumed: Long,
            val padding: Int, val ended: Boolean)
        @Volatile private var progress = Progress(DsdSourceBinding(info.sourceIdentity, 1, policy.planRevision), 0, 0, 0, false)
        private var reportKey: DsdOccurrenceKey? = null
        @Volatile private var report: OriginalDsdReport? = null
        override fun dsdSourceBinding(): DsdSourceBinding? = progress.binding
        override fun bindDsdOccurrence(key: DsdOccurrenceKey): Boolean = synchronized(reportLock) {
            val current = progress
            if (reportCancelled.get() || current.binding != DsdSourceBinding(key.sourceIdentity, key.sourceEpoch, key.planRevision)) return@synchronized false
            conversionMap?.takeIf { it.key != key }?.let { previous ->
                if (previous.hasInFlight()) {
                    if (retiredMaps.size >= 8) return@synchronized false
                    retiredMaps[previous.key] = previous
                }
                conversionMap = null
            }
            if (reportKey == key) return@synchronized true
            if (reportKey != null) return@synchronized false
            reportKey = key
            report = snapshot(key, current)
            true
        }
        override fun originalDsd(expected: DsdOccurrenceKey): OriginalDsdReport? = report?.takeIf { it.key == expected }
        private fun snapshot(key: DsdOccurrenceKey, current: Progress) = OriginalDsdReport(key, info.bitRate,
            info.positions, info.validBitsPerChannel, current.firstBit, current.consumed, current.padding, current.ended)
        private fun publishReport() {
            val current = Progress(DsdSourceBinding(info.sourceIdentity, epoch + 1, policy.planRevision), firstBit, consumedBits,
                if (inputEnded) ((8 - info.validBitsPerChannel % 8) % 8).toInt() else 0, inputEnded)
            synchronized(reportLock) {
                if (reportCancelled.get()) return@synchronized
                progress = current
                report = reportKey?.takeIf { it.sourceEpoch == current.binding?.sourceEpoch }?.let { snapshot(it, current) }
            }
        }
        private fun invalidateReport() = synchronized(reportLock) {
            progress = Progress(null, 0, 0, 0, false); reportKey = null; report = null
            val map = conversionMap
            if (map == null || !map.hasInFlight()) conversionMap = null
            else if (retiredMaps.size < 8) { retiredMaps[map.key] = map; conversionMap = null }
            // When eight predecessors remain unresolved, retain this map in the current slot;
            // new binding refuses until a real retirement frees capacity.
        }
        override fun dsdConversionSpan(expected: DsdConversionSpanKey): DsdConversionSpanEvidence? {
            val map = synchronized(reportLock) {
                conversionMap?.takeIf { it.key == expected.occurrence } ?: retiredMaps[expected.occurrence]
            } ?: return null
            if (expected.identity.sourceEpoch != map.key.sourceEpoch) return null
            val span = map.find(expected.identity.spanId) ?: return null
            return DsdConversionSpanEvidence(expected, map.settingsIdentity, map.sourceBitRateHz, map.pcmRateHz,
                map.algorithmicDelayByteFrames, map.replayOriginBit, map.discardedPcmPrefix, span.pcmStartFrame, span.pcmFrameCount,
                span.sourceValidBitStart, span.sourceValidBitEndExclusive, span.startRemainder, span.endRemainder,
                when (span.phase) {
                    DsdConversionPhase.REPLAY_HISTORY -> DsdConversionSpanPhase.REPLAY_HISTORY
                    DsdConversionPhase.PRESENTATION -> DsdConversionSpanPhase.PRESENTATION
                    DsdConversionPhase.CONVERTER_DRAIN -> DsdConversionSpanPhase.CONVERTER_DRAIN
                }, DsdConversionExactness.UNAVAILABLE)
        }
        private fun findMap(expected: DsdConversionSpanKey): DsdConversionMap? = synchronized(reportLock) {
            (conversionMap?.takeIf { it.key == expected.occurrence } ?: retiredMaps[expected.occurrence])
                ?.takeIf { it.key.sourceEpoch == expected.identity.sourceEpoch }
        }
        override fun dsdConversionProgress(expected: DsdConversionSpanKey): DsdConversionSpanProgress? {
            val progress = findMap(expected)?.progress(expected.identity.spanId) ?: return null
            return DsdConversionSpanProgress(expected, progress.first, progress.second, progress.third)
        }
        override fun accepted(key: DsdConversionSpanKey, firstPcmFrame: Long, acceptedFrames: Int) {
            findMap(key)?.accepted(key.identity.spanId, firstPcmFrame, acceptedFrames)
        }
        override fun discarded(key: DsdConversionSpanKey, firstPcmFrame: Long, discardedFrames: Int) {
            findMap(key)?.discarded(key.identity.spanId, firstPcmFrame, discardedFrames)
        }
        override fun unavailable(key: DsdConversionSpanKey) { findMap(key)?.unavailable(key.identity.spanId) }
        override fun retireDsdConversionSpan(expected: DsdConversionSpanKey): Boolean = synchronized(reportLock) {
            val map = conversionMap?.takeIf { it.key == expected.occurrence } ?: retiredMaps[expected.occurrence]
                ?: return@synchronized false
            if (expected.identity.sourceEpoch != map.key.sourceEpoch || !map.retire(expected.identity.spanId)) return@synchronized false
            if (!map.hasInFlight() && reportKey != map.key) {
                if (conversionMap === map) conversionMap = null
                retiredMaps.remove(map.key)
            }
            true
        }
        private fun spanFor(start: Long, frames: Int): DsdConversionSpanIdentity? {
            if (replaying) return null
            return synchronized(reportLock) {
                if (reportCancelled.get()) throw DsdSourceFailure("cancelled")
                val key = reportKey ?: throw DsdSourceFailure("dsd_conversion_occurrence_unbound")
                val map = conversionMap ?: DsdConversionMap(key, checkNotNull(descriptor.settingsIdentity), info.bitRate,
                    policy.outputSampleRate, delay, 0, discardedPcmPrefix, info.validBitsPerChannel).also { conversionMap = it }
                if (map.key != key) throw DsdSourceFailure("dsd_conversion_epoch_changed")
                val span = map.append(start, frames, if (inputEnded) DsdConversionPhase.CONVERTER_DRAIN else DsdConversionPhase.PRESENTATION)
                DsdConversionSpanIdentity(key.sourceEpoch, span.id)
            }
        }
        init {
            if (channels !in setOf(1, 2, 3, 4, 5, 6, 8)) throw DsdSourceFailure("pcm_layout_unqualified")
        }
        fun ledger(): DsdPcmLedger = DsdPcmLedger(info.sourceIdentity, epoch, firstBit, consumedBits,
            ((8 - info.validBitsPerChannel % 8) % 8).toInt(), emitted, delay, drained)
        @Synchronized override fun activate() {
            check(converter == null)
            val activeSource = checkNotNull(source)
            val collector = CollectOutput(channels)
            val created = newConverter(collector)
            try { activeSource.activate(epoch + 1, firstBit) } catch (failure: Throwable) {
                try { closeConverter(created) } catch (close: Throwable) { if (close !== failure) failure.addSuppressed(close) }
                throw failure
            }
            delay = created.filterDelayByteFrames; output = collector; converter = created
        }
        @Synchronized override fun next(): NativeNormalizedBlock? {
            val converter = checkNotNull(converter) { "DSD converter is not activated" }
            val output = checkNotNull(output)
            while (true) {
                val pcm = replayPcm?.also { replayPcm = null } ?: output.take()
                if (pcm.isNotEmpty()) {
                    if (cancelled() || owner.isCancelled()) throw DsdSourceFailure("cancelled")
                    owner.validateIdentity()
                    if (cancelled() || owner.isCancelled()) throw DsdSourceFailure("cancelled")
                    val frames = pcm.size / (channels * 4)
                    val start = emitted; emitted = Math.addExact(emitted, frames.toLong())
                    if (emitted > maxFrames) throw DsdSourceFailure("pcm_frame_limit")
                    val span = spanFor(start, frames)
                    return NativeNormalizedBlock(epoch, start, frames, NativePcmNumericKind.SIGNED_MSB_INT32, pcm, channels,
                        NativeSpanProof.RenderedEngineSpan(start, frames), layout?.descriptorRevision, dsdConversionSpan = span)
                }
                if (drained) {
                    if (cancelled() || owner.isCancelled()) throw DsdSourceFailure("cancelled")
                    owner.validateIdentity()
                    if (cancelled() || owner.isCancelled()) throw DsdSourceFailure("cancelled")
                    return null
                }
                if (inputEnded) {
                    converter.drain()
                    if (converter.isDrained) drained = true
                    continue
                }
                var block = pending
                if (block == null) {
                    val sourceBlock = checkNotNull(source).next()
                    if (sourceBlock == null) {
                        if (consumedBits != info.validBitsPerChannel) throw DsdSourceFailure("short_source")
                        inputEnded = true
                        publishReport()
                        continue
                    }
                    if (sourceBlock.epoch != epoch + 1 || sourceBlock.firstSourceBit != consumedBits ||
                        sourceBlock.firstBitInByte != 0 || sourceBlock.validBitsPerChannel <= 0 ||
                        sourceBlock.validBitsPerChannel > info.validBitsPerChannel - consumedBits ||
                        sourceBlock.interleavedMsb.size.toLong() != ((sourceBlock.validBitsPerChannel + 7) / 8) * channels ||
                        (sourceBlock.validBitsPerChannel % 8 != 0L && sourceBlock.validBitsPerChannel != info.validBitsPerChannel - consumedBits))
                        throw DsdSourceFailure("bit_ledger_mismatch")
                    val validTail = (sourceBlock.validBitsPerChannel % 8).toInt()
                    val input = if (validTail == 0) sourceBlock.interleavedMsb else sourceBlock.interleavedMsb.copyOf()
                    if (validTail != 0) {
                        // Fill only non-source bits with the declared alternating DSD idle pattern.
                        val lowMask = (1 shl (8 - validTail)) - 1
                        for (lane in 0 until channels) {
                            val index = input.size - channels + lane
                            input[index] = ((input[index].toInt() and lowMask.inv()) or (0x69 and lowMask)).toByte()
                        }
                    }
                    pendingValidBits = sourceBlock.validBitsPerChannel
                    block = ByteBuffer.wrap(input)
                    pending = block
                }
                val before = block.remaining(); val used = converter.write(block)
                if (used < 0 || used > before || used % channels != 0) throw DsdSourceFailure("converter_consumption")
                val validUsed = minOf(pendingValidBits, used.toLong() / channels * 8)
                consumedBits = Math.addExact(consumedBits, validUsed)
                publishReport()
                pendingValidBits -= validUsed
                if (!block.hasRemaining()) {
                    if (pendingValidBits != 0L) throw DsdSourceFailure("bit_ledger_mismatch")
                    pending = null
                }
                if (used == 0 && output.isEmpty()) throw DsdSourceFailure("converter_stalled")
            }
        }
        @Synchronized override fun seek(targetFrame: Long, nextEpoch: Long): NativeSeekResult {
            if (targetFrame < 0 || targetFrame > maxFrames || nextEpoch <= epoch || nextEpoch == Long.MAX_VALUE)
                throw DsdSourceFailure("invalid_seek")
            // Replaying from bit zero preserves filter history; never derive a bit position by
            // subtracting the algorithmic delay. Discard only actually rendered PCM frames.
            invalidateReport()
            val old = converter; converter = null; closeConverter(old); output = null
            checkNotNull(source).seek(nextEpoch + 1, 0)
            epoch = nextEpoch; emitted = 0; consumedBits = 0; firstBit = 0; pending = null; pendingValidBits = 0; replayPcm = null; inputEnded = false; drained = false
            publishReport()
            val collector = CollectOutput(channels)
            converter = newConverter(collector).also { delay = it.filterDelayByteFrames }
            output = collector
            discardedPcmPrefix = targetFrame
            replaying = true
            try { while (emitted < targetFrame) {
                val block = next() ?: return NativeSeekResult(nextEpoch, emitted, true, "DSD_REPLAY")
                if (emitted > targetFrame) {
                    val dropFrames = (targetFrame - block.sourceFrameStart).toInt()
                    val bytes = block.bytes(); bytes.position(dropFrames * channels * 4)
                    replayPcm = ByteArray(bytes.remaining()).also { bytes.get(it) }
                    emitted = targetFrame
                }
            } } finally { replaying = false }
            return NativeSeekResult(nextEpoch, targetFrame, false, "DSD_REPLAY")
        }
        @Synchronized override fun retireDecoder() {
            invalidateReport()
            val old = converter; converter = null; output = null
            val input = source; source = null
            var failure: Throwable? = null
            try { closeConverter(old) } catch (error: Throwable) { failure = error }
            try { input?.close() } catch (error: Throwable) {
                if (failure == null) failure = error else if (failure !== error) failure.addSuppressed(error)
            }
            failure?.let { throw it }
        }
        @Synchronized override fun reprepare() {
            check(source == null && converter == null); owner.validateIdentity()
            val replacement = reopen()
            if (replacement.descriptor != info) { replacement.close(); throw DsdSourceFailure("source_changed") }
            source = replacement
            emitted = 0; consumedBits = 0; firstBit = 0; pending = null; pendingValidBits = 0; replayPcm = null; inputEnded = false; drained = false; discardedPcmPrefix = 0
            publishReport()
            try { activate() } catch (failure: Throwable) {
                source = null
                invalidateReport()
                try { replacement.close() } catch (close: Throwable) { failure.addSuppressed(close) }
                throw failure
            }
        }
        override fun cancel() { reportCancelled.set(true); invalidateReport(); source?.cancel(); owner.cancel() }
        override fun close() = retireDecoder()
    }

    private class CollectOutput(private val channels: Int) : PcmOutput {
        private val bytes = ByteArrayOutputStream()
        private var drained = false
        private var closed = false
        override val writableBytes: Int get() = if (closed || drained) 0 else 65536 - bytes.size()
        override fun write(buffer: ByteBuffer): Int {
            check(!closed && !drained)
            val count = minOf(buffer.remaining(), writableBytes) / (channels * 4) * (channels * 4)
            val data = ByteArray(count); buffer.get(data); bytes.write(data); return count
        }
        fun isEmpty(): Boolean = bytes.size() == 0
        fun take(): ByteArray = bytes.toByteArray().also { bytes.reset() }
        override fun play() = Unit
        override fun pause() = Unit
        override fun flush() { check(!closed); bytes.reset(); drained = false }
        override fun drain() { check(!closed); drained = true }
        override val isDrained: Boolean get() = drained
        override val playedFrames: Long get() = 0L
        override val latencyFrames: Long get() = 0L
        override val bitPerfect: StateFlow<BitPerfectState> = MutableStateFlow(BitPerfectState.NotVerified(null, "DSD converted to PCM"))
        override fun close() { closed = true }
    }
}
