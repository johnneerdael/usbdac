package dev.usbdac.formats.essential

import androidx.media3.common.C
import dev.usbdac.media3.NativePcmNumericKind
import dev.usbdac.player.PlaybackRetirementRegistry
import dev.usbdac.player.PlaybackRetirementRegistryConsumer
import java.io.IOException
import java.math.BigInteger
import java.util.ArrayDeque

/** Shared float decoder lane for structurally admitted, clear audio containers. */
@androidx.annotation.OptIn(androidx.media3.common.util.UnstableApi::class)
internal class ClearDemuxInput(
    private val host: NativeHostInput,
    private val backendId: String,
    private val container: String,
    private val codec: String,
    private val rate: Int,
    private val channels: Int,
    private val verifySource: () -> Unit,
    private val integer: Boolean = false,
    private val integerLossless: Boolean = true,
    private val expectedBlockAlign: Int? = null,
    private val expectedExtraData: ByteArray? = null,
    private val allowMissingPts: Boolean = false,
) : PreparedNativeAudioInput, PlaybackRetirementRegistryConsumer {
    private val contexts = NativeContextScope()
    override fun bindPlaybackRetirement(registry: PlaybackRetirementRegistry) = contexts.bindPlaybackRetirement(registry)
    private val maximum = rate.toLong() * 86400
    private val numeric = if (integer) NativePcmNumericKind.SIGNED_MSB_INT32 else NativePcmNumericKind.IEEE_FLOAT32
    override val descriptor = NativeBackendDescriptor(backendId, codec, "audio/x-$container", rate, channels,
        if (integer) 16 else 32, C.TIME_UNSET, numeric, null, false,
        if (integer && integerLossless) "lossless_integer" else if (integer) "lossy_decoded_integer" else "lossy_decoded_float",
        "container_audio_order", 0, (1..channels).toList(), length = NativeBackendLength.RenderBounded(maximum),
        origin = container.uppercase(), sourcePrecisionBits = if (integer && integerLossless) 16 else null, engineVersion = "FFmpeg 9.1",
        seekMethod = if (host.access() == NativeHostAccess.STABLE_POSITIONAL) "BOUNDED_REPLAY" else "UNAVAILABLE",
        requiresActivation = true)
    private var demux: FfmpegHostInput? = null
    private var decoder: NativeDecoder? = null
    private data class Frame(val count: Int, val bytes: ByteArray, var offset: Int = 0)
    private val frames = ArrayDeque<Frame>()
    private var epoch = 0L
    private var received = 0L
    private var produced = 0L
    private var timeNumerator = 1
    private var timeDenominator = 1
    private var timestampOrigin: Long? = null
    private var emitted = 0L
    private var target = 0L
    private var ended = false
    private var eof = false
    private var pending: NativeNormalizedBlock? = null
    private var deadline = 0L
    private var replayBytes = 0L
    @Volatile private var cancelled = false
    private val meteredHost = object : NativeHostInput by host {
        override fun read(destination: ByteArray, offset: Int, count: Int): Int {
            active()
            val result = host.read(destination, offset, count)
            active()
            if (deadline != 0L && result > 0) {
                replayBytes = Math.addExact(replayBytes, result.toLong())
                if (replayBytes > 32L * 1024 * 1024) throw IOException("Decoder seek byte budget")
            }
            return result
        }
    }
    private fun active() {
        if (cancelled || host.isCancelled()) throw IOException("Decoder source cancelled")
        if (deadline != 0L && android.os.SystemClock.elapsedRealtime() > deadline) throw IOException("Decoder seek deadline")
    }
    override fun activate() {
        active(); check(demux == null && decoder == null)
        verifySource()
        val input = FfmpegHostInput.open(meteredHost, container, codec, allowNativeSeek = false, registry = contexts.registry)
        try {
            val format = GeneralCodecDescriptor.parse(input.descriptor(), allowUnresolvedGeometry = integer)
            if ((format.sampleRate != 0 && format.sampleRate != rate) || (format.channels != 0 && format.channels != channels))
                throw IOException("Demuxed audio geometry changed")
            if (expectedBlockAlign != null && format.blockAlign != expectedBlockAlign ||
                expectedExtraData != null && !format.extraData().contentEquals(expectedExtraData))
                throw IOException("Demuxed codec configuration changed")
            timeNumerator = format.timeNumerator; timeDenominator = format.timeDenominator
            decoder = NativeDecoder.create(format.decoderWire(NativeDecoder.codecId(codec), if (integer) 16 else 32, numeric,
                admittedRate = rate, admittedChannels = channels), contexts.registry)
            demux = input
        } catch (error: Throwable) {
            try { input.close() } catch (close: Throwable) { error.addSuppressed(close) }
            throw error
        }
    }
    override fun retireDecoder() {
        val oldDecoder = decoder; val oldDemux = demux
        decoder = null; demux = null; frames.clear(); pending = null
        var failure: Throwable? = null
        try { oldDecoder?.close() } catch (error: Throwable) { failure = error }
        try { oldDemux?.close() } catch (error: Throwable) { if (failure == null) failure = error else failure.addSuppressed(error) }
        failure?.let { throw it }
    }
    override fun reprepare() {
        if (host.access() != NativeHostAccess.STABLE_POSITIONAL) throw IOException("One-pass source cannot rewind")
        host.seek(0); received = 0; produced = 0; timestampOrigin = null; emitted = 0; target = 0; ended = false; eof = false; activate()
    }
    override fun cancel() { cancelled = true }
    override fun close() = retireDecoder()
    override fun seek(targetFrame: Long, nextEpoch: Long): NativeSeekResult {
        if (targetFrame < 0 || nextEpoch < 0 || host.access() != NativeHostAccess.STABLE_POSITIONAL)
            throw IOException("Seek requires a stable source")
        retireDecoder(); host.seek(0); epoch = nextEpoch; received = 0; produced = 0; timestampOrigin = null; emitted = targetFrame
        target = targetFrame; ended = false; eof = false; replayBytes = 0
        deadline = android.os.SystemClock.elapsedRealtime() + 2000
        try {
            activate()
            val block = next() ?: return NativeSeekResult(epoch, received, true, "BOUNDED_REPLAY")
            if (block.sourceFrameStart != targetFrame) throw IOException("Decoder seek landing")
            pending = block
            return NativeSeekResult(epoch, targetFrame, false, "BOUNDED_REPLAY")
        } finally { deadline = 0 }
    }
    override fun next(): NativeNormalizedBlock? {
        active(); if (ended) return null
        pending?.let { pending = null; return it }
        while (true) {
            while (frames.isNotEmpty()) {
                val frame = frames.first()
                val end = Math.addExact(received, (frame.count - frame.offset).toLong())
                if (end > maximum) throw IOException("Decoder duration bound")
                val start = maxOf(received, target)
                val skip = (start - received).coerceAtMost((frame.count - frame.offset).toLong()).toInt()
                frame.offset += skip; received += skip
                if (frame.offset == frame.count) { frames.removeFirst(); continue }
                if (start != emitted) throw IOException("Decoder output discontinuity")
                val bytesPerFrame = channels * 4
                val count = minOf(frame.count - frame.offset, 65536 / bytesPerFrame)
                val firstByte = frame.offset * bytesPerFrame
                frame.offset += count; received += count; emitted += count
                if (frame.offset == frame.count) frames.removeFirst()
                return NativeNormalizedBlock(epoch, start, count, numeric,
                    frame.bytes.copyOfRange(firstByte, firstByte + count * bytesPerFrame), channels,
                    NativeSpanProof.RenderedEngineSpan(start, count))
            }
            if (eof) { ended = true; return null }
            val packet = if (allowMissingPts) checkNotNull(demux).nextPacketWithSideData() else checkNotNull(demux).nextPacket()
            val submitted = if (allowMissingPts && packet != null) {
                val typed = NativePacketWithSideData.parse(packet)
                if (typed.skipSamples != null || typed.newExtradata != null) throw NativeBackendFailure("packet_side_data_unqualified", false)
                typed.decoderPacket(includeSkipSamples = false)
            } else packet
            val output = checkNotNull(decoder).decode(submitted)
            active(); if (packet == null) eof = true
            var previousTimestamp: Long? = null
            fun acceptTimestamp(pts: Long, count: Int) {
                if (pts < 0 && !(allowMissingPts && pts == Long.MIN_VALUE)) throw IOException("Decoder timestamp unavailable")
                if (pts != Long.MIN_VALUE) {
                    val origin = timestampOrigin ?: pts.also { timestampOrigin = it }
                    val relative = BigInteger.valueOf(pts).subtract(BigInteger.valueOf(origin))
                    val factor = BigInteger.valueOf(timeNumerator.toLong()).multiply(BigInteger.valueOf(rate.toLong()))
                    val denominator = BigInteger.valueOf(timeDenominator.toLong())
                    val lower = relative.multiply(factor).divide(denominator)
                    val upper = relative.add(BigInteger.ONE).multiply(factor).add(denominator).subtract(BigInteger.ONE).divide(denominator)
                    val actual = BigInteger.valueOf(produced)
                    if (pts != previousTimestamp && (relative.signum() < 0 || actual < lower || actual > upper))
                        throw IOException("Decoder timestamp discontinuity")
                    previousTimestamp = pts
                }
                produced = Math.addExact(produced, count.toLong())
            }
            if (integer) {
                parseDecodedBlocks(output, channels).forEach { frame ->
                    acceptTimestamp(frame.pts, frame.frames)
                    frames.add(Frame(frame.frames, ByteArray(frame.pcm.remaining()).also(frame.pcm.duplicate()::get)))
                }
            } else {
                parseNativeFloatFrames(output, channels, allowNegativePts = allowMissingPts).forEach { frame ->
                    acceptTimestamp(frame.pts, frame.frames)
                    frames.add(Frame(frame.frames, frame.bytes))
                }
            }
        }
    }
}
