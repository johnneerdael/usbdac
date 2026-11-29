package dev.usbdac.formats.essential

import dev.usbdac.media3.NativePcmNumericKind
import java.io.IOException
import java.nio.ByteBuffer
import java.nio.ByteOrder
import java.util.ArrayDeque

/** Bounded sequential ADTS; all packet reads use the selected Media3-owned host lease. */
@androidx.annotation.OptIn(androidx.media3.common.util.UnstableApi::class)
internal class AacAdtsStream(private val host: NativeHostInput, private val channels: Int) : PreparedNativeAudioInput, dev.usbdac.player.PlaybackRetirementRegistryConsumer {
    private val contexts = NativeContextScope()
    override fun bindPlaybackRetirement(registry: dev.usbdac.player.PlaybackRetirementRegistry) = contexts.bindPlaybackRetirement(registry)
    private val maxFrames = 48000L * 86400
    override val descriptor = NativeBackendDescriptor("ffmpeg-aac-adts-stream", "AAC-LC", "audio/aac", 48000, channels, 32,
        androidx.media3.common.C.TIME_UNSET, NativePcmNumericKind.IEEE_FLOAT32, null, false, "lossy_decoded_float", "adts_channel_configuration", 0,
        (1..channels).toList(), length = NativeBackendLength.RenderBounded(maxFrames), origin = "AAC", sourcePrecisionBits = null,
        engineVersion = "FFmpeg 9.1", seekMethod = "RECREATE_REPLAY", requiresActivation = true)
    private val descriptorBytes = ByteBuffer.allocate(50).order(ByteOrder.LITTLE_ENDIAN).put("UFA2".toByteArray())
        .putInt(channels).putInt(48000).putLong(-1).putLong(0).putLong(-1).putInt(0).putInt(2).putInt(1024)
        .put(0x11).put((0x80 or (channels shl 3)).toByte()).array()
    private val frames = ArrayDeque<NativeFloatFrame>()
    private var decoder: NativeDecoder? = null
    private var epoch = 0L; private var pending: NativeNormalizedBlock? = null
    private var encodedFrame = 0L; private var emitted = 0L; private var eof = false; private var ended = false; @Volatile private var cancelled = false
    override fun activate() { check(!cancelled && decoder == null); decoder = NativeDecoder.create(descriptorBytes, contexts.registry) }
    override fun retireDecoder() { decoder?.close(); decoder = null; frames.clear(); pending = null }
    override fun reprepare() {
        if (host.access() != NativeHostAccess.STABLE_POSITIONAL) throw IOException("AAC one-pass source cannot rewind")
        host.seek(0); encodedFrame = 0; emitted = 0; eof = false; ended = false; activate()
    }
    override fun cancel() { cancelled = true }
    override fun close() = retireDecoder()
    override fun seek(targetFrame: Long, nextEpoch: Long): NativeSeekResult {
        if (host.access() != NativeHostAccess.STABLE_POSITIONAL || targetFrame < 0 || targetFrame > maxFrames || nextEpoch < 0) throw IOException("AAC source seek unavailable")
        retireDecoder(); host.seek(0); encodedFrame = 0; emitted = 0; eof = false; ended = false; epoch = nextEpoch; activate()
        while (true) {
            if (cancelled || host.isCancelled()) throw IOException("AAC stream cancelled")
            val block = next() ?: return NativeSeekResult(epoch, emitted, true, "RECREATE_REPLAY")
            val end = Math.addExact(block.sourceFrameStart, block.frameCount.toLong())
            if (targetFrame < end) {
                val skip = (targetFrame - block.sourceFrameStart).toInt()
                val payload = block.bytes().apply { position(skip * channels * 4) }.let { data -> ByteArray(data.remaining()).also(data::get) }
                pending = NativeNormalizedBlock(epoch, targetFrame, block.frameCount - skip, NativePcmNumericKind.IEEE_FLOAT32,
                    payload, channels, NativeSpanProof.RenderedEngineSpan(targetFrame, block.frameCount - skip))
                return NativeSeekResult(epoch, targetFrame, false, "RECREATE_REPLAY")
            }
        }
    }
    private fun readFully(bytes: ByteArray, allowEof: Boolean): Boolean {
        var offset = 0
        while (offset < bytes.size) {
            if (cancelled || host.isCancelled()) throw IOException("AAC stream cancelled")
            val n = host.read(bytes, offset, bytes.size - offset)
            if (n == -1 && offset == 0 && allowEof) return false
            if (n <= 0 || n > bytes.size - offset) throw IOException("Truncated AAC stream")
            offset += n
        }
        return true
    }
    override fun next(): NativeNormalizedBlock? {
        if (cancelled) throw IOException("AAC stream cancelled")
        if (ended) return null
        pending?.let { pending = null; return it }
        while (true) {
            if (cancelled || host.isCancelled()) throw IOException("AAC stream cancelled")
            if (frames.isNotEmpty()) {
                val frame = frames.removeFirst()
                if (frame.pts != emitted || frame.frames <= 0 || frame.frames.toLong() > maxFrames - emitted) throw IOException("AAC stream frame timeline")
                emitted += frame.frames
                return NativeNormalizedBlock(epoch, frame.pts, frame.frames, NativePcmNumericKind.IEEE_FLOAT32, frame.bytes, channels,
                    NativeSpanProof.RenderedEngineSpan(frame.pts, frame.frames))
            }
            if (eof) { if (encodedFrame != emitted) throw IOException("AAC stream incomplete output"); ended = true; return null }
            val h = ByteArray(7)
            val present = readFully(h, true)
            val packet = if (!present) null else {
                fun b(i: Int) = h[i].toInt() and 255
                val ch = ((b(2) and 1) shl 2) or (b(3) ushr 6)
                val size = ((b(3) and 3) shl 11) or (b(4) shl 3) or (b(5) ushr 5)
                if (b(0) != 255 || b(1) and 0xf6 != 0xf0 || b(1) and 1 == 0 || b(2) ushr 6 != 1 ||
                    (b(2) ushr 2) and 15 != 3 || ch != channels || b(6) and 3 != 0 || size <= 7 || encodedFrame > maxFrames - 1024)
                    throw IOException("AAC stream profile or frame invalid")
                val payload = ByteArray(size - 7); readFully(payload, false)
                ByteBuffer.allocate(32 + payload.size).order(ByteOrder.LITTLE_ENDIAN).put("UFP1".toByteArray())
                    .putLong(encodedFrame).putLong(encodedFrame).putLong(1024).putInt(payload.size).put(payload).array().also { encodedFrame += 1024 }
            }
            val decoded = checkNotNull(decoder).decode(packet)
            if (cancelled || host.isCancelled()) throw IOException("AAC stream cancelled")
            if (packet == null) eof = true
            frames.addAll(parseNativeFloatFrames(decoded, channels))
        }
    }
}

