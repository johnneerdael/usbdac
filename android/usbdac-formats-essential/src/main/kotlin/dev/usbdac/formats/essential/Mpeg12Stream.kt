package dev.usbdac.formats.essential

import dev.usbdac.media3.NativePcmNumericKind
import java.io.IOException
import java.nio.ByteBuffer
import java.nio.ByteOrder
import java.util.ArrayDeque

internal data class Mpeg12Header(val version: Int, val layer: Int, val rate: Int, val channels: Int, val bytes: Int, val samples: Int)
internal object Mpeg12Frames {
    fun parse(bytes: ByteArray, at: Int = 0): Mpeg12Header? {
        if (at < 0 || bytes.size - at < 4) return null
        val word = ByteBuffer.wrap(bytes, at, 4).order(ByteOrder.BIG_ENDIAN).int
        if (word ushr 21 != 0x7ff) return null
        val version = (word ushr 19) and 3; val layer = (word ushr 17) and 3
        val bitrateIndex = (word ushr 12) and 15; val frequency = (word ushr 10) and 3
        if (version == 1 || layer !in 2..3 || bitrateIndex !in 1..14 || frequency == 3) return null
        val rate = intArrayOf(44100, 48000, 32000)[frequency] / when (version) { 3 -> 1; 2 -> 2; else -> 4 }
        val table = when {
            layer == 3 && version == 3 -> intArrayOf(32,64,96,128,160,192,224,256,288,320,352,384,416,448)
            layer == 3 -> intArrayOf(32,48,56,64,80,96,112,128,144,160,176,192,224,256)
            version == 3 -> intArrayOf(32,48,56,64,80,96,112,128,160,192,224,256,320,384)
            else -> intArrayOf(8,16,24,32,40,48,56,64,80,96,112,128,144,160)
        }
        val bitrate = table[bitrateIndex - 1] * 1000; val padding = (word ushr 9) and 1
        val length = if (layer == 3) (12 * bitrate / rate + padding) * 4 else 144 * bitrate / rate + padding
        val channels = if ((word ushr 6) and 3 == 3) 1 else 2
        if (length !in 8..8192) return null
        return Mpeg12Header(version, layer, rate, channels, length, if (layer == 3) 384 else 1152)
    }
    fun compatible(a: Mpeg12Header, b: Mpeg12Header) = a.version == b.version && a.layer == b.layer && a.rate == b.rate && a.channels == b.channels
}

/** Raw MPEG layers I/II; frame bytes stay on the same selected host stream. */
@androidx.annotation.OptIn(androidx.media3.common.util.UnstableApi::class)
internal class Mpeg12Registration : NativeAudioBackendRegistration, NativeHostBackendRegistration {
    override val id = "ffmpeg-mpeg12"
    override fun requiredPrefixBytes(prefix: ByteArray): Int = Mpeg12Frames.parse(prefix)?.let { maxOf(prefix.size, it.bytes + 4) } ?: prefix.size
    override fun recognizes(prefix: ByteArray): Boolean {
        val first = Mpeg12Frames.parse(prefix) ?: return false
        val second = Mpeg12Frames.parse(prefix, first.bytes) ?: return false
        return Mpeg12Frames.compatible(first, second)
    }
    override fun prepare(request: NativeBackendRequest): PreparedNativeAudioInput {
        val host = OwnedHostInput(request.input, request.cancelled); val prefix = ByteArray(8192); var size = 0
        while (size < 4) { val n = host.read(prefix, size, 4 - size); if (n <= 0) throw IOException("MPEG header truncated"); size += n }
        val first = Mpeg12Frames.parse(prefix.copyOf(size)) ?: throw IOException("MPEG header invalid")
        val required = first.bytes + 4
        while (size < required) { val n = host.read(prefix, size, required - size); if (n <= 0) throw IOException("MPEG second header truncated"); size += n }
        if (!recognizes(prefix.copyOf(size))) throw IOException("MPEG frame boundary invalid")
        host.seek(0); return Mpeg12Input(host, first)
    }
    override fun prepareHost(request: NativeHostBackendRequest): PreparedNativeAudioInput {
        val prefix = request.prefix(); if (!recognizes(prefix)) throw IOException("MPEG stream header unavailable")
        return Mpeg12Input(request.input, checkNotNull(Mpeg12Frames.parse(prefix)))
    }
}

