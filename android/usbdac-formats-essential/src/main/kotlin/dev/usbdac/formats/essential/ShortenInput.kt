package dev.usbdac.formats.essential

import dev.usbdac.media3.NativePcmNumericKind
import java.io.IOException
import java.nio.ByteBuffer
import java.nio.ByteOrder
import java.util.ArrayDeque

@androidx.annotation.OptIn(androidx.media3.common.util.UnstableApi::class)
internal class ShortenRegistration : NativeAudioBackendRegistration, NativeHostBackendRegistration {
    override val id = "ffmpeg-shorten"
    override fun requiredPrefixBytes(prefix: ByteArray): Int = if (prefix.size >= 4 && String(prefix, 0, 4, Charsets.US_ASCII) == "ajkg") maxOf(prefix.size, 8192) else prefix.size
    override fun recognizes(prefix: ByteArray) = ShortenHeader.inspect(prefix) != null
    override fun prepare(request: NativeBackendRequest): PreparedNativeAudioInput {
        val host = OwnedHostInput(request.input, request.cancelled); val data = ByteArray(minOf(8192L, host.size()).toInt()); var n = 0
        while (n < data.size) { val read = host.read(data, n, data.size - n); if (read <= 0) throw IOException("Shorten header truncated"); n += read }
        val evidence = ShortenHeader.inspect(data) ?: throw NativeBackendFailure("profile_unqualified", false)
        host.seek(0); return ShortenInput(host, evidence, data)
    }
    override fun prepareHost(request: NativeHostBackendRequest): PreparedNativeAudioInput {
        val data = request.prefix(); val evidence = ShortenHeader.inspect(data) ?: throw NativeBackendFailure("profile_unqualified", false)
        return ShortenInput(request.input, evidence, data)
    }
}

