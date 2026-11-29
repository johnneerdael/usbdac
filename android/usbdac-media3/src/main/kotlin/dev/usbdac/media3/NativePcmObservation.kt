package dev.usbdac.media3

import androidx.media3.common.util.UnstableApi
import androidx.media3.exoplayer.source.MediaSource
import java.nio.ByteBuffer
import java.util.ArrayDeque
import java.util.concurrent.atomic.AtomicBoolean

/** The actual routed occurrence and selected track; never inferred from a media ID or current UI index. */
@UnstableApi
data class NativePcmOccurrence(
    val observerToken: String,
    val occurrenceToken: String,
    val queueOccurrenceToken: String,
    val periodId: MediaSource.MediaPeriodId,
    val trackId: String?,
    val seekGeneration: Long,
    val descriptorRevision: Long,
)

/** Optional capability forwarded by the admission wrapper without exposing its underlying stream. */
@UnstableApi
interface NativeOccurrenceStream { fun nativeOccurrence(): NativePcmOccurrence? }

/** Optional period-backed decoder retirement; owner release remains a separate lifecycle. */
@UnstableApi
interface NativeBackendRetirementStream : NativeOccurrenceStream {
    fun markBackendOccurrenceAdmitted(expected: NativePcmOccurrence): Boolean
    fun requestBackendRetirement(expected: NativePcmOccurrence): Boolean
    fun backendRetired(expected: NativePcmOccurrence): Boolean
    fun backendRetirementPending(expected: NativePcmOccurrence): Boolean
    fun claimBackendHandoff(expected: NativePcmOccurrence): NativeBackendHandoff
    fun authorizeBackendReselection(expected: NativePcmOccurrence): Boolean
    fun activateBackend(expected: NativePcmOccurrence): Boolean
    fun cancelPendingBackendRetirement(expected: NativePcmOccurrence): Boolean
}

@UnstableApi
enum class NativeBackendHandoff { CLAIMED, WAITING, RESELECTED, STALE }

/** Numeric identity of each four-byte producer sample, independent of source precision. */
@UnstableApi
enum class NativePcmNumericKind { SIGNED_MSB_INT32, IEEE_FLOAT32 }
@UnstableApi
enum class NativePcmSpanKind { NONE, VERIFIED_CODING_GROUP, RENDERED_ENGINE_SPAN }

@UnstableApi
data class NativePcmBlockKey(
    val occurrence: NativePcmOccurrence,
    val sequence: Long,
    val sourceFrameStart: Long,
    val frameCount: Int,
    val sourceValidBits: Int,
    val sampleRate: Int,
    val channels: Int,
    val sourcePts: Long,
    val timeBaseNumerator: Int,
    val timeBaseDenominator: Int,
    val numericKind: NativePcmNumericKind = NativePcmNumericKind.SIGNED_MSB_INT32,
    val verifiedGroupStart: Long? = null,
    val verifiedGroupFrames: Int? = null,
    val spanKind: NativePcmSpanKind = NativePcmSpanKind.NONE,
    val renderedSpanStart: Long? = null,
    val renderedSpanFrames: Int? = null,
)

@UnstableApi
data class NativePcmDescriptor(val codec: String, val container: String, val sourceValidBits: Int, val storageBits: Int,
    val sampleRate: Int, val channels: Int, val validFrames: Long?, val leadingTrimFrames: Long,
    val nominalTailFrames: Long, val trimOwner: String, val channelLayoutEvidence: String = "UNKNOWN_COUNT_ONLY",
    val numericKind: NativePcmNumericKind = NativePcmNumericKind.SIGNED_MSB_INT32,
    val floatNormExp: Int? = null, val normalizationApplied: Boolean = false,
    val backendId: String? = null, val nativeMode: Int? = null, val fidelity: String? = null,
    val channelIdentities: List<Int> = emptyList(), val associationId: String? = null,
    val origin: String = "ENCODED_NATIVE", val sourcePrecisionBits: Int? = sourceValidBits,
    val lengthAccuracy: String = "EXACT_KNOWN", val renderFrameLimit: Long? = null,
    val estimatedDurationUs: Long? = null, val engineVersion: String? = null, val settingsIdentity: String? = null,
    val seekMethod: String = "NATIVE_GROUP", val sourceTracks: Int? = null, val sourceSampleCount: Int? = null, val sourceTitle: String? = null)