@androidx.annotation.OptIn(androidx.media3.common.util.UnstableApi::class)
internal class Mpeg12Input(private val host: NativeHostInput, private val first: Mpeg12Header) : PreparedNativeAudioInput, dev.usbdac.player.PlaybackRetirementRegistryConsumer {
    private val contexts = NativeContextScope()
    override fun bindPlaybackRetirement(registry: dev.usbdac.player.PlaybackRetirementRegistry) = contexts.bindPlaybackRetirement(registry)
    private val maxFrames = first.rate.toLong() * 86400
    override val descriptor = NativeBackendDescriptor("ffmpeg-mpeg12", if (first.layer == 3) "MPEG audio layer I" else "MPEG audio layer II", "audio/mpeg",
        first.rate, first.channels, 32, androidx.media3.common.C.TIME_UNSET, NativePcmNumericKind.IEEE_FLOAT32, null, false,
        "lossy_decoded_float", "mpeg_audio_mode", 0, (1..first.channels).toList(), length = NativeBackendLength.RenderBounded(maxFrames),
        origin = "MPEG12", sourcePrecisionBits = null, engineVersion = "FFmpeg 9.1", seekMethod = "BOUNDED_REPLAY", requiresActivation = true)
    @Volatile private var cancelled = false
    private var decoder: NativeDecoder? = null; private var epoch = 0L; private var encoded = 0L; private var through = 0L; private var emitted = 0L; private var target = 0L
    private var eof = false; private var ended = false; private var pending: NativeNormalizedBlock? = null; private val frames = ArrayDeque<NativeFloatFrame>()
    private var deadline = 0L; private var readBytes = 0L
    private fun active() { if (cancelled || host.isCancelled()) throw IOException("MPEG source cancelled"); if (deadline != 0L && android.os.SystemClock.elapsedRealtime() > deadline) throw IOException("MPEG seek deadline") }
    override fun activate() {
        active(); check(decoder == null); val id = NativeDecoder.codecId(if (first.layer == 3) "mp1" else "mp2")
        val wire = ByteBuffer.allocate(80).order(ByteOrder.LITTLE_ENDIAN).put("UFG2".toByteArray()).putInt(id).putInt(first.rate).putInt(first.channels)
            .putInt(32).putInt(1).putInt(first.rate).putLong(-1).putInt(0).putInt(2).putInt(0).putInt(0).putInt(-99).putInt(0)
            .putInt(0).putInt(0).putLong(0).putInt(0).array()
        decoder = NativeDecoder.create(wire, contexts.registry)
    }
    override fun retireDecoder() { decoder?.close(); decoder = null; frames.clear(); pending = null }
    override fun reprepare() {
        if (host.access() != NativeHostAccess.STABLE_POSITIONAL) throw IOException("MPEG one-pass source cannot rewind")
        host.seek(0); encoded = 0; through = 0; emitted = 0; target = 0; eof = false; ended = false; activate()
    }
    override fun cancel() { cancelled = true }
    override fun close() = retireDecoder()
    override fun seek(targetFrame: Long, nextEpoch: Long): NativeSeekResult {
        if (host.access() != NativeHostAccess.STABLE_POSITIONAL || targetFrame < 0 || targetFrame > first.rate.toLong() * 2 || nextEpoch < 0) throw IOException("MPEG seek requires bounded stable replay")
        retireDecoder(); host.seek(0); epoch = nextEpoch; encoded = 0; through = 0; emitted = targetFrame; target = targetFrame; eof = false; ended = false
        deadline = android.os.SystemClock.elapsedRealtime() + 2000; readBytes = 0
        try { activate(); val block = next() ?: return NativeSeekResult(epoch, through, true, "BOUNDED_REPLAY"); if (block.sourceFrameStart != targetFrame) throw IOException("MPEG seek landing"); pending = block }
        finally { deadline = 0 }
        return NativeSeekResult(epoch, targetFrame, false, "BOUNDED_REPLAY")
    }
    private fun readFully(data: ByteArray, allowEof: Boolean): Boolean {
        var at = 0
        while (at < data.size) {
            active(); val n = host.read(data, at, data.size - at); active()
            if (n == -1 && at == 0 && allowEof) return false
            if (n <= 0 || n > data.size - at) throw IOException("MPEG frame truncated")
            at += n; if (deadline != 0L) { readBytes += n; if (readBytes > 32L * 1024 * 1024) throw IOException("MPEG seek byte budget") }
        }
        return true
    }
    override fun next(): NativeNormalizedBlock? {
        active(); if (ended) return null
        pending?.let { pending = null; return it }
        while (true) {
            active()
            while (frames.isNotEmpty()) {
                val frame = frames.removeFirst(); val end = Math.addExact(frame.pts, frame.frames.toLong())
                if (frame.pts != through || end > encoded) throw IOException("MPEG decoded frame timeline")
                through = end; val start = maxOf(frame.pts, target)
                if (start >= end) continue
                if (start != emitted) throw IOException("MPEG output discontinuity")
                val count = (end - start).toInt(); val skip = (start - frame.pts).toInt() * first.channels * 4
                val pcm = frame.bytes.copyOfRange(skip, skip + count * first.channels * 4); emitted += count
                return NativeNormalizedBlock(epoch, start, count, NativePcmNumericKind.IEEE_FLOAT32, pcm, first.channels, NativeSpanProof.RenderedEngineSpan(start, count))
            }
            if (eof) { if (through != encoded || through >= target && emitted != through) throw IOException("MPEG output incomplete"); ended = true; return null }
            val header = ByteArray(4); val present = readFully(header, true)
            val packet = if (!present) null else {
                val current = Mpeg12Frames.parse(header) ?: throw IOException("MPEG frame header invalid")
                if (!Mpeg12Frames.compatible(first, current) || encoded > maxFrames - current.samples) throw IOException("MPEG stream geometry changed")
                val payload = ByteArray(current.bytes); header.copyInto(payload); val remainder = ByteArray(current.bytes - 4); readFully(remainder, false); remainder.copyInto(payload, 4)
                ByteBuffer.allocate(32 + payload.size).order(ByteOrder.LITTLE_ENDIAN).put("UFP1".toByteArray()).putLong(encoded).putLong(encoded)
                    .putLong(current.samples.toLong()).putInt(payload.size).put(payload).array().also { encoded += current.samples }
            }
            val result = checkNotNull(decoder).decode(packet); active(); if (packet == null) eof = true
            frames.addAll(parseNativeFloatFrames(result, first.channels))
        }
    }
}
