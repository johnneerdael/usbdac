package dev.usbdac.formats.essential

import java.io.IOException
import java.nio.ByteBuffer
import java.nio.ByteOrder
import androidx.media3.common.C
import dev.usbdac.media3.NativePcmNumericKind
import dev.usbdac.player.PlaybackRetirementRegistry
import dev.usbdac.player.PlaybackRetirementRegistryConsumer

/** Ogg Speex uses the existing Ogg demuxer and the selected host source. */
@androidx.annotation.OptIn(androidx.media3.common.util.UnstableApi::class)
internal class SpeexRegistration : NativeAudioBackendRegistration, NativeHostBackendRegistration {
    override val id = "ffmpeg-ogg-speex"
    private data class Header(val rate: Int, val channels: Int)

    private fun inspect(prefix: ByteArray): Header? {
        if (prefix.size < 27 || String(prefix, 0, 4, Charsets.US_ASCII) != "OggS" || prefix[4] != 0.toByte()) return null
        val count = prefix[26].toInt() and 255
        if (prefix.size < 27 + count) return null
        var length = 0
        var complete = false
        for (index in 0 until count) {
            val segment = prefix[27 + index].toInt() and 255
            length += segment
            if (segment < 255) { complete = true; break }
        }
        val start = 27 + count
        if (!complete || length < 80 || prefix.size - start < length) return null
        if (!prefix.copyOfRange(start, start + 8).contentEquals("Speex   ".toByteArray())) return null
        val fields = ByteBuffer.wrap(prefix, start, length).slice().order(ByteOrder.LITTLE_ENDIAN)
        val headerSize = fields.getInt(32); val rate = fields.getInt(36); val mode = fields.getInt(40)
        val channels = fields.getInt(48); val frameSize = fields.getInt(56); val framesPerPacket = fields.getInt(64)
        val extraHeaders = fields.getInt(68)
        if (headerSize !in 80..length || channels !in 1..2 || mode !in 0..2 ||
            rate != intArrayOf(8000, 16000, 32000)[mode] || frameSize != intArrayOf(160, 320, 640)[mode] ||
            framesPerPacket !in 0..64 || maxOf(1, framesPerPacket).toLong() * frameSize > 8192 || extraHeaders != 0)
            throw NativeBackendFailure("profile_unqualified", false)
        return Header(rate, channels)
    }
    override fun recognizes(prefix: ByteArray) = inspect(prefix) != null
    override fun requiredPrefixBytes(prefix: ByteArray): Int {
        if (prefix.size < 4 || String(prefix, 0, 4, Charsets.US_ASCII) != "OggS") return prefix.size
        if (prefix.size < 27) return 27
        val segments = prefix[26].toInt() and 255
        val start = 27 + segments
        if (prefix.size < start) return start
        var size = 0
        var complete = false
        for (index in 0 until segments) {
            val segment = prefix[27 + index].toInt() and 255
            size += segment
            if (segment < 255) { complete = true; break }
        }
        if (!complete || size < 80) return prefix.size
        if (prefix.size < start + 8) return start + 8
        if (!prefix.copyOfRange(start, start + 8).contentEquals("Speex   ".toByteArray())) return prefix.size
        return maxOf(prefix.size, start + size)
    }
    override fun prepare(request: NativeBackendRequest): PreparedNativeAudioInput {
        val host = OwnedHostInput(request.input, request.cancelled)
        val prefix = ByteArray(minOf(host.size(), 8192).toInt())
        var offset = 0
        while (offset < prefix.size) {
            val count = host.read(prefix, offset, prefix.size - offset)
            if (count <= 0) throw IOException("Speex header truncated")
            offset += count
        }
        val info = inspect(prefix) ?: throw NativeBackendFailure("profile_unqualified", false)
        host.seek(0)
        return create(host, prefix, info)
    }
    override fun prepareHost(request: NativeHostBackendRequest): PreparedNativeAudioInput {
        val prefix = request.prefix()
        return create(request.input, prefix, inspect(prefix) ?: throw NativeBackendFailure("profile_unqualified", false))
    }
    private fun create(host: NativeHostInput, prefix: ByteArray, info: Header): PreparedNativeAudioInput {
        val guarded = VerifiedHeaderHost(host, prefix)
        return SpeexPreparedInput(guarded, info.rate, info.channels)
    }
}

