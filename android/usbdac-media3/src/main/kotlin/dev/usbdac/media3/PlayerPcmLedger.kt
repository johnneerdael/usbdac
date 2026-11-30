@file:androidx.annotation.OptIn(androidx.media3.common.util.UnstableApi::class)

package dev.usbdac.media3

import androidx.annotation.RestrictTo
import dev.usbdac.PlayerStreamWriteReceipt
import dev.usbdac.PlayerPcmProcessReceipt
import dev.usbdac.PlayerPcmProcessResult
import java.math.BigInteger
import java.nio.ByteBuffer
import java.util.ArrayDeque

@RestrictTo(RestrictTo.Scope.LIBRARY_GROUP)
enum class PcmFrameDomain { SOURCE, PLAYABLE, TRANSFORM, WIRE, ANDROID }

@RestrictTo(RestrictTo.Scope.LIBRARY_GROUP)
data class PcmFrameRange(val start: Long, val endExclusive: Long, val domain: PcmFrameDomain, val epoch: Long) {
    init { require(start >= 0 && endExclusive >= start && epoch >= 0) }
    val frames: Long get() = endExclusive - start
}

/** Stock renderer bindings are independent of media IDs and include the actual stream visit. */
internal sealed interface PlayerPcmOccurrenceBinding {
    data class Native(val occurrence: NativePcmOccurrence) : PlayerPcmOccurrenceBinding
    data class Stock(val playerToken: String, val visitToken: String, val rendererToken: String,
        val occurrenceToken: String, val seekGeneration: Long, val formatRevision: Long) : PlayerPcmOccurrenceBinding {
        init {
            require(playerToken.isNotBlank() && visitToken.isNotBlank() && rendererToken.isNotBlank() &&
                occurrenceToken.isNotBlank() && seekGeneration >= 0 && formatRevision >= 0)
        }
    }
}

/** Only the playback owner may issue a disposition after its corresponding evidence is settled. */
internal sealed interface PlayerPcmDisposition {
    val source: PcmFrameRange
    data class IntentionalTrim(override val source: PcmFrameRange) : PlayerPcmDisposition
    data class FramePreservingAcceptance(override val source: PcmFrameRange,
        val operation: PlayerPcmPhysicalOperation) : PlayerPcmDisposition
    data class TransformIngestion(override val source: PcmFrameRange,
        val operation: PlayerPcmTransformOperation) : PlayerPcmDisposition
    data class ContextualPhysicalAcceptance(override val source: PcmFrameRange,
        val operation: PlayerPcmContextualOperation) : PlayerPcmDisposition
}

/** One operation bound to one ledger, source segment, exact direct view and physical output epoch. */
internal class PlayerPcmPhysicalOperation internal constructor(
    internal val owner: PlayerPcmLedger,
    internal val segment: PlayerPcmSegment,
    internal val outputEpoch: Long,
    internal val receipt: PlayerStreamWriteReceipt,
    internal val sourceBytes: Int,
) { internal var consumed = false }

internal class PlayerPcmContextualOperation internal constructor(
    internal val owner: PlayerPcmLedger, internal val segment: PlayerPcmSegment,
    val sourceBytes: Int, val failure: Throwable?,
) { internal var consumed = false }

/** Single-use transfer of an exact input prefix into one retained converter. */
internal class PlayerPcmTransformOperation internal constructor(
    internal val owner: PlayerPcmLedger, internal val segment: PlayerPcmSegment,
    internal val receipt: PlayerPcmProcessReceipt, val sourceBytes: Int, val failure: Throwable?,
) { internal var consumed = false; internal var dependencyRecorded = false; internal var ownershipIssued = false }

/** Backing slots never escape; retired or cancelled handles cannot read subsequently reused bytes. */
internal class PlayerPcmSegment internal constructor(
    val occurrence: PlayerPcmOccurrenceBinding,
    val sequence: Long,
    val source: PcmFrameRange,
    val originalPosition: Int,
    val originalLimit: Int,
    internal val originalBuffer: ByteBuffer,
    internal val slot: ByteBuffer,
    internal val slotOffset: Int,
    val sizeBytes: Int,
) {
    internal var active = true
    fun copyTo(destination: ByteBuffer) {
        check(active) { "PCM segment ownership has ended" }
        require(destination.remaining() >= sizeBytes)
        destination.put(slot.asReadOnlyBuffer().apply { position(slotOffset); limit(slotOffset + sizeBytes) })
    }
}

