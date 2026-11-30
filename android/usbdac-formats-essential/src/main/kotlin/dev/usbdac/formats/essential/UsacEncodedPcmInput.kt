package dev.usbdac.formats.essential

import androidx.media3.common.C
import androidx.media3.common.Format
import androidx.media3.common.util.UnstableApi
import androidx.media3.exoplayer.source.SampleStream
import dev.usbdac.CaptureChannel
import dev.usbdac.CaptureChannelPosition
import dev.usbdac.media3.NativePcmNumericKind
import dev.usbdac.media3.PcmLayoutDescriptor
import dev.usbdac.media3.PcmLayoutEvidence
import dev.usbdac.player.EncodedPcmOwnedStream
import dev.usbdac.player.EncodedSourceReceipt
import dev.usbdac.player.UsacEncodedAccessUnitProof
import dev.usbdac.player.UsacEncodedStreamAuthority
import dev.usbdac.player.UsacTrimClock
import dev.usbdac.player.UsacProcessingRequirement
import dev.usbdac.player.PlaybackRetirementRegistry
import java.io.Closeable
import java.io.IOException
import java.math.BigInteger
import java.security.MessageDigest

/**
 * Single-source adapter for samples already consumed from the selected stream.
 * The renderer owns readData/PEEK, waiting and EOS; this class never opens a URI.
 * Only the proven identity-clock, untrimmed, non-preroll subset is admitted.
 */
