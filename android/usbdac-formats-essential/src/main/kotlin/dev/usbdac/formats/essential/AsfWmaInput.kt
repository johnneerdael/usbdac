package dev.usbdac.formats.essential

import dev.usbdac.media3.NativePcmNumericKind
import dev.usbdac.sourceio.OwnedLocalInputLease
import java.io.IOException
import java.math.BigInteger
import java.util.ArrayDeque

/** One clear, fixed-packet ASF/WMA profile over the guarded FFmpeg source lane. */
@androidx.annotation.OptIn(androidx.media3.common.util.UnstableApi::class)
internal class AsfWmaRegistration : NativeAudioBackendRegistration, NativeHostBackendRegistration {
    override val id = "ffmpeg-asf-wma"
    override fun recognizes(prefix: ByteArray) = prefix.size >= 4 && prefix.copyOfRange(0, 4).contentEquals(byteArrayOf(0x30, 0x26, 0xb2.toByte(), 0x75))
    override fun requiredPrefixBytes(prefix: ByteArray): Int {
        if (!recognizes(prefix)) return prefix.size
        if (prefix.size < 16) return maxOf(prefix.size, 16)
        if (!AsfHeaderScan.hasHeaderGuid(prefix)) throw NativeFormatException("Invalid ASF header GUID")
        if (prefix.size < 30) return maxOf(prefix.size, 30)
        val length = java.nio.ByteBuffer.wrap(prefix).order(java.nio.ByteOrder.LITTLE_ENDIAN).getLong(16)
        if (length !in 30..(65536L - 50)) return prefix.size
        return maxOf(prefix.size, (length + 50).toInt())
    }
    override fun prepareHost(request: NativeHostBackendRequest): PreparedNativeAudioInput {
        val prefix = request.prefix()
        if (prefix.size < 30) throw NativeFormatException("ASF header truncated")
        val declaredHeader = java.nio.ByteBuffer.wrap(prefix).order(java.nio.ByteOrder.LITTLE_ENDIAN).getLong(16)
        if (declaredHeader !in 30..(65536L - 50) || prefix.size.toLong() != declaredHeader + 50)
            throw NativeBackendFailure("resource_limit", false)
        val actualLength = request.input.size()
        val cursor = ContainerHeaderCursor(if (actualLength >= 0) actualLength else Long.MAX_VALUE, { pos, dst, offset, count ->
            if (pos < 0 || pos > prefix.size || count.toLong() > prefix.size - pos) -1 else { prefix.copyInto(dst, offset, pos.toInt(), pos.toInt() + count); count }
        }, { if (request.input.isCancelled()) throw IOException("ASF preflight cancelled") }, { android.os.SystemClock.elapsedRealtime() }, android.os.SystemClock.elapsedRealtime() + 2000)
        val evidence = when (val result = AsfHeaderScan.inspect(cursor)) {
            is AsfHeaderScan.Result.Qualified -> result.value
            is AsfHeaderScan.Result.Protected -> throw dev.usbdac.player.SourceProtectionException(result.reason)
            is AsfHeaderScan.Result.Corrupt -> throw NativeFormatException(result.reason)
            is AsfHeaderScan.Result.Unqualified -> throw NativeBackendFailure("profile_unqualified", false)
        }
        if (evidence.codec == "wmalossless" && evidence.decodedBits !in setOf(16, 24)) throw NativeBackendFailure("profile_unqualified", false)
        val host = AsfStreamGuardedHost(request.input, evidence, prefix) { request.input.isCancelled() }
        return AsfWmaInput(host, evidence, { request.input.isCancelled() }, {})
    }
    override fun inspect(request: NativeBackendRequest): NativeBackendInspection {
        val source = prepare(request)
        return object : NativeBackendInspection {
            private var value: PreparedNativeAudioInput? = source
            override fun commit() = checkNotNull(value).also { value = null }
            override fun close() { value?.close(); value = null }
        }
    }
    override fun prepare(request: NativeBackendRequest): PreparedNativeAudioInput {
        val owner = request.input; val receipt = owner.resourceReceipt(); val now = { android.os.SystemClock.elapsedRealtime() }; val deadline = now() + 2000
        fun active() { if (request.cancelled() || owner.isCancelled()) throw IOException("ASF preflight cancelled"); owner.validateIdentity(); if (owner.resourceReceipt() != receipt) throw SourceChangedException("ASF owner changed") }
        val cursor = ContainerHeaderCursor(owner.grantedLength(), owner::readAt, ::active, now, deadline)
        val evidence = when (val result = AsfHeaderScan.inspect(cursor)) {
            is AsfHeaderScan.Result.Qualified -> result.value
            is AsfHeaderScan.Result.Protected -> throw dev.usbdac.player.SourceProtectionException(result.reason)
            is AsfHeaderScan.Result.Corrupt -> throw NativeFormatException(result.reason)
            is AsfHeaderScan.Result.Unqualified -> throw NativeBackendFailure("profile_unqualified", false)
        }
        if (evidence.codec == "wmalossless" && evidence.decodedBits !in setOf(16, 24)) throw NativeBackendFailure("profile_unqualified", false)
        cursor.verifyRawEvidence(deadline, admission = true); active()
        return AsfWmaInput(AsfGuardedHost(owner, evidence, request.cancelled), evidence, request.cancelled) { active(); cursor.verifyRawEvidence(); active() }
    }
}