/** Ledger-minted ownership witness; no PCM storage or native pointer is exposed. */
@RestrictTo(RestrictTo.Scope.LIBRARY_GROUP)
class PlayerPcmOwnedRange internal constructor(
    val ledgerEpoch: Long, val source: PcmFrameRange, val originalPosition: Int,
    val originalLimit: Int, val byteLength: Int, val occurrence: NativePcmOccurrence?,
    private val originalBuffer: ByteBuffer, private val current: () -> Boolean,
) {
    @Volatile private var revoked = false
    fun isCurrent(): Boolean = !revoked && current()
    fun matchesCopiedFrom(buffer: ByteBuffer, expectedPosition: Int, expectedLimit: Int): Boolean =
        originalBuffer === buffer && expectedPosition == originalPosition && expectedLimit == Math.addExact(originalPosition, byteLength) &&
            expectedLimit <= originalLimit && isCurrent()
    internal fun revoke() { revoked = true }
}

/** Playback-thread-owned fixed slots; mappings to physical writes are supplied by the owning stage. */
internal class PlayerPcmLedger(val epoch: Long, val frameBytes: Int, initialStartTrimFrames: Long = 0, initialSourceFrame: Long = 0) {
    companion object {
        const val BLOCK_BYTES = 65_536
        const val MAX_SOURCE_BYTES = 4 * BLOCK_BYTES
        const val MAX_SEGMENTS = 8_192
        private val MICROS = BigInteger.valueOf(1_000_000L)
        fun timestampUs(anchorUs: Long, frameIndex: Long, rate: Int): Long {
            require(frameIndex >= 0 && rate > 0)
            return BigInteger.valueOf(anchorUs).add(BigInteger.valueOf(frameIndex).multiply(MICROS)
                .divide(BigInteger.valueOf(rate.toLong()))).longValueExact()
        }
    }
    init { require(epoch >= 0 && frameBytes in 1..BLOCK_BYTES && initialStartTrimFrames >= 0 && initialSourceFrame >= 0) }
    private val segments = ArrayDeque<PlayerPcmSegment>()
    private val slotWitnesses = java.util.IdentityHashMap<PlayerPcmSegment, PlayerPcmOwnedRange>()
    private val retainedWitnesses = java.util.Collections.newSetFromMap(java.util.IdentityHashMap<PlayerPcmOwnedRange, Boolean>())
    private val free = ArrayDeque<ByteBuffer>().apply { repeat(4) { addLast(ByteBuffer.allocateDirect(BLOCK_BYTES)) } }
    private var nextSequence = 0L
    private var captured = initialSourceFrame
    private var ownedBytes = 0
    private var revoked = false
    private var acceptanceUnresolved = false
    private var startTrimRemaining = initialStartTrimFrames
    private var physicalEpoch: Long? = null
    private var lastPhysicalSequence = 0L
    private var outstandingOperation: PlayerPcmPhysicalOperation? = null
    private var outstandingTransform: PlayerPcmTransformOperation? = null
    private var outstandingContextual: PlayerPcmContextualOperation? = null
    private var contextualOfferRemaining = 0
    private var contextualSequence = 0L
    private var lastTransformReceipt: PlayerPcmProcessReceipt? = null
    val sourceCapturedFrames: Long get() = captured
    val retainedBytes: Int get() = ownedBytes

