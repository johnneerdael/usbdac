package dev.usbdac.formats.essential

import androidx.media3.common.C
import dev.usbdac.media3.NativePcmNumericKind
import dev.usbdac.sourceio.OwnedLocalInputLease
import java.io.IOException
import java.nio.ByteBuffer
import java.nio.ByteOrder

@androidx.annotation.OptIn(androidx.media3.common.util.UnstableApi::class)
internal class CafPcmRegistration : NativeAudioBackendRegistration, NativeHostBackendRegistration {
    override val id = "caf-lpcm"
    override fun recognizes(prefix: ByteArray): Boolean = prefix.size >= 32 &&
        String(prefix, 0, 4, Charsets.US_ASCII) == "caff" && String(prefix, 8, 4, Charsets.US_ASCII) == "desc" &&
        String(prefix, 28, 4, Charsets.US_ASCII) == "lpcm"
    override fun probe(prefix: ByteArray): NativeBackendProbe = when {
        recognizes(prefix) -> NativeBackendProbe.CANDIDATE
        prefix.size >= 12 && prefix.size < 32 && String(prefix, 0, 4, Charsets.US_ASCII) == "caff" &&
            String(prefix, 8, 4, Charsets.US_ASCII) == "desc" -> NativeBackendProbe.NEED_UP_TO_1084
        else -> NativeBackendProbe.NOT_CANDIDATE
    }
    override fun requiredPrefixBytes(prefix: ByteArray): Int {
        if (!recognizes(prefix)) return prefix.size
        var at = 8L
        repeat(256) {
            if (at > 1048576L - 12) throw NativeBackendFailure("resource_limit", false)
            if (prefix.size.toLong() < at + 12) return (at + 12).toInt()
            val index = at.toInt()
            val name = String(prefix, index, 4, Charsets.US_ASCII)
            val size = ByteBuffer.wrap(prefix, index + 4, 8).order(ByteOrder.BIG_ENDIAN).long
            if (size < -1 || size == -1L && name != "data") throw NativeFormatException("CAF chunk size")
            val end = if (name == "data") Math.addExact(at, 16) else Math.addExact(Math.addExact(at, 12), size)
            if (end > 1048576) throw NativeBackendFailure("resource_limit", false)
            if (prefix.size.toLong() < end) return end.toInt()
            if (name == "data") return prefix.size
            at = end
        }
        throw NativeBackendFailure("resource_limit", false)
    }
    override fun prepare(request: NativeBackendRequest): PreparedNativeAudioInput {
        val owner = request.input; val receipt = owner.resourceReceipt()
        val now = { android.os.SystemClock.elapsedRealtime() }; val deadline = now() + 2000
        fun active() {
            if (request.cancelled() || owner.isCancelled()) throw IOException("CAF source cancelled")
            owner.validateIdentity(); if (owner.resourceReceipt() != receipt) throw SourceChangedException("CAF source changed")
        }
        val cursor = ContainerHeaderCursor(owner.grantedLength(), owner::readAt, ::active, now, deadline)
        val evidence = admitted(CafPcmHeaderScan.inspect(cursor, stopAtData = false))
        cursor.verifyRawEvidence(deadline, admission = true); active()
        return CafPcmInput(owner, evidence, request.cancelled) { active(); cursor.verifyRawEvidence(); active() }
    }
    override fun prepareHost(request: NativeHostBackendRequest): PreparedNativeAudioInput {
        val prefix = request.prefix(); val length = request.input.size()
        val cursor = ContainerHeaderCursor(if (length >= 0) length else Long.MAX_VALUE, { position, destination, offset, count ->
            if (position < 0 || position > prefix.size || count.toLong() > prefix.size - position) -1
            else { prefix.copyInto(destination, offset, position.toInt(), position.toInt() + count); count }
        }, { if (request.input.isCancelled()) throw IOException("CAF source cancelled") },
            { android.os.SystemClock.elapsedRealtime() }, android.os.SystemClock.elapsedRealtime() + 2000)
        val evidence = admitted(CafPcmHeaderScan.inspect(cursor, stopAtData = true, unknownLength = length < 0))
        return CafPcmStreamInput(request.input, prefix, evidence, length)
    }
    private fun admitted(result: CafPcmHeaderScan.Result): CafPcmHeaderScan.Evidence = when (result) {
        is CafPcmHeaderScan.Result.Qualified -> result.value
        is CafPcmHeaderScan.Result.Unqualified -> throw NativeBackendFailure("profile_unqualified", false)
        is CafPcmHeaderScan.Result.Corrupt -> throw NativeFormatException(result.reason)
        is CafPcmHeaderScan.Result.Protected -> throw dev.usbdac.player.SourceProtectionException(result.reason)
    }
}

