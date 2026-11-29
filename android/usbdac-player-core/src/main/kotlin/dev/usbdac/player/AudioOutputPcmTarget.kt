package dev.usbdac.player

import android.os.SystemClock
import androidx.annotation.RestrictTo
import androidx.media3.common.util.UnstableApi
import androidx.media3.exoplayer.audio.AudioOutput
import dev.usbdac.BitPerfectState
import dev.usbdac.DacErrorCode
import dev.usbdac.DacException
import dev.usbdac.PcmOutput
import dev.usbdac.WriteFormat
import java.nio.ByteBuffer
import java.nio.ByteOrder
import kotlinx.coroutines.flow.MutableStateFlow
import kotlinx.coroutines.flow.StateFlow

/** Read-only evidence from the exact provider-created track. Never exposes a write handle. */
@UnstableApi
@RestrictTo(RestrictTo.Scope.LIBRARY_GROUP)
interface AudioOutputPcmPhysicalReceipt {
    /** Unsigned 32-bit AudioTrack head, or null when it cannot be observed. */
    fun readRawHead(): Long?
    fun releaseProved(): Boolean
    fun admissionCurrent(): Boolean
    fun accepted(frames: Long) {}
    /** Called after the exact output flush succeeds; future writes require a new context epoch. */
    fun onFlush() {}
    /** Valid only for the exact just-completed guarded physical write. */
    fun provesWrite(buffer: ByteBuffer, before: Int, after: Int, failure: Throwable?): Boolean
    fun ownsEpoch(context: dev.usbdac.media3.PcmTargetWriteContext): Boolean
}

@UnstableApi
@RestrictTo(RestrictTo.Scope.LIBRARY_GROUP)
data class AudioOutputPcmWriteReceipt(val acceptedBytes: Int, val acceptanceCertain: Boolean, val failed: Boolean)

@UnstableApi
@RestrictTo(RestrictTo.Scope.LIBRARY_GROUP)
data class AudioOutputPcmSnapshot(val diagnosticEpoch: Long, val acceptedFrames: Long, val presentedFrames: Long?,
    val pendingFrames: Long, val acceptanceCertain: Boolean, val failed: Boolean, val draining: Boolean, val drained: Boolean)