    /** Reserve a slot and metadata before advancing a frame-aligned source block. */
    @Synchronized fun capture(occurrence: PlayerPcmOccurrenceBinding, input: ByteBuffer, originalBuffer: ByteBuffer = input): PlayerPcmSegment? {
        check(!revoked && !acceptanceUnresolved) { "PCM ledger epoch is revoked or physical acceptance is unresolved" }
        require(input.remaining() % frameBytes == 0)
        if (!input.hasRemaining() || segments.size >= MAX_SEGMENTS || free.isEmpty()) return null
        val availableFrames = minOf(input.remaining(), BLOCK_BYTES) / frameBytes
        val captureFrames = if (startTrimRemaining > 0) minOf(availableFrames.toLong(), startTrimRemaining).toInt() else availableFrames
        val count = captureFrames * frameBytes
        if (count == 0) return null
        val end = Math.addExact(captured, (count / frameBytes).toLong())
        val next = Math.addExact(nextSequence, 1L)
        val position = input.position()
        val limit = input.limit()
        val slot = free.removeFirst()
        try {
            slot.clear()
            slot.put(input.duplicate().apply { limit(Math.addExact(position, count)) })
            val segment = PlayerPcmSegment(occurrence, nextSequence,
                PcmFrameRange(captured, end, PcmFrameDomain.SOURCE, epoch), position, limit, originalBuffer, slot, 0, count)
            segments.addLast(segment)
            input.position(Math.addExact(position, count))
            captured = end
            nextSequence = next
            ownedBytes = Math.addExact(ownedBytes, count)
            return segment
        } catch (failure: Throwable) {
            free.addFirst(slot)
            throw failure
        }
    }

    /** Witness the exact already-copied source range; it expires when that slot is retired. */
    @Synchronized fun ownedRange(segment: PlayerPcmSegment): PlayerPcmOwnedRange {
        check(!revoked && segment.active && segments.any { it === segment })
        return slotWitnesses[segment] ?: PlayerPcmOwnedRange(epoch, segment.source, segment.originalPosition,
            segment.originalLimit, segment.sizeBytes, (segment.occurrence as? PlayerPcmOccurrenceBinding.Native)?.occurrence, segment.originalBuffer) {
            synchronized(this@PlayerPcmLedger) { !revoked && segment.active && segments.any { it === segment } }
        }.also { slotWitnesses[segment] = it }
    }

    /** Exact physically accepted prefix, retained until the renderer takes its receipt. */
    @Synchronized fun ownedPrefix(segment: PlayerPcmSegment, bytes: Int): PlayerPcmOwnedRange {
        check(!revoked && segment.active && segments.peekFirst() === segment && slotWitnesses[segment] == null)
        require(bytes > 0 && bytes <= segment.sizeBytes && bytes % frameBytes == 0)
        val end = Math.addExact(segment.source.start, (bytes / frameBytes).toLong())
        return PlayerPcmOwnedRange(epoch, PcmFrameRange(segment.source.start, end, PcmFrameDomain.SOURCE, epoch),
            segment.originalPosition, segment.originalLimit, bytes,
            (segment.occurrence as? PlayerPcmOccurrenceBinding.Native)?.occurrence, segment.originalBuffer) {
            synchronized(this@PlayerPcmLedger) { !revoked && segment.active && segments.peekFirst() === segment }
        }.also { slotWitnesses[segment] = it }
    }
    @Synchronized fun skipSourceFrames(frames: Long) {
        check(!revoked && segments.isEmpty() && outstandingOperation == null && outstandingTransform == null && outstandingContextual == null)
        require(frames >= 0)
        captured = Math.addExact(captured, frames)
    }

    /** After a proven ingestion, retain a prefix witness while converter history owns it. */
    @Synchronized fun retainTransformedRange(operation: PlayerPcmTransformOperation): PlayerPcmOwnedRange {
        check(!revoked && operation === outstandingTransform && !operation.consumed && operation.dependencyRecorded && !operation.ownershipIssued &&
            retainedWitnesses.size + segments.size < MAX_SEGMENTS)
        val segment = operation.segment
        val bytes = operation.sourceBytes
        val end = Math.addExact(segment.source.start, (bytes / frameBytes).toLong())
        lateinit var witness: PlayerPcmOwnedRange
        witness = PlayerPcmOwnedRange(epoch, PcmFrameRange(segment.source.start, end, PcmFrameDomain.SOURCE, epoch),
            segment.originalPosition, segment.originalLimit, bytes,
            (segment.occurrence as? PlayerPcmOccurrenceBinding.Native)?.occurrence, segment.originalBuffer) {
            synchronized(this@PlayerPcmLedger) { !revoked && retainedWitnesses.contains(witness) }
        }
        retainedWitnesses.add(witness)
        operation.ownershipIssued = true
        return witness
    }
    @Synchronized fun settleTransformedRange(witness: PlayerPcmOwnedRange) {
        check(retainedWitnesses.remove(witness))
        witness.revoke()
    }