@androidx.annotation.OptIn(androidx.media3.common.util.UnstableApi::class)
internal class ShortenInput(private val host: NativeHostInput, private val proof: ShortenHeader.Evidence, prefix: ByteArray) : PreparedNativeAudioInput, dev.usbdac.player.PlaybackRetirementRegistryConsumer {
    private val contexts = NativeContextScope()
    override fun bindPlaybackRetirement(registry: dev.usbdac.player.PlaybackRetirementRegistry) = contexts.bindPlaybackRetirement(registry)
    private val originalPrefix = prefix.copyOf()
    override val descriptor = NativeBackendDescriptor("ffmpeg-shorten", "Shorten", "audio/x-shorten", proof.rate, proof.channels, proof.bits, proof.frames,
        NativePcmNumericKind.SIGNED_MSB_INT32, null, false, "lossless_decode_terminator_unverified", "embedded_wave_order", 0, (1..proof.channels).toList(),
        origin = "SHORTEN", sourcePrecisionBits = proof.bits, engineVersion = "FFmpeg 9.1", seekMethod = "BOUNDED_REPLAY", requiresActivation = true)
    @Volatile private var cancelled = false
    private var decoder: NativeDecoder? = null; private var epoch = 0L; private var decodedThrough = 0L; private var emitted = 0L; private var target = 0L
    private var inputEof = false; private var eof = false; private var ended = false; private var prefixPending: ByteArray? = null; private var deadline = 0L; private var replayBytes = 0L
    private val decoded = ArrayDeque<DecodedFrame>(); private var offset = 0; private var pending: NativeNormalizedBlock? = null
    private fun active() { if (cancelled || host.isCancelled()) throw IOException("Shorten cancelled"); if (deadline != 0L && android.os.SystemClock.elapsedRealtime() > deadline) throw IOException("Shorten seek deadline") }
    private fun read(data: ByteArray, offset: Int, count: Int): Int {
        active(); val n = host.read(data, offset, count); active()
        if (n > 0 && deadline != 0L) { replayBytes += n; if (replayBytes > 32L * 1024 * 1024) throw IOException("Shorten seek byte budget") }
        return n
    }
    override fun activate() {
        active(); check(decoder == null)
        val check = ByteArray(originalPrefix.size); var at = 0
        while (at < check.size) { val n = read(check, at, check.size - at); if (n <= 0) throw IOException("Shorten source prefix truncated"); at += n }
        if (!check.contentEquals(originalPrefix)) throw SourceChangedException("Shorten source prefix changed")
        prefixPending = check
        val id = NativeDecoder.codecId("shorten")
        val wire = ByteBuffer.allocate(80).order(ByteOrder.LITTLE_ENDIAN).put("UFG2".toByteArray()).putInt(id).putInt(proof.rate).putInt(proof.channels)
            .putInt(proof.bits).putInt(1).putInt(proof.rate).putLong(proof.frames).putInt(0).putInt(1).putInt(0).putInt(proof.bits).putInt(-99)
            .putInt(0).putInt(0).putInt(0).putLong(0).putInt(0).array()
        decoder = NativeDecoder.create(wire, contexts.registry)
    }
    override fun retireDecoder() { decoder?.close(); decoder = null; decoded.clear(); offset = 0; pending = null; prefixPending = null }
    override fun reprepare() { if (host.access() != NativeHostAccess.STABLE_POSITIONAL) throw IOException("Shorten one-pass source cannot rewind"); host.seek(0); decodedThrough = 0; emitted = 0; target = 0; inputEof = false; eof = false; ended = false; activate() }
    override fun cancel() { cancelled = true }
    override fun close() = retireDecoder()
    override fun seek(targetFrame: Long, nextEpoch: Long): NativeSeekResult {
        if (host.access() != NativeHostAccess.STABLE_POSITIONAL || targetFrame !in 0..proof.frames || nextEpoch < 0 || targetFrame < proof.frames && targetFrame > proof.rate.toLong() * 2)
            throw IOException("Shorten seek requires bounded stable replay")
        retireDecoder(); host.seek(0); epoch = nextEpoch; decodedThrough = 0; emitted = targetFrame; target = targetFrame; inputEof = false; eof = false; ended = targetFrame == proof.frames
        if (!ended) {
            deadline = android.os.SystemClock.elapsedRealtime() + 2000; replayBytes = 0
            try { activate(); val block = next() ?: throw IOException("Shorten seek reached unexpected end"); if (block.sourceFrameStart != targetFrame) throw IOException("Shorten seek landing"); pending = block }
            finally { deadline = 0 }
        }
        return NativeSeekResult(epoch, targetFrame, ended, "BOUNDED_REPLAY")
    }
    override fun next(): NativeNormalizedBlock? {
        active(); if (ended) return null
        pending?.let { pending = null; return it }
        while (true) {
            active()
            while (decoded.isNotEmpty()) {
                val frame = decoded.first(); val end = frame.pts + frame.frames; val first = maxOf(frame.pts + offset, target)
                if (first >= end) { decoded.removeFirst(); offset = 0; continue }
                if (first != emitted) throw IOException("Shorten decoded discontinuity")
                val skip = (first - frame.pts).toInt(); val count = minOf(frame.frames - skip, 65536 / (proof.channels * 4))
                val data = frame.pcm.duplicate().apply { position(skip * proof.channels * 4); limit((skip + count) * proof.channels * 4) }
                val bytes = ByteArray(data.remaining()).also(data::get); emitted += count; offset = skip + count
                if (offset == frame.frames) { decoded.removeFirst(); offset = 0 }
                return NativeNormalizedBlock(epoch, first, count, NativePcmNumericKind.SIGNED_MSB_INT32, bytes, proof.channels, NativeSpanProof.RenderedEngineSpan(first, count))
            }
            // The pinned decoder does not expose FN_QUIT; exact WAVE length does not certify encoded tail integrity.
            if (eof) { if (decodedThrough != proof.frames || emitted != proof.frames) throw IOException("Shorten decoded interval incomplete"); ended = true; return null }
            val input = prefixPending?.also { prefixPending = null } ?: if (inputEof) null else {
                val chunk = ByteArray(8192); val n = read(chunk, 0, chunk.size)
                if (n == -1) { inputEof = true; null } else { if (n <= 0) throw IOException("Shorten read result"); chunk.copyOf(n) }
            }
            val packet = input?.let { ByteBuffer.allocate(32 + it.size).order(ByteOrder.LITTLE_ENDIAN).put("UFP1".toByteArray())
                .putLong(decodedThrough).putLong(decodedThrough).putLong(0).putInt(it.size).put(it).array() }
            val frames = parseDecodedBlocks(checkNotNull(decoder).decode(packet), proof.channels); active(); if (packet == null) eof = true
            for (frame in frames) {
                if (frame.frames.toLong() > proof.frames - decodedThrough) throw IOException("Shorten decoded frame exceeds WAVE extent")
                decoded.add(DecodedFrame(decodedThrough, frame.frames, frame.pcm)); decodedThrough += frame.frames
            }
        }
    }
}