@androidx.annotation.OptIn(androidx.media3.common.util.UnstableApi::class)
internal class AacAdtsStreamRegistration : NativeAudioBackendRegistration, NativeHostBackendRegistration {
    override val id = "ffmpeg-aac-adts-stream"
    override fun recognizes(prefix: ByteArray): Boolean {
        if (prefix.size < 7) return false
        fun b(i: Int) = prefix[i].toInt() and 255
        val channels = ((b(2) and 1) shl 2) or (b(3) ushr 6)
        return b(0) == 255 && b(1) and 0xf6 == 0xf0 && b(1) and 1 != 0 && b(2) ushr 6 == 1 && (b(2) ushr 2) and 15 == 3 && channels in 1..2 && b(6) and 3 == 0
    }
    override fun prepare(request: NativeBackendRequest): PreparedNativeAudioInput {
        val source = request.input
        val original = source.resourceReceipt()
        val input = object : NativeHostInput {
            private var cursor = 0L
            private fun active() {
                if (request.cancelled() || source.isCancelled()) throw IOException("AAC source cancelled")
                source.validateIdentity(); if (source.resourceReceipt() != original) throw SourceChangedException("AAC source owner changed")
            }
            override fun read(destination: ByteArray, offset: Int, count: Int): Int {
                active(); val n = source.readAt(cursor, destination, offset, count); active()
                if (n > 0) cursor = Math.addExact(cursor, n.toLong()); return n
            }
            override fun position() = cursor
            override fun size() = source.grantedLength()
            override fun access() = NativeHostAccess.STABLE_POSITIONAL
            override fun seek(position: Long) { active(); if (position < 0 || position > size()) throw IOException("AAC seek outside source"); cursor = position }
            override fun isCancelled() = request.cancelled() || source.isCancelled()
        }
        val header = ByteArray(7)
        if (source.readAt(0, header, 0, header.size) != header.size || !recognizes(header)) throw IOException("AAC source profile changed")
        source.validateIdentity(); if (source.resourceReceipt() != original) throw SourceChangedException("AAC source owner changed")
        val channels = ((header[2].toInt() and 1) shl 2) or ((header[3].toInt() and 255) ushr 6)
        return AacAdtsStream(input, channels)
    }
    override fun prepareHost(request: NativeHostBackendRequest): PreparedNativeAudioInput {
        val prefix = request.prefix()
        if (!recognizes(prefix)) throw IOException("AAC source profile changed")
        val channels = ((prefix[2].toInt() and 1) shl 2) or ((prefix[3].toInt() and 255) ushr 6)
        return AacAdtsStream(request.input, channels)
    }
}
