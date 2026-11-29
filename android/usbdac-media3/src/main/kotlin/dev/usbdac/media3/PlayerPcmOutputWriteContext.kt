@file:androidx.annotation.OptIn(androidx.media3.common.util.UnstableApi::class)

package dev.usbdac.media3

import androidx.annotation.RestrictTo
import java.nio.ByteBuffer

/** The owner either retains immutable ledger storage or lends the exact buffer during this write. */
@RestrictTo(RestrictTo.Scope.LIBRARY_GROUP)
enum class PcmWriteStorageAuthority { LEDGER_OWNED, BORROWED_FOR_WRITE }

/** One scoped output-domain offer, minted by the sink/ledger rather than an application caller. */
@RestrictTo(RestrictTo.Scope.LIBRARY_GROUP)
class PcmTargetWriteContext internal constructor(
    private val offeredBuffer: ByteBuffer,
    private val epochIdentity: Any,
    private val storageIdentity: Any,
    val storageByteOffset: Int,
    val sequence: Long,
    val outputFrameStart: Long,
    val offeredFrames: Int,
    val frameBytes: Int,
    val sampleRate: Int,
    val anchorUs: Long,
    val presentationTimeUs: Long,
    val storageAuthority: PcmWriteStorageAuthority,
    val occurrence: NativePcmOccurrence?,
    val numeric: PcmNumericDescriptor?,
    val processedLayout: PcmLayoutDescriptor?,
) {
    private val position = offeredBuffer.position()
    private val limit = offeredBuffer.limit()
    init {
        require(storageByteOffset >= 0 && sequence > 0 && outputFrameStart >= 0 && offeredFrames > 0 && frameBytes > 0 && sampleRate > 0)
        require(limit - position == Math.multiplyExact(offeredFrames, frameBytes))
    }
    fun matchesOfferedBuffer(buffer: ByteBuffer): Boolean =
        offeredBuffer === buffer && buffer.position() == position && buffer.limit() == limit
    fun matchesEpoch(epoch: Any): Boolean = epochIdentity === epoch
    fun sameOutputEpoch(other: PcmTargetWriteContext): Boolean = epochIdentity === other.epochIdentity
    /** Match a retained suffix only when both contexts carry sealed ledger ownership. */
    fun matchesPending(previous: PcmTargetWriteContext, acceptedFrames: Long): Boolean {
        if (storageAuthority != PcmWriteStorageAuthority.LEDGER_OWNED ||
            previous.storageAuthority != PcmWriteStorageAuthority.LEDGER_OWNED || acceptedFrames < 0 ||
            acceptedFrames > previous.offeredFrames.toLong() || epochIdentity !== previous.epochIdentity ||
            storageIdentity !== previous.storageIdentity || frameBytes != previous.frameBytes ||
            sampleRate != previous.sampleRate || occurrence != previous.occurrence ||
            numeric != previous.numeric || processedLayout != previous.processedLayout) return false
        return try {
            sequence > previous.sequence && outputFrameStart == Math.addExact(previous.outputFrameStart, acceptedFrames) &&
                storageByteOffset.toLong() == Math.addExact(previous.storageByteOffset.toLong(), Math.multiplyExact(acceptedFrames, frameBytes.toLong())) &&
                offeredFrames.toLong() == previous.offeredFrames.toLong() - acceptedFrames
        } catch (_: ArithmeticException) { false }
    }
}

/** Optional capability; ordinary PcmOutput implementations retain their existing contract. */
@RestrictTo(RestrictTo.Scope.LIBRARY_GROUP)
interface PlayerPcmOutputWriteContext {
    fun bindPlayerPcmWrite(context: PcmTargetWriteContext)
    fun lastPlayerPhysicalWrite(): PcmPhysicalWriteResult?
    fun pendingUnacceptedBytes(): Int? = null
}

/** Read-only, no-pump view of privately owned but not physically accepted PCM. */
@RestrictTo(RestrictTo.Scope.LIBRARY_GROUP)
interface PlayerPcmPendingOwnership { fun hasUnacceptedOwnedPcm(): Boolean }

@RestrictTo(RestrictTo.Scope.LIBRARY_GROUP)
data class PcmPhysicalWriteResult(val acceptedBytes: Int, val acceptanceCertain: Boolean, val failed: Boolean)

/** Playback-owner issuer for immutable generated blocks retained by the converter. */
@RestrictTo(RestrictTo.Scope.LIBRARY_GROUP)
class PcmTargetContextIssuer(
    private val anchorUs: Long,
    private val anchorFrame: Long,
    private val epochIdentity: Any,
    private val occurrence: NativePcmOccurrence?,
    private val numeric: PcmNumericDescriptor?,
    private val layout: PcmLayoutDescriptor?,
    private val current: () -> Boolean,
) {
    private var sequence = 0L
    fun bind(target: PlayerPcmOutputWriteContext, buffer: ByteBuffer, block: dev.usbdac.PlayerPcmGeneratedBlock) {
        val frameBytes = block.frameBytes
        val sampleRate = block.sampleRate
        val globalFrameStart = block.globalFrameStart
        check(current() && block.isCurrentFor(buffer) && buffer.isDirect && frameBytes > 0 &&
            buffer.remaining() > 0 && buffer.remaining() % frameBytes == 0)
        sequence = Math.addExact(sequence, 1L)
        val pts = PlayerPcmLedger.timestampUs(anchorUs, Math.subtractExact(globalFrameStart, anchorFrame), sampleRate)
        target.bindPlayerPcmWrite(PcmTargetWriteContext(buffer, epochIdentity, block.storageIdentity(), buffer.position(),
            sequence, globalFrameStart, buffer.remaining() / frameBytes, frameBytes, sampleRate, anchorUs, pts,
            PcmWriteStorageAuthority.LEDGER_OWNED, occurrence, numeric, layout))
    }
}
