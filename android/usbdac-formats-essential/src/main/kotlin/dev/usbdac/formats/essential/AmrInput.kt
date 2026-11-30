package dev.usbdac.formats.essential

import androidx.media3.common.C
import dev.usbdac.media3.NativePcmNumericKind
import dev.usbdac.player.PlaybackRetirementRegistry
import dev.usbdac.player.PlaybackRetirementRegistryConsumer
import java.io.IOException
import java.nio.ByteBuffer
import java.nio.ByteOrder
import java.util.ArrayDeque

/** AMR storage streams, with the decoder operating on individual speech frames. */
@androidx.annotation.OptIn(androidx.media3.common.util.UnstableApi::class)
internal class AmrRegistration : NativeAudioBackendRegistration, NativeHostBackendRegistration {
    override val id = "ffmpeg-amr"

    private fun wide(prefix: ByteArray): Boolean? = when {
        prefix.size >= 9 && prefix.copyOfRange(0, 9).contentEquals("#!AMR-WB\n".toByteArray()) -> true
        prefix.size >= 6 && prefix.copyOfRange(0, 6).contentEquals("#!AMR\n".toByteArray()) -> false
        else -> null
    }

    override fun recognizes(prefix: ByteArray): Boolean = wide(prefix) != null
    override fun requiredPrefixBytes(prefix: ByteArray): Int =
        if (prefix.size >= 5 && prefix.copyOfRange(0, 5).contentEquals("#!AMR".toByteArray())) maxOf(prefix.size, 9) else prefix.size

    override fun prepare(request: NativeBackendRequest): PreparedNativeAudioInput {
        val host = OwnedHostInput(request.input, request.cancelled)
        val prefix = ByteArray(minOf(host.size(), 9).toInt())
        var offset = 0
        while (offset < prefix.size) {
            val count = host.read(prefix, offset, prefix.size - offset)
            if (count <= 0) throw IOException("AMR header truncated")
            offset += count
        }
        val isWide = wide(prefix) ?: throw NativeBackendFailure("profile_unqualified", false)
        host.seek(0)
        return AmrInput(host, isWide)
    }

    override fun prepareHost(request: NativeHostBackendRequest): PreparedNativeAudioInput =
        AmrInput(request.input, wide(request.prefix()) ?: throw NativeBackendFailure("profile_unqualified", false))
}

