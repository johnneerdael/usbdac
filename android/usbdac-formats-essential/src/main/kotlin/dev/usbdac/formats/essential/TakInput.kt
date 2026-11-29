package dev.usbdac.formats.essential

import dev.usbdac.media3.NativePcmNumericKind
import dev.usbdac.sourceio.OwnedLocalInputLease
import java.io.IOException
import java.util.ArrayDeque

@androidx.annotation.OptIn(androidx.media3.common.util.UnstableApi::class)
internal class TakRegistration : NativeAudioBackendRegistration {
    override val id = "ffmpeg-tak"
    override fun recognizes(prefix: ByteArray) = prefix.size >= 4 && String(prefix, 0, 4, Charsets.US_ASCII) == "tBaK"
    override fun inspect(request: NativeBackendRequest): NativeBackendInspection {
        val prepared = prepare(request)
        return object : NativeBackendInspection {
            private var value: PreparedNativeAudioInput? = prepared
            override fun commit() = checkNotNull(value).also { value = null }
            override fun close() { value?.close(); value = null }
        }
    }
    override fun prepare(request: NativeBackendRequest): PreparedNativeAudioInput {
        val owner = request.input; val receipt = owner.resourceReceipt(); val now = { android.os.SystemClock.elapsedRealtime() }; val deadline = now() + 2000
        fun active() {
            if (request.cancelled() || owner.isCancelled()) throw IOException("TAK preflight cancelled")
            owner.validateIdentity(); if (owner.resourceReceipt() != receipt) throw SourceChangedException("TAK owner changed")
        }
        val cursor = ContainerHeaderCursor(owner.grantedLength(), owner::readAt, ::active, now, deadline)
        val proof = when (val result = TakHeaderScan.inspect(cursor)) {
            is TakHeaderScan.Result.Qualified -> result.value
            is TakHeaderScan.Result.Unqualified -> throw NativeBackendFailure("profile_unqualified", false)
            is TakHeaderScan.Result.Corrupt -> throw NativeFormatException(result.reason)
        }
        cursor.verifyRawEvidence(deadline, admission = true); active()
        return TakInput(owner, proof, request.cancelled) { active(); cursor.verifyRawEvidence(); active() }
    }
}

