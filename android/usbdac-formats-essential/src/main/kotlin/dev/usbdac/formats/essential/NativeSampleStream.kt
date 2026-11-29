package dev.usbdac.formats.essential

import androidx.annotation.OptIn
import androidx.media3.common.C
import androidx.media3.common.Format
import androidx.media3.common.util.UnstableApi
import androidx.media3.decoder.DecoderInputBuffer
import androidx.media3.exoplayer.FormatHolder
import androidx.media3.exoplayer.source.SampleStream
import java.io.IOException
import java.math.BigInteger
import java.nio.ByteBuffer
import java.nio.ByteOrder
import java.util.ArrayDeque

/** One private, generation-scoped stream. The parent admission wrapper still inspects every read. */
@OptIn(UnstableApi::class)
internal class NativeSampleStream(private val descriptorBytes: ByteArray,
    private val occurrence: dev.usbdac.media3.NativePcmOccurrence? = null) : NativeQueueStream {
    override fun nativeOccurrence(): dev.usbdac.media3.NativePcmOccurrence? = synchronized(lock) {
        if (closed) null else occurrence?.copy(seekGeneration = epoch)
    }
    private val descriptor = NativeDescriptor.parse(descriptorBytes)
    private data class Packet(val bytes: ByteArray, val ptsUs: Long, val durationUs: Long)
    private val lock = Object()
    private val packets = ArrayDeque<Packet>()
    private val format = Format.Builder().setSampleMimeType(MIME).setSampleRate(descriptor.sampleRate)
        .setChannelCount(descriptor.channels).apply { descriptor.layout?.let { setChannelMask(checkNotNull(dev.usbdac.media3.PcmLayouts.androidMask(it))) } }
        .setInitializationData(listOf(descriptorBytes.copyOf())).build()
    private var bytes = 0L
    private var durationUs = 0L
    private var epoch = 0L
    private var formatSent = false
    private var ended = false
    private var failure: IOException? = null
    private var closed = false

    override fun trackFormat(): Format = format
    /** Blocks only the owning loader until space, reset or cancellation. */
    override fun awaitChange(token: Long, timeoutMs: Long) = synchronized(lock) {
        if (!closed && token == epoch && failure == null) lock.wait(timeoutMs)
    }
    override fun generation(): Long = synchronized(lock) { epoch }
    fun offer(token: Long, envelope: ByteArray): Boolean = synchronized(lock) {
        if (closed || token != epoch || ended || failure != null) return false
        if (envelope.size <= 32 || envelope.size > MAX_BYTES) throw NativeFormatException("Packet size")
        val buffer = ByteBuffer.wrap(envelope).order(ByteOrder.LITTLE_ENDIAN)
        val magic = ByteArray(4).also(buffer::get)
        val pts = buffer.long; buffer.long; val duration = buffer.long; val length = buffer.int
        if (!magic.contentEquals("UFP1".toByteArray()) || length != buffer.remaining() || pts == Long.MIN_VALUE || duration < 0)
            throw NativeFormatException("Invalid packet timing or envelope")
        val packetDurationUs = toMicros(duration)
        val ptsUs = toMicros(pts)
        if (packetDurationUs > MAX_DURATION_US) throw NativeFormatException("RESOURCE_LIMIT: packet duration")
        if (packets.size >= MAX_PACKETS || bytes + envelope.size > MAX_BYTES || durationUs + packetDurationUs > MAX_DURATION_US) return false
        packets.addLast(Packet(envelope.copyOf(), ptsUs, packetDurationUs))
        bytes += envelope.size; durationUs += packetDurationUs; lock.notifyAll(); true
    }
    private fun toMicros(value: Long): Long {
        val scaled = BigInteger.valueOf(value).multiply(BigInteger.valueOf(descriptor.timeBaseNumerator.toLong()))
            .multiply(BigInteger.valueOf(1_000_000))
        val divisor = BigInteger.valueOf(descriptor.timeBaseDenominator.toLong())
        val parts = scaled.divideAndRemainder(divisor)
        val rounded = if (parts[1].abs().shiftLeft(1) >= divisor) parts[0] + BigInteger.valueOf(scaled.signum().toLong()) else parts[0]
        return try { rounded.longValueExact() } catch (e: ArithmeticException) { throw NativeFormatException("Packet timestamp overflow") }
    }
    override fun end(token: Long) = synchronized(lock) { if (!closed && token == epoch) { ended = true; lock.notifyAll() } }
    override fun fail(token: Long, error: IOException) = synchronized(lock) { if (!closed && token == epoch) { failure = error; lock.notifyAll() } }
    override fun reset(): Long = synchronized(lock) {
        check(!closed); epoch++; packets.clear(); bytes = 0; durationUs = 0; ended = false; failure = null; formatSent = false
        lock.notifyAll(); epoch
    }
    override fun close() = synchronized(lock) { closed = true; epoch++; packets.clear(); bytes = 0; durationUs = 0; lock.notifyAll() }
    override fun isReady(): Boolean = synchronized(lock) { !closed && failure == null && (!formatSent || packets.isNotEmpty() || ended) }
    override fun maybeThrowError() { synchronized(lock) { failure?.let { throw it } } }
    override fun skipData(positionUs: Long): Int = 0
    override fun readData(holder: FormatHolder, buffer: DecoderInputBuffer, readFlags: Int): Int = synchronized(lock) {
        if (closed || failure != null) return C.RESULT_NOTHING_READ
        if (!formatSent || readFlags and SampleStream.FLAG_REQUIRE_FORMAT != 0) {
            holder.clear()
            holder.format = format
            if (readFlags and SampleStream.FLAG_PEEK == 0) formatSent = true
            return C.RESULT_FORMAT_READ
        }
        val packet = packets.peekFirst()
        if (packet == null) {
            if (!ended) return C.RESULT_NOTHING_READ
            buffer.clear(); buffer.addFlag(C.BUFFER_FLAG_END_OF_STREAM); return C.RESULT_BUFFER_READ
        }
        buffer.clear(); buffer.timeUs = packet.ptsUs; buffer.addFlag(C.BUFFER_FLAG_KEY_FRAME)
        if (readFlags and SampleStream.FLAG_OMIT_SAMPLE_DATA == 0) {
            buffer.ensureSpaceForWrite(packet.bytes.size)
            checkNotNull(buffer.data).put(packet.bytes)
        }
        if (readFlags and SampleStream.FLAG_PEEK == 0) {
            packets.removeFirst(); bytes -= packet.bytes.size; durationUs -= packet.durationUs; lock.notifyAll()
        }
        C.RESULT_BUFFER_READ
    }
    companion object {
        const val MIME = "audio/x-usbdac-native-packet"
        private const val MAX_BYTES = 8 * 1024 * 1024L
        private const val MAX_DURATION_US = 2_000_000L
        private const val MAX_PACKETS = 256
    }
}
