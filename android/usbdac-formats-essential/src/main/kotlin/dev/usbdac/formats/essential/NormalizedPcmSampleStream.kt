package dev.usbdac.formats.essential

import androidx.annotation.OptIn
import androidx.media3.common.C
import androidx.media3.common.Format
import androidx.media3.common.util.UnstableApi
import androidx.media3.decoder.DecoderInputBuffer
import androidx.media3.exoplayer.FormatHolder
import androidx.media3.exoplayer.source.SampleStream
import dev.usbdac.media3.NativeBackendRetirementStream
import dev.usbdac.media3.NativePcmOccurrence
import java.io.IOException
import java.math.BigInteger
import java.nio.ByteBuffer
import java.nio.ByteOrder
import java.util.ArrayDeque

/** Copied verified PCM blocks, bounded independently of the backend's native staging. */
@OptIn(UnstableApi::class)
internal class NormalizedPcmSampleStream(private val descriptor: NativeBackendDescriptor,
    private val occurrence: NativePcmOccurrence, private val retirement: BackendRetirementGate,
    private val dsdReport: dev.usbdac.media3.DsdReportSource? = null,
    private val conversion: dev.usbdac.media3.DsdConversionEvidenceSource? = null,
    initialEpoch: Long = 0,
    private val activate: (NativePcmOccurrence) -> Boolean = { true }) : NativeQueueStream, NativeBackendRetirementStream, dev.usbdac.media3.NativeTerminalPositionStream, dev.usbdac.media3.NativeSeekIntentReceiver, dev.usbdac.media3.DsdReportSource, dev.usbdac.media3.DsdConversionEvidenceSource {
    private data class Packet(val bytes: ByteArray, val timeUs: Long, val durationUs: Long, val conversionSpan: dev.usbdac.media3.DsdConversionSpanKey? = null, val pcmStart: Long = 0, val pcmFrames: Int = 0, val format: Format? = null,
        val originObligation: dev.usbdac.player.Eac3OwnedOrigin.Obligation? = null)
    private val lock = Object(); private val queue = ArrayDeque<Packet>()
    private var deliveredOrigin: dev.usbdac.player.Eac3OwnedOrigin.Obligation? = null
    fun takeDeliveredOrigin(): dev.usbdac.player.Eac3OwnedOrigin.Obligation? = synchronized(lock) {
        deliveredOrigin.also { deliveredOrigin = null }
    }
    private var bytes = 0L; private var duration = 0L; private var epoch = initialEpoch.also { require(it >= 0) }
    private var closedEpoch: Long? = null
    private var formatSent = false; private var ended = false; private var closed = false; private var failure: IOException? = null
    private var deliveredFormat: Format? = null
    private var orderedFailure: NativeBackendFailure? = null; private var orderedDelivered = false
    private var rendererAdmitted: NativePcmOccurrence? = null
    private var conversionKey: dev.usbdac.media3.DsdOccurrenceKey? = null
    private var conversionReport: dev.usbdac.media3.OriginalDsdReport? = null
    private val outstandingSpans = mutableSetOf<dev.usbdac.media3.DsdConversionSpanKey>()
    private var seekAck: dev.usbdac.media3.NativeSeekPositionAck? = null
    private var dynamicDescriptor: NativeBackendDescriptor? = null
    private var dynamicEndUs: Long? = null
    private var dynamicRenderedEndUs: Long? = null
    private var renderedEnd: Long? = null
    private var intentScope: dev.usbdac.media3.NativeSeekIntentScope? = null
    override fun setNativeSeekIntentScope(scope: dev.usbdac.media3.NativeSeekIntentScope?) = synchronized(lock) { intentScope = scope }
    fun claimIntent(targetUs: Long, before: NativePcmOccurrence, after: NativePcmOccurrence): Long? = synchronized(lock) { intentScope }?.claim(targetUs, before, after)
    override fun nativeTerminalPosition(): dev.usbdac.media3.NativeTerminalPosition? = synchronized(lock) {
        if (closed || failure != null || orderedFailure != null) return@synchronized null
        val id = occurrence.copy(seekGeneration = epoch)
        val endpoint = if (descriptor.deferredFormat) dynamicRenderedEndUs?.let {
            dev.usbdac.media3.NativeFiniteEndpoint(it, 1_000_000, dev.usbdac.media3.NativeEndpointAuthority.VERIFIED_RENDERED_END, id)
        } else when (val length = descriptor.length) {
            is NativeBackendLength.ExactKnown -> dev.usbdac.media3.NativeFiniteEndpoint(length.frames, descriptor.sampleRate, dev.usbdac.media3.NativeEndpointAuthority.EXACT_SOURCE_LENGTH, id)
            is NativeBackendLength.RenderBounded -> renderedEnd?.let { dev.usbdac.media3.NativeFiniteEndpoint(it, descriptor.sampleRate, dev.usbdac.media3.NativeEndpointAuthority.VERIFIED_RENDERED_END, id) }
        }
        dev.usbdac.media3.NativeTerminalPosition(id, endpoint, seekAck, ended)
    }
    fun commitSeek(token: Long, rawUs: Long, requested: Long, result: NativeSeekResult, intentFence: Long? = null): Boolean = synchronized(lock) {
        if (closed || token != epoch || failure != null) return@synchronized false
        val id = occurrence.copy(seekGeneration = epoch)
        seekAck = dev.usbdac.media3.NativeSeekPositionAck(rawUs, requested, result.actualFrame, descriptor.sampleRate, result.atEnd, result.method, id, intentFence)
        if (result.atEnd && descriptor.length is NativeBackendLength.RenderBounded) renderedEnd = result.actualFrame
        true
    }
    fun commitDynamicSeek(token: Long, requestedUs: Long, result: NativeDynamicSeekResult, intentFence: Long? = null): Boolean = synchronized(lock) {
        if (!descriptor.deferredFormat || closed || token != epoch || result.epoch != token || failure != null ||
            (result.atEnd && result.positionUs > requestedUs) ||
            (!result.atEnd && (result.positionUs < requestedUs || (result.positionUs != requestedUs &&
                (result.alignmentRate <= 0 || result.positionUs - requestedUs > (1_000_000L + result.alignmentRate - 1) / result.alignmentRate))))) return@synchronized false
        val id = occurrence.copy(seekGeneration = epoch)
        seekAck = dev.usbdac.media3.NativeSeekPositionAck(requestedUs, requestedUs, result.positionUs, 1_000_000, result.atEnd, result.method, id, intentFence)
        if (result.atEnd) dynamicRenderedEndUs = result.positionUs
        true
    }
    fun finishDynamic(token: Long, endUs: Long): Boolean = synchronized(lock) {
        if (!descriptor.deferredFormat || closed || token != epoch || failure != null || orderedFailure != null || endUs < 0 ||
            (dynamicEndUs != null && dynamicEndUs != endUs)) return@synchronized false
        if (dynamicDescriptor == null && seekAck?.atEnd != true) throw NativeFormatException("Deferred source ended before confirming audio")
        dynamicRenderedEndUs = endUs; ended = true; lock.notifyAll(); true
    }
    fun finish(token: Long, endFrame: Long): Boolean = synchronized(lock) {
        if (closed || token != epoch || failure != null || orderedFailure != null) return@synchronized false
        when (val length = descriptor.length) {
            is NativeBackendLength.ExactKnown -> if (endFrame != length.frames) throw NativeFormatException("Native end disagrees with exact length")
            is NativeBackendLength.RenderBounded -> { if (endFrame < 0 || endFrame > length.maxFrames) throw NativeFormatException("Invalid rendered end"); renderedEnd = endFrame }
        }
        ended = true; lock.notifyAll(); true
    }
    private val format = Format.Builder().setSampleMimeType(MIME).apply {
        if (descriptor.sampleRate > 0) setSampleRate(descriptor.sampleRate)
        if (descriptor.channels > 0) setChannelCount(descriptor.channels)
        descriptor.pcmLayout?.let { setChannelMask(checkNotNull(dev.usbdac.media3.PcmLayouts.androidMask(it))) }
    }
        .setInitializationData(listOf(NormalizedDescriptorWire.encode(descriptor))).build()
    private fun admittedDsd(key: dev.usbdac.media3.DsdOccurrenceKey): Boolean = synchronized(lock) {
        !closed && failure == null && rendererAdmitted == key.occurrence && occurrence.copy(seekGeneration = epoch) == key.occurrence
    }
    override fun dsdSourceBinding(): dev.usbdac.media3.DsdSourceBinding? {
        val expected = synchronized(lock) {
            val current = occurrence.copy(seekGeneration = epoch)
            if (closed || failure != null || rendererAdmitted != current || epoch == Long.MAX_VALUE) null else current
        } ?: return null
        val binding = dsdReport?.dsdSourceBinding() ?: return null
        return binding.takeIf {
            it.sourceEpoch == expected.seekGeneration + 1 && synchronized(lock) {
                !closed && failure == null && rendererAdmitted == expected && occurrence.copy(seekGeneration = epoch) == expected
            }
        }
    }
    override fun bindDsdOccurrence(key: dev.usbdac.media3.DsdOccurrenceKey): Boolean {
        if (!admittedDsd(key)) return false
        return dsdReport?.bindDsdOccurrence(key) == true && admittedDsd(key)
    }
    override fun originalDsd(expected: dev.usbdac.media3.DsdOccurrenceKey): dev.usbdac.media3.OriginalDsdReport? {
        if (!admittedDsd(expected)) return null
        val report = dsdReport?.originalDsd(expected) ?: return null
        return report.takeIf { it.key == expected && admittedDsd(expected) }
    }
    /** Called only by the loader after clear-track activation or a completed replay seek. */
    fun bindConversion(token: Long): dev.usbdac.media3.OriginalDsdReport? {
        val occurrence = synchronized(lock) {
            val current = occurrence.copy(seekGeneration = epoch)
            if (closed || failure != null || token != epoch || rendererAdmitted != current) null else current
        } ?: return null
        synchronized(lock) { conversionReport?.takeIf { conversionKey?.occurrence == occurrence }?.let { return it } }
        val binding = dsdSourceBinding() ?: return null
        val key = dev.usbdac.media3.DsdOccurrenceKey(occurrence, binding.sourceIdentity, binding.sourceEpoch, binding.planRevision)
        if (!bindDsdOccurrence(key)) return null
        val report = originalDsd(key) ?: return null
        synchronized(lock) { if (closed || token != epoch || rendererAdmitted != occurrence) return null; conversionKey = key; conversionReport = report }
        return report
    }
    override fun dsdConversionSpan(expected: dev.usbdac.media3.DsdConversionSpanKey): dev.usbdac.media3.DsdConversionSpanEvidence? {
        if (!admittedDsd(expected.occurrence)) return null
        val result = conversion?.dsdConversionSpan(expected) ?: return null
        return result.takeIf { it.key == expected && admittedDsd(expected.occurrence) }
    }
    override fun dsdConversionProgress(expected: dev.usbdac.media3.DsdConversionSpanKey): dev.usbdac.media3.DsdConversionSpanProgress? {
        synchronized(lock) { if (expected !in outstandingSpans) return null }
        return conversion?.dsdConversionProgress(expected)?.takeIf { it.key == expected }
    }
    override fun accepted(key: dev.usbdac.media3.DsdConversionSpanKey, firstPcmFrame: Long, acceptedFrames: Int) {
        synchronized(lock) { if (key !in outstandingSpans) return }
        if (admittedDsd(key.occurrence)) conversion?.accepted(key, firstPcmFrame, acceptedFrames) else conversion?.unavailable(key)
    }
    override fun discarded(key: dev.usbdac.media3.DsdConversionSpanKey, firstPcmFrame: Long, discardedFrames: Int) {
        synchronized(lock) { if (key !in outstandingSpans) return }
        conversion?.discarded(key, firstPcmFrame, discardedFrames)
    }
    override fun unavailable(key: dev.usbdac.media3.DsdConversionSpanKey) {
        synchronized(lock) { if (key !in outstandingSpans) return }
        conversion?.unavailable(key)
    }
    override fun retireDsdConversionSpan(expected: dev.usbdac.media3.DsdConversionSpanKey): Boolean {
        synchronized(lock) { if (expected !in outstandingSpans) return false }
        if (conversion?.retireDsdConversionSpan(expected) != true) return false
        synchronized(lock) { outstandingSpans.remove(expected) }
        return true
    }
    private fun discardQueuedSpans() {
        queue.forEach { it.originObligation?.cancelUntransferred() }
        deliveredOrigin?.cancelUntransferred(); deliveredOrigin = null
        for (packet in queue) packet.conversionSpan?.let { key ->
            conversion?.discarded(key, packet.pcmStart, packet.pcmFrames)
            if (conversion?.retireDsdConversionSpan(key) == true) outstandingSpans.remove(key)
            else if (failure == null) failure = NativeFormatException("DSD queued span retirement unresolved")
        }
    }
    override fun nativeOccurrence(): NativePcmOccurrence? = synchronized(lock) { if (closed) null else occurrence.copy(seekGeneration = epoch) }
    fun lastOccurrence(): NativePcmOccurrence = synchronized(lock) { occurrence.copy(seekGeneration = closedEpoch ?: epoch) }
    override fun markBackendOccurrenceAdmitted(expected: NativePcmOccurrence): Boolean = synchronized(lock) {
        if (closed || occurrence.copy(seekGeneration = epoch) != expected) false else { rendererAdmitted = expected; lock.notifyAll(); true }
    }
    fun lastAdmittedOccurrence(): NativePcmOccurrence? = synchronized(lock) { rendererAdmitted }
    override fun requestBackendRetirement(expected: NativePcmOccurrence): Boolean {
        val admitted = synchronized(lock) { rendererAdmitted }
        if (expected != admitted && !retirement.pending(expected) && !retirement.acknowledged(expected)) return false
        return retirement.request(expected, expected)
    }
    override fun backendRetired(expected: NativePcmOccurrence): Boolean = retirement.acknowledged(expected)
    override fun backendRetirementPending(expected: NativePcmOccurrence): Boolean = retirement.pending(expected)
    override fun claimBackendHandoff(expected: NativePcmOccurrence): dev.usbdac.media3.NativeBackendHandoff = retirement.claim(expected)
    override fun authorizeBackendReselection(expected: NativePcmOccurrence): Boolean = retirement.authorizeReselection(expected, nativeOccurrence())
    override fun activateBackend(expected: NativePcmOccurrence): Boolean {
        if (synchronized(lock) { closed || rendererAdmitted != expected }) return false
        return activate(expected)
    }
    override fun cancelPendingBackendRetirement(expected: NativePcmOccurrence): Boolean = retirement.cancel(expected)
    override fun trackFormat(): Format = format
    override fun generation(): Long = synchronized(lock) { epoch }
    override fun reset(): Long = synchronized(lock) {
        check(!closed); check(epoch < Long.MAX_VALUE) { "Native seek generation exhausted" }; discardQueuedSpans(); epoch++; queue.clear(); bytes = 0; duration = 0; formatSent = false; deliveredFormat = null; ended = false; seekAck = null; renderedEnd = null; dynamicDescriptor = null; dynamicEndUs = null; dynamicRenderedEndUs = null
        conversionKey = null; conversionReport = null
        failure = failure ?: orderedFailure; orderedFailure = null; orderedDelivered = false
        lock.notifyAll(); epoch
    }
    fun offer(token: Long, block: NativeNormalizedBlock): Boolean = synchronized(lock) {
        if (closed || token != epoch || block.epoch != token || ended || failure != null) return false
        val limit = when (val length = descriptor.length) { is NativeBackendLength.ExactKnown -> length.frames; is NativeBackendLength.RenderBounded -> length.maxFrames }
        if (block.numericKind != descriptor.numericKind || block.channels != descriptor.channels ||
            block.layoutRevision != descriptor.pcmLayout?.descriptorRevision ||
            (descriptor.origin in setOf("WAVPACK", "TTA", "TAK", "APE") && block.span !is NativeSpanProof.VerifiedCodingGroup) ||
            (descriptor.origin !in setOf("WAVPACK", "TTA", "TAK", "APE") && block.span !is NativeSpanProof.RenderedEngineSpan) ||
            block.sourceFrameStart > limit || block.frameCount.toLong() > limit - block.sourceFrameStart)
            throw NativeFormatException("Normalized block disagrees with descriptor")
        val identity = block.dsdConversionSpan
        if ((descriptor.origin == "DSD_CONVERTED_PCM") != (identity != null)) throw NativeFormatException("DSD conversion span missing or unexpected")
        val key = identity?.let { dev.usbdac.media3.DsdConversionSpanKey(conversionKey ?: throw NativeFormatException("DSD source is not bound"), it) }
        if (key != null) {
            val evidence = conversion?.dsdConversionSpan(key) ?: throw NativeFormatException("DSD conversion span unavailable")
            if (evidence.key != key || evidence.pcmStartFrame != block.sourceFrameStart || evidence.pcmFrameCount != block.frameCount ||
                evidence.exactness != dev.usbdac.media3.DsdConversionExactness.UNAVAILABLE) throw NativeFormatException("DSD conversion span disagrees with PCM")
        }
        val payload = block.bytes(); val size = (if (descriptor.pcmLayout == null) 48 else 56) + (if (identity == null) 0 else 16) + payload.remaining()
        val durationUs = micros(block.frameCount.toLong()); val timeUs = micros(block.sourceFrameStart)
        if (queue.size >= 64 || bytes + size > 2 * 1024 * 1024 || duration + durationUs > 2_000_000) return false
        val wire = ByteBuffer.allocate(size).order(ByteOrder.LITTLE_ENDIAN)
            .putInt(if (identity == null) { if (descriptor.pcmLayout == null) 0x3250534e else 0x3350534e } else { if (descriptor.pcmLayout == null) 0x3450534e else 0x3550534e }).putLong(block.epoch).putLong(block.sourceFrameStart).putInt(block.frameCount)
            .putInt(if (block.numericKind == dev.usbdac.media3.NativePcmNumericKind.SIGNED_MSB_INT32) 1 else 2)
            .putInt(if (block.span is NativeSpanProof.VerifiedCodingGroup) 1 else 2)
            .putLong(block.span.start).putInt(block.span.frames).putInt(payload.remaining())
        if (descriptor.pcmLayout != null) wire.putLong(checkNotNull(block.layoutRevision))
        identity?.let { wire.putLong(it.sourceEpoch).putLong(it.spanId) }
        wire.put(payload)
        if (key != null && !outstandingSpans.add(key)) throw NativeFormatException("DSD conversion span reused")
        queue.addLast(Packet(wire.array(), timeUs, durationUs, key, block.sourceFrameStart, block.frameCount)); bytes += size; duration += durationUs; lock.notifyAll(); true
    }
    /** Queue each descriptor revision immediately before its first owned PCM block. */
    fun offerDynamic(token: Long, value: NativeDynamicPcmBlock): Boolean = synchronized(lock) {
        if (!descriptor.deferredFormat || closed || token != epoch || value.block.epoch != token || ended || failure != null) return false
        val current = value.descriptor
        val layout = current.pcmLayout ?: throw NativeFormatException("Dynamic PCM layout unavailable")
        if (current.backendId != descriptor.backendId || current.sourceMime != descriptor.sourceMime || current.deferredFormat ||
            current.sampleRate !in 1..384000 ||
            current.channels !in 1..(if (layout.evidence == dev.usbdac.media3.PcmLayoutEvidence.EAC3_PRESENTATION) 16 else 8) || value.block.layoutRevision != layout.descriptorRevision ||
            (dynamicEndUs != null && value.presentationTimeUs != dynamicEndUs))
            throw NativeFormatException("Dynamic PCM revision or timeline changed unexpectedly")
        val previous = dynamicDescriptor
        val changed = previous == null || previous.pcmLayout?.descriptorRevision != layout.descriptorRevision
        if (!changed && (previous!!.sampleRate != current.sampleRate || previous.channels != current.channels ||
                previous.numericKind != current.numericKind || previous.pcmLayout != current.pcmLayout || previous.sourcePrecisionBits != current.sourcePrecisionBits))
            throw NativeFormatException("Dynamic PCM geometry changed without a revision")
        if (changed && previous != null && layout.descriptorRevision <= checkNotNull(previous.pcmLayout).descriptorRevision)
            throw NativeFormatException("Dynamic PCM revision is not increasing")
        val payload = value.block.bytes()
        val size = 56 + payload.remaining()
        val durationUs = value.endTimeUs - value.presentationTimeUs
        if (queue.size + (if (changed) 2 else 1) > 64 || bytes + size > 2 * 1024 * 1024 || duration + durationUs > 2_000_000) return false
        val confirmed = if (changed) Format.Builder().setSampleMimeType(MIME).setSampleRate(current.sampleRate).setChannelCount(current.channels)
            .apply { dev.usbdac.media3.PcmLayouts.androidMask(layout)?.let(::setChannelMask) }
            .setInitializationData(listOf(NormalizedDescriptorWire.encode(current, dynamicConfirmed = true))).build() else null
        val block = value.block
        val wire = ByteBuffer.allocate(size).order(ByteOrder.LITTLE_ENDIAN).putInt(0x3650534e).putLong(block.epoch)
            .putLong(block.sourceFrameStart).putInt(block.frameCount)
            .putInt(if (block.numericKind == dev.usbdac.media3.NativePcmNumericKind.SIGNED_MSB_INT32) 1 else 2)
            .putInt(if (block.span is NativeSpanProof.VerifiedCodingGroup) 1 else 2)
            .putLong(block.span.start).putInt(block.span.frames).putInt(payload.remaining()).putLong(layout.descriptorRevision).put(payload)
        if (value.originObligation?.mayDeliver() == false) throw NativeFormatException("E-AC-3 source origin cancelled")
        confirmed?.let { queue.addLast(Packet(ByteArray(0), value.presentationTimeUs, 0, format = it)) }
        queue.addLast(Packet(wire.array(), value.presentationTimeUs, durationUs, originObligation = value.originObligation))
        bytes += size; duration += durationUs; dynamicDescriptor = current; dynamicEndUs = value.endTimeUs; lock.notifyAll(); true
    }
    private fun micros(frames: Long): Long = try { BigInteger.valueOf(frames).multiply(BigInteger.valueOf(1_000_000)).divide(BigInteger.valueOf(descriptor.sampleRate.toLong())).longValueExact() }
        catch (_: ArithmeticException) { throw NativeFormatException("Normalized time overflow") }
    override fun awaitChange(token: Long, timeoutMs: Long) = synchronized(lock) { if (!closed && token == epoch && failure == null) lock.wait(timeoutMs) }
    override fun end(token: Long) = synchronized(lock) { if (!closed && token == epoch) { ended = true; lock.notifyAll() } }
    override fun fail(token: Long, error: IOException) = synchronized(lock) { if (!closed && token == epoch) { failure = error; lock.notifyAll() } }
    fun failAfterVerifiedPrefix(token: Long, error: NativeBackendFailure) = synchronized(lock) {
        require(error.preserveVerifiedPrefix && error.reason in setOf("source_io", "integrity_failure"))
        if (!closed && token == epoch) { orderedFailure = error; lock.notifyAll() }
    }
    override fun close() = synchronized(lock) { if (!closed) { closed = true; closedEpoch = epoch; discardQueuedSpans(); if (epoch < Long.MAX_VALUE) epoch++; queue.clear(); bytes = 0; duration = 0; lock.notifyAll() } }
    override fun isReady(): Boolean = synchronized(lock) { !closed && failure == null && (!formatSent || queue.isNotEmpty() || ended || orderedFailure != null) }
    override fun maybeThrowError() { synchronized(lock) { failure?.let { throw it }; if (orderedDelivered) orderedFailure?.let { throw it } } }
    override fun skipData(positionUs: Long): Int = 0
    override fun readData(holder: FormatHolder, buffer: DecoderInputBuffer, readFlags: Int): Int = synchronized(lock) {
        if (closed || failure != null) return C.RESULT_NOTHING_READ
        if (!formatSent || readFlags and SampleStream.FLAG_REQUIRE_FORMAT != 0) {
            val nextFormat = if (formatSent) queue.peekFirst()?.format ?: deliveredFormat ?: format else format
            holder.clear(); holder.format = nextFormat; holder.drmSession = null
            if (readFlags and SampleStream.FLAG_PEEK == 0) {
                formatSent = true
                if (queue.peekFirst()?.format === nextFormat) { queue.removeFirst(); lock.notifyAll() }
                deliveredFormat = nextFormat
            }
            return C.RESULT_FORMAT_READ
        }
        val packet = queue.peekFirst()
        if (packet == null) {
            orderedFailure?.let { error ->
                buffer.clear(); buffer.timeUs = 0; buffer.addFlag(C.BUFFER_FLAG_KEY_FRAME)
                if (readFlags and SampleStream.FLAG_OMIT_SAMPLE_DATA == 0) {
                    buffer.ensureSpaceForWrite(16)
                    checkNotNull(buffer.data).order(ByteOrder.LITTLE_ENDIAN).putInt(0x31455657).putLong(epoch).putInt(if (error.reason == "source_io") 1 else 2)
                }
                if (readFlags and (SampleStream.FLAG_OMIT_SAMPLE_DATA or SampleStream.FLAG_PEEK) == 0) orderedDelivered = true
                return C.RESULT_BUFFER_READ
            }
            if (!ended) return C.RESULT_NOTHING_READ
            buffer.clear(); buffer.addFlag(C.BUFFER_FLAG_END_OF_STREAM); return C.RESULT_BUFFER_READ
        }
        packet.format?.let { confirmed ->
            holder.clear(); holder.format = confirmed; holder.drmSession = null
            if (readFlags and SampleStream.FLAG_PEEK == 0) { queue.removeFirst(); deliveredFormat = confirmed; lock.notifyAll() }
            return C.RESULT_FORMAT_READ
        }
        buffer.clear(); buffer.timeUs = packet.timeUs; buffer.addFlag(C.BUFFER_FLAG_KEY_FRAME)
        if (readFlags and SampleStream.FLAG_OMIT_SAMPLE_DATA == 0) { buffer.ensureSpaceForWrite(packet.bytes.size); checkNotNull(buffer.data).put(packet.bytes) }
        if (readFlags and SampleStream.FLAG_PEEK == 0) {
            if (readFlags and SampleStream.FLAG_OMIT_SAMPLE_DATA != 0) packet.conversionSpan?.let { key ->
                conversion?.discarded(key, packet.pcmStart, packet.pcmFrames)
                if (conversion?.retireDsdConversionSpan(key) == true) outstandingSpans.remove(key)
                else { failure = NativeFormatException("DSD omitted span retirement unresolved"); buffer.clear(); return@synchronized C.RESULT_NOTHING_READ }
            }
            if (readFlags and SampleStream.FLAG_OMIT_SAMPLE_DATA != 0) packet.originObligation?.cancelUntransferred()
            else if (packet.originObligation != null) {
                if (deliveredOrigin != null) throw NativeFormatException("E-AC-3 source origin delivery overlap")
                deliveredOrigin = packet.originObligation
            }
            queue.removeFirst(); bytes -= packet.bytes.size; duration -= packet.durationUs; lock.notifyAll()
        }
        C.RESULT_BUFFER_READ
    }
    companion object { const val MIME = "audio/x-usbdac-normalized-pcm" }
}
