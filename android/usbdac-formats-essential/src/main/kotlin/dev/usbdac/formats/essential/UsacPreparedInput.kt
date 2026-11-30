package dev.usbdac.formats.essential

import androidx.media3.common.C
import dev.usbdac.CaptureChannel
import dev.usbdac.CaptureChannelPosition
import dev.usbdac.media3.NativePcmNumericKind
import dev.usbdac.media3.PcmLayoutDescriptor
import dev.usbdac.media3.PcmLayoutEvidence
import dev.usbdac.player.PlaybackRetirementRegistry
import dev.usbdac.player.PlaybackRetirementRegistryConsumer
import java.io.IOException
import java.math.BigInteger
import java.util.ArrayDeque

/** One admitted ISO sample owner and one libxaac session, with presentation trim. */
@androidx.annotation.OptIn(androidx.media3.common.util.UnstableApi::class)
internal class UsacPreparedInput(private val input: UsacAccessUnitSource) : DeferredNativeAudioInput, PlaybackRetirementRegistryConsumer {
    private val contexts = NativeContextScope()
    override fun bindPlaybackRetirement(registry: PlaybackRetirementRegistry) = contexts.bindPlaybackRetirement(registry)
    override val descriptor = NativeBackendDescriptor("libxaac-usac", "USAC", "audio/mp4a-latm", 0, 0, 24,
        C.TIME_UNSET, NativePcmNumericKind.SIGNED_MSB_INT32, null, false, "decoded_pcm",
        "decoder_channel_order", 0, emptyList(), length = NativeBackendLength.RenderBounded(Long.MAX_VALUE / 8),
        origin = "USAC", sourcePrecisionBits = null, engineVersion = "libxaac-2fbadd57",
        settingsIdentity = UsacMetadataFreeProfile.inspect(input.audioSpecificConfig)?.requestedIdentity ?: "usac-unsupported-profile", seekMethod = "MEDIA_TIME_REPLAY",
        requiresActivation = true, deferredFormat = true)

    private data class UnitState(val unit: UsacAccessUnit, var frames: Long = -1, var used: Long = 0, var rate: Int = 0)
    private data class QueuedBlock(val block: NativeDynamicPcmBlock,
        val startNumerator: BigInteger, val startDenominator: BigInteger,
        val endNumerator: BigInteger, val endDenominator: BigInteger)
    private val ready = ArrayDeque<QueuedBlock>()
    private var pump: UsacDecoderPump? = null
    private var activeEngineVersion: String? = null
    private var activeProcessingIdentity: String? = null
    private val sourceConfig = input.audioSpecificConfig.copyOf()
    private val sourceProfile = UsacMetadataFreeProfile.inspect(sourceConfig)
    private var prerollTracker = UsacMetadataFreeProfile.PrerollTracker()
    private var epoch = 0L
    private var previousDtsEnd: Long? = null
    private var previousScale = 0
    private var segmentRate = 0
    private var segmentChannels = 0
    private var revision = 0L
    private var segmentFrames = 0L
    private var clockNumerator = BigInteger.ZERO
    private var clockDenominator = BigInteger.ONE
    private var ended = false
    private var pendingSeek: QueuedBlock? = null
    private var lastDequeued: QueuedBlock? = null
    private var replayDeadline = 0L
    private var replayBytes = 0L
    @Volatile private var cancelled = false

