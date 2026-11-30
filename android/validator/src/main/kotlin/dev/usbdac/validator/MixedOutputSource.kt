package dev.usbdac.validator

import android.os.SystemClock
import dev.usbdac.BitPerfectState
import dev.usbdac.PcmOutput
import dev.usbdac.StreamEncoding
import dev.usbdac.StreamRequest
import dev.usbdac.WriteFormat
import dev.usbdac.media3.OpenedOutput
import dev.usbdac.media3.OutputSource
import kotlinx.coroutines.flow.MutableStateFlow
import java.nio.ByteBuffer

/** Paced supplied target for one mixed Player; native byte comparison remains in the keyed observer. */
internal class MixedOutputSource : OutputSource {
    private var active = 0
    private var activeOutput: PcmOutput? = null
    private var activeBitDepth: Int? = null
    var maxActive = 0; private set
    var opens = 0; private set
    var closes = 0; private set
    var acceptedFrames = 0L; private set
    var attenuationRequested = false; private set
    var stockPcm16Frames = 0L; private set
    var stockPcm16Peak = 0; private set
    val encodings = mutableListOf<StreamEncoding>()
    data class Snapshot(val active: Int, val maxActive: Int, val opens: Int, val closes: Int,
        val acceptedFrames: Long, val stockPcm16Frames: Long, val stockPcm16Peak: Int,
        val attenuationRequested: Boolean, val encodings: List<StreamEncoding>, val activeBitDepth: Int?) {
        val retired: Boolean get() = active == 0 && opens == closes
    }
    @Synchronized fun snapshot() = Snapshot(active, maxActive, opens, closes, acceptedFrames, stockPcm16Frames,
        stockPcm16Peak, attenuationRequested, encodings.toList(), activeBitDepth)
    /** Never hold the outer monitor while entering a PcmOutput method. */
    fun playedFramesSnapshot(): Long? {
        val output = synchronized(this) { activeOutput } ?: return null
        val frames = output.playedFrames
        return synchronized(this) { if (activeOutput === output) frames else null }
    }
    @Synchronized override fun open(request: StreamRequest): OpenedOutput {
        check(request.sampleRate == 48000 && request.channels in 1..2 && request.bitDepth in setOf(16, 24, 32))
        check(request.encoding in setOf(StreamEncoding.PCM, StreamEncoding.PCM_FLOAT32))
        check(request.encoding != StreamEncoding.PCM_FLOAT32 || request.bitDepth == 32)
        check(active == 0) { "Overlapping mixed output leases" }
        active++; opens++; maxActive = maxOf(maxActive, active); encodings += request.encoding
        val format = WriteFormat(request.sampleRate, request.channels, request.bitDepth / 8, request.bitDepth, request.sampleRate, request.encoding)
        val output = object : PcmOutput {
            private var written = 0L; private var presented = 0L; private var playing = true; private var closed = false; private var eos = false
            private var tick = SystemClock.elapsedRealtimeNanos()
            private fun update() {
                val now = SystemClock.elapsedRealtimeNanos()
                if (playing) {
                    val elapsed = (now - tick).coerceAtLeast(0) * format.counterRateHz / 1_000_000_000L
                    val advanced = minOf(elapsed, written - presented); presented += advanced
                    tick = if (advanced == elapsed) tick + advanced * 1_000_000_000L / format.counterRateHz else now
                } else tick = now
            }
            @get:Synchronized override val writableBytes: Int get() { update(); return ((format.counterRateHz / 10 - (written - presented)).coerceAtLeast(0) * format.bytesPerFrame).toInt() }
            @Synchronized override fun write(buffer: ByteBuffer): Int {
                check(!closed && !eos); val count = minOf(buffer.remaining(), writableBytes, 4096) / format.bytesPerFrame * format.bytesPerFrame
                if (request.encoding == StreamEncoding.PCM && request.bitDepth == 16 && request.channels == 2) {
                    val sample = buffer.duplicate().order(java.nio.ByteOrder.LITTLE_ENDIAN).apply { limit(position() + count) }
                    var peak = 0
                    while (sample.remaining() >= 2) peak = maxOf(peak, kotlin.math.abs(sample.short.toInt()))
                    synchronized(this@MixedOutputSource) { stockPcm16Frames += count / format.bytesPerFrame; stockPcm16Peak = maxOf(stockPcm16Peak, peak) }
                }
                buffer.position(buffer.position() + count); written += count / format.bytesPerFrame
                synchronized(this@MixedOutputSource) { acceptedFrames += count / format.bytesPerFrame }
                return count
            }
            @Synchronized override fun play() { update(); playing = true; tick = SystemClock.elapsedRealtimeNanos() }
            @Synchronized override fun pause() { update(); playing = false }
            @Synchronized override fun flush() { written = 0; presented = 0; eos = false; tick = SystemClock.elapsedRealtimeNanos() }
            @Synchronized override fun drain() { eos = true }
            @get:Synchronized override val isDrained: Boolean get() { update(); return eos && written == presented }
            @get:Synchronized override val playedFrames: Long get() { update(); return presented }
            @get:Synchronized override val latencyFrames: Long get() { update(); return written - presented }
            override val bitPerfect = MutableStateFlow<BitPerfectState>(BitPerfectState.Unverifiable("silent keyed mixed reference"))
            @Synchronized override fun close() {
                if (!closed) { closed = true; synchronized(this@MixedOutputSource) { active--; closes++; activeOutput = null; activeBitDepth = null } }
            }
        }
        activeOutput = output; activeBitDepth = request.bitDepth
        return OpenedOutput(output, format, request)
    }
    override fun close(output: OpenedOutput) = output.output.close()
    override fun takeLookAgain() = false
    @Synchronized override fun setVolumeMultiplier(multiplier: Float) { if (multiplier < 1f) attenuationRequested = true }
}
