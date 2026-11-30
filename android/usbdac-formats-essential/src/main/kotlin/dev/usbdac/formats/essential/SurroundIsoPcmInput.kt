package dev.usbdac.formats.essential

import androidx.media3.common.C
import dev.usbdac.media3.NativePcmNumericKind
import dev.usbdac.player.PlaybackRetirementRegistry
import dev.usbdac.player.PlaybackRetirementRegistryConsumer
import java.io.IOException
import java.math.BigInteger
import java.nio.ByteBuffer
import java.nio.ByteOrder
import java.util.ArrayDeque

/** Indexed surround samples using their admitted container clock and the typed decoder. */
@androidx.annotation.OptIn(androidx.media3.common.util.UnstableApi::class)
internal class SurroundIsoPcmInput(private val codec: String, private val sampleEntry: String, private val nominalRate: Int?, private val config: ByteArray,
    private val packets: IsoBmffPacketReader, private val identityTimeline: Boolean,
    private val sourceTrackId: Long, private val initializationDigest: ByteArray) : DeferredNativeAudioInput, PlaybackRetirementRegistryConsumer {
    private val contexts = NativeContextScope()
    override fun bindPlaybackRetirement(registry: PlaybackRetirementRegistry) = contexts.bindPlaybackRetirement(registry)
    override val descriptor = NativeBackendDescriptor("ffmpeg-surround-mov", codec, "audio/$codec", 0, 0, 32, C.TIME_UNSET,
        NativePcmNumericKind.IEEE_FLOAT32, null, false, "decoded_pcm_unverified", "decoder_frame_order", 0, emptyList(),
        length = NativeBackendLength.RenderBounded(Long.MAX_VALUE / 8), origin = "FFMPEG_DYNAMIC", sourcePrecisionBits = null,
        engineVersion = "FFmpeg 9.1", settingsIdentity = "decoder-layout-v1:drc-disabled:movie-identity-clock",
        seekMethod = "MEDIA_TIME_REPLAY", requiresActivation = true, deferredFormat = true)
    private var decoder: NativeDecoder? = null
    private val frames = ArrayDeque<NativeTypedFrame>()
    private var timeline = ContainerPcmTimeline(packets, identityTimeline)
    private var firstPacket: IsoBmffAudioPacket? = null
    private var packetIndex = 0
    private var frameOffset = 0
    private var frameTiming: ContainerFrameTiming? = null
    private var segmentRevision = 0L
    private var segmentFrame = 0L
    private var lastBlockTiming: ContainerFrameTiming? = null
    private var lastBlockOffset = 0
    private var epoch = 0L
    private var pending: NativeDynamicPcmBlock? = null
    private var inputEnded = false
    private var ended = false
    private var replayDeadline = 0L
    private var replayBytes = 0L
    @Volatile private var cancelled = false

    private fun active() {
        if (cancelled) throw IOException("Movie decoder cancelled")
        if (replayDeadline != 0L && android.os.SystemClock.elapsedRealtime() > replayDeadline) throw IOException("Movie seek deadline")
    }
    private fun checkPacket(data: ByteArray) {
        if (codec in setOf("ac3", "eac3", "dts")) {
            if (inspectSurroundFirstPacket(codec, nominalRate, config, data, sampleEntry) != SurroundFirstPacketStatus.BOUND_HEADER)
                throw IOException("Movie access-unit profile or configuration changed")
            return
        }
        if (codec != "truehd") throw NativeBackendFailure("movie_codec_profile_unqualified", false)
        var offset = 0
        while (offset < data.size) {
            if (data.size - offset < 8) throw IOException("TrueHD access-unit header truncated")
            val size = (((data[offset].toInt() and 15) shl 8) or (data[offset + 1].toInt() and 255)) * 2
            if (size !in 8..8190 || size > data.size - offset) throw IOException("TrueHD access-unit extent")
            if (data[offset + 4] == 0xf8.toByte() && data[offset + 5] == 0x72.toByte() &&
                data[offset + 6] == 0x6f.toByte() && data[offset + 7] == 0xba.toByte() &&
                inspectSurroundFirstPacket(codec, nominalRate, config, data.copyOfRange(offset, offset + size), sampleEntry) != SurroundFirstPacketStatus.BOUND_HEADER)
                throw IOException("TrueHD major-sync configuration changed")
            offset += size
        }
    }
    override fun activate() {
        active(); check(decoder == null)
        val first = packets.read(0)
        when (inspectSurroundFirstPacket(codec, nominalRate, config, first.bytes(), sampleEntry)) {
            SurroundFirstPacketStatus.INCONSISTENT -> throw IOException("Movie codec configuration contradicts first packet")
            SurroundFirstPacketStatus.PROFILE_PENDING -> throw NativeBackendFailure("movie_codec_profile_unqualified", false)
            SurroundFirstPacketStatus.BOUND_HEADER -> Unit
        }
        firstPacket = first; packetIndex = 1
        // The admitted sample table requires exactly one stsd entry and stsc index 1.
        val extra = if (codec == "eac3") AdaptiveEac3AccessUnits.IsoIdentity(epoch, sourceTrackId, 1, initializationDigest).configuration(config) else byteArrayOf()
        val wire = ByteBuffer.allocate(88 + extra.size).order(ByteOrder.LITTLE_ENDIAN).put("UFG3".toByteArray())
            .putInt(NativeDecoder.codecId(codec)).putInt(0).putInt(0).putInt(0).putInt(1).putInt(packets.timescale.toInt())
            .putLong(-1).putInt(extra.size).putInt(0).putInt(0).putInt(0).putInt(-99).putInt(0).putInt(0).putInt(0)
            .putLong(0).putInt(0).putInt(1).putInt(if (codec == "eac3") 1 else 0).put(extra).array()
        decoder = NativeDecoder.create(wire, contexts.registry)
    }
    override fun next(): NativeNormalizedBlock? = throw IOException("Movie PCM requires confirmed format control")
    override fun activationEvidence(): String = "Identity movie timing with source-owned packet PTS and no unhandled trim"
    override fun nextDynamic(): NativeDynamicPcmBlock? {
        active(); if (ended) return null
        pending?.let { pending = null; return it }
        while (true) {
            val frame = frames.peekFirst()
            if (frame != null) {
                if (frameOffset == 0) frameTiming = timeline.accept(frame)
                if (frame.layout.descriptorRevision != segmentRevision) { segmentRevision = frame.layout.descriptorRevision; segmentFrame = 0 }
                val timing = checkNotNull(frameTiming); val channels = frame.layout.orderedChannels.size
                val count = minOf(frame.frameCount - frameOffset, 65536 / (channels * 4))
                if (count <= 0) throw IOException("Movie PCM frame geometry")
                val offset = frameOffset; val first = segmentFrame
                val bytes = frame.bytes.copyOfRange(offset * channels * 4, (offset + count) * channels * 4)
                frameOffset += count; segmentFrame = Math.addExact(segmentFrame, count.toLong())
                lastBlockTiming = timing; lastBlockOffset = offset
                if (frameOffset == frame.frameCount) { frames.removeFirst(); frameOffset = 0; frameTiming = null }
                val actual = NativeBackendDescriptor("ffmpeg-surround-mov", codec, "audio/$codec", frame.sampleRate, channels,
                    frame.sourceValidBits ?: 32, C.TIME_UNSET, frame.numericKind, null, false, "decoded_pcm_unverified",
                    "decoder_frame_order", 0, emptyList(), length = NativeBackendLength.RenderBounded(Long.MAX_VALUE / 8),
                    origin = "FFMPEG_DYNAMIC", sourcePrecisionBits = frame.sourceValidBits,
                    engineVersion = if (codec == "eac3") NativeDecoder.presentationIdentity() else "FFmpeg 9.1",
                    settingsIdentity = if (codec == "eac3") "eac3:iso-dec3:no-downmix:drc0:heavy0:target0" else "decoder-layout-v1:drc-disabled:movie-identity-clock", seekMethod = "MEDIA_TIME_REPLAY",
                    requiresActivation = true, pcmLayout = frame.layout)
                val block = NativeNormalizedBlock(epoch, first, count, frame.numericKind, bytes, channels,
                    NativeSpanProof.RenderedEngineSpan(first, count), frame.layout.descriptorRevision)
                return NativeDynamicPcmBlock(actual, block, timing.atOffset(offset), timing.atOffset(offset + count))
            }
            if (inputEnded) {
                if (!timeline.finished()) throw IOException("Movie decoded endpoint does not match packet timeline")
                ended = true; return null
            }
            val inputIndex = if (firstPacket != null) 0 else packetIndex
            val packet = firstPacket?.also { firstPacket = null } ?: if (packetIndex < packets.packetCount) packets.read(packetIndex++) else null
            if (packet != null && replayDeadline != 0L) {
                replayBytes = Math.addExact(replayBytes, packet.location.size.toLong())
                if (replayBytes > 32L * 1024 * 1024) throw IOException("Movie seek byte budget")
            }
            val decoded = if (codec == "eac3") {
                if (packet == null) checkNotNull(decoder).decodePresentation(null, null) else {
                    val payload = packet.bytes()
                    val frequencyCode = if (config.size >= 3) (config[2].toInt() and 255) ushr 6 else 3
                    if (frequencyCode !in 0..2) throw IOException("Movie E-AC-3 configuration")
                    val rate = intArrayOf(48000, 44100, 32000)[frequencyCode]
                    if (nominalRate != null && nominalRate != rate) throw IOException("Movie E-AC-3 rate changed")
                    val location = packet.location
                    val parsed = AdaptiveEac3AccessUnits.parseIso(payload, rate, packets.timescale, location.duration, config, false)
                    val quotient = BigInteger.valueOf(location.pts).multiply(BigInteger.valueOf(rate.toLong()))
                        .divideAndRemainder(BigInteger.valueOf(packets.timescale))
                    if (quotient[1] != BigInteger.ZERO) throw IOException("Movie E-AC-3 timestamp is not on sample clock")
                    var frame = try { quotient[0].longValueExact() } catch (_: ArithmeticException) { throw IOException("Movie E-AC-3 timestamp overflow") }
                    val pts = parsed.slices.map { slice -> frame.also { frame = Math.addExact(frame, slice.frames.first().blocks.toLong() * 256) } }
                    checkNotNull(decoder).decodePresentation(payload, AdaptiveEac3AccessUnits.nativePlan(parsed, AdaptiveEac3AccessUnits.IsoIdentity(epoch, sourceTrackId, 1, initializationDigest), 1, rate, pts))
                }
            } else {
                val wire = packet?.let {
                    val location = it.location
                    val payload = it.bytes(); checkPacket(payload)
                    NativePacketWithSideData.create(location.pts, location.dts, location.duration, 0, payload).decoderPacket(false)
                }
                checkNotNull(decoder).decode(wire)
            }
            active()
            if (packet == null) inputEnded = true else timeline.submitted(inputIndex)
            frames.addAll(parseNativeTypedFrames(decoded))
        }
    }
    override fun seek(targetFrame: Long, nextEpoch: Long): NativeSeekResult = throw IOException("Movie PCM uses media-time seeking")
    override fun seekDynamic(positionUs: Long, nextEpoch: Long): NativeDynamicSeekResult {
        if (positionUs < 0 || nextEpoch < 0) throw IOException("Movie seek range")
        if (!packets.seekable) {
            if (positionUs == 0L && timeline.positionUs() == 0L) { epoch = nextEpoch; return NativeDynamicSeekResult(epoch, 0, false, "MEDIA_TIME_REPLAY") }
            throw NativeBackendFailure("seek_unavailable_source_access", false)
        }
        retireDecoder(); packets.verifyForSeek(); epoch = nextEpoch; resetTimeline()
        replayDeadline = android.os.SystemClock.elapsedRealtime() + 2000; replayBytes = 0
        try {
            activate()
            var precedingRate: Int? = null
            while (true) {
                val block = nextDynamic() ?: return NativeDynamicSeekResult(epoch, timeline.positionUs(), true, "MEDIA_TIME_REPLAY")
                val timing = checkNotNull(lastBlockTiming); val offset = lastBlockOffset; val rate = block.descriptor.sampleRate
                val numerator = timing.numerator.multiply(BigInteger.valueOf(rate.toLong()))
                    .add(BigInteger.valueOf(offset.toLong()).multiply(timing.denominator))
                val denominator = timing.denominator.multiply(BigInteger.valueOf(rate.toLong()))
                val target = BigInteger.valueOf(positionUs)
                val micros = BigInteger.valueOf(1000000)
                val delta = target.multiply(denominator).subtract(numerator.multiply(micros)).max(BigInteger.ZERO)
                val divisor = denominator.multiply(micros)
                val skipped = delta.multiply(BigInteger.valueOf(rate.toLong())).add(divisor).subtract(BigInteger.ONE).divide(divisor)
                if (skipped >= BigInteger.valueOf(block.block.frameCount.toLong())) { precedingRate = rate; continue }
                val skip = skipped.intValueExact()
                val byteOffset = skip * block.descriptor.channels * 4
                val view = block.block.bytes().apply { position(byteOffset) }; val bytes = ByteArray(view.remaining()).also(view::get)
                val first = block.block.sourceFrameStart + skip; val count = block.block.frameCount - skip
                val startUs = timing.atOffset(offset + skip)
                pending = NativeDynamicPcmBlock(block.descriptor, NativeNormalizedBlock(epoch, first, count, block.block.numericKind,
                    bytes, block.block.channels, NativeSpanProof.RenderedEngineSpan(first, count), block.block.layoutRevision), startUs, block.endTimeUs)
                return NativeDynamicSeekResult(epoch, startUs, false, "MEDIA_TIME_REPLAY", minOf(rate, precedingRate ?: rate))
            }
        } finally { replayDeadline = 0 }
    }
    private fun resetTimeline() {
        timeline = ContainerPcmTimeline(packets, identityTimeline); frames.clear(); firstPacket = null; packetIndex = 0; frameOffset = 0; frameTiming = null
        segmentRevision = 0; segmentFrame = 0; lastBlockTiming = null; pending = null; inputEnded = false; ended = false
    }
    override fun retireDecoder() { val current = decoder; decoder = null; frames.clear(); pending = null; current?.close() }
    override fun reprepare() { if (!packets.seekable) throw IOException("One-pass movie cannot rewind"); packets.verifyForSeek(); resetTimeline(); activate() }
    override fun cancel() { cancelled = true }
    override fun close() = retireDecoder()
}