@UnstableApi
internal class UsacEncodedPcmInput private constructor(
    private val stream: SampleStream,
    private val authority: UsacEncodedStreamAuthority,
    private val receipt: EncodedSourceReceipt,
    private val generation: Long,
    private val representation: String,
    private val config: ByteArray,
    private val configurationIdentity: String,
    private val processing: UsacProcessingRequirement,
    private val epoch: Long,
    private val rendererOffsetUs: Long,
    private val retirement: PlaybackRetirementRegistry?,
) : Closeable {
    private var session: UsacNativeSession? = null
    private var pump: UsacDecoderPump? = null
    private var ordinal = 0L
    private var expectedDts: Long? = null
    private var clockScale = 0
    private var segmentRate = 0
    private var segmentChannels = 0
    private var decodedRate = 0
    private var decodedChannels = 0
    private var revision = 0L
    private var frameCursor = 0L
    private var hasPresentation = false
    private var terminalUnitSeen = false
    private var presentationOffsetFrames: Long? = null
    @Volatile private var ended = false
    @Volatile private var failed = false
    private var identity: String? = null
    private var effectiveProcessingIdentity: String? = null
    private val digest = MessageDigest.getInstance("SHA-256")
    private val profile = UsacMetadataFreeProfile.inspect(config) ?: throw IOException("Unsupported USAC presentation profile")
    private val prerollTracker = UsacMetadataFreeProfile.PrerollTracker()

    private fun current() {
        if (failed || ended || authority.receipt !== receipt || !receipt.clear || !receipt.isCurrent() ||
            receipt.generation != generation || receipt.representationIdentity != representation ||
            !authority.ownsStream(stream) || (stream as? EncodedPcmOwnedStream)?.encodedAuthority !== authority ||
            authority.configurationIdentity != configurationIdentity ||
            authority.processingRequirement() != processing ||
            !authority.isWorkerEpochCurrent(generation, representation, configurationIdentity))
            throw IOException("USAC source authority changed")
    }
    private fun currentWorker() {
        if (failed || ended || !authority.isWorkerEpochCurrent(generation, representation, configurationIdentity))
            throw IOException("USAC source worker epoch changed")
    }
    fun checkBeforePublish() = current()
    fun invalidate() { failed = true }
    fun activate() {
        currentWorker(); if (pump != null) throw IOException("USAC adapter already active")
        val native = UsacNativeSession.open(retirement, profile.processing())
        try {
            val created = UsacDecoderPump(native)
            val result = created.submit(config)
            if (!result.initialized || result.needsInput || result.finished || result.frameCount != 0)
                throw IOException("USAC ASC did not initialize independently")
            identity = "libxaac-2fbadd57+" + native.buildIdentity()
            session = native; pump = created
        } catch (failure: Throwable) {
            try { native.close() } catch (close: Throwable) { failure.addSuppressed(close) }
            failed = true; throw failure
        }
    }
    /** Capture immediately after a genuine non-PEEK read on the source thread. */
    fun captureConsumedProof(): UsacEncodedAccessUnitProof {
        current()
        val proof = authority.consumedUsacAccessUnit(stream) ?: throw IOException("USAC sample ledger unavailable")
        current()
        return proof.copy(sampleSha256 = proof.sampleSha256.copyOf())
    }
    /** Supply one owned sample and its captured source proof to the decoder worker. */
    fun consume(data: ByteArray, rendererTimeUs: Long, encrypted: Boolean, decodeOnly: Boolean,
                p: UsacEncodedAccessUnitProof): List<NativeDynamicPcmBlock> {
        try {
            currentWorker()
            if (encrypted || data.isEmpty() || data.size > 1024 * 1024 || terminalUnitSeen) throw IOException("Unsupported USAC sample protection or ordering")
            val owned = data.copyOf()
            val prerollProof = UsacMetadataFreeProfile.accessUnitPreroll(profile, owned)
                ?: throw IOException("Unsupported USAC AudioPreRoll configuration")
            val prerollCount = prerollTracker.expected(prerollProof)
            currentWorker()
            if (p.ordinal != ordinal || p.sourceGeneration != generation ||
                p.representationIdentity != representation || !p.complete || p.configurationRevision != 0L ||
                p.timeScale <= 0 || p.duration <= 0 || p.pts != p.dts || (decodeOnly && !p.decoderPreroll) ||
                p.trimStartFrames < 0 || p.trimEndFrames < 0 ||
                ((p.trimStartFrames != 0L || p.trimEndFrames != 0L) && p.trimClock != UsacTrimClock.SOURCE_INTERVAL) ||
                (p.presentationOffsetFrames != 0L && p.trimClock != UsacTrimClock.SOURCE_INTERVAL) ||
                (p.decoderPreroll && (p.trimStartFrames != 0L || p.trimEndFrames != 0L || p.terminalAfterUnit)) ||
                (p.trimStartFrames != 0L && hasPresentation) || (p.trimEndFrames != 0L && !p.terminalAfterUnit) ||
                p.sampleSha256.size != 32 ||
                !MessageDigest.isEqual(p.sampleSha256, digest.digest(owned)) ||
                (ordinal == 0L && !p.restartPoint)) throw IOException("USAC sample proof does not match selected stream")
            val end = Math.addExact(p.dts, p.duration)
            if (presentationOffsetFrames != null && presentationOffsetFrames != p.presentationOffsetFrames)
                throw IOException("USAC presentation origin changed")
            presentationOffsetFrames = p.presentationOffsetFrames
            if (expectedDts != null && (clockScale != p.timeScale || expectedDts != p.dts)) throw IOException("USAC sample clock discontinuity")
            fun scaled(value: Long, multiplier: Long): Long {
                val divisor = BigInteger.valueOf(p.timeScale.toLong())
                val parts = BigInteger.valueOf(value).multiply(BigInteger.valueOf(multiplier)).divideAndRemainder(divisor)
                return (if (parts[1].signum() < 0) parts[0].subtract(BigInteger.ONE) else parts[0]).longValueExact()
            }
            val startUs = Math.addExact(scaled(p.pts, 1_000_000), rendererOffsetUs)
            val endUs = Math.addExact(scaled(end, 1_000_000), rendererOffsetUs)
            if (startUs != rendererTimeUs || endUs <= startUs) throw IOException("USAC renderer timestamp disagrees with source")
            val result = (pump ?: throw IOException("USAC adapter not active")).submit(owned)
            currentWorker()
            if (!result.initialized || result.needsInput || result.finished || result.frameCount != profile.outputFrames || result.sampleRate != profile.sampleRateHz ||
                result.prerollSlices != prerollCount || (result.drc != null) != (processing == UsacProcessingRequirement.REQUIRED_UNIDRC))
                throw IOException("USAC output is not attributable to one presentation AU")
            val actualProcessing = result.drc?.identity() ?: "usac-s24-no-downmix-no-conceal-no-limiter:drc-disabled"
            if (actualProcessing.length > 128 || (effectiveProcessingIdentity != null && effectiveProcessingIdentity != actualProcessing))
                throw IOException("USAC effective processing changed within the epoch")
            effectiveProcessingIdentity = actualProcessing
            prerollTracker.commit(prerollProof)
            val startFrame = scaled(p.pts, result.sampleRate.toLong())
            val endFrame = scaled(end, result.sampleRate.toLong())
            val divisor = BigInteger.valueOf(p.timeScale.toLong())
            if (BigInteger.valueOf(p.pts).multiply(BigInteger.valueOf(result.sampleRate.toLong())).remainder(divisor).signum() != 0 ||
                BigInteger.valueOf(end).multiply(BigInteger.valueOf(result.sampleRate.toLong())).remainder(divisor).signum() != 0)
                throw IOException("USAC source timestamps are not aligned to decoded frames")
            if (Math.subtractExact(endFrame, startFrame) != result.frameCount.toLong()) throw IOException("USAC AU duration disagrees with decoded frames")
            if (p.trimStartFrames > result.frameCount.toLong() || p.trimEndFrames > result.frameCount.toLong() - p.trimStartFrames)
                throw IOException("USAC trim exceeds decoded access unit")
            if (decodedRate != 0 && (decodedRate != result.sampleRate || decodedChannels != result.channels))
                throw IOException("USAC decoder geometry changed across preroll or presentation")
            decodedRate = result.sampleRate; decodedChannels = result.channels
            expectedDts = end; clockScale = p.timeScale; ordinal = Math.addExact(ordinal, 1)
            if (p.decoderPreroll) return emptyList()
            terminalUnitSeen = p.terminalAfterUnit
            if (segmentRate != 0 && (segmentRate != result.sampleRate || segmentChannels != result.channels))
                throw IOException("USAC output geometry changed within the selected epoch")
            if (segmentRate == 0) {
                revision = Math.addExact(revision, 1); segmentRate = result.sampleRate; segmentChannels = result.channels; frameCursor = 0
            }
            val roles = if (result.channels == 1) listOf(CaptureChannelPosition.FRONT_CENTER)
                else listOf(CaptureChannelPosition.FRONT_LEFT, CaptureChannelPosition.FRONT_RIGHT)
            val layout = PcmLayoutDescriptor(roles.mapIndexed { i, role -> CaptureChannel(i, role) }, PcmLayoutEvidence.DECODER_CHANNEL_LAYOUT, revision)
            val descriptor = NativeBackendDescriptor("libxaac-usac", "USAC", "audio/mp4a-latm", result.sampleRate, result.channels, 24,
                C.TIME_UNSET, NativePcmNumericKind.SIGNED_MSB_INT32, null, false, if (result.drc == null) "decoded_pcm" else "decoded_pcm_drc_processed", "decoder_channel_order", 0, emptyList(),
                length = NativeBackendLength.RenderBounded(Long.MAX_VALUE / 8), origin = "USAC", sourcePrecisionBits = null,
                engineVersion = identity ?: throw IOException("USAC build identity unavailable"),
                settingsIdentity = actualProcessing, seekMethod = "SOURCE_RESTART",
                requiresActivation = true, pcmLayout = layout)
            val resultBlocks = ArrayList<NativeDynamicPcmBlock>()
            val frameBytes = result.channels * 4
            fun frameTimeUs(frame: Int): Long {
                val numerator = BigInteger.valueOf(p.pts).multiply(BigInteger.valueOf(result.sampleRate.toLong()))
                    .add(BigInteger.valueOf(frame.toLong()).multiply(BigInteger.valueOf(p.timeScale.toLong())))
                    .add(BigInteger.valueOf(p.presentationOffsetFrames).multiply(BigInteger.valueOf(p.timeScale.toLong())))
                    .multiply(BigInteger.valueOf(1_000_000))
                val divisor = BigInteger.valueOf(p.timeScale.toLong()).multiply(BigInteger.valueOf(result.sampleRate.toLong()))
                val parts = numerator.divideAndRemainder(divisor)
                val value = if (parts[1].signum() < 0) parts[0].subtract(BigInteger.ONE) else parts[0]
                return Math.addExact(value.longValueExact(), rendererOffsetUs)
            }
            var index = p.trimStartFrames.toInt()
            val presentationEnd = result.frameCount - p.trimEndFrames.toInt()
            if (index >= presentationEnd) throw IOException("USAC trimmed access unit has no presentation")
            if (frameTimeUs(index) < 0) throw IOException("USAC retained presentation starts before zero")
            while (index < presentationEnd) {
                val count = minOf(presentationEnd - index, 65536 / frameBytes)
                val blockStart = frameCursor; frameCursor = Math.addExact(frameCursor, count.toLong())
                val bytes = result.pcm.copyOfRange(index * frameBytes, (index + count) * frameBytes)
                val pcm = NativeNormalizedBlock(epoch, blockStart, count, NativePcmNumericKind.SIGNED_MSB_INT32, bytes,
                    result.channels, NativeSpanProof.RenderedEngineSpan(blockStart, count), revision)
                val blockUs = frameTimeUs(index)
                val blockEndUs = frameTimeUs(index + count)
                resultBlocks.add(NativeDynamicPcmBlock(descriptor, pcm, blockUs, blockEndUs)); index += count
            }
            hasPresentation = true
            return resultBlocks
        } catch (failure: Throwable) { failed = true; throw failure }
    }
    fun finish() { currentWorker(); (pump ?: throw IOException("USAC adapter not active")).finish(); ended = true }
    override fun close() { try { pump?.close() ?: session?.close() } finally { pump = null; session = null; ended = true } }

    companion object {
        fun admit(format: Format, stream: SampleStream, authority: UsacEncodedStreamAuthority,
                  epoch: Long, rendererOffsetUs: Long, retirement: PlaybackRetirementRegistry?): UsacEncodedPcmInput? {
            val receipt = authority.receipt
            if (epoch < 0 || !receipt.clear || !receipt.isCurrent() || receipt.generation < 0 ||
                receipt.representationIdentity.isBlank() || !authority.ownsStream(stream) ||
                (stream as? EncodedPcmOwnedStream)?.encodedAuthority !== authority ||
                !authority.ownsInitialPosition(stream) || !authority.hasRequiredPreroll(format) ||
                !authority.guaranteesBoundedConsumption(1024 * 1024) ||
                format.drmInitData != null || format.cryptoType != C.CRYPTO_TYPE_NONE ||
                format.sampleMimeType != "audio/mp4a-latm") return null
            val configIdentity = authority.configurationIdentity
            if (configIdentity.isBlank() || configIdentity.length > 256) return null
            val config = authority.immutableAudioSpecificConfig().copyOf()
            val profile = UsacMetadataFreeProfile.inspect(config) ?: return null
            val processing = authority.processingRequirement()
            if (processing == UsacProcessingRequirement.UNSUPPORTED ||
                (processing == UsacProcessingRequirement.REQUIRED_UNIDRC) != profile.requiresDrc ||
                (processing == UsacProcessingRequirement.METADATA_FREE && !authority.supportsUnprocessedPresentation())) return null
            if (config.size !in 2..1048576 || config[0].toInt() and 0xf8 != 0xf8 ||
                (((config[0].toInt() and 7) shl 3) or ((config[1].toInt() and 255) ushr 5)) != 10 ||
                format.initializationData.size != 1 || !format.initializationData[0].contentEquals(config)) return null
            if (!receipt.isCurrent() || authority.configurationIdentity != configIdentity) return null
            if (authority.receipt !== receipt) return null
            return UsacEncodedPcmInput(stream, authority, receipt, receipt.generation, receipt.representationIdentity, config, configIdentity, processing, epoch, rendererOffsetUs, retirement)
        }
    }
}