    /** Bind a fresh physical output epoch before admitting any operation on it. */
    @Synchronized fun bindPhysicalEpoch(outputEpoch: Long) {
        check(!revoked && !acceptanceUnresolved && outstandingOperation == null && outstandingTransform == null && outstandingContextual == null)
        require(outputEpoch > 0 && (physicalEpoch == null || outputEpoch > checkNotNull(physicalEpoch)))
        physicalEpoch = outputEpoch
        lastPhysicalSequence = 0
    }

    /** Execute one frame-preserving offer; the physical writer receives exactly this slot view. */
    @Synchronized fun writeFramePreserving(segment: PlayerPcmSegment,
        writer: (ByteBuffer) -> PlayerStreamWriteReceipt): PlayerPcmPhysicalOperation? {
        check(!revoked && !acceptanceUnresolved && startTrimRemaining == 0L && segments.peekFirst() === segment &&
            segment.active && outstandingOperation == null && outstandingTransform == null && outstandingContextual == null)
        val epoch = checkNotNull(physicalEpoch)
        val offered = segment.slot.asReadOnlyBuffer().apply {
            position(segment.slotOffset); limit(segment.slotOffset + segment.sizeBytes)
        }.slice().asReadOnlyBuffer()
        val receipt = try { writer(offered) } catch (failure: Throwable) {
            acceptanceUnresolved = true
            throw failure
        }
        val bound = receipt.isForOfferedBuffer(offered) && receipt.outputEpoch == epoch &&
            receipt.sequence > lastPhysicalSequence && receipt.offeredPosition == 0 &&
            receipt.offeredLimit == segment.sizeBytes && receipt.acceptanceCertain &&
            receipt.acceptedBytes >= 0 && receipt.acceptedBytes <= segment.sizeBytes &&
            offered.position() == receipt.acceptedBytes
        if (!bound) {
            acceptanceUnresolved = true
            throw IllegalStateException("physical receipt is not bound to this source segment")
        }
        lastPhysicalSequence = receipt.sequence
        if (receipt.acceptedBytes == 0) {
            receipt.failure?.let { throw it }
            return null
        }
        if (receipt.acceptedBytes % frameBytes != 0) {
            acceptanceUnresolved = true
            throw IllegalStateException("physical receipt split a PCM frame")
        }
        return PlayerPcmPhysicalOperation(this, segment, epoch, receipt, receipt.acceptedBytes).also { outstandingOperation = it }
    }

