package dev.usbdac.formats.essential

import androidx.media3.common.C
import dev.usbdac.media3.NativePcmNumericKind
import dev.usbdac.player.PlaybackRetirementRegistry
import dev.usbdac.player.PlaybackRetirementRegistryConsumer
import java.io.IOException
import java.math.BigInteger
import java.util.ArrayDeque

/** One admitted FFmpeg source, retaining decoded frame ownership across format revisions. */
@androidx.annotation.OptIn(androidx.media3.common.util.UnstableApi::class)
internal class DeferredFfmpegInput(
    private val host: NativeHostInput,
    private val backendId: String,
    private val demuxer: String,
    private val codec: String,
    private val mime: String,
    expectedPrefix: ByteArray? = null,
) : DeferredNativeAudioInput, PlaybackRetirementRegistryConsumer {
    init {
        // These raw demuxers use ff_raw_read_partial_packet, which supplies no
        // container timestamps. Any PTS subsequently populated by libavformat
        // is interpolated from parser durations, not a source timestamp.
        require(demuxer == codec && demuxer in setOf("ac3", "eac3", "dts", "truehd", "mlp"))
    }
    private val sourcePrefix = expectedPrefix?.copyOf()
    private var replayPrefix: ByteArray? = null
    private var replayPrefixOffset = 0
    private val contexts = NativeContextScope()
    override fun bindPlaybackRetirement(registry: PlaybackRetirementRegistry) = contexts.bindPlaybackRetirement(registry)
    override val descriptor = NativeBackendDescriptor(backendId, codec, mime, 0, 0, 32, C.TIME_UNSET,
        NativePcmNumericKind.IEEE_FLOAT32, null, false, "decoded_pcm_unverified", "decoder_frame_order", 0, emptyList(),
        length = NativeBackendLength.RenderBounded(Long.MAX_VALUE / 8), origin = "FFMPEG_DYNAMIC", sourcePrecisionBits = null,
        engineVersion = "FFmpeg 9.1", settingsIdentity = "decoder-layout-v1:drc-disabled:raw-sample-clock", seekMethod = "MEDIA_TIME_REPLAY",
        requiresActivation = true, deferredFormat = true)
    private val frames = ArrayDeque<NativeTypedFrame>()
    private var source: FfmpegHostInput? = null
    private var decoder: NativeDecoder? = null
    private var frameOffset = 0
    private var segmentRevision = 0L
    private var segmentFrame = 0L
    private var timeNumerator = BigInteger.ZERO
    private var timeDenominator = BigInteger.ONE
    private var epoch = 0L
    private var ended = false
    private var inputEnded = false
    private var pending: NativeDynamicPcmBlock? = null
    private var replayDeadline = 0L
    private var replayBytes = 0L
    private var lastRawPtsNumerator: BigInteger? = null
    private var lastRawPtsDenominator: BigInteger? = null
    @Volatile private var cancelled = false
    private val meteredHost = object : NativeHostInput by host {
        override fun read(destination: ByteArray, offset: Int, count: Int): Int {
            active()
            val prefix = replayPrefix
            val fromPrefix = prefix != null && replayPrefixOffset < prefix.size
            val value = if (fromPrefix) {
                checkNotNull(prefix)
                val copied = minOf(count, prefix.size - replayPrefixOffset)
                prefix.copyInto(destination, offset, replayPrefixOffset, replayPrefixOffset + copied)
                replayPrefixOffset += copied
                copied
            } else host.read(destination, offset, count)
            active()
            if (replayDeadline != 0L && value > 0 && !fromPrefix) {
                replayBytes = Math.addExact(replayBytes, value.toLong())
                if (replayBytes > 32L * 1024 * 1024) throw IOException("Decoder replay byte budget")
            }
            return value
        }
        override fun position(): Long = replayPrefix?.let { if (replayPrefixOffset < it.size) replayPrefixOffset.toLong() else host.position() } ?: host.position()
        override fun seek(position: Long) {
            active(); host.seek(position); replayPrefix = null; replayPrefixOffset = 0
        }
    }

    private fun active() {
        if (cancelled || host.isCancelled()) throw IOException("Decoder source cancelled")
        if (replayDeadline != 0L && android.os.SystemClock.elapsedRealtime() > replayDeadline) throw IOException("Decoder replay deadline")
    }
    override fun activate() {
        active(); check(source == null && decoder == null)
        sourcePrefix?.let { expected ->
            val actual = ByteArray(expected.size)
            var offset = 0
            while (offset < actual.size) {
                active()
                val count = host.read(actual, offset, actual.size - offset)
                if (count <= 0 || count > actual.size - offset) throw IOException("Decoder source prefix truncated")
                offset += count
                if (replayDeadline != 0L) {
                    replayBytes = Math.addExact(replayBytes, count.toLong())
                    if (replayBytes > 32L * 1024 * 1024) throw IOException("Decoder replay byte budget")
                }
            }
            if (!actual.contentEquals(expected)) throw SourceChangedException("Decoder source prefix changed")
            replayPrefix = actual; replayPrefixOffset = 0
        }
        val opened = FfmpegHostInput.open(meteredHost, demuxer, codec, allowNativeSeek = false, registry = contexts.registry)
        try {
            val format = GeneralCodecDescriptor.parse(opened.descriptor(), allowUnresolvedGeometry = true)
            decoder = NativeDecoder.create(format.typedDecoderWire(NativeDecoder.codecId(codec)), contexts.registry)
            source = opened
        } catch (failure: Throwable) {
            try { opened.close() } catch (close: Throwable) { failure.addSuppressed(close) }
            throw failure
        }
    }
    override fun next(): NativeNormalizedBlock? = throw IOException("Deferred PCM requires confirmed format control")
    override fun activationEvidence(): String = "Raw demux timestamps are absent or parser-interpolated; PCM time follows decoded sample counts"
    private fun observeRawTimestamp(frame: NativeTypedFrame) {
        if (frame.pts == Long.MIN_VALUE) return
        val numerator = BigInteger.valueOf(frame.pts).multiply(BigInteger.valueOf(frame.timeNumerator.toLong()))
        val denominator = BigInteger.valueOf(frame.timeDenominator.toLong())
        val previous = lastRawPtsNumerator
        val previousDenominator = lastRawPtsDenominator
        // Several decoded frames may share one packet PTS. A backward value is
        // inconsistent even for the raw parser's interpolated packet clock.
        if (previous != null && previousDenominator != null &&
            numerator.multiply(previousDenominator) < previous.multiply(denominator))
            throw IOException("Raw decoder timestamp moved backwards")
        lastRawPtsNumerator = numerator; lastRawPtsDenominator = denominator
    }
    private fun nowUs(): Long = try {
        timeNumerator.multiply(BigInteger.valueOf(1_000_000)).divide(timeDenominator).longValueExact()
    } catch (_: ArithmeticException) { throw IOException("Decoder presentation time overflow") }
    private fun advance(frames: Int, rate: Int) {
        val r = BigInteger.valueOf(rate.toLong())
        timeNumerator = timeNumerator.multiply(r).add(BigInteger.valueOf(frames.toLong()).multiply(timeDenominator))
        timeDenominator = timeDenominator.multiply(r)
        val divisor = timeNumerator.gcd(timeDenominator)
        timeNumerator = timeNumerator.divide(divisor); timeDenominator = timeDenominator.divide(divisor)
    }
    override fun nextDynamic(): NativeDynamicPcmBlock? {
        active(); if (ended) return null
        pending?.let { pending = null; return it }
        while (true) {
            active()
            val frame = frames.peekFirst()
            if (frame != null) {
                if (frameOffset == 0) observeRawTimestamp(frame)
                if (frame.discard) { frames.removeFirst(); frameOffset = 0; continue }
                if ((frame.startSkip ?: 0) != 0L || (frame.endDiscard ?: 0) != 0L)
                    throw IOException("Decoded sample trimming requires a source ledger")
                if (frame.layout.descriptorRevision != segmentRevision) { segmentRevision = frame.layout.descriptorRevision; segmentFrame = 0 }
                val channels = frame.layout.orderedChannels.size
                val count = minOf(frame.frameCount - frameOffset, 65536 / (channels * 4))
                if (count <= 0) throw IOException("Decoded frame geometry")
                val start = nowUs(); advance(count, frame.sampleRate); val end = nowUs()
                val first = segmentFrame
                segmentFrame = Math.addExact(segmentFrame, count.toLong())
                val bytes = frame.bytes.copyOfRange(frameOffset * channels * 4, (frameOffset + count) * channels * 4)
                frameOffset += count
                if (frameOffset == frame.frameCount) { frames.removeFirst(); frameOffset = 0 }
                val actual = NativeBackendDescriptor(backendId, codec, mime, frame.sampleRate, channels,
                    frame.sourceValidBits ?: 32, C.TIME_UNSET, frame.numericKind, null, false,
                    if (codec == "dts") "decoded_pcm_unverified" else "decoded_pcm", "decoder_frame_order", 0, emptyList(),
                    length = NativeBackendLength.RenderBounded(Long.MAX_VALUE / 8), origin = "FFMPEG_DYNAMIC",
                    sourcePrecisionBits = frame.sourceValidBits, engineVersion = "FFmpeg 9.1", settingsIdentity = "decoder-layout-v1:drc-disabled:raw-sample-clock",
                    seekMethod = "MEDIA_TIME_REPLAY", requiresActivation = true, pcmLayout = frame.layout)
                val block = NativeNormalizedBlock(epoch, first, count, frame.numericKind, bytes, channels,
                    NativeSpanProof.RenderedEngineSpan(first, count), frame.layout.descriptorRevision)
                return NativeDynamicPcmBlock(actual, block, start, end)
            }
            if (inputEnded) { ended = true; return null }
            val packet = checkNotNull(source).nextPacketWithSideData()
            val decoded = checkNotNull(decoder).decode(packet)
            active(); if (packet == null) inputEnded = true
            frames.addAll(parseNativeTypedFrames(decoded))
        }
    }
    override fun seek(targetFrame: Long, nextEpoch: Long): NativeSeekResult = throw IOException("Deferred PCM uses media-time seeking")
    override fun seekDynamic(positionUs: Long, nextEpoch: Long): NativeDynamicSeekResult {
        if (positionUs < 0 || nextEpoch < 0) throw IOException("Invalid decoder seek")
        if (host.access() != NativeHostAccess.STABLE_POSITIONAL) {
            if (positionUs == 0L && nowUs() == 0L) { epoch = nextEpoch; return NativeDynamicSeekResult(epoch, 0, false, "MEDIA_TIME_REPLAY") }
            throw NativeBackendFailure("seek_unavailable_source_access", false)
        }
        retireDecoder(); host.seek(0); epoch = nextEpoch; resetTimeline()
        replayBytes = 0; replayDeadline = android.os.SystemClock.elapsedRealtime() + 2000
        try {
            activate()
            var precedingRate: Int? = null
            while (true) {
                val startNumerator = timeNumerator
                val startDenominator = timeDenominator
                val next = nextDynamic() ?: return NativeDynamicSeekResult(epoch, nowUs(), true, "MEDIA_TIME_REPLAY")
                val target = BigInteger.valueOf(positionUs)
                if (target.multiply(timeDenominator) < timeNumerator.multiply(BigInteger.valueOf(1_000_000))) {
                    val rate = next.descriptor.sampleRate
                    val micros = BigInteger.valueOf(1_000_000)
                    val difference = target.multiply(startDenominator).subtract(startNumerator.multiply(micros)).max(BigInteger.ZERO)
                    val denominator = startDenominator.multiply(micros)
                    val skip = difference.multiply(BigInteger.valueOf(rate.toLong())).add(denominator).subtract(BigInteger.ONE)
                        .divide(denominator).intValueExact()
                    if (skip >= next.block.frameCount) { precedingRate = rate; continue }
                    val frameBytes = next.descriptor.channels * 4
                    val data = next.block.bytes().apply { position(skip * frameBytes) }
                    val bytes = ByteArray(data.remaining()).also(data::get)
                    val first = next.block.sourceFrameStart + skip
                    val count = next.block.frameCount - skip
                    val exactNumerator = startNumerator.multiply(BigInteger.valueOf(rate.toLong())).add(BigInteger.valueOf(skip.toLong()).multiply(startDenominator))
                    val actualUs = exactNumerator.multiply(micros).divide(startDenominator.multiply(BigInteger.valueOf(rate.toLong()))).longValueExact()
                    pending = NativeDynamicPcmBlock(next.descriptor, NativeNormalizedBlock(epoch, first, count, next.block.numericKind,
                        bytes, next.block.channels, NativeSpanProof.RenderedEngineSpan(first, count), next.block.layoutRevision), actualUs, next.endTimeUs)
                    return NativeDynamicSeekResult(epoch, actualUs, false, "MEDIA_TIME_REPLAY", minOf(rate, precedingRate ?: rate))
                }
            }
        } finally { replayDeadline = 0 }
    }
    private fun resetTimeline() {
        frames.clear(); frameOffset = 0; segmentRevision = 0; segmentFrame = 0; replayPrefix = null; replayPrefixOffset = 0
        timeNumerator = BigInteger.ZERO; timeDenominator = BigInteger.ONE; lastRawPtsNumerator = null; lastRawPtsDenominator = null
        ended = false; inputEnded = false; pending = null
    }
    override fun retireDecoder() {
        val oldDecoder = decoder; val oldSource = source; decoder = null; source = null; frames.clear(); pending = null
        var failure: Throwable? = null
        try { oldDecoder?.close() } catch (error: Throwable) { failure = error }
        try { oldSource?.close() } catch (error: Throwable) { if (failure == null) failure = error else failure.addSuppressed(error) }
        failure?.let { throw it }
    }
    override fun reprepare() {
        if (host.access() != NativeHostAccess.STABLE_POSITIONAL) throw IOException("One-pass decoder cannot rewind")
        host.seek(0); resetTimeline(); activate()
    }
    override fun cancel() { cancelled = true }
    override fun close() = retireDecoder()
}
