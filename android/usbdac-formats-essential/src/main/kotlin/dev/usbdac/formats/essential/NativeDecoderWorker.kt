package dev.usbdac.formats.essential

import java.io.Closeable
import java.io.IOException
import java.util.ArrayDeque

/** Decoder work is serialized on one worker; no handle is freed while native decode is active. */
internal interface DecoderBackend : Closeable {
    fun decode(packet: ByteArray?): ByteArray
    fun flush()
}

internal class NativeDecoderWorker(private val factory: () -> DecoderBackend, private val channels: Int,
    private val sampleRate: Int, private val layoutMask: Int? = null, private val onRetired: (Throwable?) -> Unit = {}) : Closeable {
    private data class Input(val generation: Long, val bytes: ByteArray?, val durationUs: Long)
    data class Output(val generation: Long, val frames: List<DecodedFrame>, val endOfStream: Boolean)
    private val monitor = Object()
    private val inputs = ArrayDeque<Input>()
    private val outputs = ArrayDeque<Output>()
    private var inputBytes = 0L
    private var inputDuration = 0L
    private var inFlightBytes = 0L
    private var inFlightDuration = 0L
    private var endQueued = false
    private var outputBytes = 0L
    private var outputFrames = 0L
    private var inUse: Output? = null
    private var generation = 0L
    private var closing = false
    private var failure: Pair<Long, IOException>? = null
    private val closed = java.util.concurrent.CountDownLatch(1)
    init { require((channels in 1..2 && layoutMask == null || channels in setOf(6, 8) && layoutMask != null) && sampleRate in 1..384000) }
    private val worker = Thread(::run, "usbdac-native-decoder").apply { isDaemon = true; start() }
    fun currentGeneration(): Long = synchronized(monitor) { generation }
    fun offer(token: Long, packet: ByteArray?, durationUs: Long): Boolean = synchronized(monitor) {
        require(durationUs >= 0)
        if (closing || token != generation || failure != null || endQueued) return false
        val size = packet?.size ?: 0
        if (size > MAX_INPUT_BYTES || durationUs > MAX_INPUT_DURATION_US) throw IOException("RESOURCE_LIMIT: decoder packet")
        if (inputs.size >= MAX_INPUT_PACKETS || inputBytes + inFlightBytes + size > MAX_INPUT_BYTES || inputDuration + inFlightDuration + durationUs > MAX_INPUT_DURATION_US) return false
        inputs.addLast(Input(token, packet?.copyOf(), durationUs)); inputBytes += size; inputDuration += durationUs
        if (packet == null) endQueued = true
        monitor.notifyAll(); true
    }
    fun poll(token: Long): Output? = synchronized(monitor) {
        if (token != generation) return null
        failure?.takeIf { it.first == token }?.let { throw it.second }
        if (inUse != null) return null
        val result = outputs.pollFirst() ?: return null
        inUse = result
        result
    }
    fun release(output: Output) = synchronized(monitor) {
        if (inUse === output) {
            outputBytes -= output.frames.sumOf { it.pcm.remaining().toLong() }
            outputFrames -= output.frames.sumOf { it.frames.toLong() }
            inUse = null; monitor.notifyAll()
        }
    }
    /** Invalidates in-flight results immediately; the worker flushes before using the new generation. */
    fun advanceGeneration(): Long = synchronized(monitor) {
        check(!closing)
        generation++
        inputs.clear(); inputBytes = 0; inputDuration = 0; endQueued = false; failure = null
        while (outputs.isNotEmpty()) {
            val old = outputs.removeFirst()
            outputBytes -= old.frames.sumOf { it.pcm.remaining().toLong() }
            outputFrames -= old.frames.sumOf { it.frames.toLong() }
        }
        monitor.notifyAll(); generation
    }
    private fun run() {
        var decoderGeneration = 0L
        var decoder: DecoderBackend? = null
        try {
            val backend = factory()
            decoder = backend
            while (true) {
                val job = synchronized(monitor) {
                    while (!closing && (inputs.isEmpty() || outputs.isNotEmpty() || inUse != null)) monitor.wait()
                    if (closing) return
                    inputs.removeFirst().also { inputBytes -= it.bytes?.size ?: 0; inputDuration -= it.durationUs; inFlightBytes = (it.bytes?.size ?: 0).toLong(); inFlightDuration = it.durationUs; monitor.notifyAll() }
                }
                try {
                    if (decoderGeneration != job.generation) { backend.flush(); decoderGeneration = job.generation }
                    val decoded = parseDecodedBlocks(backend.decode(job.bytes), channels, layoutMask)
                    val bytes = decoded.sumOf { it.pcm.remaining().toLong() }
                    val frames = decoded.sumOf { it.frames.toLong() }
                    if (bytes > MAX_OUTPUT_BYTES || frames * 1_000_000L > MAX_OUTPUT_DURATION_US * sampleRate) throw IOException("RESOURCE_LIMIT: decoded packet")
                    synchronized(monitor) {
                        while (!closing && job.generation == generation &&
                            (outputs.size >= MAX_OUTPUT_BLOCKS || outputBytes + bytes > MAX_OUTPUT_BYTES ||
                                (outputFrames + frames) * 1_000_000L > MAX_OUTPUT_DURATION_US * sampleRate)) monitor.wait()
                        if (!closing && job.generation == generation) {
                            outputs.addLast(Output(job.generation, decoded, job.bytes == null))
                            outputBytes += bytes; outputFrames += frames; monitor.notifyAll()
                        }
                    }
                } catch (error: Exception) {
                    synchronized(monitor) {
                        if (!closing && job.generation == generation) {
                            failure = job.generation to (error as? IOException ?: IOException("Decoder failed", error))
                            inputs.clear(); inputBytes = 0; inputDuration = 0; monitor.notifyAll()
                        }
                    }
                } finally {
                    synchronized(monitor) { inFlightBytes = 0; inFlightDuration = 0; monitor.notifyAll() }
                }
            }
        } catch (error: LinkageError) {
            synchronized(monitor) {
                if (!closing) failure = generation to IOException("Native backend packaging/linkage failure", error)
                monitor.notifyAll()
            }
        } catch (error: Exception) {
            synchronized(monitor) {
                if (!closing) failure = generation to (error as? IOException ?: IOException("Decoder initialization failed", error))
                monitor.notifyAll()
            }
        } finally {
            var closeError: Throwable? = null
            try { decoder?.close() } catch (error: Throwable) { closeError = error }
            try { onRetired(closeError) } finally { closed.countDown() }
        }
    }
    /** Cooperative: the worker retains and closes its native handle after in-flight decode exits. */
    override fun close() = synchronized(monitor) {
        if (!closing) { closing = true; generation++; inputs.clear(); outputs.clear(); monitor.notifyAll() }
    }
    fun awaitClosed(timeoutMs: Long): Boolean = closed.await(timeoutMs, java.util.concurrent.TimeUnit.MILLISECONDS)
    companion object {
        private const val MAX_INPUT_BYTES = 8 * 1024 * 1024L
        private const val MAX_INPUT_DURATION_US = 2_000_000L
        private const val MAX_INPUT_PACKETS = 256
        private const val MAX_OUTPUT_BYTES = 4 * 1024 * 1024L
        private const val MAX_OUTPUT_DURATION_US = 250_000L
        private const val MAX_OUTPUT_BLOCKS = 256
    }
}