@androidx.annotation.OptIn(androidx.media3.common.util.UnstableApi::class)
internal class TakInput(private val owner: OwnedLocalInputLease, private val proof: TakHeaderScan.Evidence,
    private val cancelledByHost: () -> Boolean, private val verifyHeaders: () -> Unit) : PreparedNativeAudioInput, dev.usbdac.player.PlaybackRetirementRegistryConsumer {
    private val contexts = NativeContextScope()
    override fun bindPlaybackRetirement(registry: dev.usbdac.player.PlaybackRetirementRegistry) = contexts.bindPlaybackRetirement(registry)
    private val receipt = owner.resourceReceipt(); private val logicalLength = Math.addExact(proof.dataOffset, proof.dataLength)
    override val descriptor = NativeBackendDescriptor("ffmpeg-tak", "TAK", "audio/tak", proof.rate, proof.channels, proof.bits, proof.samples,
        NativePcmNumericKind.SIGNED_MSB_INT32, null, false, "lossless_integer", "tak_channel_order", 0,
        (1..proof.channels).toList(), origin = "TAK", sourcePrecisionBits = proof.bits, engineVersion = "FFmpeg 9.1",
        seekMethod = "BOUNDED_REPLAY", requiresActivation = true)
    @Volatile private var cancelled = false
    private var position = 0L; private var epoch = 0L; private var emitted = 0L; private var target = 0L
    private var input: FfmpegHostInput? = null; private var decoder: NativeDecoder? = null
    private val decoded = ArrayDeque<DecodedFrame>(); private var offset = 0; private var eof = false; private var ended = false
    private var replayDeadline = 0L; private var replayBytes = 0L; private var pending: NativeNormalizedBlock? = null
    private fun active() {
        if (cancelled || cancelledByHost() || owner.isCancelled()) throw IOException("TAK source cancelled")
        if (replayDeadline != 0L && android.os.SystemClock.elapsedRealtime() > replayDeadline) throw IOException("TAK seek budget")
        owner.validateIdentity(); if (owner.resourceReceipt() != receipt) throw SourceChangedException("TAK owner changed")
    }
    private val host = object : NativeHostInput {
        override fun read(destination: ByteArray, offset: Int, count: Int): Int {
            active(); if (offset < 0 || count < 0 || offset > destination.size - count) throw IOException("TAK host read")
            if (count == 0) return 0
            if (position >= logicalLength) return -1
            val allowed = minOf(count.toLong(), logicalLength - position).toInt()
            val n = owner.readAt(position, destination, offset, allowed); active()
            if (n <= 0 || n > allowed) throw IOException("TAK host read result")
            position += n
            if (replayDeadline != 0L) { replayBytes += n; if (replayBytes > 32L * 1024 * 1024) throw IOException("TAK seek byte budget") }
            return n
        }
        override fun position() = position
        override fun size() = logicalLength
        override fun access() = NativeHostAccess.STABLE_POSITIONAL
        override fun seek(position: Long) { active(); if (position < 0 || position > logicalLength) throw IOException("TAK source range"); this@TakInput.position = position }
        override fun isCancelled() = cancelled || cancelledByHost() || owner.isCancelled()
    }
    override fun activate() {
        active(); check(input == null && decoder == null); position = 0
        val source = FfmpegHostInput.open(host, "tak", "tak", proof.frameSamples, proof.samples, allowNativeSeek = false, registry = contexts.registry)
        try {
            val format = GeneralCodecDescriptor.parse(source.descriptor())
            if (format.sampleRate != proof.rate || format.channels != proof.channels || format.codedBits != proof.bits ||
                format.timeNumerator != 1 || format.timeDenominator != proof.rate || format.duration != proof.samples || !format.extraData().contentEquals(proof.streamInfo))
                throw IOException("TAK demux disagrees with source")
            decoder = NativeDecoder.create(format.decoderWire(format.codecId, proof.bits, NativePcmNumericKind.SIGNED_MSB_INT32, allowTakUnspecified = true), contexts.registry); input = source
        } catch (error: Throwable) { try { source.close() } catch (close: Throwable) { error.addSuppressed(close) }; throw error }
    }
    override fun retireDecoder() {
        val oldDecoder = decoder; val oldInput = input; decoder = null; input = null; decoded.clear(); offset = 0; pending = null
        var failure: Throwable? = null
        try { oldDecoder?.close() } catch (error: Throwable) { failure = error }
        try { oldInput?.close() } catch (error: Throwable) { if (failure == null) failure = error else failure.addSuppressed(error) }
        failure?.let { throw it }
    }
    override fun reprepare() { emitted = 0; target = 0; eof = false; ended = false; activate() }
    override fun cancel() { cancelled = true }
    override fun close() = retireDecoder()
    override fun seek(targetFrame: Long, nextEpoch: Long): NativeSeekResult {
        if (targetFrame !in 0..proof.samples || nextEpoch < 0) throw IOException("TAK seek range")
        if (targetFrame != proof.samples && targetFrame > proof.rate.toLong() * 2) throw IOException("TAK seek requires unqualified long replay")
        retireDecoder(); active(); verifyHeaders(); active(); epoch = nextEpoch; target = targetFrame; emitted = targetFrame; eof = false
        ended = targetFrame == proof.samples
        if (!ended) {
            replayDeadline = android.os.SystemClock.elapsedRealtime() + 2000; replayBytes = 0
            try {
                activate(); val first = next() ?: throw IOException("TAK seek reached unexpected end")
                if (first.sourceFrameStart != targetFrame) throw IOException("TAK seek landing")
                pending = first
            } finally { replayDeadline = 0 }
        }
        active(); return NativeSeekResult(epoch, targetFrame, ended, "BOUNDED_REPLAY")
    }
    override fun next(): NativeNormalizedBlock? {
        active(); if (ended) return null
        pending?.let { pending = null; return it }
        while (true) {
            active()
            while (decoded.isNotEmpty()) {
                val block = decoded.first(); val end = Math.addExact(block.pts, block.frames.toLong())
                if (block.pts < 0 || end > proof.samples) throw IOException("TAK decoded frame bounds")
                val first = maxOf(block.pts + offset, target)
                if (first >= end) { decoded.removeFirst(); offset = 0; continue }
                if (first != emitted) throw IOException("TAK decoded timeline discontinuity")
                val startOffset = (first - block.pts).toInt(); val count = minOf(block.frames - startOffset, 65536 / (proof.channels * 4))
                val data = block.pcm.duplicate().apply { position(startOffset * proof.channels * 4); limit((startOffset + count) * proof.channels * 4) }
                val bytes = ByteArray(data.remaining()).also(data::get); emitted += count; offset = startOffset + count
                if (offset == block.frames) { decoded.removeFirst(); offset = 0 }
                return NativeNormalizedBlock(epoch, first, count, NativePcmNumericKind.SIGNED_MSB_INT32, bytes, proof.channels,
                    NativeSpanProof.VerifiedCodingGroup(block.pts, block.frames))
            }
            if (eof) { if (emitted != proof.samples) throw IOException("TAK decoded interval incomplete"); ended = true; return null }
            val packet = checkNotNull(input).nextPacket(); val bytes = checkNotNull(decoder).decode(packet)
            active(); if (packet == null) eof = true
            decoded.addAll(parseDecodedBlocks(bytes, proof.channels))
        }
    }
}