    private fun active() {
        if (cancelled) throw IOException("USAC source cancelled")
        if (replayDeadline != 0L && android.os.SystemClock.elapsedRealtime() > replayDeadline) throw IOException("USAC replay deadline")
    }
    override fun activate() {
        active(); check(pump == null)
        val profile = sourceProfile ?: throw IOException("Unsupported USAC presentation profile")
        val session = UsacNativeSession.open(contexts.registry, profile.processing())
        val created = try { UsacDecoderPump(session) } catch (failure: Throwable) {
            try { session.close() } catch (close: Throwable) { failure.addSuppressed(close) }
            throw failure
        }
        try {
            val config = sourceConfig
            val result = created.submit(config)
            if (result.frameCount != 0 || result.finished || result.needsInput || !result.initialized)
                throw IOException("USAC configuration did not initialize a complete decoder")
            activeEngineVersion = "libxaac-2fbadd57+" + session.buildIdentity()
            pump = created
        } catch (failure: Throwable) {
            try { created.close() } catch (close: Throwable) { failure.addSuppressed(close) }
            throw failure
        }
    }
    override fun next(): NativeNormalizedBlock? = throw IOException("USAC requires its confirmed PCM format")
    private fun timeUs(): Long = clockNumerator.multiply(BigInteger.valueOf(1000000)).divide(clockDenominator).longValueExact()
    private fun advance(frames: Int, rate: Int) {
        val denominator = BigInteger.valueOf(rate.toLong())
        clockNumerator = clockNumerator.multiply(denominator).add(BigInteger.valueOf(frames.toLong()).multiply(clockDenominator))
        clockDenominator = clockDenominator.multiply(denominator)
        val common = clockNumerator.gcd(clockDenominator)
        clockNumerator = clockNumerator.divide(common); clockDenominator = clockDenominator.divide(common)
    }
    private fun samplesAt(value: Long, rate: Int, scale: Int): Long {
        val division = BigInteger.valueOf(value).multiply(BigInteger.valueOf(rate.toLong())).divideAndRemainder(BigInteger.valueOf(scale.toLong()))
        return (if (division[1].signum() < 0) division[0].subtract(BigInteger.ONE) else division[0]).longValueExact()
    }
    private fun admit(unit: UsacAccessUnit): UnitState {
        if (unit.timeScale <= 0 || unit.duration <= 0 || unit.configurationRevision != 0L || unit.trimStartFrames < 0 || unit.trimEndFrames < 0)
            throw IOException("Unsupported USAC sample timing")
        // The first admitted ISO profile has no edit or composition-offset
        // table. Do not manufacture a presentation clock for another profile.
        if (unit.pts != unit.dts || previousDtsEnd == null && unit.dts != 0L ||
            unit.trimStartFrames != 0L || unit.trimEndFrames != 0L || unit.decoderPreroll)
            throw IOException("USAC presentation timeline requires edit handling")
        previousDtsEnd?.let { if (previousScale != unit.timeScale || unit.dts != it) throw IOException("USAC decode-time discontinuity") }
        previousScale = unit.timeScale
        previousDtsEnd = Math.addExact(unit.dts, unit.duration)
        return UnitState(unit)
    }
    private fun consume(result: UsacNativeSession.Result, state: UnitState) {
        if (result.frameCount == 0) return
        if (result.sampleRate !in 1..384000 || result.channels !in 1..2 || result.pcm.size != result.frameCount * result.channels * 4)
            throw IOException("USAC decoder output geometry")
        var offset = 0
        while (offset < result.frameCount) {
            if (state.frames < 0) {
                val end = Math.addExact(state.unit.pts, state.unit.duration)
                val divisor = BigInteger.valueOf(state.unit.timeScale.toLong())
                val sampleRate = BigInteger.valueOf(result.sampleRate.toLong())
                if (BigInteger.valueOf(state.unit.pts).multiply(sampleRate).remainder(divisor).signum() != 0 ||
                    BigInteger.valueOf(end).multiply(sampleRate).remainder(divisor).signum() != 0)
                    throw IOException("USAC source timestamps are not aligned to decoded frames")
                state.frames = Math.subtractExact(samplesAt(end, result.sampleRate, state.unit.timeScale), samplesAt(state.unit.pts, result.sampleRate, state.unit.timeScale))
                state.rate = result.sampleRate
                if (state.frames <= 0 || state.unit.trimStartFrames > state.frames ||
                    state.unit.trimEndFrames > state.frames - state.unit.trimStartFrames)
                    throw IOException("USAC access-unit duration or trim")
                val sourceFrame = samplesAt(state.unit.pts, result.sampleRate, state.unit.timeScale)
                val presentationFrame = clockNumerator.multiply(BigInteger.valueOf(result.sampleRate.toLong()))
                    .divide(clockDenominator).longValueExact()
                if (sourceFrame != presentationFrame) throw IOException("USAC presentation clock disagrees with source")
            }
            if (state.rate != result.sampleRate) throw IOException("USAC rate changed inside an access unit")
            val take = minOf((state.frames - state.used), (result.frameCount - offset).toLong()).toInt()
            if (take <= 0) throw IOException("USAC access-unit accounting")
            val validStart = state.unit.trimStartFrames
            val validEnd = state.frames - state.unit.trimEndFrames
            val first = maxOf(state.used, validStart)
            val last = minOf(state.used + take, validEnd)
            if (!state.unit.decoderPreroll && first < last) {
                if (segmentRate != result.sampleRate || segmentChannels != result.channels) {
                    revision = Math.addExact(revision, 1); segmentRate = result.sampleRate; segmentChannels = result.channels; segmentFrames = 0
                }
                val roles = if (result.channels == 1) listOf(CaptureChannelPosition.FRONT_CENTER)
                    else listOf(CaptureChannelPosition.FRONT_LEFT, CaptureChannelPosition.FRONT_RIGHT)
                val layout = PcmLayoutDescriptor(roles.mapIndexed { index, role -> CaptureChannel(index, role) }, PcmLayoutEvidence.DECODER_CHANNEL_LAYOUT, revision)
                val actual = NativeBackendDescriptor(descriptor.backendId, descriptor.codec, descriptor.sourceMime, result.sampleRate,
                    result.channels, 24, C.TIME_UNSET, NativePcmNumericKind.SIGNED_MSB_INT32, null, false,
                    if (result.drc == null) "decoded_pcm" else "decoded_pcm_drc_processed", "decoder_channel_order", 0, emptyList(), length = descriptor.length, origin = "USAC",
                    sourcePrecisionBits = null, engineVersion = activeEngineVersion ?: throw IOException("USAC build identity unavailable"),
                    settingsIdentity = activeProcessingIdentity ?: throw IOException("USAC processing identity unavailable"),
                    seekMethod = descriptor.seekMethod, requiresActivation = true, pcmLayout = layout)
                var from = offset + (first - state.used).toInt()
                var left = (last - first).toInt()
                val frameBytes = result.channels * 4
                while (left > 0) {
                    val count = minOf(left, 65536 / frameBytes)
                    val startNumerator = clockNumerator; val startDenominator = clockDenominator
                    val startUs = timeUs(); advance(count, result.sampleRate); val endUs = timeUs()
                    val bytes = result.pcm.copyOfRange(from * frameBytes, (from + count) * frameBytes)
                    val startFrame = segmentFrames; segmentFrames = Math.addExact(segmentFrames, count.toLong())
                    val block = NativeNormalizedBlock(epoch, startFrame, count, NativePcmNumericKind.SIGNED_MSB_INT32,
                        bytes, result.channels, NativeSpanProof.RenderedEngineSpan(startFrame, count), revision)
                    ready.add(QueuedBlock(NativeDynamicPcmBlock(actual, block, startUs, endUs),
                        startNumerator, startDenominator, clockNumerator, clockDenominator))
                    from += count; left -= count
                }
            }
            state.used += take; offset += take
        }
        if (state.used != state.frames) throw IOException("USAC access unit has incomplete decoded output")
    }
    override fun nextDynamic(): NativeDynamicPcmBlock? {
        active(); pendingSeek?.let { pendingSeek = null; lastDequeued = it; return it.block }
        while (ready.isEmpty() && !ended) {
            val unit = input.nextAccessUnit()
            if (unit == null) {
                pump?.finish()
                ended = true
            } else {
                if (replayDeadline != 0L) {
                    replayBytes = Math.addExact(replayBytes, unit.bytes.size.toLong())
                    if (replayBytes > 32L * 1024 * 1024) throw IOException("USAC replay byte budget")
                }
                val state = admit(unit)
                val decoder = checkNotNull(pump) { "USAC decoder not active" }
                val initialized = decoder.initialized
                val profile = sourceProfile ?: throw IOException("Unsupported USAC presentation profile")
                val prerollProof = UsacMetadataFreeProfile.accessUnitPreroll(profile, unit.bytes)
                    ?: throw IOException("Unsupported USAC AudioPreRoll configuration")
                val prerollCount = prerollTracker.expected(prerollProof)
                val result = decoder.submit(unit.bytes)
                if (!initialized || !result.initialized || result.needsInput || result.frameCount != profile.outputFrames || result.sampleRate != profile.sampleRateHz)
                    throw IOException("USAC access unit did not produce attributable presentation output")
                if ((result.drc != null) != profile.requiresDrc) throw IOException("USAC required processing was not applied")
                val effective = result.drc?.identity() ?: "usac-s24-no-downmix-no-conceal-no-limiter:drc-disabled"
                if (effective.length > 128 || (activeProcessingIdentity != null && activeProcessingIdentity != effective))
                    throw IOException("USAC effective processing changed within the epoch")
                activeProcessingIdentity = effective
                if (result.prerollSlices != prerollCount) throw IOException("USAC decoder preroll count disagrees with AU")
                prerollTracker.commit(prerollProof)
                consume(result, state)
                if (result.finished) throw IOException("USAC decoder ended before the container")
            }
        }
        if (ready.isEmpty()) return null
        return ready.removeFirst().also { lastDequeued = it }.block
    }
    override fun seek(targetFrame: Long, nextEpoch: Long): NativeSeekResult = throw IOException("USAC uses media-time seeking")
    override fun seekDynamic(positionUs: Long, nextEpoch: Long): NativeDynamicSeekResult {
        if (positionUs < 0 || nextEpoch < 0) throw IOException("Invalid USAC seek")
        replayBytes = 0; replayDeadline = android.os.SystemClock.elapsedRealtime() + 2000
        try {
            retireDecoder(); input.rewind(); active(); epoch = nextEpoch; reset(); activate()
            var precedingRate: Int? = null
            val micros = BigInteger.valueOf(1000000)
            while (true) {
                val block = nextDynamic() ?: return NativeDynamicSeekResult(epoch, timeUs(), true, "MEDIA_TIME_REPLAY")
                val exact = checkNotNull(lastDequeued)
                val requested = BigInteger.valueOf(positionUs)
                if (requested.multiply(exact.endDenominator) >= exact.endNumerator.multiply(micros)) {
                    precedingRate = block.descriptor.sampleRate
                    continue
                }
                val rate = block.descriptor.sampleRate
                val delta = requested.multiply(exact.startDenominator).subtract(exact.startNumerator.multiply(micros)).max(BigInteger.ZERO)
                val denominator = exact.startDenominator.multiply(micros)
                val skip = delta.multiply(BigInteger.valueOf(rate.toLong())).add(denominator).subtract(BigInteger.ONE)
                    .divide(denominator).intValueExact()
                if (skip >= block.block.frameCount) { precedingRate = rate; continue }
                val bytesPerFrame = block.block.channels * 4
                val bytes = block.block.bytes().apply { position(skip * bytesPerFrame) }.let { source -> ByteArray(source.remaining()).also(source::get) }
                val first = block.block.sourceFrameStart + skip
                val count = block.block.frameCount - skip
                val actualNumerator = exact.startNumerator.multiply(BigInteger.valueOf(rate.toLong()))
                    .add(BigInteger.valueOf(skip.toLong()).multiply(exact.startDenominator))
                val actualDenominator = exact.startDenominator.multiply(BigInteger.valueOf(rate.toLong()))
                val actual = actualNumerator.multiply(micros).divide(actualDenominator).longValueExact()
                val sliced = NativeNormalizedBlock(epoch, first, count, block.block.numericKind, bytes, block.block.channels,
                    NativeSpanProof.RenderedEngineSpan(first, count), block.block.layoutRevision)
                pendingSeek = QueuedBlock(NativeDynamicPcmBlock(block.descriptor, sliced, actual, block.endTimeUs),
                    actualNumerator, actualDenominator, exact.endNumerator, exact.endDenominator)
                return NativeDynamicSeekResult(epoch, actual, false, "MEDIA_TIME_REPLAY", minOf(rate, precedingRate ?: rate))
            }
        } finally { replayDeadline = 0 }
    }
    private fun reset() {
        prerollTracker = UsacMetadataFreeProfile.PrerollTracker()
        activeProcessingIdentity = null
        ready.clear(); previousDtsEnd = null; previousScale = 0; segmentRate = 0; segmentChannels = 0
        revision = 0; segmentFrames = 0; clockNumerator = BigInteger.ZERO; clockDenominator = BigInteger.ONE
        ended = false; pendingSeek = null; lastDequeued = null
    }
    override fun retireDecoder() { pump?.close(); pump = null; ready.clear(); pendingSeek = null }
    override fun reprepare() { input.rewind(); reset(); activate() }
    override fun cancel() { cancelled = true; input.cancel() }
    override fun close() { try { retireDecoder() } finally { input.close() } }
}