/** One guarded AudioOutput, one bounded immutable retry buffer, one physical writer. */
@UnstableApi
@RestrictTo(RestrictTo.Scope.LIBRARY_GROUP)
class AudioOutputPcmTarget constructor(private val output: AudioOutput, val format: WriteFormat,
    private val physical: AudioOutputPcmPhysicalReceipt, private val onReleaseRequested: () -> Unit) : PcmOutput, dev.usbdac.media3.PlayerPcmOutputWriteContext {
    companion object {
        private val nextDiagnosticEpoch = java.util.concurrent.atomic.AtomicLong(0)
        private fun newDiagnosticEpoch(): Long = nextDiagnosticEpoch.updateAndGet { Math.addExact(it, 1) }
    }
    private var diagnosticEpoch = newDiagnosticEpoch()
    private val frameBytes = format.bytesPerFrame.also { require(it in 1..65536 && format.sampleRate > 0) }
    private val pending = ByteBuffer.allocateDirect(65536).order(ByteOrder.nativeOrder()).apply { limit(0) }
    private val perfect = MutableStateFlow<BitPerfectState>(BitPerfectState.NotVerified(null, "Android route, mixer and receiver presentation are not verified"))
    override val bitPerfect: StateFlow<BitPerfectState> get() = perfect
    private var binding: dev.usbdac.media3.PcmTargetWriteContext? = null
    private var pendingBinding: dev.usbdac.media3.PcmTargetWriteContext? = null
    private var failed = false
    private var pendingPts = 0L
    private var pendingFramesAccepted = 0L
    private var accepted = 0L
    private var lastRaw: Long? = null
    private var headWrap = 0L
    private var baseline = 0L
    private var played = 0L
    private var requireResetHead = false
    private var playing = false
    private var closed = false
    private var draining = false
    private var terminal = 0L
    private var drained = false
    private var drainActiveMs = 0L
    private var drainStartedMs: Long? = null
    private var stopSent = false
    var lastWriteReceipt: AudioOutputPcmWriteReceipt? = null
        private set

    @Synchronized override fun bindPlayerPcmWrite(value: dev.usbdac.media3.PcmTargetWriteContext) {
        check(!closed && !draining && !failed && value.storageAuthority == dev.usbdac.media3.PcmWriteStorageAuthority.LEDGER_OWNED &&
            value.frameBytes == frameBytes && value.sampleRate == format.sampleRate && physical.ownsEpoch(value))
        check(binding == null) { "Previous PCM write context was not consumed" }
        binding = value
    }
    private fun rawHead(): Long? {
        val raw = physical.readRawHead() ?: return null
        if (raw !in 0..0xffff_ffffL) throw DacException(DacErrorCode.INVALID_STATE, "invalid Android PCM playback head")
        if (requireResetHead) {
            if (raw != 0L) return null
            requireResetHead = false; lastRaw = 0; headWrap = 0; baseline = 0
        }
        val old = lastRaw
        if (old != null && raw < old) {
            if (old >= 0xc000_0000L && raw <= 0x3fff_ffffL) headWrap = Math.addExact(headWrap, 0x1_0000_0000L)
            else throw DacException(DacErrorCode.INVALID_STATE, "Android PCM playback head regressed")
        }
        lastRaw = raw
        val absolute = Math.addExact(headWrap, raw)
        val current = Math.subtractExact(absolute, baseline)
        if (current < played || current > accepted) throw DacException(DacErrorCode.INVALID_STATE, "Android PCM playback head is inconsistent")
        played = current
        return current
    }
    @Synchronized override fun pendingUnacceptedBytes(): Int = pending.remaining()
    @Synchronized fun snapshot(): AudioOutputPcmSnapshot? {
        if (closed || !physical.admissionCurrent()) return null
        val presented = if (drained) terminal else runCatching { rawHead() }.getOrNull()
        return AudioOutputPcmSnapshot(diagnosticEpoch, accepted, presented, (pending.remaining() / frameBytes).toLong(),
            !failed || lastWriteReceipt?.acceptanceCertain == true, failed, draining, drained)
    }
    @Synchronized override fun lastPlayerPhysicalWrite(): dev.usbdac.media3.PcmPhysicalWriteResult? =
        lastWriteReceipt?.let { dev.usbdac.media3.PcmPhysicalWriteResult(it.acceptedBytes, it.acceptanceCertain, it.failed) }
    @Synchronized override fun write(buffer: ByteBuffer): Int {
        lastWriteReceipt = null
        check(!closed && !draining && !failed)
        if (!physical.admissionCurrent()) { failed = true; throw DacException(DacErrorCode.INVALID_STATE, "Android PCM admission expired") }
        val current = checkNotNull(binding) { "PCM write lacks ledger authority" }; binding = null
        require(current.matchesOfferedBuffer(buffer) && buffer.remaining() % frameBytes == 0)
        if (requireResetHead && rawHead() == null) return 0
        if (!pending.hasRemaining()) {
            val bytes = minOf(buffer.remaining(), pending.capacity()) / frameBytes * frameBytes
            if (bytes == 0) return 0
            check(bytes / frameBytes <= current.offeredFrames)
            pending.clear(); pending.put(buffer.duplicate().apply { limit(position() + bytes) }); pending.flip()
            pendingBinding = current; pendingPts = current.presentationTimeUs; pendingFramesAccepted = 0
        } else {
            val original = checkNotNull(pendingBinding)
            check(current.matchesPending(original, pendingFramesAccepted)) { "PCM retry identity changed" }
            check(buffer.remaining() >= pending.remaining()) { "PCM retry suffix shortened" }
            val copy = buffer.duplicate(); val retained = pending.asReadOnlyBuffer()
            while (retained.hasRemaining()) check(copy.get() == retained.get()) { "PCM retry bytes changed" }
        }
        val before = pending.position(); val limit = pending.limit(); var success = false; var failure: Throwable? = null
        try { success = output.write(pending, 1, pendingPts) } catch (error: Throwable) { failure = error }
        val delta = pending.position() - before
        val certain = pending.limit() == limit && delta >= 0 && delta <= limit - before && delta % frameBytes == 0 &&
            if (failure == null) success == !pending.hasRemaining() else runCatching { physical.provesWrite(pending, before, pending.position(), failure) }.getOrDefault(false)
        if (!certain || delta > buffer.remaining()) {
            failed = true; lastWriteReceipt = AudioOutputPcmWriteReceipt(0, false, true)
            throw DacException(DacErrorCode.INVALID_STATE, "Android PCM physical acceptance is uncertain", failure)
        }
        buffer.position(buffer.position() + delta)
        val frames = delta / frameBytes
        try { accepted = Math.addExact(accepted, frames.toLong()); pendingFramesAccepted = Math.addExact(pendingFramesAccepted, frames.toLong()) }
        catch (error: ArithmeticException) { failed = true; lastWriteReceipt = AudioOutputPcmWriteReceipt(delta, false, true); throw error }
        try { if (frames > 0) physical.accepted(frames.toLong()) } catch (error: Throwable) {
            failed = true; lastWriteReceipt = AudioOutputPcmWriteReceipt(delta, true, true)
            throw DacException(DacErrorCode.INVALID_STATE, "Android PCM acceptance observation failed", error)
        }
        lastWriteReceipt = AudioOutputPcmWriteReceipt(delta, true, failure != null)
        if (!pending.hasRemaining()) { pendingBinding = null; pendingFramesAccepted = 0 }
        if (failure != null) { failed = true; throw DacException(DacErrorCode.TRANSFER, "Android PCM output write failed", failure) }
        return delta
    }
    @get:Synchronized override val writableBytes: Int get() {
        if (closed || draining || failed) return 0
        if (pending.hasRemaining()) return pending.remaining()
        val head = rawHead() ?: return 0
        val queued = (accepted - head).coerceAtLeast(0)
        val free = (output.bufferSizeInFrames - queued).coerceAtLeast(0)
        return (minOf((65536 / frameBytes).toLong(), free) * frameBytes).toInt()
    }
    @Synchronized override fun play() { check(!closed && !failed); if (!playing) { output.play(); playing = true; if (draining) drainStartedMs = SystemClock.elapsedRealtime() } }
    @Synchronized override fun pause() { if (!closed && playing) { output.pause(); playing = false; drainStartedMs?.let { drainActiveMs += SystemClock.elapsedRealtime() - it }; drainStartedMs = null } }
    @Synchronized override fun drain() {
        check(!closed && !failed && !pending.hasRemaining() && binding == null)
        if (!draining) { draining = true; terminal = accepted; if (playing) drainStartedMs = SystemClock.elapsedRealtime() }
    }
    @get:Synchronized override val isDrained: Boolean get() {
        if (!draining || failed) return false
        if (drained) return true
        if (terminal == 0L || playing && rawHead()?.let { it >= terminal } == true) {
            if (!stopSent) { output.stop(); stopSent = true }
            drained = true; drainStartedMs = null; return true
        }
        val elapsed = drainActiveMs + (drainStartedMs?.let { SystemClock.elapsedRealtime() - it } ?: 0)
        if (elapsed >= 5000) throw DacException(DacErrorCode.RECONFIGURE_DRAIN_TIMEOUT, "Android PCM drain did not reach its actual terminal frame")
        return false
    }
    @get:Synchronized override val playedFrames: Long get() = if (drained) terminal else rawHead() ?: played
    @get:Synchronized override val latencyFrames: Long get() = (accepted - playedFrames).coerceAtLeast(0)
    @Synchronized override fun flush() {
        check(!closed && !failed); output.pause(); output.flush(); physical.onFlush(); pending.clear(); pending.limit(0); binding = null; pendingBinding = null
        diagnosticEpoch = newDiagnosticEpoch()
        accepted = 0; played = 0; lastRaw = null; headWrap = 0; baseline = 0; requireResetHead = true
        draining = false; drained = false; terminal = 0; stopSent = false; drainActiveMs = 0; drainStartedMs = null
        if (playing) output.play()
    }
    @Synchronized fun retirementProved(): Boolean = closed && physical.releaseProved()
    @Synchronized override fun close() { if (!closed) { closed = true; binding = null; try { output.release() } finally { onReleaseRequested() } } }
}