@UnstableApi
sealed interface NativePcmEvent {
    val id: Long
    data class Normalized(override val id: Long, val key: NativePcmBlockKey, val pcm: ByteBuffer) : NativePcmEvent
    data class Accepted(override val id: Long, val key: NativePcmBlockKey, val firstFrame: Long,
        val attemptedFrames: Int, val acceptedFrames: Int, val pcm: ByteBuffer) : NativePcmEvent
    data class Retired(override val id: Long, val key: NativePcmBlockKey, val stagedFrames: Int,
        val acceptedFrames: Int, val discardedFrames: Int?, val acceptanceCertain: Boolean, val reason: String) : NativePcmEvent
    data class Source(override val id: Long, val occurrence: NativePcmOccurrence, val state: String, val detail: String) : NativePcmEvent
    data class Descriptor(override val id: Long, val occurrence: NativePcmOccurrence, val descriptor: NativePcmDescriptor) : NativePcmEvent
    data class Eos(override val id: Long, val occurrence: NativePcmOccurrence, val emittedFrames: Long) : NativePcmEvent
}

/** Per-playback nonblocking channel. The consumer performs comparisons off the playback thread. */
@UnstableApi
class NativePcmObservationChannel(val observerToken: String, private val capacityBytes: Int = 4 * 1024 * 1024,
    private val maxEvents: Int = 4096) {
    init { require(observerToken.isNotBlank() && observerToken.length <= 128 && capacityBytes in 1..4 * 1024 * 1024 && maxEvents in 8..4096) }
    class Lease internal constructor(val id: Long) { internal val acknowledged = AtomicBoolean(false); fun isAcknowledged() = acknowledged.get() }
    class Reservation internal constructor(internal val owner: NativePcmObservationChannel, internal val key: NativePcmBlockKey, internal val first: Long,
        internal val attempted: Int, internal val frameBytes: Int, internal val offered: ByteArray) {
        internal val completed = AtomicBoolean(false)
    }
    private data class Entry(val event: NativePcmEvent, val bytes: Int, val lease: Lease)
    private val occurrences = mutableMapOf<String, NativePcmOccurrence>()
    private val pending = ArrayDeque<Entry>()
    private val available = java.util.concurrent.Semaphore(0)
    private val outstanding = mutableMapOf<Long, Entry>()
    private var next = 0L
    private var used = 0
    private var closed = false
    private var failed: String? = null
    private val reservedRetirements = mutableSetOf<NativePcmBlockKey>()
    private var reservedAccepted = 0
    @Synchronized fun registerOccurrence(occurrence: NativePcmOccurrence) {
        require(!closed && occurrence.observerToken == observerToken && occurrence.trackId == null)
        check(occurrences.size < 4096) { "Occurrence registry limit" }
        check(occurrences.putIfAbsent(occurrence.occurrenceToken, occurrence) == null) { "Duplicate occurrence token" }
    }
    @Synchronized fun isRegistered(occurrence: NativePcmOccurrence): Boolean {
        val original = occurrences[occurrence.occurrenceToken] ?: return false
        return original.observerToken == occurrence.observerToken && original.queueOccurrenceToken == occurrence.queueOccurrenceToken && original.periodId == occurrence.periodId
    }
    @Synchronized fun failure(): String? = failed
    @Synchronized fun fail(reason: String) { if (failed == null) failed = reason }
    private fun checkToken(key: NativePcmBlockKey) {
        require(key.occurrence.observerToken == observerToken && isRegistered(key.occurrence) && !key.occurrence.trackId.isNullOrBlank()) { "Unregistered observation occurrence" }
        require((key.verifiedGroupStart == null) == (key.verifiedGroupFrames == null))
        if (key.verifiedGroupStart != null && key.verifiedGroupFrames != null)
            require(key.verifiedGroupStart >= 0 && key.verifiedGroupFrames > 0 && key.sourceFrameStart >= key.verifiedGroupStart &&
                key.sourceFrameStart - key.verifiedGroupStart <= key.verifiedGroupFrames.toLong() - key.frameCount)
        require((key.renderedSpanStart == null) == (key.renderedSpanFrames == null))
        if (key.renderedSpanStart != null && key.renderedSpanFrames != null)
            require(key.renderedSpanStart >= 0 && key.renderedSpanFrames > 0 && key.sourceFrameStart >= key.renderedSpanStart &&
                key.sourceFrameStart - key.renderedSpanStart <= key.renderedSpanFrames.toLong() - key.frameCount)
        when (key.spanKind) {
            NativePcmSpanKind.NONE -> require(key.verifiedGroupStart == null && key.renderedSpanStart == null)
            NativePcmSpanKind.VERIFIED_CODING_GROUP -> require(key.verifiedGroupStart != null && key.renderedSpanStart == null)
            NativePcmSpanKind.RENDERED_ENGINE_SPAN -> require(key.verifiedGroupStart == null && key.renderedSpanStart != null)
        }
    }
    @Synchronized fun reserveRetirement(key: NativePcmBlockKey): Boolean {
        checkToken(key)
        if (closed || failed != null || pending.size + outstanding.size + reservedRetirements.size + reservedAccepted >= maxEvents) return false
        check(reservedRetirements.add(key)) { "Block already reserved" }; return true
    }
    @Synchronized fun hasRetirement(key: NativePcmBlockKey): Boolean { checkToken(key); return key in reservedRetirements }
    @Synchronized fun offerSource(occurrence: NativePcmOccurrence, state: String, detail: String): Boolean {
        require(occurrence.observerToken == observerToken && isRegistered(occurrence) && state.length <= 128 && detail.length <= 1024)
        return enqueue(0) { NativePcmEvent.Source(it, occurrence, state, detail) } != null
    }
    @Synchronized fun offerDescriptor(occurrence: NativePcmOccurrence, descriptor: NativePcmDescriptor): Boolean {
        require(occurrence.observerToken == observerToken && isRegistered(occurrence) && !occurrence.trackId.isNullOrBlank())
        return enqueue(0) { NativePcmEvent.Descriptor(it, occurrence, descriptor) } != null
    }
    @Synchronized fun offerEos(occurrence: NativePcmOccurrence, emittedFrames: Long): Boolean {
        require(occurrence.observerToken == observerToken && isRegistered(occurrence) && !occurrence.trackId.isNullOrBlank() && emittedFrames >= 0)
        return enqueue(0) { NativePcmEvent.Eos(it, occurrence, emittedFrames) } != null
    }
    @Synchronized fun offerNormalized(key: NativePcmBlockKey, data: ByteBuffer): Lease? {
        checkToken(key)
        require(key.frameCount > 0 && key.channels in 1..2 && data.remaining().toLong() == key.frameCount.toLong() * key.channels * 4)
        val view = data.asReadOnlyBuffer()
        if (view.remaining() > capacityBytes) { fail("Normalized block exceeds observation capacity"); return null }
        return enqueue(view.remaining()) { NativePcmEvent.Normalized(it, key, view) }
    }
    /** Reserve/copy an attempted producer slice before its backing buffer can be compacted. */
    @Synchronized fun reserveAccepted(key: NativePcmBlockKey, first: Long, attemptedFrames: Int,
        frameBytes: Int, offered: ByteBuffer): Reservation? {
        checkToken(key)
        require(attemptedFrames >= 0 && frameBytes > 0 && offered.remaining() == Math.multiplyExact(attemptedFrames, frameBytes))
        if (offered.remaining() > capacityBytes) { fail("Accepted slice exceeds observation capacity"); return null }
        if (closed || failed != null || offered.remaining() > capacityBytes - used || pending.size + outstanding.size + reservedRetirements.size + reservedAccepted >= maxEvents) return null
        val copy = ByteArray(offered.remaining()); offered.duplicate().get(copy); used += copy.size; reservedAccepted++
        return Reservation(this, key, first, attemptedFrames, frameBytes, copy)
    }
    @Synchronized fun cancel(reservation: Reservation) {
        require(reservation.owner === this); checkToken(reservation.key)
        check(reservation.completed.compareAndSet(false, true)); used -= reservation.offered.size; reservedAccepted--
    }
    @Synchronized fun commit(reservation: Reservation, acceptedFrames: Int): Boolean {
        require(reservation.owner === this); checkToken(reservation.key)
        require(acceptedFrames in 0..reservation.attempted)
        check(reservation.completed.compareAndSet(false, true)); reservedAccepted--
        val accepted = Math.multiplyExact(acceptedFrames, reservation.frameBytes)
        // The accepted view retains the entire offered backing array until acknowledgement.
        val id = ++next; val lease = Lease(id)
        val view = ByteBuffer.wrap(reservation.offered, 0, accepted).slice().asReadOnlyBuffer()
        pending.addLast(Entry(NativePcmEvent.Accepted(id, reservation.key, reservation.first, reservation.attempted, acceptedFrames, view), reservation.offered.size, lease))
        available.release(); return true
    }
    @Synchronized fun retire(key: NativePcmBlockKey, staged: Int, accepted: Int, reason: String, acceptanceCertain: Boolean = true) {
        checkToken(key)
        check(reservedRetirements.remove(key)) { "Block has no retirement reservation" }
        require(staged >= accepted && staged <= key.frameCount && accepted >= 0)
        val id = ++next; val lease = Lease(id)
        pending.addLast(Entry(NativePcmEvent.Retired(id, key, staged, accepted, if (acceptanceCertain) key.frameCount - accepted else null, acceptanceCertain, reason), 0, lease))
        available.release()
    }
    fun poll(): NativePcmEvent? {
        if (!available.tryAcquire()) return null
        return takeAcquired()
    }
    fun awaitEvent(timeoutMs: Long): NativePcmEvent? {
        require(timeoutMs >= 0)
        if (!available.tryAcquire(timeoutMs, java.util.concurrent.TimeUnit.MILLISECONDS)) return null
        return takeAcquired()
    }
    @Synchronized private fun takeAcquired(): NativePcmEvent? {
        val entry = pending.pollFirst() ?: return null
        outstanding[entry.lease.id] = entry
        return entry.event
    }
    @Synchronized fun acknowledge(event: NativePcmEvent) {
        val entry = outstanding[event.id] ?: throw IllegalArgumentException("Unknown observation lease")
        require(entry.event === event) { "Observation belongs to another channel" }
        outstanding.remove(event.id)
        used -= entry.bytes; entry.lease.acknowledged.set(true)
    }
    @Synchronized fun isDrained(): Boolean = pending.isEmpty() && outstanding.isEmpty() && reservedRetirements.isEmpty() && reservedAccepted == 0 && used == 0
    @Synchronized fun close() { if (closed) return; closed = true; if (!isDrained()) fail("Observer closed with outstanding work"); available.release() }
    private inline fun enqueue(bytes: Int, make: (Long) -> NativePcmEvent): Lease? {
        if (closed || failed != null || bytes > capacityBytes - used || pending.size + outstanding.size + reservedRetirements.size + reservedAccepted >= maxEvents) return null
        val id = ++next; val lease = Lease(id); used += bytes
        pending.addLast(Entry(make(id), bytes, lease)); available.release(); return lease
    }
}

/** Explicitly forwarded only through the PCM policy/lease wrappers. */
@UnstableApi
interface NativePcmKeyedSink {
    fun supportsNativePcmKeys(): Boolean
    fun beginNativePcmBlock(key: NativePcmBlockKey, channel: NativePcmObservationChannel, buffer: ByteBuffer): Boolean
}
