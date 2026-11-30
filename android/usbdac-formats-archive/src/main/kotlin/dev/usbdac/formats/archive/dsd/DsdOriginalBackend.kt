package dev.usbdac.formats.archive.dsd

import androidx.annotation.OptIn
import androidx.media3.common.util.UnstableApi
import dev.usbdac.CaptureChannelPosition
import dev.usbdac.formats.essential.*
import dev.usbdac.media3.*
import dev.usbdac.sourceio.OwnedLocalInputLease

/** Source choice only; it grants no DSD-to-PCM conversion or physical transport fallback. */
class DsdSourceSelection(val sacdArea: SacdArea = SacdArea.STEREO,
    sacdMultichannelOrder: List<CaptureChannelPosition>? = null, val sacdTrack: Int? = null) {
    val sacdMultichannelOrder = sacdMultichannelOrder?.let { java.util.Collections.unmodifiableList(it.toList()) }
    init {
        require(sacdTrack == null || sacdTrack in 1..255)
        require(this.sacdMultichannelOrder == null || sacdArea == SacdArea.MULTICHANNEL &&
            this.sacdMultichannelOrder.size in setOf(5, 6) && this.sacdMultichannelOrder.distinct().size == this.sacdMultichannelOrder.size)
    }
}

@OptIn(UnstableApi::class)
internal class DsdOriginalBackend(private val selection: DsdSourceSelection, private val planRevision: Long) : NativeAudioBackendRegistration, NativeFixedProbeBackend {
    private val classifier = DsdPcmBackend(null)
    override val id = "archive-original-dsd"
    override fun recognizes(prefix: ByteArray) = classifier.recognizes(prefix)
    override fun fixedProbeWindows(prefix: ByteArray) = classifier.fixedProbeWindows(prefix)
    override fun classifyFixedProbe(results: List<NativeProbeResult>) = classifier.classifyFixedProbe(results)
    override fun prepare(request: NativeBackendRequest): PreparedNativeAudioInput = originalPrepared(id, request, planRevision) {
        val prefix = ByteArray(4)
        if (request.input.readAt(0, prefix, 0, 4) != 4) throw DsdSourceFailure("truncated")
        when (String(prefix, Charsets.US_ASCII)) {
            "DSD " -> DsfSource.prepare(request.input, request.cancelled)
            "FRM8" -> try { DffRawSource.prepare(request.input, request.cancelled) }
                catch (error: DsdSourceFailure) { if (error.reason == "dst_requires_decoder") DffDstSource.prepare(request.input, request.cancelled, request.retirementRegistry) else throw error }
            else -> SacdSource.prepare(request.input, request.cancelled, if (selection.sacdArea == SacdArea.STEREO) 2 else 1,
                selection.sacdMultichannelOrder, selection.sacdTrack)
        }
    }
}

@OptIn(UnstableApi::class)
internal class WavPackOriginalDsdBackend(private val planRevision: Long) : NativeAudioBackendRegistration {
    override val id = "archive-original-wavpack-dsd"
    override fun recognizes(prefix: ByteArray) = prefix.size >= 4 && prefix.copyOfRange(0, 4).contentEquals("wvpk".toByteArray())
    override fun probe(prefix: ByteArray): NativeBackendProbe = when {
        !recognizes(prefix) -> NativeBackendProbe.NOT_CANDIDATE
        prefix.size < 32 -> NativeBackendProbe.NEED_UP_TO_1084
        prefix[27].toInt() and 0x80 != 0 -> NativeBackendProbe.CANDIDATE
        else -> NativeBackendProbe.NOT_CANDIDATE
    }
    override fun prepare(request: NativeBackendRequest): PreparedNativeAudioInput =
        originalPrepared(id, request, planRevision) { WavPackDsdSource.prepare(request) }
}

@OptIn(UnstableApi::class)
private fun originalPrepared(id: String, request: NativeBackendRequest, planRevision: Long, create: () -> DsdSource): PreparedNativeAudioInput {
    fun tracked() = trackedDsdSource(request, create)
    val source = tracked()
    return try { DsdOriginalPrepared(id, request.input, source, ::tracked, planRevision) }
    catch (failure: Throwable) { try { source.close() } catch (close: Throwable) { failure.addSuppressed(close) }; throw failure }
}

