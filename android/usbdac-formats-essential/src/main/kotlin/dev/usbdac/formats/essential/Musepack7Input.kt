package dev.usbdac.formats.essential

import dev.usbdac.media3.NativePcmNumericKind
import dev.usbdac.sourceio.OwnedLocalInputLease
import java.io.IOException
import java.nio.ByteBuffer
import java.nio.ByteOrder
import java.util.ArrayDeque

/** Bounded SV7 header preflight, preserving the original source and decoder extradata. */
@androidx.annotation.OptIn(androidx.media3.common.util.UnstableApi::class)
internal class Musepack7Registration : NativeAudioBackendRegistration {
    override val id = "ffmpeg-musepack7"
    override fun recognizes(prefix: ByteArray) = prefix.size >= 4 && prefix[0] == 'M'.code.toByte() && prefix[1] == 'P'.code.toByte() && prefix[2] == '+'.code.toByte() && (prefix[3].toInt() and 255) in setOf(7, 23)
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
        fun active() { if (request.cancelled() || owner.isCancelled()) throw IOException("Musepack admission cancelled"); owner.validateIdentity(); if (owner.resourceReceipt() != receipt) throw SourceChangedException("Musepack owner changed") }
        val cursor = ContainerHeaderCursor(owner.grantedLength(), owner::readAt, ::active, now, deadline)
        val header = cursor.read(0, 24)
        if (!recognizes(header)) throw NativeFormatException("Musepack SV7 header")
        val count = ByteBuffer.wrap(header, 4, 4).order(ByteOrder.LITTLE_ENDIAN).int.toLong() and 0xffffffffL
        // Pinned demux allocates one MPCFrame and one index entry per frame.
        if (count !in 1..65536) throw NativeBackendFailure("resource_limit", false)
        val extra = header.copyOfRange(8, 24); val rate = intArrayOf(44100, 48000, 37800, 32000)[extra[2].toInt() and 3]
        cursor.verifyRawEvidence(deadline, admission = true); active()
        return Musepack7Input(owner, count.toInt(), rate, extra, request.cancelled) { active(); cursor.verifyRawEvidence(); active() }
    }
}

