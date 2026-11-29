package dev.usbdac.formats.essential

import dev.usbdac.media3.NativePcmNumericKind
import dev.usbdac.sourceio.OwnedLocalInputLease
import java.io.IOException
import java.nio.ByteBuffer
import java.nio.ByteOrder
import java.util.zip.CRC32

internal class TtaHeaderCorruptException(message: String) : IOException(message)

/** TTA1 header/table admission and frame CRC checks on the original local lease. */
@androidx.annotation.OptIn(androidx.media3.common.util.UnstableApi::class)
internal class TtaRegistration : NativeAudioBackendRegistration, NativeHostBackendRegistration {
    override val id = "ffmpeg-tta"
    override fun recognizes(prefix: ByteArray) = prefix.size >= 4 && String(prefix, 0, 4, Charsets.US_ASCII) == "TTA1"
    override fun requiredPrefixBytes(prefix: ByteArray): Int {
        if (prefix.size < 4 || String(prefix, 0, 4, Charsets.US_ASCII) != "TTA1") return prefix.size
        if (prefix.size < 22) return maxOf(prefix.size, 22)
        val h = ByteBuffer.wrap(prefix).order(ByteOrder.LITTLE_ENDIAN)
        val format = h.getShort(4).toInt() and 65535; val channels = h.getShort(6).toInt() and 65535; val bits = h.getShort(8).toInt() and 65535
        val rate = h.getInt(10); val samples = h.getInt(14).toLong() and 0xffffffffL; val checksum = h.getInt(18).toLong() and 0xffffffffL
        if (format == 2) throw dev.usbdac.player.SourceProtectionException("Encrypted TTA")
        if (format != 1 || channels !in 1..2 || bits !in setOf(8, 16, 24) || rate !in 1..384000 || samples == 0L) throw NativeBackendFailure("profile_unqualified", false)
        if (crc(prefix, 0, 18) != checksum) throw TtaHeaderCorruptException("TTA header CRC")
        val frame = rate.toLong() * 256 / 245; val count = (samples + frame - 1) / frame
        if (count !in 1..131072 || frame * channels * 4 > 4L * 1024 * 1024) throw NativeBackendFailure("resource_limit", false)
        return maxOf(prefix.size, 26 + count.toInt() * 4)
    }
    override fun prepareHost(request: NativeHostBackendRequest): PreparedNativeAudioInput {
        val prefix = request.prefix()
        if (prefix.size < 26 || !recognizes(prefix)) throw NativeFormatException("TTA header truncated")
        val h = ByteBuffer.wrap(prefix).order(ByteOrder.LITTLE_ENDIAN); h.position(4)
        val format = h.short.toInt() and 65535; val channels = h.short.toInt() and 65535; val bits = h.short.toInt() and 65535
        val rate = h.int; val frames = h.int.toLong() and 0xffffffffL; val checksum = h.int.toLong() and 0xffffffffL
        if (format == 2) throw dev.usbdac.player.SourceProtectionException("Encrypted TTA")
        if (format != 1 || channels !in 1..2 || bits !in setOf(8, 16, 24) || rate !in 1..384000 || frames == 0L)
            throw NativeBackendFailure("profile_unqualified", false)
        if (crc(prefix, 0, 18) != checksum) throw TtaHeaderCorruptException("TTA header CRC")
        val frameLength = (rate.toLong() * 256 / 245).toInt(); val count = (frames + frameLength - 1) / frameLength
        if (count !in 1..131072 || frameLength.toLong() * channels * 4 > 4L * 1024 * 1024) throw NativeBackendFailure("resource_limit", false)
        val metadata = 26 + count.toInt() * 4
        if (prefix.size < metadata || crc(prefix, 22, metadata - 26) != (ByteBuffer.wrap(prefix).order(ByteOrder.LITTLE_ENDIAN).getInt(metadata - 4).toLong() and 0xffffffffL))
            throw NativeFormatException("TTA seek table CRC or extent")
        val table = ByteBuffer.wrap(prefix).order(ByteOrder.LITTLE_ENDIAN); table.position(22)
        val sizes = IntArray(count.toInt()) { (table.int.toLong() and 0xffffffffL).also { if (it !in 5..8L * 1024 * 1024) throw NativeFormatException("TTA frame size") }.toInt() }
        val totalBytes = sizes.fold(metadata.toLong()) { sum, size -> Math.addExact(sum, size.toLong()) }
        if (request.input.size() >= 0 && totalBytes > request.input.size()) throw NativeFormatException("TTA frame extent")
        return TtaSequentialInput(request.input, prefix, metadata, prefix.copyOfRange(0, 22), sizes, channels, bits, rate, frames, frameLength)
    }
    override fun inspect(request: NativeBackendRequest): NativeBackendInspection {
        val source = prepare(request)
        return object : NativeBackendInspection {
            private var pending: PreparedNativeAudioInput? = source
            override fun commit() = checkNotNull(pending).also { pending = null }
            override fun close() { pending?.close(); pending = null }
        }
    }
    override fun prepare(request: NativeBackendRequest): PreparedNativeAudioInput {
        val owner = request.input; val receipt = owner.resourceReceipt(); val now = { android.os.SystemClock.elapsedRealtime() }; val deadline = now() + 2000
        fun active() {
            if (request.cancelled() || owner.isCancelled()) throw IOException("TTA admission cancelled")
            owner.validateIdentity(); if (owner.resourceReceipt() != receipt) throw SourceChangedException("TTA owner changed")
        }
        val cursor = ContainerHeaderCursor(owner.grantedLength(), owner::readAt, ::active, now, deadline)
        val header = cursor.read(0, 22); val h = ByteBuffer.wrap(header).order(ByteOrder.LITTLE_ENDIAN)
        if (h.int != 0x31415454) throw NativeFormatException("Invalid TTA signature")
        val format = h.short.toInt() and 65535; val channels = h.short.toInt() and 65535; val bits = h.short.toInt() and 65535
        val rate = h.int; val frames = h.int.toLong() and 0xffffffffL; val checksum = h.int.toLong() and 0xffffffffL
        if (format == 2) throw dev.usbdac.player.SourceProtectionException("Encrypted TTA")
        if (format != 1 || channels !in 1..2 || bits !in setOf(8, 16, 24) || rate !in 1..384000 || frames == 0L)
            throw NativeBackendFailure("profile_unqualified", false)
        if (crc(header, 0, 18) != checksum) throw TtaHeaderCorruptException("TTA header CRC")
        val frameLength = (rate.toLong() * 256 / 245).toInt()
        if (frameLength <= 0 || frameLength.toLong() * channels * 4 > 4L * 1024 * 1024) throw NativeBackendFailure("resource_limit", false)
        val count = (frames + frameLength - 1) / frameLength
        if (count !in 1..131072) throw NativeBackendFailure("resource_limit", false)
        val table = cursor.read(22, Math.addExact(Math.multiplyExact(count.toInt(), 4), 4))
        val tableBuffer = ByteBuffer.wrap(table).order(ByteOrder.LITTLE_ENDIAN)
        if (crc(table, 0, table.size - 4) != (tableBuffer.getInt(table.size - 4).toLong() and 0xffffffffL)) throw NativeFormatException("TTA seek table CRC")
        var offset = 22L + table.size; val positions = LongArray(count.toInt()); val sizes = IntArray(count.toInt())
        for (i in sizes.indices) {
            cursor.consumeWork(1)
            val size = tableBuffer.int.toLong() and 0xffffffffL
            if (size !in 5..8L * 1024 * 1024 || offset > cursor.length || size > cursor.length - offset) throw NativeFormatException("TTA frame extent")
            positions[i] = offset; sizes[i] = size.toInt(); offset = Math.addExact(offset, size)
        }
        cursor.verifyRawEvidence(deadline, admission = true); active()
        return TtaInput(owner, header, positions, sizes, channels, bits, rate, frames, frameLength, request.cancelled) { active(); cursor.verifyRawEvidence(); active() }
    }
    companion object {
        fun crc(data: ByteArray, offset: Int, length: Int): Long = CRC32().apply { update(data, offset, length) }.value
    }
}

