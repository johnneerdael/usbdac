package dev.passage.profiles

import dev.usbdac.BitPerfectState
import dev.usbdac.DacErrorCode
import dev.usbdac.DacException
import dev.usbdac.PcmOutput
import dev.usbdac.WriteFormat
import java.nio.ByteBuffer
import java.util.concurrent.atomic.AtomicBoolean
import kotlin.math.pow
import kotlinx.coroutines.flow.MutableStateFlow
import kotlinx.coroutines.flow.StateFlow

/**
 * A [PcmOutput] that applies a [PassageProfile] before the target. It keeps the
 * target's frame counters and buffer depth; only sample values change.
 *
 * A disabled profile is a pass-through and keeps the target's bit-perfect
 * verdict. An enabled profile reports [BitPerfectState.NotVerified] because the
 * samples were changed; [transportBitPerfect] still exposes what the USB
 * transport itself says, for [PassageProfiles.describeSignalPath].
 */
public class ProfileOutput internal constructor(
    private val target: PcmOutput,
    public val format: WriteFormat,
    public val profile: PassageProfile,
    internal val processor: ProfileProcessor?,
    transport: StateFlow<BitPerfectState> = target.bitPerfect,
) : PcmOutput {
    private val lock = Any()
    private val closed = AtomicBoolean(false)
    private val pending: ByteBuffer = ByteBuffer.allocateDirect(CHUNK_BYTES).also { it.limit(0) }
    private val frameBytes: Int = format.bytesPerFrame
    private var draining = false
    private var targetDrained = false

    /** The transport's verdict, not the profile's and not a lower wrapper's conversion. */
    public val transportBitPerfect: StateFlow<BitPerfectState> = transport

    /** Always not verified while the profile is enabled: samples were changed. */
    override val bitPerfect: StateFlow<BitPerfectState> =
        if (processor != null) {
            MutableStateFlow<BitPerfectState>(
                BitPerfectState.NotVerified(
                    null,
                    "Personalized profile: ${profile.headphoneCorrection?.profileId ?: "profile"}",
                ),
            )
        } else {
            target.bitPerfect
        }

    /** The stages actually applied, or empty when the profile is disabled. */
    public val stages: List<ProfileStageInfo> get() = processor?.stages ?: emptyList()

    /** Live counters; null when the profile is disabled or the output is closed. */
    public fun stats(): ProfileStats? = if (closed.get()) null else processor?.stats()

    public val effectivePreampDb: Float get() = stats()?.effectivePreampDb ?: 0f
    public val peakGainDb: Float get() = stats()?.peakGainDb ?: 0f
    public val clippedSamples: Long get() = stats()?.clippedSamples ?: 0L
    public val invalidSamples: Long get() = stats()?.invalidSamples ?: 0L
    public val customized: Boolean get() = stats()?.customized ?: false
    public val bassBoostDb: Float get() = stats()?.bassBoostDb ?: 0f
    public val trebleBoostDb: Float get() = stats()?.trebleBoostDb ?: 0f
    public val requestedMaxGainDb: Float? get() = stats()?.requestedMaxGainDb
    public val clampedBands: Int get() = stats()?.clampedBands ?: 0

    /** The graph of the exact final cascade, including boosts and preamp. */
    public fun curve(points: Int = 128): ProfileCurve =
        if (closed.get()) flatCurve(points) else processor?.curve(points) ?: flatCurve(points)

    override fun write(buffer: ByteBuffer): Int = synchronized(lock) {
        checkOpen()
        if (draining) throw DacException(DacErrorCode.INVALID_STATE, "the output is drained; flush before writing")
        val processor = processor ?: return target.write(buffer)
        if (buffer.remaining() < frameBytes) return 0
        pumpPending()
        if (pending.hasRemaining()) return 0
        var total = 0
        while (buffer.remaining() >= frameBytes) {
            val room = target.writableBytes
            if (room < frameBytes) break
            val wanted = minOf(buffer.remaining(), room, CHUNK_BYTES)
            val take = wanted - wanted % frameBytes
            if (take <= 0) break
            pending.clear()
            val slice = buffer.duplicate().apply { limit(position() + take) }
            pending.put(slice)
            buffer.position(buffer.position() + take)
            pending.flip()
            val processed = processor.process(pending, 0, pending.limit())
            if (processed != pending.limit()) {
                throw DacException(DacErrorCode.INVALID_STATE, "profile processor returned an inconsistent byte count")
            }
            target.write(pending)
            total += take
            if (pending.hasRemaining()) break
        }
        total
    }

    override val writableBytes: Int
        get() = synchronized(lock) {
            if (closed.get() || draining) return 0
            if (processor == null) return target.writableBytes
            pumpPending()
            if (pending.hasRemaining()) 0 else target.writableBytes
        }

    override fun play(): Unit = synchronized(lock) {
        checkOpen()
        target.play()
    }

    override fun pause(): Unit = synchronized(lock) {
        checkOpen()
        target.pause()
    }

    override fun flush(): Unit = synchronized(lock) {
        checkOpen()
        processor?.reset()
        pending.limit(0)
        draining = false
        targetDrained = false
        target.flush()
    }

    override fun drain(): Unit = synchronized(lock) {
        checkOpen()
        if (processor == null) {
            target.drain()
            draining = true
            targetDrained = true
            return
        }
        draining = true
        pumpPending()
        if (!pending.hasRemaining() && !targetDrained) {
            target.drain()
            targetDrained = true
        }
    }

    override val isDrained: Boolean
        get() = synchronized(lock) {
            if (closed.get()) return false
            if (processor == null) return target.isDrained
            if (!draining) return false
            pumpPending()
            if (!pending.hasRemaining() && !targetDrained) {
                target.drain()
                targetDrained = true
            }
            targetDrained && !pending.hasRemaining() && target.isDrained
        }

    override val playedFrames: Long get() = target.playedFrames
    override val latencyFrames: Long
        get() = synchronized(lock) {
            target.latencyFrames + pending.remaining() / frameBytes
        }

    override fun close(): Unit {
        if (!closed.compareAndSet(false, true)) return
        try {
            processor?.close()
        } finally {
            target.close()
        }
    }

    private fun checkOpen() {
        if (closed.get()) throw DacException(DacErrorCode.INVALID_STATE, "the output is closed")
    }

    /** Give the target another chance to take audio it did not accept earlier. */
    private fun pumpPending() {
        if (pending.hasRemaining()) target.write(pending)
    }

    private fun flatCurve(points: Int): ProfileCurve {
        val count = points.coerceIn(2, 512)
        val frequencies = FloatArray(count) { index ->
            (20.0 * 1000.0.pow(index.toDouble() / (count - 1))).toFloat()
        }
        return ProfileCurve(
            frequenciesHz = frequencies,
            magnitudeDb = FloatArray(count),
            outputDb = FloatArray(count),
            effectivePreampDb = 0f,
            peakGainDb = 0f,
        )
    }

    private companion object {
        const val CHUNK_BYTES = 64 * 1024
    }
}