@androidx.annotation.OptIn(androidx.media3.common.util.UnstableApi::class)
internal class Musepack7Input(private val owner: OwnedLocalInputLease, private val frameCount: Int, private val rate: Int, extra: ByteArray,
    private val cancelledByHost: () -> Boolean, private val verifyHeaders: () -> Unit) : PreparedNativeAudioInput, dev.usbdac.player.PlaybackRetirementRegistryConsumer {
    private val contexts = NativeContextScope()
    override fun bindPlaybackRetirement(registry: dev.usbdac.player.PlaybackRetirementRegistry) = contexts.bindPlaybackRetirement(registry)
    private val extra = extra.copyOf(); private val receipt = owner.resourceReceipt(); private val maxFrames = frameCount.toLong() * 1152
    override val descriptor = NativeBackendDescriptor("ffmpeg-musepack7", "Musepack SV7", "audio/x-musepack", rate, 2, 16,
        androidx.media3.common.C.TIME_UNSET, NativePcmNumericKind.SIGNED_MSB_INT32, null, false, "lossy_decoded_integer", "musepack_stereo", 0, listOf(1, 2),
        length = NativeBackendLength.RenderBounded(maxFrames), origin = "MUSEPACK", sourcePrecisionBits = null, engineVersion = "FFmpeg 9.1", seekMethod = "BOUNDED_REPLAY", requiresActivation = true)
    @Volatile private var cancelled = false
    private var position = 0L; private var epoch = 0L; private var emitted = 0L; private var decodedThrough = 0L; private var target = 0L; private var nextPacketIndex = 0L
    private var input: FfmpegHostInput? = null; private var decoder: NativeDecoder? = null
    private val decoded = ArrayDeque<DecodedFrame>(); private var offset = 0; private var eof = false; private var ended = false
    private var pending: NativeNormalizedBlock? = null; private var replayDeadline = 0L; private var replayBytes = 0L
    private fun active() {
        if (cancelled || cancelledByHost() || owner.isCancelled()) throw IOException("Musepack cancelled")
        if (replayDeadline != 0L && android.os.SystemClock.elapsedRealtime() > replayDeadline) throw IOException("Musepack seek deadline")
        owner.validateIdentity(); if (owner.resourceReceipt() != receipt) throw SourceChangedException("Musepack owner changed")
    }
    private val host = object : NativeHostInput {
        override fun read(destination: ByteArray, offset: Int, count: Int): Int {
            active(); if (offset < 0 || count < 0 || offset > destination.size - count) throw IOException("Musepack read bounds")
            if (count == 0) return 0
            if (position >= size()) return -1
            val allowed = minOf(count.toLong(), size() - position).toInt(); val n = owner.readAt(position, destination, offset, allowed); active()
            if (n <= 0 || n > allowed) throw IOException("Musepack source truncated")
            position += n; if (replayDeadline != 0L) { replayBytes += n; if (replayBytes > 32L * 1024 * 1024) throw IOException("Musepack seek byte budget") }
            return n
        }
        override fun position() = position
        override fun size() = owner.grantedLength()
        override fun access() = NativeHostAccess.STABLE_POSITIONAL
        override fun seek(position: Long) { active(); if (position !in 0..size()) throw IOException("Musepack seek range"); this@Musepack7Input.position = position }
        override fun isCancelled() = cancelled || cancelledByHost() || owner.isCancelled()
    }
    override fun activate() {
        active(); check(input == null && decoder == null); position = 0
        val source = FfmpegHostInput.open(host, "mpc", "musepack7", seekAfterHeader = true, registry = contexts.registry)
        try {
            val format = GeneralCodecDescriptor.parse(source.descriptor())
            if (format.sampleRate != rate || format.channels != 2 || format.codedBits != 16 || format.timeNumerator != 1152 ||
                format.timeDenominator != rate || format.duration != frameCount.toLong() || !format.extraData().contentEquals(extra)) throw IOException("Musepack demux geometry")
            decoder = NativeDecoder.create(format.decoderWire(format.codecId, 16, NativePcmNumericKind.SIGNED_MSB_INT32), contexts.registry); input = source
        } catch (failure: Throwable) { try { source.close() } catch (close: Throwable) { failure.addSuppressed(close) }; throw failure }
    }
    override fun retireDecoder() {
        val oldDecoder = decoder; val oldInput = input; decoder = null; input = null; decoded.clear(); offset = 0; pending = null
        var failure: Throwable? = null; try { oldDecoder?.close() } catch (error: Throwable) { failure = error }
        try { oldInput?.close() } catch (error: Throwable) { if (failure == null) failure = error else failure.addSuppressed(error) }
        failure?.let { throw it }
    }
    override fun reprepare() { emitted = 0; decodedThrough = 0; target = 0; nextPacketIndex = 0; eof = false; ended = false; activate() }
    override fun cancel() { cancelled = true }
    override fun close() = retireDecoder()
    override fun seek(targetFrame: Long, nextEpoch: Long): NativeSeekResult {
        if (targetFrame < 0 || targetFrame > rate.toLong() * 2 || nextEpoch < 0) throw IOException("Musepack seek requires unqualified long replay")
        retireDecoder(); active(); verifyHeaders(); active(); epoch = nextEpoch; emitted = targetFrame; decodedThrough = 0; target = targetFrame; nextPacketIndex = 0; eof = false; ended = false
        replayDeadline = android.os.SystemClock.elapsedRealtime() + 2000; replayBytes = 0
        try {
            activate(); val block = next() ?: return NativeSeekResult(epoch, decodedThrough, true, "BOUNDED_REPLAY")
            if (block.sourceFrameStart != targetFrame) throw IOException("Musepack seek landing")
            pending = block
        } finally { replayDeadline = 0 }
        return NativeSeekResult(epoch, targetFrame, false, "BOUNDED_REPLAY")
    }
    override fun next(): NativeNormalizedBlock? {
        active(); if (ended) return null
        pending?.let { pending = null; return it }
        while (true) {
            active()
            while (decoded.isNotEmpty()) {
                val frame = decoded.first(); val end = Math.addExact(frame.pts, frame.frames.toLong()); val first = maxOf(frame.pts + offset, target)
                if (first >= end) { decoded.removeFirst(); offset = 0; continue }
                if (first != emitted) throw IOException("Musepack decoded timeline")
                val skip = (first - frame.pts).toInt(); val count = minOf(frame.frames - skip, 65536 / 8)
                val data = frame.pcm.duplicate().apply { position(skip * 8); limit((skip + count) * 8) }; val bytes = ByteArray(data.remaining()).also(data::get)
                emitted += count; offset = skip + count; if (offset == frame.frames) { decoded.removeFirst(); offset = 0 }
                return NativeNormalizedBlock(epoch, first, count, NativePcmNumericKind.SIGNED_MSB_INT32, bytes, 2, NativeSpanProof.RenderedEngineSpan(first, count))
            }
            if (eof) { if (decodedThrough >= target && emitted != decodedThrough) throw IOException("Musepack decoded interval incomplete"); ended = true; return null }
            val packet = checkNotNull(input).nextPacket()
            if (packet == null) {
                if (nextPacketIndex != frameCount.toLong()) throw IOException("Musepack packet count")
                eof = true
                if (parseDecodedBlocks(checkNotNull(decoder).decode(null), 2).isNotEmpty()) throw IOException("Musepack unexpected delayed output")
                continue
            }
            val packetIndex = ByteBuffer.wrap(packet).order(ByteOrder.LITTLE_ENDIAN).getLong(4)
            if (packetIndex != nextPacketIndex++) throw IOException("Musepack packet sequence")
            val output = parseDecodedBlocks(checkNotNull(decoder).decode(packet), 2); active()
            if (output.size != 1 || output[0].pts != packetIndex || output[0].frames !in 1..1152) throw IOException("Musepack decoded packet geometry")
            val first = Math.multiplyExact(packetIndex, 1152L)
            if (first != decodedThrough || output[0].frames.toLong() > maxFrames - first) throw IOException("Musepack frame interval")
            decodedThrough += output[0].frames
            decoded.add(DecodedFrame(first, output[0].frames, output[0].pcm))
        }
    }
}
