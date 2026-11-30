package dev.usbdac.formats.essential

import androidx.media3.common.C
import dev.usbdac.player.EncodedSourceStreamAuthority
import dev.usbdac.player.PlaybackRetirementRegistry
import java.io.IOException
import java.nio.ByteBuffer
import java.nio.ByteOrder
import java.util.ArrayDeque

/** One typed FFmpeg session for source-proven complete AC-3 access units. */
@androidx.annotation.OptIn(androidx.media3.common.util.UnstableApi::class)
internal class AdaptiveAc3Decoder(private val authority: EncodedSourceStreamAuthority,
    private val source: androidx.media3.exoplayer.source.SampleStream,
    rate: Int?, channels: Int?, private val retirement: PlaybackRetirementRegistry?, private val eac3: Boolean = false,
    private val sourceMime: String = if (eac3) "audio/eac3" else "audio/ac3") : java.io.Closeable {
    private val receipt = authority.receipt
    private val parser = AdaptiveAc3AccessUnits(rate, channels)
    private data class Pending(val bytes: ByteArray, val rate: Int, val channels: Int, val timeUs: Long,
        val firstFrame: Long, val originUs: Long, val frameCount: Int, val roles: List<dev.usbdac.CaptureChannelPosition>?, val decodeOnly: Boolean = false,
        val origin: dev.usbdac.player.Eac3OwnedOrigin? = null)
    private val pending = ArrayDeque<Pending>()
    private var eac3OriginUs: Long? = null
    private var eac3Frames = 0L
    private var eac3Rate: Int? = null
    private var eac3Joc: Boolean? = null
    private var eac3Configuration: ByteArray? = null
    private var eac3Identity: AdaptiveEac3AccessUnits.IsoIdentity? = null
    private var decoder: NativeDecoder? = null
    private var framePosition = 0L
    private var revision = 0L
    private var closed = false
    @Volatile private var invalidated = false
    fun invalidate() { invalidated = true }
    private fun current() = !invalidated && !closed && receipt.clear && receipt.isCurrent()
    private fun current(origin: dev.usbdac.player.Eac3OwnedOrigin?) =
        if (origin == null) current() else !invalidated && !closed && origin.isActive()
    fun activate() {
        if (!current()) throw IOException("Adaptive source authority expired")
        if (!eac3) createDecoder(byteArrayOf())
    }
    private fun createDecoder(extra: ByteArray, origin: dev.usbdac.player.Eac3OwnedOrigin? = null) {
        val wire = ByteBuffer.allocate(88 + extra.size).order(ByteOrder.LITTLE_ENDIAN).put("UFG3".toByteArray())
            .putInt(NativeDecoder.codecId(if (eac3) "eac3" else "ac3")).putInt(0).putInt(0).putInt(0).putInt(1).putInt(1_000_000)
            .putLong(-1).putInt(extra.size).putInt(0).putInt(0).putInt(0).putInt(-99).putInt(0).putInt(0).putInt(0)
            .putLong(0).putInt(0).putInt(1).putInt(if (eac3) 1 else 0).put(extra).array()
        val created = NativeDecoder.create(wire, retirement)
        if (!current(origin)) {
            created.close()
            throw IOException("Adaptive source authority expired during decoder creation")
        }
        decoder = created
    }
    fun decode(bytes: ByteArray, timeUs: Long, supplemental: Boolean, decodeOnly: Boolean, epoch: Long, proof: dev.usbdac.player.Eac3EncodedAccessUnitProof? = null,
        origin: dev.usbdac.player.Eac3OwnedOrigin? = null): List<NativeDynamicPcmBlock> {
        if (!current(origin) || (decodeOnly && !eac3)) throw IOException("Adaptive AC-3 source or preroll unavailable")
        if (pending.size >= 32) throw IOException("AC-3 pending access-unit limit")
        val rate: Int
        var presentationPlan: ByteArray? = null
        if (eac3) {
            val verified = proof ?: throw IOException("eac3_source_proof_unavailable")
            if (origin?.isActive() != true || (sourceMime == "audio/eac3-joc" && !verified.joc) || supplemental || verified.sampleTimeUs != timeUs || verified.sourceGeneration != receipt.generation ||
                verified.representationIdentity != receipt.representationIdentity) throw IOException("eac3_source_proof_unavailable")
            val parsed = AdaptiveEac3AccessUnits.parse(bytes, verified)
            if (pending.size + parsed.sliceFrames.size > 32) throw IOException("eac3_pending_limit")
            rate = parsed.rate
            val configuration = verified.dec3()
            val identity = AdaptiveEac3AccessUnits.IsoIdentity(verified.sourceGeneration, verified.trackId,
                verified.sampleDescriptionIndex, verified.initializationDigest())
            if (eac3Rate != null && eac3Rate != rate || eac3Joc != null && eac3Joc != verified.joc || eac3Configuration?.contentEquals(configuration) == false ||
                eac3Identity?.let { it.sourceGeneration != identity.sourceGeneration || it.trackId != identity.trackId ||
                    it.descriptionIndex != identity.descriptionIndex || !it.initializationDigest.contentEquals(identity.initializationDigest) } == true)
                throw IOException("eac3_configuration_changed")
            eac3Rate = rate; eac3Joc = verified.joc
            if (eac3Configuration == null) {
                if (!current(origin)) throw IOException("Adaptive source authority expired before decoder creation")
                createDecoder(identity.configuration(configuration), origin)
                eac3Configuration = configuration.copyOf(); eac3Identity = identity
            }
            val clockOriginUs = eac3OriginUs ?: timeUs.also { eac3OriginUs = it }
            fun clock(frame: Long): Long = java.math.BigInteger.valueOf(clockOriginUs).add(java.math.BigInteger.valueOf(frame)
                .multiply(java.math.BigInteger.valueOf(1_000_000)).divide(java.math.BigInteger.valueOf(rate.toLong()))).longValueExact()
            if (timeUs != clock(eac3Frames)) throw IOException("eac3_source_clock_discontinuity")
            val slicePts = ArrayList<Long>(parsed.slices.size)
            for (slice in parsed.slices) {
                val count = slice.frames.first().blocks * 256
                val start = clock(eac3Frames)
                slicePts.add(start)
                pending.add(Pending(bytes, rate, slice.lanes.size, start, eac3Frames, clockOriginUs, count, slice.lanes.map { it.role }, decodeOnly, origin))
                eac3Frames = Math.addExact(eac3Frames, count.toLong())
            }
            presentationPlan = AdaptiveEac3AccessUnits.nativePlan(parsed, identity, 1, 1_000_000, slicePts)
        } else {
            val parsed = parser.accept(bytes, timeUs, supplemental)
            rate = parsed.rate
            pending.add(Pending(parsed.bytes, rate, parsed.channels, parsed.timeUs, parsed.firstFrame, parsed.originUs, 1536, null))
        }
        if (!current(origin)) throw IOException("Adaptive source authority expired before decode")
        val active = checkNotNull(decoder)
        val output = if (eac3) active.decodePresentation(bytes, checkNotNull(presentationPlan)) else {
            val packet = NativePacketWithSideData.create(timeUs, timeUs, 1536L * 1_000_000 / rate, 1, bytes).decoderPacket(false)
            active.decode(packet)
        }
        return frames(output, epoch, origin)
    }
    fun finish(epoch: Long): List<NativeDynamicPcmBlock> {
        if (!current()) throw IOException("Adaptive source authority expired")
        val active = decoder ?: return if (pending.isEmpty()) emptyList() else
            throw IOException("Adaptive AC-3 decoder has pending input without a decoder")
        val blocks = frames(if (eac3) active.decodePresentation(null, null) else active.decode(null), epoch)
        if (pending.isNotEmpty()) throw IOException("Adaptive AC-3 decoder did not settle its inputs")
        return blocks
    }
    private fun frames(wire: ByteArray, epoch: Long, origin: dev.usbdac.player.Eac3OwnedOrigin? = null): List<NativeDynamicPcmBlock> {
        if (!current(origin)) throw IOException("Adaptive source authority expired")
        val result = ArrayList<NativeDynamicPcmBlock>()
        try {
        for (frame in parseNativeTypedFrames(wire)) {
            val source = pending.pollFirst() ?: throw IOException("Unexpected AC-3 decoded output")
            if (frame.discard || frame.startSkip != null || frame.endDiscard != null || frame.frameCount != source.frameCount ||
                frame.sampleRate != source.rate || frame.layout.orderedChannels.size != source.channels ||
                (source.roles != null && frame.layout.orderedChannels.map { it.position } != source.roles) ||
                frame.timeNumerator != 1 || frame.timeDenominator != 1_000_000 || frame.pts != source.timeUs)
                throw IOException("AC-3 decoded timing or geometry changed")
            if (source.decodeOnly) continue
            if (revision != frame.layout.descriptorRevision) { revision = frame.layout.descriptorRevision; framePosition = 0 }
            var offset = 0
            while (offset < frame.frameCount) {
                val channels = frame.layout.orderedChannels.size
                val count = minOf(frame.frameCount - offset, 65536 / (channels * 4))
                if (count <= 0) throw IOException("AC-3 PCM block geometry")
                fun time(at: Int): Long = try {
                    val frame = java.math.BigInteger.valueOf(source.firstFrame).add(java.math.BigInteger.valueOf(at.toLong()))
                    java.math.BigInteger.valueOf(source.originUs).add(frame.multiply(java.math.BigInteger.valueOf(1_000_000)).divide(java.math.BigInteger.valueOf(source.rate.toLong()))).longValueExact()
                } catch (_: ArithmeticException) { throw IOException("AC-3 clock overflow") }
                val start = time(offset); val end = time(offset + count)
                val actual = NativeBackendDescriptor(if (eac3) "ffmpeg-adaptive-eac3" else "ffmpeg-adaptive-ac3", if (eac3) "E-AC-3 decoded channel presentation" else "AC-3", sourceMime, frame.sampleRate, channels,
                    frame.sourceValidBits ?: 32, C.TIME_UNSET, frame.numericKind, null, false, "decoded_pcm_unverified", "decoder_frame_order", 0, emptyList(),
                    length = NativeBackendLength.RenderBounded(Long.MAX_VALUE / 8), origin = "FFMPEG_DYNAMIC", sourcePrecisionBits = frame.sourceValidBits,
                    engineVersion = if (eac3) NativeDecoder.presentationIdentity() else "FFmpeg 9.1", settingsIdentity = if (eac3) "eac3:iso-dec3:no-downmix:drc0:heavy0:target0:joc=${eac3Joc == true}" else "adaptive-ac3:drc-disabled", seekMethod = "SOURCE_RESTART", requiresActivation = true, pcmLayout = frame.layout)
                val block = NativeNormalizedBlock(epoch, framePosition, count, frame.numericKind,
                    frame.bytes.copyOfRange(offset * channels * 4, (offset + count) * channels * 4), channels,
                    NativeSpanProof.RenderedEngineSpan(framePosition, count), frame.layout.descriptorRevision)
                result.add(NativeDynamicPcmBlock(actual, block, start, end,
                    source.origin?.obligation(framePosition, count.toLong(), epoch)))
                framePosition = Math.addExact(framePosition, count.toLong()); offset += count
            }
        }
        return result
        } catch (failure: Throwable) {
            result.forEach { it.originObligation?.cancelUntransferred() }
            throw failure
        }
    }
    override fun close() { closed = true; decoder?.close(); decoder = null; pending.clear() }
}