/** Packet timestamps and Ogg granule-derived durations own presentation trimming. */
@androidx.annotation.OptIn(androidx.media3.common.util.UnstableApi::class)
private class SpeexPreparedInput(private val host: VerifiedHeaderHost, private val rate: Int, private val channels: Int) :
    PreparedNativeAudioInput, PlaybackRetirementRegistryConsumer {
    private val contexts = NativeContextScope()
    override fun bindPlaybackRetirement(registry: PlaybackRetirementRegistry) = contexts.bindPlaybackRetirement(registry)
    private val maximum = rate.toLong() * 86400
    override val descriptor = NativeBackendDescriptor("ffmpeg-ogg-speex", "Speex", "audio/ogg", rate, channels, 32,
        C.TIME_UNSET, NativePcmNumericKind.IEEE_FLOAT32, null, false, "lossy_decoded_float", "speex_channel_order", 0,
        (1..channels).toList(), length = NativeBackendLength.RenderBounded(maximum), origin = "SPEEX",
        sourcePrecisionBits = null, engineVersion = "FFmpeg 9.1",
        seekMethod = if (host.access() == NativeHostAccess.STABLE_POSITIONAL) "BOUNDED_REPLAY" else "UNAVAILABLE", requiresActivation = true)
    private var demux: FfmpegHostInput? = null
    private var decoder: NativeDecoder? = null
    private var epoch = 0L
    private var cursor = 0L
    private var target = 0L
    private var emitted = 0L
    private var pending: NativeNormalizedBlock? = null
    private var ended = false
    private var deadline = 0L
    private var replayBytes = 0L
    @Volatile private var cancelled = false
    private val metered = object : NativeHostInput by host {
        override fun read(destination: ByteArray, offset: Int, count: Int): Int {
            active()
            val result = host.read(destination, offset, count)
            active()
            if (deadline != 0L && result > 0) {
                replayBytes = Math.addExact(replayBytes, result.toLong())
                if (replayBytes > 32L * 1024 * 1024) throw IOException("Speex seek byte budget")
            }
            return result
        }
    }
    private fun active() {
        if (cancelled || host.isCancelled()) throw IOException("Speex source cancelled")
        if (deadline != 0L && android.os.SystemClock.elapsedRealtime() > deadline) throw IOException("Speex seek deadline")
    }
    override fun activate() {
        active(); check(demux == null && decoder == null)
        host.verify()
        val opened = FfmpegHostInput.open(metered, "ogg", "speex", allowNativeSeek = false, registry = contexts.registry)
        try {
            val format = GeneralCodecDescriptor.parse(opened.descriptor())
            if (format.sampleRate != rate || format.channels != channels || format.timeNumerator != 1 || format.timeDenominator != rate)
                throw IOException("Speex demux geometry changed")
            decoder = NativeDecoder.create(format.decoderWire(NativeDecoder.codecId("speex"), 32, NativePcmNumericKind.IEEE_FLOAT32), contexts.registry)
            demux = opened
        } catch (error: Throwable) {
            try { opened.close() } catch (close: Throwable) { error.addSuppressed(close) }
            throw error
        }
    }
    override fun retireDecoder() {
        val oldDecoder = decoder; val oldDemux = demux
        decoder = null; demux = null; pending = null
        var failure: Throwable? = null
        try { oldDecoder?.close() } catch (error: Throwable) { failure = error }
        try { oldDemux?.close() } catch (error: Throwable) { if (failure == null) failure = error else failure.addSuppressed(error) }
        failure?.let { throw it }
    }
    override fun reprepare() {
        if (host.access() != NativeHostAccess.STABLE_POSITIONAL) throw IOException("Speex one-pass source cannot rewind")
        host.seek(0); cursor = 0; target = 0; emitted = 0; ended = false; activate()
    }
    override fun cancel() { cancelled = true }
    override fun close() = retireDecoder()
    override fun seek(targetFrame: Long, nextEpoch: Long): NativeSeekResult {
        if (host.access() != NativeHostAccess.STABLE_POSITIONAL || targetFrame < 0 || nextEpoch < 0)
            throw IOException("Speex seek requires a stable source")
        retireDecoder(); host.seek(0); epoch = nextEpoch; cursor = 0; target = targetFrame; emitted = targetFrame; ended = false
        deadline = android.os.SystemClock.elapsedRealtime() + 2000; replayBytes = 0
        try {
            activate()
            val block = next() ?: return NativeSeekResult(epoch, cursor, true, "BOUNDED_REPLAY")
            if (block.sourceFrameStart != targetFrame) throw IOException("Speex seek landing")
            pending = block
            return NativeSeekResult(epoch, targetFrame, false, "BOUNDED_REPLAY")
        } finally { deadline = 0 }
    }
    override fun next(): NativeNormalizedBlock? {
        active(); if (ended) return null
        pending?.let { pending = null; return it }
        while (true) {
            val wire = checkNotNull(demux).nextPacketWithSideData()
            if (wire == null) {
                if (parseNativeFloatFrames(checkNotNull(decoder).decode(null), channels, allowNegativePts = true).isNotEmpty())
                    throw IOException("Unexpected delayed Speex output")
                ended = true
                return null
            }
            val packet = NativePacketWithSideData.parse(wire)
            if (packet.pts == Long.MIN_VALUE || packet.duration <= 0 || packet.newExtradata != null)
                throw NativeBackendFailure("speex_timing_or_link_unqualified", false)
            val output = parseNativeFloatFrames(checkNotNull(decoder).decode(packet.decoderPacket(includeSkipSamples = false)),
                channels, allowNegativePts = true)
            if (output.size != 1) throw IOException("Speex packet output geometry")
            val frame = output.single()
            if (frame.pts != packet.pts || packet.duration > frame.frames) throw IOException("Speex packet timing")
            val trim = packet.skipSamples?.let { ByteBuffer.wrap(it).order(ByteOrder.LITTLE_ENDIAN) }
            val leading = trim?.getInt(0)?.toLong()?.and(0xffffffffL) ?: 0
            val trailing = trim?.getInt(4)?.toLong()?.and(0xffffffffL) ?: 0
            if (leading + trailing > frame.frames) throw IOException("Speex packet trim")
            val start = maxOf(0L, Math.addExact(packet.pts, leading))
            val granuleEnd = Math.addExact(packet.pts, packet.duration)
            val sampleEnd = Math.addExact(packet.pts, frame.frames.toLong() - trailing)
            val end = minOf(granuleEnd, sampleEnd)
            if (end <= 0) continue
            if (end < start || end > maximum || start != cursor && end > start) throw IOException("Speex packet discontinuity")
            cursor = maxOf(cursor, end)
            val first = maxOf(start, target)
            if (first >= end) continue
            if (first != emitted) throw IOException("Speex output discontinuity")
            val skip = (first - packet.pts).toInt(); val count = (end - first).toInt(); val frameBytes = channels * 4
            emitted += count
            return NativeNormalizedBlock(epoch, first, count, NativePcmNumericKind.IEEE_FLOAT32,
                frame.bytes.copyOfRange(skip * frameBytes, (skip + count) * frameBytes), channels,
                NativeSpanProof.RenderedEngineSpan(first, count))
        }
    }
}