    /** Frame-preserving channel permutation/packing with a separately acknowledged wire prefix. */
    @Synchronized fun writeMappedFramePreserving(segment: PlayerPcmSegment, inputSampleBytes: Int, outputSampleBytes: Int,
        channels: Int, wireToInput: List<Int>, writer: (ByteBuffer) -> PlayerStreamWriteReceipt): PlayerPcmPhysicalOperation? {
        check(!revoked && !acceptanceUnresolved && startTrimRemaining == 0L && segments.peekFirst() === segment &&
            segment.active && outstandingOperation == null && outstandingTransform == null && outstandingContextual == null)
        require(channels > 0 && inputSampleBytes * channels == frameBytes && outputSampleBytes > 0 &&
            wireToInput.size == channels && wireToInput.toSet() == (0 until channels).toSet())
        val wireFrame = Math.multiplyExact(outputSampleBytes, channels)
        require(wireFrame <= BLOCK_BYTES)
        val epoch = checkNotNull(physicalEpoch)
        val stage = free.pollFirst() ?: return null
        try {
            val count = minOf(segment.sizeBytes / frameBytes, BLOCK_BYTES / wireFrame)
            stage.clear()
            repeat(count) { frame ->
                for (lane in wireToInput) {
                    repeat((outputSampleBytes - inputSampleBytes).coerceAtLeast(0)) { stage.put(0) }
                    val start = segment.slotOffset + frame * frameBytes + lane * inputSampleBytes +
                        (inputSampleBytes - outputSampleBytes).coerceAtLeast(0)
                    repeat(minOf(inputSampleBytes, outputSampleBytes)) { stage.put(segment.slot.get(start + it)) }
                }
            }
            stage.flip()
            val offered = stage.asReadOnlyBuffer()
            val expectedBytes = offered.remaining()
            val receipt = try { writer(offered) } catch (failure: Throwable) { acceptanceUnresolved = true; throw failure }
            val valid = receipt.isForOfferedBuffer(offered) && receipt.outputEpoch == epoch && receipt.sequence > lastPhysicalSequence &&
                receipt.offeredPosition == 0 && receipt.offeredLimit == expectedBytes && receipt.acceptanceCertain &&
                receipt.acceptedBytes in 0..expectedBytes && receipt.acceptedBytes % wireFrame == 0 && offered.position() == receipt.acceptedBytes
            if (!valid) { acceptanceUnresolved = true; throw IllegalStateException("mapped PCM physical receipt is inconsistent") }
            lastPhysicalSequence = receipt.sequence
            if (receipt.acceptedBytes == 0) { receipt.failure?.let { throw it }; return null }
            val sourceBytes = Math.multiplyExact(receipt.acceptedBytes / wireFrame, frameBytes)
            return PlayerPcmPhysicalOperation(this, segment, epoch, receipt, sourceBytes).also { outstandingOperation = it }
        } finally { free.addFirst(stage) }
    }

    /** Physically submit a ledger-owned mapped prefix through an explicitly contextual output. */
    @Synchronized fun writeContextual(segment: PlayerPcmSegment, mapping: PlayerPcmFrameMapping,
        output: dev.usbdac.PcmOutput, contextTarget: PlayerPcmOutputWriteContext, outputEpoch: Any,
        outputFrameStart: Long, anchorUs: Long, sampleRate: Int, numeric: PcmNumericDescriptor?,
        layout: PcmLayoutDescriptor?): PlayerPcmContextualOperation? {
        check(!revoked && !acceptanceUnresolved && startTrimRemaining == 0L && segments.peekFirst() === segment &&
            segment.active && outstandingOperation == null && outstandingTransform == null && outstandingContextual == null)
        require(mapping.inputFrameBytes == frameBytes && sampleRate > 0)
        val stage = free.pollFirst() ?: return null
        try {
            val maximum = minOf(segment.sizeBytes / frameBytes, BLOCK_BYTES / mapping.outputFrameBytes)
            if (contextualOfferRemaining == 0) contextualOfferRemaining = maximum
            val count = minOf(maximum, contextualOfferRemaining)
            check(count == contextualOfferRemaining && count > 0)
            stage.clear()
            repeat(count) { frame -> for (lane in mapping.wireToInput) {
                repeat((mapping.outputSampleBytes - mapping.inputSampleBytes).coerceAtLeast(0)) { stage.put(0) }
                val offset = segment.slotOffset + frame * frameBytes + lane * mapping.inputSampleBytes +
                    (mapping.inputSampleBytes - mapping.outputSampleBytes).coerceAtLeast(0)
                repeat(minOf(mapping.inputSampleBytes, mapping.outputSampleBytes)) { stage.put(segment.slot.get(offset + it)) }
            } }
            stage.flip()
            val offered = stage.asReadOnlyBuffer()
            contextualSequence = Math.addExact(contextualSequence, 1L)
            val offset = Math.multiplyExact(segment.slotOffset / frameBytes, mapping.outputFrameBytes)
            val occurrence = (segment.occurrence as? PlayerPcmOccurrenceBinding.Native)?.occurrence
            val pts = PlayerPcmLedger.timestampUs(anchorUs, outputFrameStart, sampleRate)
            contextTarget.bindPlayerPcmWrite(PcmTargetWriteContext(offered, outputEpoch, segment.slot, offset, contextualSequence,
                outputFrameStart, count, mapping.outputFrameBytes, sampleRate, anchorUs, pts, PcmWriteStorageAuthority.LEDGER_OWNED,
                occurrence, numeric, layout))
            var failure: Throwable? = null
            val returned = try { output.write(offered) } catch (error: Throwable) { failure = error; null }
            val receipt = contextTarget.lastPlayerPhysicalWrite()
            val accepted = offered.position()
            if (receipt == null || !receipt.acceptanceCertain || receipt.acceptedBytes != accepted ||
                accepted < 0 || accepted > offered.limit() || accepted % mapping.outputFrameBytes != 0 ||
                (returned != null && returned != accepted) || (failure != null && !receipt.failed)) {
                acceptanceUnresolved = true
                throw failure ?: IllegalStateException("contextual PCM acceptance is uncertain")
            }
            contextualOfferRemaining -= accepted / mapping.outputFrameBytes
            if (accepted == 0) { failure?.let { throw it }; return null }
            val sourceBytes = Math.multiplyExact(accepted / mapping.outputFrameBytes, frameBytes)
            return PlayerPcmContextualOperation(this, segment, sourceBytes, failure).also { outstandingContextual = it }
        } finally { free.addFirst(stage) }
    }

