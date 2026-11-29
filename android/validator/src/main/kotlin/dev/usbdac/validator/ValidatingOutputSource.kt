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
import java.nio.ByteOrder
import java.security.MessageDigest

/** Silent bounded target. Comparison follows bytes actually accepted, never submitted bytes. */
internal class ValidatingOutputSource(private val reference: ReferenceCorpus.Case, private val compareExact: Boolean = true) : OutputSource {
    @Volatile var error: String? = null
        private set
    @Volatile var acceptedFrames: Long = 0
        private set
    @Volatile var openAttempts = 0
        private set
    @Volatile var everOpened = false
        private set
    @Volatile var closed = false
        private set
    @Volatile var drained = false
        private set
    data class Epoch(val startFrame: Int, val repetitions: Int, val samples: Long, val digest: String, val error: String?)
    private var epochStart = 0
    private var sampleIndex = 0L
    private var epochError: String? = null
    private var digest = MessageDigest.getInstance("SHA-256")
    private val finishedEpochs = mutableListOf<Epoch>()
    private var repetitions = 1
    private var pendingEpoch: Pair<Int, Int>? = null
    /** Queue the expected post-seek offset; only flush on the playback thread activates it. */
    @Synchronized fun requestEpoch(frame: Int, repetitions: Int = 1) {
        require(frame in 0..reference.frames && repetitions in 1..2 && (repetitions == 1 || frame == 0))
        check(pendingEpoch == null)
        pendingEpoch = frame to repetitions
    }
    @Synchronized private fun finishEpoch() {
        val hash = digest.digest().joinToString("") { "%02x".format(it.toInt() and 255) }
        finishedEpochs.add(Epoch(epochStart, repetitions, sampleIndex, hash, epochError))
        digest = MessageDigest.getInstance("SHA-256")
    }
    @Synchronized fun applyPendingEpoch() {
        val next = pendingEpoch ?: return
        finishEpoch()
        epochStart = next.first; repetitions = next.second; sampleIndex = 0; epochError = null; pendingEpoch = null
    }
    @Synchronized fun epochs(): List<Epoch> {
        val hash = (digest.clone() as MessageDigest).digest().joinToString("") { "%02x".format(it.toInt() and 255) }
        return finishedEpochs.toList() + Epoch(epochStart, repetitions, sampleIndex, hash, epochError)
    }
    @Synchronized fun fullReferenceMatches(): Boolean = compareExact && epochs().any {
        it.startFrame == 0 && it.samples == reference.frames.toLong() * reference.channels &&
            it.error == null && it.digest == reference.referenceSha256
    }
    @Synchronized fun compare(bytes: ByteBuffer) {
        digest.update(bytes.duplicate())
        val samples = bytes.order(ByteOrder.LITTLE_ENDIAN)
        while (samples.remaining() >= 4) {
            val actual = samples.int
            val logicalFrame = epochStart.toLong() + sampleIndex / reference.channels
            val frame = if (repetitions > 1) (logicalFrame % reference.frames).toInt() else logicalFrame.coerceAtMost(Int.MAX_VALUE.toLong()).toInt()
            val channel = (sampleIndex % reference.channels).toInt()
            if (logicalFrame >= reference.frames.toLong() * repetitions || (compareExact && !(reference.renderedTracker && reference.expectedPcm == null) && actual != reference.sample(frame, channel))) {
                if (epochError == null) epochError = "Mismatch at frame $frame channel $channel"
                if (error == null) error = epochError
            }
            sampleIndex++
        }
    }
    override fun open(request: StreamRequest): OpenedOutput {
        openAttempts++
        closed = false; drained = false
        check(request.sampleRate == reference.sampleRate && request.channels == reference.channels && request.bitDepth == 32 &&
            request.encoding == (if (reference.numericKind == ReferenceCorpus.NumericKind.IEEE_FLOAT32) StreamEncoding.PCM_FLOAT32 else StreamEncoding.PCM)) { "Unexpected request: $request" }
        val format = WriteFormat(request.sampleRate, request.channels, 4, 32, request.sampleRate, request.encoding)
        val output = object : PcmOutput {
            private var written = 0L
            private var presented = 0L
            private var playing = true
            private var isClosed = false
            private var eos = false
            private var tick = SystemClock.elapsedRealtimeNanos()
            private fun update() {
                val now = SystemClock.elapsedRealtimeNanos()
                if (playing) {
                    val elapsed = (now - tick).coerceAtLeast(0) * format.counterRateHz / 1_000_000_000L
                    val advanced = minOf(elapsed, written - presented)
                    presented += advanced
                    tick = if (advanced == elapsed) tick + advanced * 1_000_000_000L / format.counterRateHz else now
                } else tick = now
            }
            @get:Synchronized override val writableBytes: Int get() {
                update()
                return ((format.counterRateHz / 10 - (written - presented)).coerceAtLeast(0) * format.bytesPerFrame).toInt()
            }
            @Synchronized override fun write(buffer: ByteBuffer): Int {
                check(!isClosed && !eos)
                drained = false
                val count = minOf(buffer.remaining(), writableBytes, 4096) / format.bytesPerFrame * format.bytesPerFrame
                val view = buffer.duplicate().apply { limit(position() + count) }
                compare(view)
                buffer.position(buffer.position() + count)
                written += count / format.bytesPerFrame
                acceptedFrames += count / format.bytesPerFrame
                return count
            }
            @Synchronized override fun play() { update(); playing = true; tick = SystemClock.elapsedRealtimeNanos() }
            @Synchronized override fun pause() { update(); playing = false }
            @Synchronized override fun flush() { applyPendingEpoch(); drained = false; written = 0; presented = 0; eos = false; tick = SystemClock.elapsedRealtimeNanos() }
            @Synchronized override fun drain() { eos = true }
            @get:Synchronized override val isDrained: Boolean get() { update(); return (eos && written == presented).also { if (it) drained = true } }
            @get:Synchronized override val playedFrames: Long get() { update(); return presented }
            @get:Synchronized override val latencyFrames: Long get() { update(); return written - presented }
            override val bitPerfect = MutableStateFlow<BitPerfectState>(BitPerfectState.Unverifiable("silent reference comparison"))
            @Synchronized override fun close() { if (!isClosed) { update(); if (eos && presented == written) drained = true; isClosed = true; closed = true } }
        }
        return OpenedOutput(output, format, request).also { everOpened = true }
    }
    override fun close(output: OpenedOutput) = output.output.close()
    override fun takeLookAgain() = false
    @Volatile var attenuationRequested = false
        private set
    override fun setVolumeMultiplier(multiplier: Float) { if (multiplier < 1f) attenuationRequested = true }
}