@androidx.annotation.OptIn(androidx.media3.common.util.UnstableApi::class)
internal class AmrInput(private val host: NativeHostInput, private val wide: Boolean) :
    PreparedNativeAudioInput, PlaybackRetirementRegistryConsumer {
    private val contexts = NativeContextScope()
    override fun bindPlaybackRetirement(registry: PlaybackRetirementRegistry) = contexts.bindPlaybackRetirement(registry)
    private val rate = if (wide) 16000 else 8000
    private val samplesPerFrame = rate / 50
    private val maxFrames = rate.toLong() * 86400
    private val magic = if (wide) "#!AMR-WB\n".toByteArray() else "#!AMR\n".toByteArray()
    private val sizes = if (wide) intArrayOf(18, 24, 33, 37, 41, 47, 51, 59, 61, 6, 1, 1, 1, 1, 1, 1)
        else intArrayOf(13, 14, 16, 18, 20, 21, 27, 32, 6, 1, 1, 1, 1, 1, 1, 1)
    override val descriptor = NativeBackendDescriptor("ffmpeg-amr", if (wide) "AMR-WB" else "AMR-NB",
        if (wide) "audio/amr-wb" else "audio/3gpp", rate, 1, 32, C.TIME_UNSET,
        NativePcmNumericKind.IEEE_FLOAT32, null, false, "lossy_decoded_float", "amr_mono", 0, listOf(1),
        length = NativeBackendLength.RenderBounded(maxFrames), origin = "AMR", sourcePrecisionBits = null,
        engineVersion = "FFmpeg 9.1", seekMethod = if (host.access() == NativeHostAccess.STABLE_POSITIONAL) "BOUNDED_REPLAY" else "UNAVAILABLE",
        requiresActivation = true)
    private var decoder: NativeDecoder? = null
    private val decoded = ArrayDeque<NativeFloatFrame>()
    private var epoch = 0L
    private var encoded = 0L
    private var received = 0L
    private var emitted = 0L
    private var target = 0L
    private var inputEnded = false
    private var ended = false
    private var pending: NativeNormalizedBlock? = null
    private var deadline = 0L
    private var replayBytes = 0L
    @Volatile private var cancelled = false

    private fun active() {
        if (cancelled || host.isCancelled()) throw IOException("AMR source cancelled")
        if (deadline != 0L && android.os.SystemClock.elapsedRealtime() > deadline) throw IOException("AMR seek deadline")
    }

    private fun readFully(bytes: ByteArray, start: Int = 0, allowEof: Boolean = false): Boolean {
        var offset = start
        while (offset < bytes.size) {
            active()
            val count = host.read(bytes, offset, bytes.size - offset)
            active()
            if (count == -1 && offset == start && allowEof) return false
            if (count <= 0 || count > bytes.size - offset) throw IOException("AMR frame truncated")
            offset += count
            if (deadline != 0L) {
                replayBytes += count
                if (replayBytes > 32L * 1024 * 1024) throw IOException("AMR seek byte budget")
            }
        }
        return true
    }

    override fun activate() {
        active()
        check(decoder == null)
        val header = ByteArray(magic.size)
        readFully(header)
        if (!header.contentEquals(magic)) throw SourceChangedException("AMR header changed")
        val codec = NativeDecoder.codecId(if (wide) "amr_wb" else "amr_nb")
        val descriptor = ByteBuffer.allocate(80).order(ByteOrder.LITTLE_ENDIAN)
            .put("UFG2".toByteArray()).putInt(codec).putInt(rate).putInt(1).putInt(32)
            .putInt(1).putInt(rate).putLong(-1).putInt(0).putInt(2).putInt(0).putInt(0)
            .putInt(-99).putInt(0).putInt(0).putInt(0).putLong(0).putInt(0).array()
        decoder = NativeDecoder.create(descriptor, contexts.registry)
    }

    override fun retireDecoder() { decoder?.close(); decoder = null; decoded.clear(); pending = null }
    override fun reprepare() {
        if (host.access() != NativeHostAccess.STABLE_POSITIONAL) throw IOException("AMR one-pass source cannot rewind")
        host.seek(0); encoded = 0; received = 0; emitted = 0; target = 0; inputEnded = false; ended = false
        activate()
    }
    override fun cancel() { cancelled = true }
    override fun close() = retireDecoder()

    override fun seek(targetFrame: Long, nextEpoch: Long): NativeSeekResult {
        if (host.access() != NativeHostAccess.STABLE_POSITIONAL || targetFrame < 0 || nextEpoch < 0)
            throw IOException("AMR seek requires a stable source")
        retireDecoder(); host.seek(0); epoch = nextEpoch; encoded = 0; received = 0; emitted = targetFrame
        target = targetFrame; inputEnded = false; ended = false
        deadline = android.os.SystemClock.elapsedRealtime() + 2000; replayBytes = 0
        try {
            activate()
            val block = next() ?: return NativeSeekResult(epoch, received, true, "BOUNDED_REPLAY")
            if (block.sourceFrameStart != targetFrame) throw IOException("AMR seek landing")
            pending = block
            return NativeSeekResult(epoch, targetFrame, false, "BOUNDED_REPLAY")
        } finally { deadline = 0 }
    }

    override fun next(): NativeNormalizedBlock? {
        active()
        if (ended) return null
        pending?.let { pending = null; return it }
        while (true) {
            while (decoded.isNotEmpty()) {
                val frame = decoded.removeFirst()
                val end = Math.addExact(received, frame.frames.toLong())
                if (frame.pts != received || end > encoded) throw IOException("AMR decoded timeline")
                val start = maxOf(received, target)
                received = end
                if (start >= end) continue
                if (start != emitted) throw IOException("AMR output discontinuity")
                val skip = (start - frame.pts).toInt() * 4
                val count = (end - start).toInt()
                emitted += count
                return NativeNormalizedBlock(epoch, start, count, NativePcmNumericKind.IEEE_FLOAT32,
                    frame.bytes.copyOfRange(skip, skip + count * 4), 1, NativeSpanProof.RenderedEngineSpan(start, count))
            }
            if (inputEnded) {
                if (received != encoded || received >= target && emitted != received) throw IOException("AMR decoded interval incomplete")
                ended = true
                return null
            }
            val header = ByteArray(1)
            val packet = if (!readFully(header, allowEof = true)) null else {
                val value = header[0].toInt() and 255
                val mode = (value ushr 3) and 15
                if (value and 0x83 != 0 || (wide && mode in 10..13) || (!wide && mode in 9..14))
                    throw IOException("Unsupported AMR frame mode")
                val payload = ByteArray(sizes[mode])
                payload[0] = header[0]
                readFully(payload, 1)
                if (encoded > maxFrames - samplesPerFrame) throw IOException("AMR stream duration limit")
                ByteBuffer.allocate(32 + payload.size).order(ByteOrder.LITTLE_ENDIAN)
                    .put("UFP1".toByteArray()).putLong(encoded).putLong(encoded).putLong(samplesPerFrame.toLong())
                    .putInt(payload.size).put(payload).array().also { encoded += samplesPerFrame }
            }
            val output = checkNotNull(decoder).decode(packet)
            if (packet == null) inputEnded = true
            decoded.addAll(parseNativeFloatFrames(output, 1))
        }
    }
}