    /** Reserve dependency metadata before transferring a source prefix into the converter. */
    @Synchronized fun processIntoTransform(segment: PlayerPcmSegment, journal: PlayerPcmTransformDependencies,
        currentProgress: () -> dev.usbdac.PlayerPcmProgress,
        nativeBlock: NativePcmBlockKey? = null, dsdSpan: DsdConversionSpanKey? = null,
        process: (ByteBuffer) -> PlayerPcmProcessResult): PlayerPcmTransformOperation? {
        check(!revoked && !acceptanceUnresolved && startTrimRemaining == 0L && segments.peekFirst() === segment &&
            segment.active && outstandingOperation == null && outstandingTransform == null && outstandingContextual == null)
        journal.compact(currentProgress())
        if (!journal.reserve()) return null
        val offered = segment.slot.asReadOnlyBuffer().apply {
            position(segment.slotOffset); limit(segment.slotOffset + segment.sizeBytes)
        }.slice().asReadOnlyBuffer()
        val result = try { process(offered) } catch (failure: Throwable) {
            journal.cancelReservation(); acceptanceUnresolved = true; throw failure
        }
        val receipt = result.receipt
        if (receipt == null) {
            journal.cancelReservation(); acceptanceUnresolved = true
            throw result.failure ?: IllegalStateException("transform receipt unavailable")
        }
        val previous = lastTransformReceipt
        if (!receipt.isForOfferedBuffer(offered) || receipt.offeredPosition != 0 || receipt.offeredLimit != segment.sizeBytes ||
            receipt.consumedBytes < 0 || receipt.consumedBytes > segment.sizeBytes || receipt.consumedBytes % frameBytes != 0 ||
            offered.position() != receipt.consumedBytes || (previous != null && (!receipt.sameConverter(previous) || receipt.sequence <= previous.sequence))) {
            journal.cancelReservation(); acceptanceUnresolved = true
            throw IllegalStateException("transform receipt is not bound to this source segment")
        }
        lastTransformReceipt = receipt
        if (receipt.consumedBytes == 0 && receipt.before.generatedFrames == receipt.after.generatedFrames &&
            receipt.before.acceptedWireFrames == receipt.after.acceptedWireFrames) {
            journal.cancelReservation(); result.failure?.let { throw it }; return null
        }
        val binding = segment.occurrence
        try {
            journal.commit((binding as? PlayerPcmOccurrenceBinding.Native)?.occurrence, nativeBlock, dsdSpan,
                receipt.before, receipt.after, (binding as? PlayerPcmOccurrenceBinding.Stock)?.occurrenceToken,
                PcmFrameRange(segment.source.start, Math.addExact(segment.source.start, (receipt.consumedBytes / frameBytes).toLong()),
                    PcmFrameDomain.SOURCE, epoch), frontier = receipt.afterFrontier)
        } catch (failure: Throwable) {
            journal.cancelReservation(); acceptanceUnresolved = true; throw failure
        }
        if (receipt.consumedBytes == 0) { result.failure?.let { throw it }; return null }
        return PlayerPcmTransformOperation(this, segment, receipt, receipt.consumedBytes, result.failure).also {
            it.dependencyRecorded = true
            outstandingTransform = it
        }
    }

