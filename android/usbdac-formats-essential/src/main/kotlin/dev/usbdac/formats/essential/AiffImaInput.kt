package dev.usbdac.formats.essential

import dev.usbdac.media3.NativePcmNumericKind
import dev.usbdac.sourceio.OwnedLocalInputLease
import java.io.IOException
import java.util.ArrayDeque

/** Header-admitted AIFF/AU compressed PCM through the common FFmpeg host/demux/decoder lane. */
@androidx.annotation.OptIn(androidx.media3.common.util.UnstableApi::class)
internal class AiffImaInput(private val owner: OwnedLocalInputLease, private val evidence: AiffHeaderScan.Evidence,
    private val cancelledByHost: () -> Boolean, private val verifyHeaders: () -> Unit,
    private val containerFormat: String = "aiff", private val backendId: String = "aiff-pcm", private val mime: String = "audio/aiff") : PreparedNativeAudioInput, dev.usbdac.player.PlaybackRetirementRegistryConsumer {
    private val contexts = NativeContextScope()
    override fun bindPlaybackRetirement(registry: dev.usbdac.player.PlaybackRetirementRegistry) = contexts.bindPlaybackRetirement(registry)
    private val receipt = owner.resourceReceipt()
    override val descriptor = NativeBackendDescriptor(backendId, "${containerFormat.uppercase()} ${evidence.compression}", mime, evidence.sampleRate,
        evidence.channels, 16, evidence.frames, NativePcmNumericKind.SIGNED_MSB_INT32, null, false, "lossy_decoded_integer",
        "aiff_channel_order", 0, (1..evidence.channels).toList(), origin = containerFormat.uppercase(), sourcePrecisionBits = null,
        engineVersion = "FFmpeg 9.1", seekMethod = "RECREATE_REPLAY", requiresActivation = true)
    @Volatile private var cancelled = false
    private var position = 0L; private var epoch = 0L; private var requested = 0L; private var emitted = 0L
    private var demux: FfmpegHostInput? = null; private var decoder: NativeDecoder? = null
    private var eof = false; private var ended = false; private var pending: NativeNormalizedBlock? = null; private var lastDecodedEnd: Long? = null; private var expectedLanding = 0L
    private val decoded = ArrayDeque<DecodedFrame>()
    private fun active() {
        if (cancelled || cancelledByHost() || owner.isCancelled()) throw IOException("AIFF input cancelled")
        owner.validateIdentity(); if (owner.resourceReceipt() != receipt) throw SourceChangedException("AIFF owner changed")
    }
    private val logicalLength = if (containerFormat == "au") Math.addExact(evidence.dataOffset, evidence.dataBytes) else owner.grantedLength()
    private val host = object : NativeHostInput {
        override fun read(destination: ByteArray, offset: Int, count: Int): Int {
            active()
            if (offset < 0 || count < 0 || offset > destination.size - count) throw IOException("Invalid AIFF/AU host read")
            if (count == 0) return 0
            if (position >= logicalLength) return -1
            val allowed = minOf(count.toLong(), logicalLength - position).toInt()
            val n = owner.readAt(position, destination, offset, allowed); active()
            if (n > allowed) throw IOException("AIFF/AU host read exceeds admitted range")
            if (n > 0) position = Math.addExact(position, n.toLong()); return n
        }
        override fun position() = position
        override fun size() = logicalLength
        override fun access() = NativeHostAccess.STABLE_POSITIONAL
        override fun seek(position: Long) { active(); if (position < 0 || position > size()) throw IOException("AIFF seek range"); this@AiffImaInput.position = position }
        override fun isCancelled() = cancelled || cancelledByHost() || owner.isCancelled()
    }
    override fun activate() {
        active(); check(demux == null && decoder == null); position = 0
        val codecName = when (evidence.compression) { "ima4" -> "adpcm_ima_qt"; "alaw" -> "pcm_alaw"; "ulaw" -> "pcm_mulaw"; else -> throw IOException("AIFF codec") }
        val source = FfmpegHostInput.open(host, containerFormat, codecName, registry = contexts.registry)
        try {
            val format = GeneralCodecDescriptor.parse(source.descriptor())
            val ima = evidence.compression == "ima4"
            val expectedAlign = evidence.channels * if (ima) 34 else 1
            val expectedTag = if (containerFormat == "au") { if (evidence.compression == "alaw") 27 else 1 }
                else when (evidence.compression) { "ima4" -> 0x34616d69; "alaw" -> 0x77616c61; else -> 0x77616c75 }
            val expectedCodedBits = if (containerFormat == "au") 8 else 16
            val expectedRate = evidence.sampleRate.toLong() * expectedAlign * 8 / if (ima) 64 else 1
            if (format.sampleRate != evidence.sampleRate || format.channels != evidence.channels ||
                format.timeNumerator != 1 || format.timeDenominator != evidence.sampleRate || format.duration != evidence.frames ||
                format.blockAlign != expectedAlign || format.codedBits != expectedCodedBits || format.codecTag != expectedTag || format.bitRate != expectedRate)
                throw IOException("AIFF demux geometry disagrees with source")
            val codec = NativeDecoder.create(format.decoderWire(format.codecId, 16, NativePcmNumericKind.SIGNED_MSB_INT32), contexts.registry)
            demux = source; decoder = codec
        } catch (failure: Throwable) { try { source.close() } catch (close: Throwable) { failure.addSuppressed(close) }; throw failure }
    }
    override fun reprepare() {
        requested = 0; emitted = 0; eof = false; ended = false; lastDecodedEnd = null; expectedLanding = 0
        activate()
    }
    override fun retireDecoder() {
        val oldDecoder = decoder; val oldDemux = demux; decoder = null; demux = null; decoded.clear(); pending = null
        var failure: Throwable? = null
        try { oldDecoder?.close() } catch (error: Throwable) { failure = error }
        try { oldDemux?.close() } catch (error: Throwable) { if (failure == null) failure = error else failure.addSuppressed(error) }
        failure?.let { throw it }
    }
    override fun cancel() { cancelled = true }
    override fun close() = retireDecoder()
    override fun seek(targetFrame: Long, nextEpoch: Long): NativeSeekResult {
        if (targetFrame !in 0..evidence.frames || nextEpoch < 0) throw IOException("AIFF seek range")
        retireDecoder(); active(); verifyHeaders(); active(); epoch = nextEpoch; requested = targetFrame; emitted = targetFrame; eof = false; lastDecodedEnd = null
        ended = targetFrame == evidence.frames; expectedLanding = if (evidence.compression == "ima4") targetFrame / 64 * 64 else targetFrame
        if (!ended) {
            activate(); checkNotNull(demux).seek(targetFrame)
            val first = next() ?: throw IOException("AIFF seek reached unexpected end")
            if (first.sourceFrameStart != targetFrame) throw IOException("AIFF seek landed after target")
            pending = first
        }
        active(); return NativeSeekResult(epoch, targetFrame, ended, "RECREATE_REPLAY")
    }
    override fun next(): NativeNormalizedBlock? {
        active(); if (ended) return null
        pending?.let { pending = null; return it }
        while (true) {
            active()
            while (decoded.isNotEmpty()) {
                val frame = decoded.removeFirst(); val end = Math.addExact(frame.pts, frame.frames.toLong())
                if (frame.pts < 0 || (evidence.compression == "ima4" && (frame.pts % 64 != 0L || frame.frames != 64)) || end > evidence.frames ||
                    (lastDecodedEnd == null && frame.pts != expectedLanding) ||
                    (lastDecodedEnd != null && frame.pts != lastDecodedEnd)) throw IOException("AIFF IMA4 decoded frame bounds")
                lastDecodedEnd = end
                val first = maxOf(frame.pts, requested); val limit = minOf(end, evidence.frames)
                if (limit <= first) continue
                if (first != emitted) throw IOException("AIFF decoded timeline discontinuity")
                val samples = (limit - first).toInt(); val skip = (first - frame.pts).toInt() * evidence.channels * 4
                val data = frame.pcm.duplicate().apply { position(skip); limit(skip + samples * evidence.channels * 4) }
                val bytes = ByteArray(data.remaining()).also(data::get); emitted += samples
                return NativeNormalizedBlock(epoch, first, samples, NativePcmNumericKind.SIGNED_MSB_INT32, bytes,
                    evidence.channels, NativeSpanProof.RenderedEngineSpan(first, samples))
            }
            if (eof) { if (emitted != evidence.frames) throw IOException("AIFF decoded interval incomplete"); ended = true; return null }
            val packet = checkNotNull(demux).nextPacket(); val output = checkNotNull(decoder).decode(packet)
            active(); if (packet == null) eof = true
            decoded.addAll(parseDecodedBlocks(output, evidence.channels))
        }
    }
}
