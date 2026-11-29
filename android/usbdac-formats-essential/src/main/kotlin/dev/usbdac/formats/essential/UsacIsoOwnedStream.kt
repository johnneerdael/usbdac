package dev.usbdac.formats.essential

import androidx.media3.common.C
import androidx.media3.common.Format
import androidx.media3.common.util.UnstableApi
import androidx.media3.decoder.DecoderInputBuffer
import androidx.media3.exoplayer.FormatHolder
import androidx.media3.exoplayer.source.SampleStream
import dev.usbdac.media3.NativeOccurrenceStream
import dev.usbdac.media3.NativePcmOccurrence
import dev.usbdac.player.EncodedPcmOwnedStream
import dev.usbdac.player.EncodedPcmOccurrenceStream
import dev.usbdac.player.EncodedSourceReceipt
import dev.usbdac.player.UsacEncodedAccessUnitProof
import dev.usbdac.player.UsacEncodedStreamAuthority
import dev.usbdac.player.UsacTrimClock
import dev.usbdac.player.UsacProcessingRequirement
import java.math.BigInteger
import java.security.MessageDigest
import java.util.UUID
import java.util.concurrent.atomic.AtomicBoolean
import dev.usbdac.sourceio.OwnedLocalInputLease

/** Committed source table belongs to the same positional owner used by the stock child. */
@UnstableApi
internal class UsacIsoStreamPlan(ledger: IsoBmffAudioAdmission.UsacLedger, private val committed: UsacAccessUnitSource,
                                 private val owner: OwnedLocalInputLease, pinnedProgressiveExtractor: Boolean) {
    @Volatile var pinnedProgressiveExtractor = pinnedProgressiveExtractor
        private set
    internal fun confirmPinnedExtractor() { if (valid.get()) pinnedProgressiveExtractor = true }
    val config = ledger.config.copyOf()
    val timescale = ledger.timescale
    val packets = ledger.packets.toList()
    val maxPacketSize = packets.maxOf { it.size }
    val profile = UsacMetadataFreeProfile.inspect(config)
    val leadingFrames = ledger.edit?.startFrames ?: 0L
    val trailingFrames = ledger.edit?.let { packets.last().pts + packets.last().duration - it.endFrames } ?: 0L
    val representation = "iso-usac:" + UUID.randomUUID().toString()
    val configIdentity = MessageDigest.getInstance("SHA-256").digest(config).joinToString("") { "%02x".format(it.toInt() and 255) }
    private val valid = AtomicBoolean(true)
    private val ownerReceipt = owner.resourceReceipt()
    fun valid() = valid.get()
    fun invalidate() { valid.set(false) }
    /** Called on the stock loader thread before the shared owner is read. */
    fun verifyOwner() {
        if (!valid.get()) return
        try { owner.validateIdentity(); if (owner.resourceReceipt() != ownerReceipt) invalidate() }
        catch (_: Exception) { invalidate() }
    }
    fun close() { valid.set(false); committed.close() }
}