@androidx.annotation.OptIn(androidx.media3.common.util.UnstableApi::class)
internal class AsfWmaInput(private val host: AsfPlaybackHost, private val evidence: AsfHeaderScan.Evidence,
    private val cancelledByHost: () -> Boolean, private val verifyHeaders: () -> Unit) : PreparedNativeAudioInput, dev.usbdac.player.PlaybackRetirementRegistryConsumer {
    private val contexts = NativeContextScope()
    override fun bindPlaybackRetirement(registry: dev.usbdac.player.PlaybackRetirementRegistry) = contexts.bindPlaybackRetirement(registry)
    private val lossless = evidence.codec == "wmalossless"
    private val numeric = if (lossless) NativePcmNumericKind.SIGNED_MSB_INT32 else NativePcmNumericKind.IEEE_FLOAT32
    private val bits = if (lossless) checkNotNull(evidence.decodedBits) else 32
    override val descriptor = NativeBackendDescriptor("ffmpeg-asf-wma", evidence.codec, "audio/x-ms-wma", evidence.rate,
        evidence.channels, bits, androidx.media3.common.C.TIME_UNSET, numeric, null, false,
        if (lossless) "lossless_integer" else "lossy_decoded_float", "asf_audio_order", 0, (1..evidence.channels).toList(),
        length = NativeBackendLength.RenderBounded(evidence.maxFrames), origin = "ASF", sourcePrecisionBits = if (lossless) bits else null,
        engineVersion = "FFmpeg 9.1", seekMethod = if (host.access() == NativeHostAccess.STABLE_POSITIONAL) "BOUNDED_REPLAY" else "UNAVAILABLE", requiresActivation = true)
    @Volatile private var cancelled = false
    private var source: FfmpegHostInput? = null; private var decoder: NativeDecoder? = null
    private data class Frame(val first: Long, val count: Int, val bytes: ByteArray)
    private val frames = ArrayDeque<Frame>(); private var offset = 0; private var epoch = 0L
    private var decodedFrames = 0L; private var emitted = 0L; private var target = 0L; private var eof = false; private var ended = false
    private var pending: NativeNormalizedBlock? = null; private var seekDeadline = 0L
    private fun active() {
        if (cancelled || cancelledByHost() || host.isCancelled()) throw IOException("ASF source cancelled")
        if (seekDeadline != 0L && android.os.SystemClock.elapsedRealtime() > seekDeadline) throw IOException("ASF seek deadline")
    }
    override fun activate() {
        active(); check(source == null && decoder == null); host.resetForOpen()
        val opened = FfmpegHostInput.open(host, "asf", evidence.codec, allowNativeSeek = false, registry = contexts.registry)
        try {
            val format = GeneralCodecDescriptor.parse(opened.descriptor())
            if (format.sampleRate != evidence.rate || format.channels != evidence.channels || format.blockAlign != evidence.blockAlign ||
                format.codedBits != evidence.codedBits || format.timeNumerator != 1 || format.timeDenominator != 1000 || !format.extraData().contentEquals(evidence.extra))
                throw IOException("ASF demux geometry disagrees with source")
            decoder = NativeDecoder.create(format.decoderWire(format.codecId, bits, numeric), contexts.registry); source = opened
        } catch (error: Throwable) { try { opened.close() } catch (close: Throwable) { error.addSuppressed(close) }; throw error }
    }
    override fun retireDecoder() {
        val oldDecoder = decoder; val oldSource = source; decoder = null; source = null; frames.clear(); offset = 0; pending = null
        var failure: Throwable? = null
        try { oldDecoder?.close() } catch (error: Throwable) { failure = error }
        try { oldSource?.close() } catch (error: Throwable) { if (failure == null) failure = error else failure.addSuppressed(error) }
        failure?.let { throw it }
    }
    override fun reprepare() { if (host.access() != NativeHostAccess.STABLE_POSITIONAL) throw IOException("ASF one-pass source cannot rewind"); decodedFrames = 0; emitted = 0; target = 0; eof = false; ended = false; activate() }
    override fun cancel() { cancelled = true }
    override fun close() = retireDecoder()
    override fun seek(targetFrame: Long, nextEpoch: Long): NativeSeekResult {
        if (host.access() != NativeHostAccess.STABLE_POSITIONAL || targetFrame < 0 || targetFrame > evidence.rate.toLong() * 2 || nextEpoch < 0) throw IOException("ASF seek requires unqualified long replay")
        retireDecoder(); verifyHeaders(); active(); epoch = nextEpoch; decodedFrames = 0; emitted = targetFrame; target = targetFrame; eof = false; ended = false
        seekDeadline = android.os.SystemClock.elapsedRealtime() + 2000; host.beginReplayBudget()
        try {
            activate(); val first = next() ?: return NativeSeekResult(epoch, decodedFrames, true, "BOUNDED_REPLAY")
            if (first.sourceFrameStart != targetFrame) throw IOException("ASF seek landing")
            pending = first
        } finally { seekDeadline = 0; host.endReplayBudget() }
        return NativeSeekResult(epoch, targetFrame, false, "BOUNDED_REPLAY")
    }
    override fun next(): NativeNormalizedBlock? {
        active(); if (ended) return null
        pending?.let { pending = null; return it }
        while (true) {
            active()
            while (frames.isNotEmpty()) {
                val frame = frames.first(); val end = Math.addExact(frame.first, frame.count.toLong())
                val first = maxOf(frame.first + offset, target)
                if (first >= end) { frames.removeFirst(); offset = 0; continue }
                if (first != emitted) throw IOException("ASF decoded discontinuity")
                val skip = (first - frame.first).toInt(); val count = minOf(frame.count - skip, 65536 / (evidence.channels * 4))
                val data = frame.bytes.copyOfRange(skip * evidence.channels * 4, (skip + count) * evidence.channels * 4)
                emitted += count; offset = skip + count; if (offset == frame.count) { frames.removeFirst(); offset = 0 }
                return NativeNormalizedBlock(epoch, first, count, numeric, data, evidence.channels, NativeSpanProof.RenderedEngineSpan(first, count))
            }
            if (eof) {
                if (decodedFrames >= target && emitted != decodedFrames) throw IOException("ASF decoded interval incomplete")
                ended = true; return null
            }
            val packet = checkNotNull(source).nextPacket(); val output = checkNotNull(decoder).decode(packet); active(); if (packet == null) eof = true
            val parsed = if (lossless) parseDecodedBlocks(output, evidence.channels).map { Triple(it.pts, it.frames, ByteArray(it.pcm.remaining()).also(it.pcm.duplicate()::get)) }
                else parseNativeFloatFrames(output, evidence.channels).map { Triple(it.pts, it.frames, it.bytes) }
            var packetPts: Long? = null
            for ((pts, count, bytes) in parsed) {
                if (pts < 0) throw IOException("ASF decoded timestamp unavailable")
                val lower = BigInteger.valueOf(pts).multiply(BigInteger.valueOf(evidence.rate.toLong())).divide(BigInteger.valueOf(1000)).longValueExact()
                val upper = BigInteger.valueOf(pts + 1).multiply(BigInteger.valueOf(evidence.rate.toLong())).add(BigInteger.valueOf(999)).divide(BigInteger.valueOf(1000)).longValueExact()
                if (!(decodedFrames in lower until upper || packetPts == pts)) throw IOException("ASF timestamp discontinuity")
                packetPts = pts
                if (count.toLong() > evidence.maxFrames - decodedFrames) throw IOException("ASF duration bound")
                frames.add(Frame(decodedFrames, count, bytes)); decodedFrames += count
            }
        }
    }
}