@androidx.annotation.OptIn(androidx.media3.common.util.UnstableApi::class)
internal class TtaInput(private val owner: OwnedLocalInputLease, header: ByteArray, private val positions: LongArray,
    private val sizes: IntArray, private val channels: Int, private val bits: Int, private val rate: Int, private val total: Long,
    private val frameLength: Int, private val cancelledByHost: () -> Boolean, private val verifyHeaders: () -> Unit) : PreparedNativeAudioInput, dev.usbdac.player.PlaybackRetirementRegistryConsumer {
    private val contexts = NativeContextScope()
    override fun bindPlaybackRetirement(registry: dev.usbdac.player.PlaybackRetirementRegistry) = contexts.bindPlaybackRetirement(registry)
    private val receipt = owner.resourceReceipt(); private val header = header.copyOf()
    override val descriptor = NativeBackendDescriptor("ffmpeg-tta", "TTA1", "audio/tta", rate, channels, bits, total,
        NativePcmNumericKind.SIGNED_MSB_INT32, null, false, "lossless_integer", "tta_channel_order", 0,
        (1..channels).toList(), origin = "TTA", sourcePrecisionBits = bits, engineVersion = "FFmpeg 9.1", seekMethod = "INDEXED_FRAME", requiresActivation = true)
    @Volatile private var cancelled = false
    private var decoder: NativeDecoder? = null; private var index = 0; private var epoch = 0L; private var target = 0L
    private var emitted = 0L; private var decoded: DecodedFrame? = null; private var decodedOffset = 0; private var drained = false
    private fun active() {
        if (cancelled || cancelledByHost() || owner.isCancelled()) throw IOException("TTA source cancelled")
        owner.validateIdentity(); if (owner.resourceReceipt() != receipt) throw SourceChangedException("TTA source changed")
    }
    override fun activate() {
        active(); check(decoder == null)
        val codec = NativeDecoder.codecId("tta")
        val config = ByteBuffer.allocate(80 + header.size).order(ByteOrder.LITTLE_ENDIAN).put("UFG2".toByteArray())
            .putInt(codec).putInt(rate).putInt(channels).putInt(bits).putInt(1).putInt(rate).putLong(total)
            .putInt(header.size).putInt(1).putInt(0).putInt(bits).putInt(-99).putInt(0).putInt(0).putInt(0).putLong(0).putInt(0).put(header).array()
        decoder = NativeDecoder.create(config, contexts.registry)
    }
    override fun retireDecoder() { decoder?.close(); decoder = null; decoded = null; decodedOffset = 0 }
    override fun reprepare() { index = 0; target = 0; emitted = 0; drained = false; activate() }
    override fun cancel() { cancelled = true }
    override fun close() = retireDecoder()
    override fun seek(targetFrame: Long, nextEpoch: Long): NativeSeekResult {
        if (targetFrame !in 0..total || nextEpoch < 0) throw IOException("TTA seek range")
        retireDecoder(); active(); verifyHeaders(); active(); epoch = nextEpoch; target = targetFrame; emitted = targetFrame; drained = false
        index = if (targetFrame == total) sizes.size else (targetFrame / frameLength).toInt()
        if (targetFrame < total) {
            activate(); val block = decodeNextFrame() ?: throw IOException("TTA seek reached unexpected end")
            val frameStart = index.toLong().minus(1) * frameLength
            if (block.pts != frameStart || targetFrame < frameStart || targetFrame >= frameStart + block.frames) throw IOException("TTA seek landing")
            decoded = block; decodedOffset = (targetFrame - frameStart).toInt()
        }
        active(); return NativeSeekResult(epoch, targetFrame, targetFrame == total, "INDEXED_FRAME")
    }
    private fun decodeNextFrame(): DecodedFrame? {
        active()
        if (index == sizes.size) {
            if (!drained) {
                drained = true
                if (parseDecodedBlocks(checkNotNull(decoder).decode(null), channels).isNotEmpty()) throw IOException("TTA unexpected delayed output")
            }
            return null
        }
        val frameIndex = index; val bytes = ByteArray(sizes[index]); var done = 0
        while (done < bytes.size) {
            active(); val n = owner.readAt(positions[index] + done, bytes, done, bytes.size - done); active()
            if (n <= 0 || n > bytes.size - done) throw IOException("TTA frame truncated")
            done += n
        }
        val crc = ByteBuffer.wrap(bytes, bytes.size - 4, 4).order(ByteOrder.LITTLE_ENDIAN).int.toLong() and 0xffffffffL
        if (TtaRegistration.crc(bytes, 0, bytes.size - 4) != crc) throw IOException("TTA frame CRC")
        val start = frameIndex.toLong() * frameLength; val count = minOf(frameLength.toLong(), total - start).toInt()
        val packet = ByteBuffer.allocate(32 + bytes.size).order(ByteOrder.LITTLE_ENDIAN).put("UFP1".toByteArray())
            .putLong(start).putLong(start).putLong(count.toLong()).putInt(bytes.size).put(bytes).array()
        val frames = parseDecodedBlocks(checkNotNull(decoder).decode(packet), channels)
        active(); if (frames.size != 1 || frames[0].pts != start || frames[0].frames != count) throw IOException("TTA decoded frame mismatch")
        index++; return frames.single()
    }
    override fun next(): NativeNormalizedBlock? {
        active()
        if (emitted == total) { if (!drained && decoder != null) decodeNextFrame(); return null }
        val frame = decoded ?: decodeNextFrame()?.also { decoded = it; decodedOffset = maxOf(0L, target - it.pts).toInt() }
            ?: throw IOException("TTA premature end")
        if (frame.pts + decodedOffset != emitted) throw IOException("TTA output discontinuity")
        val count = minOf(frame.frames - decodedOffset, 65536 / (channels * 4))
        if (count <= 0) throw IOException("TTA output geometry")
        val pcm = frame.pcm.duplicate().apply { position(decodedOffset * channels * 4); limit((decodedOffset + count) * channels * 4) }
        val bytes = ByteArray(pcm.remaining()).also(pcm::get); val first = emitted
        emitted += count; decodedOffset += count; if (decodedOffset == frame.frames) { decoded = null; decodedOffset = 0 }
        return NativeNormalizedBlock(epoch, first, count, NativePcmNumericKind.SIGNED_MSB_INT32, bytes, channels,
            NativeSpanProof.VerifiedCodingGroup(frame.pts, frame.frames))
    }
}