/** Serialized exclusively by the media-period loader. Seek replays from source bit zero. */
@OptIn(UnstableApi::class)
private class DsdOriginalPrepared(id: String, private val owner: OwnedLocalInputLease,
    initial: DsdSource, private val reopen: () -> DsdSource, private val planRevision: Long) : PreparedDsdAudioInput, DsdReportSource {
    private var source: DsdSource? = initial
    private val info = initial.descriptor
    private val sourceFrames = Math.addExact(info.validBitsPerChannel, 7) / 8
    private val seekMethod = if (initial.supportsByteAlignedSeek) "DSD_POSITIONAL" else "DSD_REPLAY"
    override val dsdDescriptor = DsdStreamDescriptor(info.sourceIdentity, info.bitRate, info.positions, info.validBitsPerChannel, info.codec)
    override val descriptor = NativeBackendDescriptor(id, info.codec, "audio/x-dsd", info.bitRate / 8, info.channels,
        8, sourceFrames, NativePcmNumericKind.SIGNED_MSB_INT32, null, false, "original_dsd", "dsd_source_named_positions", 0,
        emptyList(), origin = "ORIGINAL_DSD", sourcePrecisionBits = null,
        seekMethod = seekMethod, requiresActivation = true)
    private var epoch = 0L
    private var readBits = 0L
    private var skipToBit = 0L
    private var firstBit = 0L
    private var ended = false
    private var pending: DsdStreamBlock? = null
    private val cancelled = java.util.concurrent.atomic.AtomicBoolean(false)
    private val reportLock = Any()
    private var bound: DsdOccurrenceKey? = null
    @Volatile private var snapshot: OriginalDsdReport? = null
    @Volatile private var sourceBinding: DsdSourceBinding? = DsdSourceBinding(info.sourceIdentity, 1, planRevision)
    private fun invalidate() = synchronized(reportLock) { bound = null; snapshot = null; sourceBinding = null }
    private fun publish() = synchronized(reportLock) {
        if (cancelled.get()) return@synchronized
        sourceBinding = DsdSourceBinding(info.sourceIdentity, epoch + 1, planRevision)
        bound?.let { key ->
            if (key.sourceEpoch == epoch + 1) snapshot = OriginalDsdReport(key, info.bitRate, info.positions,
                info.validBitsPerChannel, firstBit, (readBits - firstBit).coerceAtLeast(0), 0, ended)
        }
    }
    override fun dsdSourceBinding(): DsdSourceBinding? = sourceBinding
    override fun bindDsdOccurrence(key: DsdOccurrenceKey): Boolean = synchronized(reportLock) {
        if (cancelled.get() || sourceBinding != DsdSourceBinding(key.sourceIdentity, key.sourceEpoch, key.planRevision)) return@synchronized false
        if (bound == key) return@synchronized true
        if (bound != null) return@synchronized false
        bound = key
        snapshot = OriginalDsdReport(key, info.bitRate, info.positions, info.validBitsPerChannel, firstBit,
            (readBits - firstBit).coerceAtLeast(0), 0, ended)
        true
    }
    override fun originalDsd(expected: DsdOccurrenceKey): OriginalDsdReport? = snapshot?.takeIf { it.key == expected }
    override fun activate() { checkNotNull(source).activate(epoch + 1, 0); publish() }
    override fun next(): NativeNormalizedBlock? = throw DsdSourceFailure("original_dsd_has_no_pcm_blocks")
    override fun nextDsdBlock(): DsdStreamBlock? {
        if (cancelled.get()) throw DsdSourceFailure("cancelled")
        if (ended) return null
        pending?.let { pending = null; return it }
        while (true) {
            if (cancelled.get()) throw DsdSourceFailure("cancelled")
            val block = checkNotNull(source).next() ?: run {
                if (readBits != info.validBitsPerChannel) throw DsdSourceFailure("short_source")
                ended = true; publish(); return null
            }
            if (cancelled.get()) throw DsdSourceFailure("cancelled")
            if (block.epoch != epoch + 1 || block.firstSourceBit != readBits || block.firstBitInByte != 0 ||
                block.validBitsPerChannel <= 0 || block.validBitsPerChannel > info.validBitsPerChannel - readBits ||
                block.interleavedMsb.size.toLong() != (block.validBitsPerChannel + 7) / 8 * info.channels ||
                (block.validBitsPerChannel % 8 != 0L && block.validBitsPerChannel != info.validBitsPerChannel - readBits))
                throw DsdSourceFailure("bit_ledger_mismatch")
            readBits = Math.addExact(readBits, block.validBitsPerChannel)
            if (readBits <= skipToBit) { publish(); continue }
            val dropped = (skipToBit - block.firstSourceBit).coerceAtLeast(0)
            if (dropped % 8 != 0L) throw DsdSourceFailure("unaligned_seek")
            val byteOffset = Math.multiplyExact(dropped / 8, info.channels.toLong()).toInt()
            val data = block.interleavedMsb.copyOfRange(byteOffset, block.interleavedMsb.size)
            val first = block.firstSourceBit + dropped; val valid = block.validBitsPerChannel - dropped
            publish()
            return DsdStreamBlock(epoch + 1, first, valid, 0, data, info.channels)
        }
    }
    override fun seek(targetFrame: Long, nextEpoch: Long): NativeSeekResult {
        if (targetFrame !in 0..sourceFrames || nextEpoch <= epoch || nextEpoch == Long.MAX_VALUE) throw DsdSourceFailure("invalid_seek")
        invalidate()
        val targetBit = if (targetFrame == sourceFrames) info.validBitsPerChannel else Math.multiplyExact(targetFrame, 8)
        val input = checkNotNull(source)
        val direct = targetFrame < sourceFrames && input.supportsByteAlignedSeek
        input.seek(nextEpoch + 1, if (direct) targetBit else 0)
        epoch = nextEpoch; readBits = if (direct) targetBit else 0; skipToBit = targetBit
        firstBit = skipToBit; ended = targetFrame == sourceFrames; pending = null; publish()
        if (ended) return NativeSeekResult(nextEpoch, sourceFrames, true, seekMethod)
        // The loader acknowledges only an actual verified successor block; retain it for delivery.
        val landing = nextDsdBlock() ?: throw DsdSourceFailure("seek_landing_missing")
        if (landing.firstSourceBit != skipToBit) throw DsdSourceFailure("seek_landing_mismatch")
        pending = landing
        return NativeSeekResult(nextEpoch, landing.firstSourceBit / 8, false, seekMethod)
    }
    override fun retireDecoder() { invalidate(); val old = source; source = null; old?.close() }
    override fun reprepare() {
        check(source == null); owner.validateIdentity(); val replacement = reopen()
        if (replacement.descriptor != info || replacement.supportsByteAlignedSeek != (seekMethod == "DSD_POSITIONAL")) { replacement.close(); throw DsdSourceFailure("source_changed") }
        source = replacement; readBits = 0; firstBit = 0; skipToBit = 0; ended = false
        try { activate() } catch (failure: Throwable) { source = null; invalidate(); replacement.close(); throw failure }
    }
    override fun cancel() { cancelled.set(true); invalidate(); source?.cancel(); owner.cancel() }
    override fun close() = retireDecoder()
}
