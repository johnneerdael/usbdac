package dev.usbdac.formats.archive.dsd

import androidx.annotation.OptIn
import androidx.media3.common.util.UnstableApi
import dev.usbdac.CaptureChannelPosition as P
import dev.usbdac.sourceio.OwnedLocalInputLease
import java.nio.ByteBuffer
import java.nio.ByteOrder

/** DSDIFF DST frames, decoded to chronological one-bit bytes by the isolated native codec. */
@OptIn(UnstableApi::class)
internal class DffDstSource private constructor(private val owner: OwnedLocalInputLease, private val cancelled: () -> Boolean,
    override val descriptor: DsdSourceDescriptor, private val firstFrame: Long, private val end: Long,
    private val frameCount: Long, private val frameRate: Int, private val retirement: dev.usbdac.player.PlaybackRetirementRegistry?) : DsdSource {
    private var decoder: DstNativeDecoder? = null
    private var cursor = firstFrame; private var frame = 0L; private var epoch = 0L; private var closed = false
    private var pending: ByteArray? = null; private var pendingOffset = 0; private var publishedBits = 0L
    private var crcPresent: Boolean? = null
    override fun activate(epoch: Long, firstBit: Long) {
        if (closed || this.epoch != 0L || firstBit != 0L || epoch <= 0) throw DsdSourceFailure("invalid_activation")
        decoder = DstNativeDecoder(descriptor.bitRate, descriptor.channels, frameRate, retirement); this.epoch = epoch
    }
    override fun seek(epoch: Long, firstBit: Long) {
        if (closed || decoder == null || epoch <= this.epoch || firstBit != 0L) throw DsdSourceFailure("invalid_seek")
        this.epoch = epoch; cursor = firstFrame; frame = 0; pending = null; pendingOffset = 0; publishedBits = 0; crcPresent = null
    }
    override fun next(): DsdSourceBlock? {
        val codec = decoder ?: throw DsdSourceFailure("not_active")
        if (cancelled() || owner.isCancelled()) throw DsdSourceFailure("cancelled")
        owner.validateIdentity()
        pending?.let { data ->
            val count = minOf(data.size - pendingOffset, 65536 / descriptor.channels * descriptor.channels)
            val first = publishedBits
            val part = data.copyOfRange(pendingOffset, pendingOffset + count)
            pendingOffset += count; publishedBits += (count / descriptor.channels).toLong() * 8
            if (pendingOffset == data.size) { pending = null; pendingOffset = 0 }
            return DsdSourceBlock(epoch, first, (count / descriptor.channels).toLong() * 8, 0, part)
        }
        if (frame == frameCount) {
            if (cursor != end) throw DsdSourceFailure("unexpected_dst_tail")
            owner.validateIdentity(); return null
        }
        if (end - cursor < 12) throw DsdSourceFailure("truncated_dst")
        val header = read(owner, cursor, 12, cancelled)
        val size = word64(header, 4); val payload = cursor + 12
        val rawSize = descriptor.bitRate.toLong() / frameRate / 8 * descriptor.channels
        val maxPacket = maxOf(32720L, rawSize + 1024).coerceAtMost(262144L)
        if (id(header) != "DSTF" || size !in 2..maxPacket || size > end - payload ||
            Math.addExact(size, size and 1L) > end - payload) throw DsdSourceFailure("invalid_dst_frame")
        val packet = read(owner, payload, size.toInt(), cancelled)
        cursor = payload + size + (size and 1L)
        val bits = codec.decode(packet)
        val expectedBytes = descriptor.bitRate / frameRate / 8 * descriptor.channels
        if (bits.size != expectedBytes) throw DsdSourceFailure("dst_frame_size")
        var hasCrc = false
        if (end - cursor >= 12) {
            val crcHeader = read(owner, cursor, 12, cancelled)
            if (id(crcHeader) == "DSTC") {
                if (word64(crcHeader, 4) != 4L || end - cursor < 16) throw DsdSourceFailure("invalid_dst_crc")
                val expected = ByteBuffer.wrap(read(owner, cursor + 12, 4, cancelled)).order(ByteOrder.BIG_ENDIAN).int
                if (dsdCrc(bits) { cancelled() || owner.isCancelled() } != expected) throw DsdSourceFailure("dst_crc_mismatch")
                cursor += 16; hasCrc = true
            }
        }
        if (crcPresent != null && crcPresent != hasCrc) throw DsdSourceFailure("inconsistent_dst_crc")
        if (cancelled() || owner.isCancelled()) throw DsdSourceFailure("cancelled")
        owner.validateIdentity()
        crcPresent = hasCrc; frame++
        pending = bits; pendingOffset = 0
        return next()
    }
    override fun cancel() = owner.cancel()
    override fun close() { if (!closed) { closed = true; decoder?.close(); decoder = null } }

    companion object {
        // DSDIFF 1.5: x^32 + x^31 + x^4 + 1, MSB-first, initial remainder zero.
        private fun dsdCrc(bytes: ByteArray, cancelled: () -> Boolean): Int {
            var remainder = 0
            for ((index, byte) in bytes.withIndex()) {
                if (index % 1024 == 0 && cancelled()) throw DsdSourceFailure("cancelled")
                for (bit in 7 downTo 0) {
                val carry = ((remainder ushr 31) xor ((byte.toInt() ushr bit) and 1)) != 0
                remainder = remainder shl 1
                if (carry) remainder = remainder xor 0x80000011.toInt()
                }
            }
            return remainder
        }
        private fun id(bytes: ByteArray, offset: Int = 0) = String(bytes, offset, 4, Charsets.US_ASCII)
        private fun word64(bytes: ByteArray, offset: Int) = ByteBuffer.wrap(bytes, offset, 8).order(ByteOrder.BIG_ENDIAN).long
        private fun read(owner: OwnedLocalInputLease, offset: Long, count: Int, cancelled: () -> Boolean): ByteArray {
            if (offset < 0 || count < 0 || offset > owner.grantedLength() - count) throw DsdSourceFailure("source_bounds")
            val result = ByteArray(count); var done = 0; owner.validateIdentity()
            while (done < count) {
                if (cancelled() || owner.isCancelled()) throw DsdSourceFailure("cancelled")
                val n = owner.readAt(offset + done, result, done, minOf(65536, count - done))
                if (n <= 0 || n > count - done) throw DsdSourceFailure("truncated")
                done += n
            }
            owner.validateIdentity(); return result
        }
        fun prepare(owner: OwnedLocalInputLease, cancelled: () -> Boolean, retirement: dev.usbdac.player.PlaybackRetirementRegistry? = null): DffDstSource {
            val length = owner.grantedLength(); val head = read(owner, 0, 16, cancelled)
            if (id(head) != "FRM8" || id(head, 12) != "DSD ") throw DsdSourceFailure("invalid_dff")
            val size = word64(head, 4); if (size < 4 || size > length - 12) throw DsdSourceFailure("invalid_dff_size")
            val end = 12 + size; var cursor = 16L; var rate = 0; var positions: List<P>? = null; var compression: String? = null
            var versionSeen = false; var dstStart = -1L; var dstEnd = -1L; var budget = 1024 * 1024; var chunks = 0
            fun metadata(offset: Long, count: Int): ByteArray { if (count > budget) throw DsdSourceFailure("header_limit"); budget -= count; return read(owner, offset, count, cancelled) }
            fun properties(start: Long, limit: Long) {
                var at = start
                while (at < limit) {
                    if (++chunks > 4096 || limit - at < 12) throw DsdSourceFailure("chunk_bounds")
                    val h = metadata(at, 12); val kind = id(h); val n = word64(h, 4); val body = at + 12
                    if (n < 0 || n > limit - body || Math.addExact(n, n and 1L) > limit - body) throw DsdSourceFailure("chunk_bounds")
                    when (kind) {
                        "FS  " -> { if (rate != 0 || n != 4L) throw DsdSourceFailure("invalid_rate"); rate = ByteBuffer.wrap(metadata(body, 4)).order(ByteOrder.BIG_ENDIAN).int }
                        "CMPR" -> { if (compression != null || n < 5) throw DsdSourceFailure("invalid_compression"); compression = id(metadata(body, 4)) }
                        "CHNL" -> {
                            if (positions != null || n !in 6L..34L) throw DsdSourceFailure("invalid_channels")
                            val data = metadata(body, n.toInt()); val count = ByteBuffer.wrap(data).order(ByteOrder.BIG_ENDIAN).short.toInt() and 0xffff
                            if (count !in 1..6 || n != 2L + count * 4L) throw DsdSourceFailure("invalid_channels")
                            positions = (0 until count).map { index -> when (id(data, 2 + index * 4)) {
                                "SLFT", "MLFT" -> P.FRONT_LEFT; "SRGT", "MRGT" -> P.FRONT_RIGHT
                                "C   " -> P.FRONT_CENTER; "LFE " -> P.LOW_FREQUENCY; "LS  " -> P.BACK_LEFT; "RS  " -> P.BACK_RIGHT
                                else -> throw DsdSourceFailure("unsupported_channel")
                            } }
                        }
                    }
                    at = body + n + (n and 1L)
                }
                if (at != limit) throw DsdSourceFailure("chunk_bounds")
            }
            while (cursor < end) {
                if (++chunks > 4096 || end - cursor < 12) throw DsdSourceFailure("chunk_bounds")
                val h = metadata(cursor, 12); val kind = id(h); val n = word64(h, 4); val body = cursor + 12
                if (n < 0 || n > end - body || Math.addExact(n, n and 1L) > end - body) throw DsdSourceFailure("chunk_bounds")
                if (kind == "FVER") {
                    if (versionSeen || n != 4L) throw DsdSourceFailure("invalid_dff_version")
                    val version = ByteBuffer.wrap(metadata(body, 4)).order(ByteOrder.BIG_ENDIAN).int
                    if ((version ushr 24) != 1 || (version ushr 16 and 0xff) > 5) throw DsdSourceFailure("unsupported_dff_version")
                    versionSeen = true
                }
                if (kind == "PROP") { if (n < 4 || id(metadata(body, 4)) != "SND ") throw DsdSourceFailure("invalid_properties"); properties(body + 4, body + n) }
                if (kind == "DST ") { if (dstStart >= 0) throw DsdSourceFailure("multiple_audio_chunks"); dstStart = body; dstEnd = body + n }
                cursor = body + n + (n and 1L)
            }
            val channelOrder = positions ?: throw DsdSourceFailure("missing_channels")
            if (!versionSeen || compression != "DST " || rate !in setOf(2_822_400, 5_644_800, 11_289_600, 22_579_200) || dstStart < 0 || dstEnd - dstStart < 18 || channelOrder.distinct().size != channelOrder.size)
                throw DsdSourceFailure("unsupported_dst_profile")
            val first = metadata(dstStart, 18)
            if (id(first) != "FRTE" || word64(first, 4) != 6L) throw DsdSourceFailure("missing_dst_frame_table")
            val info = ByteBuffer.wrap(first, 12, 6).order(ByteOrder.BIG_ENDIAN)
            val frames = info.int.toLong() and 0xffffffffL; val fps = info.short.toInt() and 0xffff
            if (frames <= 0 || fps != 75 || rate % (fps * 8) != 0) throw DsdSourceFailure("unsupported_dst_frame_rate")
            val bits = Math.multiplyExact(frames, (rate / fps).toLong())
            return DffDstSource(owner, cancelled, DsdSourceDescriptor(rate, channelOrder, bits, "DSDIFF_DST", owner.resourceReceipt().token), dstStart + 18, dstEnd, frames, fps, retirement)
        }
    }
}