/** Sequential TTA source: header/table replay and packet CRCs remain on the same committed host. */
@androidx.annotation.OptIn(androidx.media3.common.util.UnstableApi::class)
internal class TtaSequentialInput(private val host: NativeHostInput, prefix: ByteArray, private val metadataSize: Int, header: ByteArray,
    private val sizes: IntArray, private val channels: Int, private val bits: Int, private val rate: Int, private val total: Long,
    private val frameLength: Int) : PreparedNativeAudioInput, dev.usbdac.player.PlaybackRetirementRegistryConsumer {
    private val contexts = NativeContextScope()
    override fun bindPlaybackRetirement(registry: dev.usbdac.player.PlaybackRetirementRegistry) = contexts.bindPlaybackRetirement(registry)
    private val original = prefix.copyOf(); private val header = header.copyOf()
    override val descriptor = NativeBackendDescriptor("ffmpeg-tta", "TTA1", "audio/tta", rate, channels, bits, total,
        NativePcmNumericKind.SIGNED_MSB_INT32, null, false, "lossless_integer", "tta_channel_order", 0, (1..channels).toList(),
        origin = "TTA", sourcePrecisionBits = bits, engineVersion = "FFmpeg 9.1", seekMethod = "UNAVAILABLE", requiresActivation = true)
    @Volatile private var cancelled = false
    private var decoder: NativeDecoder? = null; private var stash = ByteArray(0); private var stashOffset = 0
    private var index = 0; private var emitted = 0L; private var decoded: DecodedFrame? = null; private var decodedOffset = 0; private var drained = false
    private fun active() { if (cancelled || host.isCancelled()) throw IOException("TTA source cancelled") }
    private fun readFully(data: ByteArray) {
        var at = 0
        while (at < data.size) {
            active()
            if (stashOffset < stash.size) { val n = minOf(data.size - at, stash.size - stashOffset); stash.copyInto(data, at, stashOffset, stashOffset + n); stashOffset += n; at += n }
            else { val n = host.read(data, at, data.size - at); active(); if (n <= 0 || n > data.size - at) throw IOException("TTA frame truncated"); at += n }
        }
    }
    override fun activate() {
        active(); check(decoder == null)
        val prefix = ByteArray(original.size); var at = 0
        while (at < prefix.size) { val n = host.read(prefix, at, prefix.size - at); active(); if (n <= 0 || n > prefix.size - at) throw IOException("TTA prefix truncated"); at += n }
        if (!prefix.contentEquals(original)) throw SourceChangedException("TTA prefix changed")
        stash = prefix.copyOfRange(metadataSize, prefix.size); stashOffset = 0
        val codec = NativeDecoder.codecId("tta")
        val wire = ByteBuffer.allocate(80 + header.size).order(ByteOrder.LITTLE_ENDIAN).put("UFG2".toByteArray()).putInt(codec).putInt(rate).putInt(channels)
            .putInt(bits).putInt(1).putInt(rate).putLong(total).putInt(header.size).putInt(1).putInt(0).putInt(bits).putInt(-99).putInt(0)
            .putInt(0).putInt(0).putLong(0).putInt(0).put(header).array()
        decoder = NativeDecoder.create(wire, contexts.registry)
    }
    override fun retireDecoder() { decoder?.close(); decoder = null; decoded = null; stash = ByteArray(0) }
    override fun reprepare() { throw IOException("TTA one-pass source cannot rewind") }
    override fun cancel() { cancelled = true }
    override fun close() = retireDecoder()
    override fun seek(targetFrame: Long, nextEpoch: Long): NativeSeekResult = throw IOException("TTA sequential seek unavailable")
    override fun next(): NativeNormalizedBlock? {
        active()
        if (emitted == total) {
            if (!drained && decoder != null) { drained = true; if (parseDecodedBlocks(checkNotNull(decoder).decode(null), channels).isNotEmpty()) throw IOException("TTA delayed output") }
            return null
        }
        var current = decoded
        if (current == null) {
            if (index >= sizes.size) throw IOException("TTA premature end")
            val raw = ByteArray(sizes[index]); readFully(raw)
            val expectedCrc = ByteBuffer.wrap(raw, raw.size - 4, 4).order(ByteOrder.LITTLE_ENDIAN).int.toLong() and 0xffffffffL
            if (TtaRegistration.crc(raw, 0, raw.size - 4) != expectedCrc) throw IOException("TTA frame CRC")
            val start = index.toLong() * frameLength; val count = minOf(frameLength.toLong(), total - start).toInt()
            val packet = ByteBuffer.allocate(32 + raw.size).order(ByteOrder.LITTLE_ENDIAN).put("UFP1".toByteArray())
                .putLong(start).putLong(start).putLong(count.toLong()).putInt(raw.size).put(raw).array()
            val output = parseDecodedBlocks(checkNotNull(decoder).decode(packet), channels); active()
            if (output.size != 1 || output[0].pts != start || output[0].frames != count) throw IOException("TTA frame geometry")
            index++; current = output.single(); decoded = current; decodedOffset = 0
        }
        if (current.pts + decodedOffset != emitted) throw IOException("TTA output discontinuity")
        val count = minOf(current.frames - decodedOffset, 65536 / (channels * 4))
        val pcm = current.pcm.duplicate().apply { position(decodedOffset * channels * 4); limit((decodedOffset + count) * channels * 4) }
        val bytes = ByteArray(pcm.remaining()).also(pcm::get); val first = emitted
        emitted += count; decodedOffset += count; if (decodedOffset == current.frames) { decoded = null; decodedOffset = 0 }
        return NativeNormalizedBlock(0, first, count, NativePcmNumericKind.SIGNED_MSB_INT32, bytes, channels,
            NativeSpanProof.VerifiedCodingGroup(current.pts, current.frames))
    }
}