    /** Process a mapped whole-frame prefix while retaining its independent producer range. */
    @Synchronized fun processMappedIntoTransform(segment: PlayerPcmSegment, journal: PlayerPcmTransformDependencies,
        mapping: PlayerPcmFrameMapping, currentProgress: () -> dev.usbdac.PlayerPcmProgress,
        nativeBlock: NativePcmBlockKey? = null, dsdSpan: DsdConversionSpanKey? = null,
        process: (ByteBuffer) -> PlayerPcmProcessResult): PlayerPcmTransformOperation? {
        check(!revoked && !acceptanceUnresolved && startTrimRemaining == 0L && segments.peekFirst() === segment &&
            segment.active && outstandingOperation == null && outstandingTransform == null && outstandingContextual == null)
        require(mapping.inputFrameBytes == frameBytes)
        journal.compact(currentProgress())
        if (!journal.reserve()) return null
        val stage = free.pollFirst() ?: run { journal.cancelReservation(); return null }
        try {
            val count = minOf(segment.sizeBytes / frameBytes, BLOCK_BYTES / mapping.outputFrameBytes)
            stage.clear()
            repeat(count) { frame ->
                for (lane in mapping.wireToInput) {
                    repeat((mapping.outputSampleBytes - mapping.inputSampleBytes).coerceAtLeast(0)) { stage.put(0) }
                    val offset = segment.slotOffset + frame * frameBytes + lane * mapping.inputSampleBytes +
                        (mapping.inputSampleBytes - mapping.outputSampleBytes).coerceAtLeast(0)
                    repeat(minOf(mapping.inputSampleBytes, mapping.outputSampleBytes)) { stage.put(segment.slot.get(offset + it)) }
                }
            }
            stage.flip()
            val offered = stage.asReadOnlyBuffer()
            val offeredLimit = offered.limit()
            val result = try { process(offered) } catch (failure: Throwable) {
                journal.cancelReservation(); acceptanceUnresolved = true; throw failure
            }
            val receipt = result.receipt
            val previous = lastTransformReceipt
            if (receipt == null || !receipt.isForOfferedBuffer(offered) || receipt.offeredPosition != 0 || receipt.offeredLimit != offeredLimit ||
                receipt.consumedBytes !in 0..offeredLimit || receipt.consumedBytes % mapping.outputFrameBytes != 0 ||
                offered.position() != receipt.consumedBytes || (previous != null && (!receipt.sameConverter(previous) || receipt.sequence <= previous.sequence))) {
                journal.cancelReservation(); acceptanceUnresolved = true
                throw result.failure ?: IllegalStateException("mapped transform receipt is inconsistent")
            }
            lastTransformReceipt = receipt
            val sourceBytes = Math.multiplyExact(receipt.consumedBytes / mapping.outputFrameBytes, frameBytes)
            if (sourceBytes == 0 && receipt.before.generatedFrames == receipt.after.generatedFrames &&
                receipt.before.globalAcceptedWireFrames == receipt.after.globalAcceptedWireFrames) {
                journal.cancelReservation(); result.failure?.let { throw it }; return null
            }
            val binding = segment.occurrence
            try {
                journal.commit((binding as? PlayerPcmOccurrenceBinding.Native)?.occurrence, nativeBlock, dsdSpan,
                    receipt.before, receipt.after, (binding as? PlayerPcmOccurrenceBinding.Stock)?.occurrenceToken,
                    PcmFrameRange(segment.source.start, Math.addExact(segment.source.start, (sourceBytes / frameBytes).toLong()), PcmFrameDomain.SOURCE, epoch),
                    receipt.afterFrontier)
            } catch (failure: Throwable) { journal.cancelReservation(); acceptanceUnresolved = true; throw failure }
            if (sourceBytes == 0) { result.failure?.let { throw it }; return null }
            return PlayerPcmTransformOperation(this, segment, receipt, sourceBytes, result.failure).also {
                it.dependencyRecorded = true; outstandingTransform = it
            }
        } finally { free.addFirst(stage) }
    }