private fun pcmDescriptor(e: CafPcmHeaderScan.Evidence, seek: String): NativeBackendDescriptor {
    val numeric = if (e.floating) NativePcmNumericKind.IEEE_FLOAT32 else NativePcmNumericKind.SIGNED_MSB_INT32
    val length = e.frames?.let { NativeBackendLength.ExactKnown(it) } ?: NativeBackendLength.RenderBounded(Long.MAX_VALUE / e.frameBytes)
    return NativeBackendDescriptor("caf-lpcm", "CAF linear PCM", "audio/x-caf", e.rate, e.channels, e.bits,
        e.frames ?: C.TIME_UNSET, numeric, null, false, "source_pcm_exact", "caf_header_order", 0,
        if (e.layout == null) (1..e.channels).toList() else emptyList(), length = length,
        origin = "CAF_PCM", sourcePrecisionBits = if (e.floating) null else e.bits,
        seekMethod = seek, requiresActivation = true, pcmLayout = e.layout)
        .also { if (!e.floating) it.markOriginalIntegerPrecision() }
}

private fun normalizeCafPcm(raw: ByteArray, e: CafPcmHeaderScan.Evidence): ByteArray {
    val width = e.bits / 8
    val output = ByteBuffer.allocate(Math.multiplyExact(raw.size / width, 4)).order(ByteOrder.LITTLE_ENDIAN)
    repeat(raw.size / width) { sample ->
        val offset = sample * width
        var value = 0
        repeat(width) { lane ->
            val at = if (e.littleEndian) offset + width - 1 - lane else offset + lane
            value = (value shl 8) or (raw[at].toInt() and 255)
        }
        if (!e.floating && e.bits < 32) value = value shl (32 - e.bits)
        if (e.floating && value and 0x7f800000 == 0x7f800000) throw IOException("Nonfinite CAF float")
        output.putInt(value)
    }
    return output.array()
}

@androidx.annotation.OptIn(androidx.media3.common.util.UnstableApi::class)
private class CafPcmInput(private val owner: OwnedLocalInputLease, private val e: CafPcmHeaderScan.Evidence,
    private val cancelledByHost: () -> Boolean, private val verify: () -> Unit) : PreparedNativeAudioInput {
    private val receipt = owner.resourceReceipt()
    override val descriptor = pcmDescriptor(e, "POSITIONAL_PCM")
    @Volatile private var cancelled = false
    private var active = false; private var frame = 0L; private var epoch = 0L
    private fun checkOwner() {
        if (cancelled || cancelledByHost() || owner.isCancelled()) throw IOException("CAF source cancelled")
        owner.validateIdentity(); if (owner.resourceReceipt() != receipt) throw SourceChangedException("CAF source changed")
    }
    override fun activate() { checkOwner(); check(!active); active = true }
    override fun retireDecoder() { active = false }
    override fun reprepare() = activate()
    override fun cancel() { cancelled = true }
    override fun close() { active = false }
    override fun seek(targetFrame: Long, nextEpoch: Long): NativeSeekResult {
        val total = checkNotNull(e.frames)
        if (!active || targetFrame !in 0..total || nextEpoch < 0) throw IOException("CAF seek range")
        checkOwner(); verify(); checkOwner(); frame = targetFrame; epoch = nextEpoch
        return NativeSeekResult(epoch, frame, frame == total, "POSITIONAL_PCM")
    }
    override fun next(): NativeNormalizedBlock? {
        checkOwner(); if (!active) throw IOException("CAF input inactive")
        val total = checkNotNull(e.frames); if (frame == total) return null
        val count = minOf(2048L, total - frame).toInt(); val raw = ByteArray(Math.multiplyExact(count, e.frameBytes))
        val start = Math.addExact(e.dataOffset, Math.multiplyExact(frame, e.frameBytes.toLong()))
        var offset = 0
        while (offset < raw.size) {
            val n = owner.readAt(Math.addExact(start, offset.toLong()), raw, offset, raw.size - offset)
            checkOwner(); if (n <= 0 || n > raw.size - offset) throw IOException("CAF PCM truncated"); offset += n
        }
        val first = frame; frame += count
        return NativeNormalizedBlock(epoch, first, count, descriptor.numericKind, normalizeCafPcm(raw, e), e.channels,
            NativeSpanProof.RenderedEngineSpan(first, count), e.layout?.descriptorRevision)
    }
}