/** Outward selected stock stream; a proof failure never replaces stock playback. */
@UnstableApi
internal class UsacIsoOwnedStream(val child: SampleStream, private val plan: UsacIsoStreamPlan,
                                  private val occurrence: NativePcmOccurrence,
                                  private val initialPosition: Boolean) : SampleStream, EncodedPcmOwnedStream,
    NativeOccurrenceStream, EncodedPcmOccurrenceStream, UsacEncodedStreamAuthority {
    private val active = AtomicBoolean(true)
    private val generation = occurrence.seekGeneration
    private val digest = MessageDigest.getInstance("SHA-256")
    private var next = 0
    private var last: UsacEncodedAccessUnitProof? = null
    private var matchedFormat = false
    override val encodedAuthority: UsacEncodedStreamAuthority get() = this
    override val configurationIdentity: String get() = plan.configIdentity
    override val receipt: EncodedSourceReceipt = object : EncodedSourceReceipt {
        override val sourceKind = "progressive-iso-bmff"
        override val representationIdentity = plan.representation
        override val generation = this@UsacIsoOwnedStream.generation
        override val clear = true
        override fun isCurrent() = active.get() && plan.valid()
    }
    fun invalidate() { active.set(false); last = null }
    override fun nativeOccurrence(): NativePcmOccurrence? = if (receipt.isCurrent()) occurrence else null
    override fun encodedPcmOccurrence(): NativePcmOccurrence? = if (receipt.isCurrent()) occurrence else null
    override fun immutableAudioSpecificConfig() = plan.config.copyOf()
    override fun ownsStream(stream: SampleStream) = stream === this && receipt.isCurrent()
    override fun ownsInitialPosition(stream: SampleStream) = ownsStream(stream) && initialPosition && next == 0
    override fun hasRequiredPreroll(format: Format): Boolean = receipt.isCurrent() && initialPosition &&
        plan.packets.firstOrNull()?.let { it.pts == 0L && it.dts == 0L && !it.decoderPreroll && it.leadingTrim == 0L } == true &&
        format.sampleMimeType == "audio/mp4a-latm" && format.initializationData.size == 1 &&
        format.initializationData[0].contentEquals(plan.config) && format.drmInitData == null && format.cryptoType == C.CRYPTO_TYPE_NONE &&
        ((plan.leadingFrames == 0L && plan.trailingFrames == 0L) || format.sampleRate.toLong() == plan.timescale) &&
        format.encoderDelay.toLong() == plan.leadingFrames && format.encoderPadding.toLong() == plan.trailingFrames
    // Pinned Media3 1.11.1 Mp4Extractor forwards an ordinary mp4a sample's
    // table-sized bytes with null crypto data; SampleQueue advances only after
    // bounded sample/supplemental copies succeed.
    override fun guaranteesBoundedConsumption(maxAudioBytes: Int) = pinnedExtractor(maxAudioBytes)
    private fun pinnedExtractor(maxAudioBytes: Int) = plan.pinnedProgressiveExtractor && receipt.isCurrent() &&
        maxAudioBytes in 1..1024 * 1024 && plan.maxPacketSize <= maxAudioBytes
    override fun isWorkerEpochCurrent(generation: Long, representationIdentity: String, configurationIdentity: String) =
        receipt.isCurrent() && generation == this.generation && representationIdentity == plan.representation && configurationIdentity == plan.configIdentity
    // Only the positively parsed metadata-free profile may bypass DRC.
    override fun supportsUnprocessedPresentation() = receipt.isCurrent() && plan.profile?.requiresDrc == false
    override fun processingRequirement() = when {
        !receipt.isCurrent() || plan.profile == null -> UsacProcessingRequirement.UNSUPPORTED
        plan.profile.requiresDrc -> UsacProcessingRequirement.REQUIRED_UNIDRC
        else -> UsacProcessingRequirement.METADATA_FREE
    }
    override fun consumedUsacAccessUnit(stream: SampleStream): UsacEncodedAccessUnitProof? {
        if (!ownsStream(stream)) return null
        return last.also { last = null }
    }
    override fun isReady() = child.isReady
    override fun maybeThrowError() = child.maybeThrowError()
    override fun getFlags() = child.flags
    override fun skipData(positionUs: Long): Int = child.skipData(positionUs).also { if (it > 0) invalidate() }
    override fun readData(holder: FormatHolder, buffer: DecoderInputBuffer, readFlags: Int): Int {
        val start = buffer.data?.position() ?: 0
        val result = child.readData(holder, buffer, readFlags)
        if (readFlags and SampleStream.FLAG_PEEK != 0) {
            if ((result == C.RESULT_BUFFER_READ && !buffer.isEndOfStream && (buffer.isEncrypted || buffer.waitingForKeys)) ||
                (result == C.RESULT_FORMAT_READ && (holder.drmSession != null || holder.format?.drmInitData != null ||
                    holder.format?.cryptoType != C.CRYPTO_TYPE_NONE))) invalidate()
            return result
        }
        last = null
        if (!receipt.isCurrent()) return result
        if (result == C.RESULT_FORMAT_READ) {
            val format = holder.format
            matchedFormat = holder.drmSession == null && format != null && hasRequiredPreroll(format)
            if (!matchedFormat) invalidate()
        } else if (result == C.RESULT_BUFFER_READ && !buffer.isEndOfStream) {
            val location = plan.packets.getOrNull(next)
            val source = buffer.data?.duplicate()
            val count = source?.position()?.minus(start) ?: -1
            val expectedUs = try { location?.let {
                BigInteger.valueOf(it.pts).multiply(BigInteger.valueOf(1_000_000)).divide(BigInteger.valueOf(plan.timescale)).longValueExact()
            } } catch (_: ArithmeticException) { invalidate(); return result }
            if (!matchedFormat || location == null || count != location.size || buffer.timeUs != expectedUs || buffer.isEncrypted ||
                buffer.waitingForKeys || buffer.hasSupplementalData() || readFlags and SampleStream.FLAG_OMIT_SAMPLE_DATA != 0 ||
                source == null || start < 0 || count < 0 || location.configurationRevision != 0L) {
                invalidate(); return result
            }
            try {
                source.limit(source.position()); source.position(start)
                digest.reset(); digest.update(source)
                val packetEnd = Math.addExact(location.pts, location.duration)
                val decoderPreroll = packetEnd <= plan.leadingFrames
                val leading = if (!decoderPreroll && location.pts < plan.leadingFrames)
                    Math.subtractExact(plan.leadingFrames, location.pts) else location.leadingTrim
                last = UsacEncodedAccessUnitProof(next.toLong(), generation, plan.representation, location.pts, location.dts,
                    location.duration, plan.timescale.toInt(), location.configurationRevision, true, next == 0,
                    decoderPreroll || location.decoderPreroll, leading,
                    if (next == plan.packets.lastIndex) plan.trailingFrames else location.trailingTrim, digest.digest(),
                    if (plan.leadingFrames != 0L || plan.trailingFrames != 0L) UsacTrimClock.SOURCE_INTERVAL else UsacTrimClock.NONE,
                    next == plan.packets.lastIndex, -plan.leadingFrames)
                next++
            } catch (_: RuntimeException) { invalidate() }
        }
        return result
    }
}
