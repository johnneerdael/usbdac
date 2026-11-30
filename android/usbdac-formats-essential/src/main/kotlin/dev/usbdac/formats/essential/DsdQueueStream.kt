package dev.usbdac.formats.essential

import androidx.media3.common.C
import androidx.media3.common.Format
import androidx.media3.decoder.DecoderInputBuffer
import androidx.media3.exoplayer.FormatHolder
import androidx.media3.exoplayer.source.SampleStream
import dev.usbdac.media3.*
import java.io.IOException
import java.util.ArrayDeque

/** Exclusive original-DSD queue; only the MediaPeriod loader offers, renderer polls without I/O. */
@androidx.annotation.OptIn(androidx.media3.common.util.UnstableApi::class)
internal class DsdQueueStream(private val descriptor: DsdStreamDescriptor, private val occurrence: NativePcmOccurrence,
    private val retirement: BackendRetirementGate, private val reportSource: DsdReportSource? = null,
    private val activate: (NativePcmOccurrence) -> Boolean) : NativeQueueStream, DsdBlockStream, DsdReportSource {
    private val lock = Object(); private val queue = ArrayDeque<DsdStreamBlock>()
    private var bytes = 0; private var epoch = 0L; private var expectedBit = 0L
    private var formatSent = false; private var ended = false; private var closed = false; private var failure: IOException? = null
    private var admitted: NativePcmOccurrence? = null; private var closedEpoch: Long? = null
    private val format = Format.Builder().setSampleMimeType(ORIGINAL_DSD_MIME).setSampleRate(descriptor.bitRateHz / 8)
        .setChannelCount(descriptor.positions.size).build()
    override fun trackFormat() = format
    override fun nativeOccurrence(): NativePcmOccurrence? = synchronized(lock) { if (closed) null else occurrence.copy(seekGeneration = epoch) }
    fun lastOccurrence(): NativePcmOccurrence = synchronized(lock) { admitted ?: occurrence.copy(seekGeneration = closedEpoch ?: epoch) }
    override fun markBackendOccurrenceAdmitted(expected: NativePcmOccurrence): Boolean = synchronized(lock) {
        if (closed || failure != null || occurrence.copy(seekGeneration = epoch) != expected) false else { admitted = expected; true }
    }
    private fun admittedReport(key: DsdOccurrenceKey): Boolean = synchronized(lock) {
        !closed && failure == null && admitted == key.occurrence && occurrence.copy(seekGeneration = epoch) == key.occurrence
    }
    override fun dsdSourceBinding(): DsdSourceBinding? {
        val current = synchronized(lock) {
            val value = occurrence.copy(seekGeneration = epoch)
            if (closed || failure != null || admitted != value || epoch == Long.MAX_VALUE) null else value
        } ?: return null
        val binding = reportSource?.dsdSourceBinding() ?: return null
        return binding.takeIf { it.sourceEpoch == current.seekGeneration + 1 && synchronized(lock) {
            !closed && failure == null && admitted == current && occurrence.copy(seekGeneration = epoch) == current
        } }
    }
    override fun bindDsdOccurrence(key: DsdOccurrenceKey): Boolean = admittedReport(key) && reportSource?.bindDsdOccurrence(key) == true && admittedReport(key)
    override fun originalDsd(expected: DsdOccurrenceKey): OriginalDsdReport? {
        if (!admittedReport(expected)) return null
        val report = reportSource?.originalDsd(expected) ?: return null
        return report.takeIf { it.key == expected && admittedReport(expected) }
    }
    override fun dsdDescriptor(expected: NativePcmOccurrence): DsdStreamDescriptor? = synchronized(lock) {
        if (!closed && failure == null && admitted == expected && occurrence.copy(seekGeneration = epoch) == expected) descriptor else null
    }
    override fun pollDsdBlock(expected: NativePcmOccurrence): DsdBlockRead = synchronized(lock) {
        if (closed || admitted != expected || occurrence.copy(seekGeneration = epoch) != expected) return@synchronized DsdBlockRead.Failure("stale DSD occurrence")
        failure?.let { return@synchronized DsdBlockRead.Failure(it.message?.take(256)?.ifBlank { "DSD source failed" } ?: "DSD source failed") }
        val block = queue.pollFirst()
        if (block != null) { bytes -= block.bytes().remaining(); lock.notifyAll(); return@synchronized DsdBlockRead.Block(block) }
        if (ended) DsdBlockRead.End else DsdBlockRead.Waiting
    }
    fun offer(token: Long, block: DsdStreamBlock): Boolean = synchronized(lock) {
        if (closed || token != epoch || failure != null || ended) return false
        val size = block.bytes().remaining()
        if (block.sourceEpoch != epoch + 1 || block.channels != descriptor.positions.size || block.firstSourceBit != expectedBit ||
            block.firstBitInByte != (expectedBit % 8).toInt() || block.validBitsPerChannel > descriptor.validBitsPerChannel - expectedBit)
            throw IOException("Invalid DSD block identity or extent")
        if (queue.size >= 64 || bytes + size > 2 * 1024 * 1024) return false
        queue.addLast(block); bytes += size; expectedBit += block.validBitsPerChannel; lock.notifyAll(); true
    }
    fun seeked(token: Long, byteFrame: Long): Boolean = synchronized(lock) {
        if (closed || token != epoch || byteFrame < 0) return false
        val bits = try { Math.multiplyExact(byteFrame, 8L) } catch (_: ArithmeticException) { return false }
        expectedBit = minOf(bits, descriptor.validBitsPerChannel); true
    }
    override fun generation() = synchronized(lock) { epoch }
    override fun reset(): Long = synchronized(lock) {
        check(!closed && epoch < Long.MAX_VALUE - 1); epoch++; queue.clear(); bytes = 0; formatSent = false; ended = false; failure = null; expectedBit = 0; lock.notifyAll(); epoch
    }
    override fun awaitChange(token: Long, timeoutMs: Long) = synchronized(lock) { if (!closed && token == epoch && failure == null) lock.wait(timeoutMs) }
    override fun end(token: Long) = synchronized(lock) {
        if (!closed && token == epoch) { if (expectedBit != descriptor.validBitsPerChannel) failure = IOException("DSD source ended before valid bits") else ended = true; lock.notifyAll() }
    }
    override fun fail(token: Long, error: IOException) = synchronized(lock) { if (!closed && token == epoch) { failure = error; lock.notifyAll() } }
    override fun close() = synchronized(lock) { if (!closed) { closed = true; closedEpoch = epoch; queue.clear(); bytes = 0; lock.notifyAll() } }
    override fun isReady() = synchronized(lock) { !closed && failure == null && (!formatSent || queue.isNotEmpty() || ended) }
    override fun maybeThrowError() { synchronized(lock) { failure?.let { throw it } } }
    override fun skipData(positionUs: Long) = 0
    override fun readData(holder: FormatHolder, buffer: DecoderInputBuffer, readFlags: Int): Int = synchronized(lock) {
        if (closed || failure != null) return@synchronized C.RESULT_NOTHING_READ
        if (!formatSent) { holder.clear(); holder.format = format; holder.drmSession = null; if (readFlags and SampleStream.FLAG_PEEK == 0) formatSent = true; return@synchronized C.RESULT_FORMAT_READ }
        if (ended && queue.isEmpty()) { buffer.clear(); buffer.addFlag(C.BUFFER_FLAG_END_OF_STREAM); return@synchronized C.RESULT_BUFFER_READ }
        C.RESULT_NOTHING_READ
    }
    override fun requestBackendRetirement(expected: NativePcmOccurrence): Boolean {
        val last = synchronized(lock) { admitted }
        if (expected != last && !retirement.pending(expected) && !retirement.acknowledged(expected)) return false
        return retirement.request(expected, expected)
    }
    override fun backendRetired(expected: NativePcmOccurrence) = retirement.acknowledged(expected)
    override fun backendRetirementPending(expected: NativePcmOccurrence) = retirement.pending(expected)
    override fun claimBackendHandoff(expected: NativePcmOccurrence) = retirement.claim(expected)
    override fun authorizeBackendReselection(expected: NativePcmOccurrence) = retirement.authorizeReselection(expected, nativeOccurrence())
    override fun activateBackend(expected: NativePcmOccurrence): Boolean = synchronized(lock) { !closed && failure == null && admitted == expected && occurrence.copy(seekGeneration = epoch) == expected } && activate(expected)
    override fun cancelPendingBackendRetirement(expected: NativePcmOccurrence) = retirement.cancel(expected)
}