    /** A transform-independent retirement is valid only for an explicit whole-segment disposition. */
    @Synchronized fun retireFirst(segment: PlayerPcmSegment, disposition: PlayerPcmDisposition) {
        check(!revoked && !acceptanceUnresolved && segments.peekFirst() === segment && segment.active)
        val retiredBytes = when (disposition) {
            is PlayerPcmDisposition.IntentionalTrim -> {
                require(disposition.source == segment.source && segment.source.frames <= startTrimRemaining) {
                    "trim exceeds occurrence start-trim budget"
                }
                startTrimRemaining -= segment.source.frames
                segment.sizeBytes
            }
            is PlayerPcmDisposition.FramePreservingAcceptance -> {
                val operation = disposition.operation
                check(startTrimRemaining == 0L && operation.owner === this && operation.segment === segment &&
                    operation === outstandingOperation && !operation.consumed && operation.outputEpoch == physicalEpoch)
                val count = operation.sourceBytes
                val end = Math.addExact(segment.source.start, (count / frameBytes).toLong())
                require(disposition.source == PcmFrameRange(segment.source.start, end, PcmFrameDomain.SOURCE, epoch))
                operation.consumed = true
                outstandingOperation = null
                count
            }
            is PlayerPcmDisposition.ContextualPhysicalAcceptance -> {
                val operation = disposition.operation
                check(startTrimRemaining == 0L && operation.owner === this && operation.segment === segment &&
                    operation === outstandingContextual && !operation.consumed)
                val count = operation.sourceBytes
                val end = Math.addExact(segment.source.start, (count / frameBytes).toLong())
                require(disposition.source == PcmFrameRange(segment.source.start, end, PcmFrameDomain.SOURCE, epoch))
                operation.consumed = true; outstandingContextual = null
                count
            }
            is PlayerPcmDisposition.TransformIngestion -> {
                val operation = disposition.operation
                check(startTrimRemaining == 0L && operation.owner === this && operation.segment === segment &&
                    operation === outstandingTransform && !operation.consumed && operation.dependencyRecorded)
                val count = operation.sourceBytes
                val end = Math.addExact(segment.source.start, (count / frameBytes).toLong())
                require(disposition.source == PcmFrameRange(segment.source.start, end, PcmFrameDomain.SOURCE, epoch))
                operation.consumed = true
                outstandingTransform = null
                count
            }
        }
        val suffixSequence = if (retiredBytes < segment.sizeBytes) nextSequence else null
        val nextAfterSuffix = if (suffixSequence != null) Math.addExact(nextSequence, 1L) else nextSequence
        segments.removeFirst()
        slotWitnesses.remove(segment)?.revoke()
        segment.active = false
        ownedBytes = Math.subtractExact(ownedBytes, retiredBytes)
        if (retiredBytes == segment.sizeBytes) free.addLast(segment.slot)
        else {
            val sequence = checkNotNull(suffixSequence)
            nextSequence = nextAfterSuffix
            val sourceStart = Math.addExact(segment.source.start, (retiredBytes / frameBytes).toLong())
            segments.addFirst(PlayerPcmSegment(segment.occurrence, sequence,
                PcmFrameRange(sourceStart, segment.source.endExclusive, PcmFrameDomain.SOURCE, epoch),
                Math.addExact(segment.originalPosition, retiredBytes), segment.originalLimit, segment.originalBuffer, segment.slot,
                Math.addExact(segment.slotOffset, retiredBytes), segment.sizeBytes - retiredBytes))
        }
    }

    @Synchronized fun pending(): List<PlayerPcmSegment> = segments.toList()
    @Synchronized fun cancel() {
        revoked = true
        slotWitnesses.values.forEach { it.revoke() }; slotWitnesses.clear()
        retainedWitnesses.forEach { it.revoke() }; retainedWitnesses.clear()
        outstandingOperation?.consumed = true
        outstandingOperation = null
        outstandingTransform?.consumed = true
        outstandingTransform = null
        outstandingContextual?.consumed = true
        outstandingContextual = null
        contextualOfferRemaining = 0
        while (segments.isNotEmpty()) {
            val segment = segments.removeFirst()
            segment.active = false
            free.addLast(segment.slot)
        }
        ownedBytes = 0
    }
}
