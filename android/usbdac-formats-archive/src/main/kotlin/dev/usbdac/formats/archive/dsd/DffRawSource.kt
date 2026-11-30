package dev.usbdac.formats.archive.dsd

import androidx.annotation.OptIn
import androidx.media3.common.util.UnstableApi
import dev.usbdac.CaptureChannelPosition as P
import dev.usbdac.sourceio.OwnedLocalInputLease
import java.nio.ByteBuffer
import java.nio.ByteOrder

/** Bounded DSDIFF raw-DSD owner. Compressed DST requires its own frame decoder. */
@OptIn(UnstableApi::class)
internal class DffRawSource private constructor(private val owner: OwnedLocalInputLease,
    private val cancelled: () -> Boolean, override val descriptor: DsdSourceDescriptor,
    private val mediaOffset: Long, private val mediaBytes: Long) : DsdSource {
    private var epoch = 0L
    private var byteFrame = 0L
    private var closed = false
    override val supportsByteAlignedSeek: Boolean get() = true
    override fun activate(epoch: Long, firstBit: Long) {
        if (this.epoch != 0L) throw DsdSourceFailure("already_active")
        position(epoch, firstBit)
    }
    override fun seek(epoch: Long, firstBit: Long) {
        if (this.epoch == 0L || epoch <= this.epoch) throw DsdSourceFailure("invalid_epoch")
        position(epoch, firstBit)
    }
    private fun position(epoch: Long, firstBit: Long) {
        if (closed || epoch <= 0 || firstBit !in 0..descriptor.validBitsPerChannel || firstBit % 8 != 0L)
            throw DsdSourceFailure("unsupported_bit_seek")
        owner.validateIdentity(); this.epoch = epoch; byteFrame = firstBit / 8
    }
    override fun next(): DsdSourceBlock? {
        if (closed || epoch == 0L) throw DsdSourceFailure("not_active")
        if (cancelled() || owner.isCancelled()) throw DsdSourceFailure("cancelled")
        val totalFrames = mediaBytes / descriptor.channels
        if (byteFrame == totalFrames) { owner.validateIdentity(); return null }
        val frames = minOf(totalFrames - byteFrame, (65536 / descriptor.channels).toLong()).toInt()
        val bytes = ByteArray(frames * descriptor.channels)
        owner.validateIdentity()
        readExact(owner, Math.addExact(mediaOffset, Math.multiplyExact(byteFrame, descriptor.channels.toLong())), bytes, cancelled)
        owner.validateIdentity()
        val first = Math.multiplyExact(byteFrame, 8); byteFrame += frames
        return DsdSourceBlock(epoch, first, frames.toLong() * 8, 0, bytes)
    }
    override fun cancel() { owner.cancel() }
    override fun close() { closed = true } // outer period owns the input lease

    companion object {
        fun prepare(owner: OwnedLocalInputLease, cancelled: () -> Boolean): DffRawSource {
            val length = owner.grantedLength()
            var budget = 1024 * 1024
            var chunks = 0
            fun read(offset: Long, count: Int): ByteArray {
                if (count < 0 || count > budget || offset < 0 || offset > length - count) throw DsdSourceFailure("header_bounds")
                budget -= count
                return ByteArray(count).also { readExact(owner, offset, it, cancelled) }
            }
            fun id(bytes: ByteArray, offset: Int = 0): String = String(bytes, offset, 4, Charsets.US_ASCII)
            fun u64(bytes: ByteArray, offset: Int): Long = ByteBuffer.wrap(bytes, offset, 8).order(ByteOrder.BIG_ENDIAN).long
            val head = read(0, 16)
            if (id(head) != "FRM8" || id(head, 12) != "DSD ") throw DsdSourceFailure("invalid_dff")
            val formSize = u64(head, 4)
            if (formSize < 4 || formSize > length - 12) throw DsdSourceFailure("invalid_dff_size")
            val end = Math.addExact(12L, formSize)
            var rate = 0; var channels: List<P>? = null; var compression: String? = null; var versionSeen = false
            var dataOffset = -1L; var dataSize = -1L
            fun walk(start: Long, limit: Long, properties: Boolean) {
                var at = start
                while (at < limit) {
                    if (++chunks > 4096 || limit - at < 12) throw DsdSourceFailure("chunk_bounds")
                    val header = read(at, 12); val name = id(header); val size = u64(header, 4)
                    if (size < 0 || size > limit - at - 12) throw DsdSourceFailure("chunk_bounds")
                    val payload = at + 12; val padded = Math.addExact(size, size and 1L)
                    if (padded > limit - payload) throw DsdSourceFailure("chunk_padding")
                    when {
                        !properties && name == "FVER" -> {
                            if (versionSeen || size != 4L) throw DsdSourceFailure("invalid_dff_version")
                            val version = ByteBuffer.wrap(read(payload, 4)).order(ByteOrder.BIG_ENDIAN).int
                            if ((version ushr 24) != 1 || (version ushr 16 and 0xff) > 5) throw DsdSourceFailure("unsupported_dff_version")
                            versionSeen = true
                        }
                        !properties && name == "PROP" -> {
                            if (size < 4 || id(read(payload, 4)) != "SND ") throw DsdSourceFailure("invalid_properties")
                            walk(payload + 4, payload + size, true)
                        }
                        properties && name == "FS  " -> {
                            if (size != 4L || rate != 0) throw DsdSourceFailure("invalid_rate")
                            rate = ByteBuffer.wrap(read(payload, 4)).order(ByteOrder.BIG_ENDIAN).int
                        }
                        properties && name == "CHNL" -> {
                            if (channels != null || size !in 6L..34L) throw DsdSourceFailure("invalid_channels")
                            val value = read(payload, size.toInt()); val count = ByteBuffer.wrap(value).order(ByteOrder.BIG_ENDIAN).short.toInt() and 0xffff
                            if (count !in 1..8 || size != (2 + 4 * count).toLong()) throw DsdSourceFailure("invalid_channels")
                            channels = (0 until count).map { index -> when (id(value, 2 + 4 * index)) {
                                "SLFT", "MLFT" -> P.FRONT_LEFT; "SRGT", "MRGT" -> P.FRONT_RIGHT; "C   ", "M   " -> P.FRONT_CENTER
                                "LFE " -> P.LOW_FREQUENCY; "LS  " -> P.BACK_LEFT; "RS  " -> P.BACK_RIGHT
                                else -> throw DsdSourceFailure("unsupported_channel")
                            } }
                        }
                        properties && name == "CMPR" -> {
                            if (compression != null || size < 5L) throw DsdSourceFailure("invalid_compression")
                            compression = id(read(payload, 4))
                        }
                        !properties && name in setOf("DSD ", "DST ") -> {
                            if (dataOffset >= 0) throw DsdSourceFailure("multiple_audio_chunks")
                            dataOffset = payload; dataSize = size
                            if (name == "DST ") throw DsdSourceFailure("dst_requires_decoder")
                        }
                    }
                    at = Math.addExact(payload, padded)
                }
                if (at != limit) throw DsdSourceFailure("chunk_bounds")
            }
            owner.validateIdentity(); walk(16, end, false); owner.validateIdentity()
            val positions = channels ?: throw DsdSourceFailure("missing_channels")
            if (!versionSeen || compression != "DSD " || rate !in setOf(2_822_400, 3_072_000, 5_644_800, 6_144_000, 11_289_600, 12_288_000, 22_579_200, 24_576_000) ||
                dataOffset < 0 || dataSize <= 0 || dataSize % positions.size != 0L || positions.distinct().size != positions.size)
                throw DsdSourceFailure("unsupported_dff_profile")
            return DffRawSource(owner, cancelled, DsdSourceDescriptor(rate, positions,
                Math.multiplyExact(dataSize / positions.size, 8), "DSDIFF_RAW", owner.resourceReceipt().token), dataOffset, dataSize)
        }
        private fun readExact(owner: OwnedLocalInputLease, offset: Long, bytes: ByteArray, cancelled: () -> Boolean) {
            var done = 0
            while (done < bytes.size) {
                if (cancelled() || owner.isCancelled()) throw DsdSourceFailure("cancelled")
                val count = owner.readAt(offset + done, bytes, done, minOf(65536, bytes.size - done))
                if (count <= 0 || count > bytes.size - done) throw DsdSourceFailure("truncated")
                done += count
            }
        }
    }
}