@androidx.annotation.OptIn(androidx.media3.common.util.UnstableApi::class)
private class CafPcmStreamInput(private val host: NativeHostInput, private val prefix: ByteArray,
    private val e: CafPcmHeaderScan.Evidence, private val sourceLength: Long) : PreparedNativeAudioInput {
    override val descriptor = pcmDescriptor(e, "UNAVAILABLE")
    @Volatile private var cancelled = false
    private var active = false; private var ended = false; private var frame = 0L
    private var position = 0L; private var retained = ByteArray(0); private var retainedOffset = 0
    private fun checkActive() { if (cancelled || host.isCancelled()) throw IOException("CAF stream cancelled") }
    private fun read(bytes: ByteArray, offset: Int, count: Int): Int {
        checkActive()
        val n = if (retainedOffset < retained.size) {
            val size = minOf(count, retained.size - retainedOffset)
            retained.copyInto(bytes, offset, retainedOffset, retainedOffset + size); retainedOffset += size; size
        } else host.read(bytes, offset, count)
        checkActive()
        if (n == 0 || n < -1 || n > count) throw IOException("Invalid CAF stream read")
        if (n > 0) position = Math.addExact(position, n.toLong())
        return n
    }
    private fun readFully(bytes: ByteArray, start: Int = 0) {
        var offset = start
        while (offset < bytes.size) {
            val n = read(bytes, offset, bytes.size - offset)
            if (n == -1) throw IOException("CAF stream truncated")
            offset += n
        }
    }
    override fun activate() {
        checkActive(); check(!active)
        val actual = ByteArray(prefix.size); readFully(actual)
        if (!actual.contentEquals(prefix)) throw SourceChangedException("CAF stream prefix changed")
        val dataStart = Math.toIntExact(e.dataOffset)
        retained = actual.copyOfRange(dataStart, actual.size); retainedOffset = 0; position = e.dataOffset
        active = true
    }
    override fun retireDecoder() { active = false; retained = ByteArray(0) }
    override fun reprepare() { throw IOException("CAF one-pass source cannot rewind") }
    override fun cancel() { cancelled = true }
    override fun close() = retireDecoder()
    override fun seek(targetFrame: Long, nextEpoch: Long): NativeSeekResult =
        throw NativeBackendFailure("seek_unavailable_source_access", false)
    override fun next(): NativeNormalizedBlock? {
        checkActive(); if (!active) throw IOException("CAF input inactive"); if (ended) return null
        val total = e.frames
        if (total != null && frame == total) { finishContainer(); ended = true; return null }
        val requested = if (total == null) 2048 else minOf(2048L, total - frame).toInt()
        val raw = ByteArray(Math.multiplyExact(requested, e.frameBytes)); var used = 0
        while (used < raw.size) {
            val n = read(raw, used, raw.size - used)
            if (n == -1) {
                if (total != null || used % e.frameBytes != 0) throw IOException("CAF PCM truncated")
                ended = true; break
            }
            used += n
        }
        if (used == 0) return null
        val count = used / e.frameBytes
        val first = frame; frame = Math.addExact(frame, count.toLong())
        if (frame > ((descriptor.length as? NativeBackendLength.RenderBounded)?.maxFrames ?: Long.MAX_VALUE))
            throw IOException("CAF frame limit")
        return NativeNormalizedBlock(0, first, count, descriptor.numericKind,
            normalizeCafPcm(if (used == raw.size) raw else raw.copyOf(used), e), e.channels,
            NativeSpanProof.RenderedEngineSpan(first, count), e.layout?.descriptorRevision)
    }
    private fun finishContainer() {
        var chunks = 0
        while (sourceLength < 0 || position < sourceLength) {
            if (++chunks > 256) throw IOException("CAF trailing chunk limit")
            val header = ByteArray(12)
            val first = read(header, 0, 1)
            if (first == -1) {
                if (sourceLength >= 0 && position != sourceLength) throw IOException("CAF trailing data truncated")
                return
            }
            readFully(header, 1)
            val kind = String(header, 0, 4, Charsets.US_ASCII)
            val size = ByteBuffer.wrap(header).order(ByteOrder.BIG_ENDIAN).getLong(4)
            if (size < 0 || sourceLength >= 0 && size > sourceLength - position) throw IOException("CAF trailing chunk extent")
            if (kind in setOf("encr", "drms", "sinf")) throw dev.usbdac.player.SourceProtectionException("CAF protection chunk $kind")
            if (kind != "free") throw IOException("CAF trailing metadata requires separate admission")
            var remaining = size
            while (remaining > 0) {
                val chunk = ByteArray(minOf(remaining, 8192).toInt()); readFully(chunk); remaining -= chunk.size
            }
        }
        if (position != sourceLength) throw IOException("CAF trailing extent")
    }
}
