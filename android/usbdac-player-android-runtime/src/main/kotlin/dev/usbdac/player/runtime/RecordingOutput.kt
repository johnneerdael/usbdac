package dev.usbdac.player.runtime

import dev.usbdac.BitPerfectState
import dev.usbdac.PcmOutput
import dev.usbdac.StreamEncoding
import dev.usbdac.StreamRequest
import dev.usbdac.WriteFormat
import dev.usbdac.media3.OpenedOutput
import dev.usbdac.media3.OutputFormatSupport
import dev.usbdac.media3.OutputSource
import dev.usbdac.media3.OutputSupport
import kotlinx.coroutines.flow.MutableStateFlow
import java.nio.ByteBuffer

/** Bounded recording output. Reading it is an explicit internal test/consumer operation. */
internal class RecordingOutput : OutputSource, dev.usbdac.player.PlaybackRetirementRegistryConsumer {
    private var outputTicket: dev.usbdac.player.PlaybackRetirementTicket? = null
    private var payloadTicket: dev.usbdac.player.PlaybackRetirementTicket? = null
    private var releaseRequested = false
    override fun bindPlaybackRetirement(registry: dev.usbdac.player.PlaybackRetirementRegistry) = synchronized(lock) {
        check(outputTicket == null && payloadTicket == null)
        outputTicket = registry.register("AUDIO_OUTPUT")
        payloadTicket = registry.register("RECORDING_PAYLOAD")
    }
    override fun onPlaybackReleaseRequested() = synchronized(lock) {
        releaseRequested = true; outputTicket?.releaseRequested(); payloadTicket?.releaseRequested()
        if (current == null) outputTicket?.quiescent()
    }
    fun markPayloadRetired() = synchronized(lock) {
        check(releaseRequested && current == null && used == 0)
        payloadTicket?.quiescent()
    }
    private val lock = Any()
    private val bytes = ByteArray(1024 * 1024)
    private var readAt = 0
    private var used = 0
    private var current: Recorder? = null
    override fun formatSupport(request: StreamRequest): OutputSupport = OutputSupport(
        if (request.encoding == StreamEncoding.PCM && request.bitDepth == 32) OutputFormatSupport.DIRECT else OutputFormatSupport.UNSUPPORTED,
        request,
    )
    override fun open(request: StreamRequest): OpenedOutput = synchronized(lock) {
        require(request.encoding == StreamEncoding.PCM && request.bitDepth == 32 && request.channels > 0 && request.sampleRate > 0)
        check(current == null)
        val format = WriteFormat(request.sampleRate, request.channels, 4, 32, request.sampleRate)
        val output = Recorder(format.bytesPerFrame)
        current = output
        OpenedOutput(output, format, request)
    }
    override fun close(output: OpenedOutput) = synchronized(lock) {
        check(output.output === current)
        try { current?.close(); current = null; if (releaseRequested) outputTicket?.quiescent() }
        catch (error: Throwable) { outputTicket?.failed("recording close failed: ${error.javaClass.simpleName}"); throw error }
    }
    override fun takeLookAgain() = false
    override fun setVolumeMultiplier(multiplier: Float) = Unit
    fun read(maxBytes: Int): ByteArray = synchronized(lock) {
        require(maxBytes in 1..65536)
        val count = minOf(maxBytes, used)
        ByteArray(count).also { out ->
            for (i in 0 until count) out[i] = bytes[(readAt + i) % bytes.size]
            readAt = (readAt + count) % bytes.size
            used -= count
        }
    }
    /** Valid only after player release: the output must have closed and all recorded bytes been collected. */
    fun canDispose(): Boolean = synchronized(lock) { current == null && used == 0 }
    private inner class Recorder(private val frameBytes: Int) : PcmOutput {
        private var closed = false
        private var draining = false
        private var frames = 0L
        override val bitPerfect = MutableStateFlow<BitPerfectState>(BitPerfectState.Unverifiable("recorded software output"))
        override fun write(buffer: ByteBuffer): Int = synchronized(lock) {
            check(!closed && !draining)
            val count = minOf(buffer.remaining(), bytes.size - used) / frameBytes * frameBytes
            for (i in 0 until count) bytes[(readAt + used + i) % bytes.size] = buffer.get()
            used += count
            frames = Math.addExact(frames, (count / frameBytes).toLong())
            count
        }
        override val writableBytes: Int get() = synchronized(lock) { (bytes.size - used) / frameBytes * frameBytes }
        override fun play() = Unit
        override fun pause() = Unit
        // Already recorded bytes remain owned by the reader across flush; only the output clock resets.
        override fun flush() = synchronized(lock) { frames = 0; draining = false }
        override fun drain() = synchronized(lock) { draining = true }
        override val isDrained: Boolean get() = synchronized(lock) { draining }
        override val playedFrames: Long get() = synchronized(lock) { frames }
        override val latencyFrames: Long get() = 0
        override fun close() = synchronized(lock) { closed = true }
    }
}
