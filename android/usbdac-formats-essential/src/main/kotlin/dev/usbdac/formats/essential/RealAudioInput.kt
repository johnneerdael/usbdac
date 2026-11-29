package dev.usbdac.formats.essential

import java.io.IOException
import java.nio.ByteBuffer
import java.nio.ByteOrder

/** A bounded, single-audio-stream RealMedia header before FFmpeg demux allocation. */
@androidx.annotation.OptIn(androidx.media3.common.util.UnstableApi::class)
internal class RealAudioRegistration : NativeAudioBackendRegistration, NativeHostBackendRegistration {
    override val id = "ffmpeg-realaudio"
    private data class Header(val size: Int, val codec: String, val rate: Int, val channels: Int,
        val extraData: ByteArray? = null, val allowMissingPts: Boolean = false)
    override fun recognizes(prefix: ByteArray) = prefix.size >= 4 &&
        (String(prefix, 0, 4, Charsets.US_ASCII) == ".RMF" ||
            prefix.copyOfRange(0, 4).contentEquals(byteArrayOf(46, 114, 97, 0xfd.toByte())))

    private fun needed(prefix: ByteArray): Int {
        if (!recognizes(prefix)) return prefix.size
        if (prefix.size < 8) return 8
        val bytes = ByteBuffer.wrap(prefix).order(ByteOrder.BIG_ENDIAN)
        if (prefix[1] == 'r'.code.toByte()) {
            val version = bytes.getShort(4).toInt() and 65535
            if (version == 3) {
                val size = (bytes.getShort(6).toInt() and 65535) + 8
                if (size < 18) throw NativeFormatException("RealAudio header size")
                return size
            }
            if (version !in 4..5) throw NativeBackendFailure("profile_unqualified", false)
            var cursor = if (version == 5) 62 else 56
            if (prefix.size < cursor) return cursor
            if (version == 5) cursor += 8 else repeat(2) {
                if (prefix.size <= cursor) return cursor + 1
                cursor += 1 + (prefix[cursor].toInt() and 255)
                if (prefix.size < cursor) return cursor
            }
            cursor += 3
            if (prefix.size < cursor) return cursor
            repeat(4) {
                if (prefix.size <= cursor) return cursor + 1
                cursor += 1 + (prefix[cursor].toInt() and 255)
                if (prefix.size < cursor) return cursor
            }
            return cursor
        }
        fun u32(offset: Int) = bytes.getInt(offset).toLong() and 0xffffffffL
        val root = u32(4)
        if (root !in 10..1048576) throw NativeFormatException("RealMedia header size")
        var at = root.toInt()
        for (count in 0 until 256) {
            if (at > 1048576 - 18) throw NativeBackendFailure("resource_limit", false)
            if (prefix.size < at + 10) return at + 10
            val tag = String(prefix, at, 4, Charsets.US_ASCII)
            val size = u32(at + 4)
            if (tag == "DATA") return at + 18
            if (size !in 10..1048576 || size > 1048576 - at) throw NativeFormatException("RealMedia object extent")
            at += size.toInt()
            if (prefix.size < at) return at
        }
        throw NativeBackendFailure("resource_limit", false)
    }

    private fun inspect(prefix: ByteArray): Header? {
        if (!recognizes(prefix)) return null
        val extent = needed(prefix)
        if (extent > prefix.size) return null
        val b = ByteBuffer.wrap(prefix).order(ByteOrder.BIG_ENDIAN)
        fun u16(pos: Int) = b.getShort(pos).toInt() and 65535
        fun u32(pos: Int) = b.getInt(pos).toLong() and 0xffffffffL
        if (prefix[1] == 'r'.code.toByte()) {
            val version = u16(4)
            if (version == 3) return Header(extent, "ra_144", 8000, 1, allowMissingPts = true)
            val coded = u32(24); val height = u16(40); val frame = u16(42); val subpacket = u16(44)
            val shift = if (version == 5) 6 else 0
            val rate = u16(48 + shift); val channels = u16(54 + shift)
            if (rate !in 1..384000 || channels !in 1..2 || frame == 0 || height == 0 ||
                coded > 8 * 1024 * 1024 || frame.toLong() * height > 8L * 1024 * 1024)
                throw NativeBackendFailure("resource_limit", false)
            var position = 56 + shift
            fun rawTag(): String {
                val size = if (version == 5) 4 else (prefix[position++].toInt() and 255)
                if (size > extent - position) throw NativeFormatException("RealAudio codec tag extent")
                return String(prefix, position, size, Charsets.US_ASCII).also { position += size }
            }
            val interleave = rawTag()
            val codec = when (rawTag()) { "sipr" -> "sipr"; "28_8" -> "ra_288"; else -> throw NativeBackendFailure("profile_unqualified", false) }
            if (codec == "ra_288" && (interleave != "Int4" || channels != 1 || coded != 38L || height <= 1 || coded * height != 2L * frame) ||
                codec == "sipr" && (interleave !in setOf("sipr", "Int0") || channels != 1 || u16(22) > 3) || subpacket > frame)
                throw NativeBackendFailure("profile_unqualified", false)
            return Header(extent, codec, rate, channels, allowMissingPts = true)
        }
        var at = u32(4).toInt()
        var result: Header? = null
        while (at + 10 <= extent) {
            val tag = String(prefix, at, 4, Charsets.US_ASCII)
            if (tag == "DATA") break
            val end = at + u32(at + 4).toInt()
            if (tag == "MDPR") {
                if (result != null || end - at < 45) throw NativeBackendFailure("profile_unqualified", false)
                var field = at + 40
                fun string(): String {
                    if (field >= end) throw NativeFormatException("RealMedia stream header")
                    val count = prefix[field++].toInt() and 255
                    if (count > end - field) throw NativeFormatException("RealMedia string extent")
                    return String(prefix, field, count, Charsets.US_ASCII).also { field += count }
                }
                string()
                if (!string().startsWith("audio/")) throw NativeBackendFailure("audiovisual_source_unqualified", false)
                if (end - field < 4) throw NativeFormatException("RealMedia codec header")
                val dataSize = u32(field); field += 4
                if (dataSize >= 24 && dataSize <= end - field && String(prefix, field, 4, Charsets.US_ASCII) == "LSD:") {
                    if (dataSize > 1024 * 1024 || u16(field + 4) != 0x103) throw NativeBackendFailure("profile_unqualified", false)
                    val channels = u16(field + 8); val rate = u32(field + 12); val frameSize = u32(field + 16)
                    if (channels !in 1..2 || rate !in 8000L..96000L || frameSize !in 1L..1048576L)
                        throw NativeBackendFailure("profile_unqualified", false)
                    result = Header(extent, "ralf", rate.toInt(), channels,
                        prefix.copyOfRange(field, field + dataSize.toInt()))
                    at = end
                    continue
                }
                if (dataSize >= 8 && dataSize <= end - field &&
                    prefix.copyOfRange(field, field + 4).contentEquals(byteArrayOf(46, 114, 97, 0xfd.toByte())) && u16(field + 4) == 3) {
                    val headerSize = u16(field + 6)
                    if (headerSize < 10 || headerSize + 8 > dataSize) throw NativeFormatException("RealAudio 14.4 header extent")
                    result = Header(extent, "ra_144", 8000, 1)
                    at = end
                    continue
                }
                if (dataSize > end - field || dataSize < 58 || !prefix.copyOfRange(field, field + 4).contentEquals(byteArrayOf(46, 114, 97, 0xfd.toByte())))
                    throw NativeBackendFailure("profile_unqualified", false)
                val codecEnd = field + dataSize.toInt()
                val version = u16(field + 4)
                if (version !in 4..5 || version == 5 && dataSize < 78) throw NativeBackendFailure("profile_unqualified", false)
                val coded = u32(field + 24); val height = u16(field + 40); val frame = u16(field + 42); val subpacket = u16(field + 44)
                val shift = if (version == 5) 6 else 0
                val rate = u16(field + 48 + shift); val channels = u16(field + 54 + shift)
                if (rate !in 1..384000 || channels !in 1..2 || frame == 0 || height == 0 || coded > 8 * 1024 * 1024 ||
                    frame.toLong() * height > 8L * 1024 * 1024) throw NativeBackendFailure("resource_limit", false)
                var name = field + 56 + shift
                fun tagString(): String {
                    if (name >= codecEnd) throw NativeFormatException("RealAudio codec tag")
                    val count = prefix[name++].toInt() and 255
                    if (count > codecEnd - name) throw NativeFormatException("RealAudio codec tag extent")
                    return String(prefix, name, count, Charsets.US_ASCII).also { name += count }
                }
                fun fixedTag(): String {
                    if (codecEnd - name < 4) throw NativeFormatException("RealAudio codec tag extent")
                    return String(prefix, name, 4, Charsets.US_ASCII).also { name += 4 }
                }
                val interleave = if (version == 5) fixedTag() else tagString()
                val codecTag = if (version == 5) fixedTag() else tagString()
                val codec = when (codecTag) { "cook" -> "cook"; "atrc" -> "atrac3"; "sipr" -> "sipr"; "28_8" -> "ra_288"; else -> throw NativeBackendFailure("profile_unqualified", false) }
                if (codec == "ra_288") {
                    if (interleave != "Int4" || channels != 1 || coded != 38L || height <= 1 || coded * height != 2L * frame)
                        throw NativeBackendFailure("profile_unqualified", false)
                    result = Header(extent, codec, rate, channels)
                    at = end
                    continue
                }
                val prefixBytes = if (version == 5) 4 else 3
                if (codecEnd - name < prefixBytes + 4) throw NativeFormatException("RealAudio codec data header")
                val extraSize = u32(name + prefixBytes)
                if (extraSize > 1024 * 1024 || extraSize > codecEnd - name - prefixBytes - 4)
                    throw NativeFormatException("RealAudio codec data extent")
                if (interleave !in setOf("genr", "sipr", "Int0") || interleave == "genr" && (subpacket == 0 || frame % subpacket != 0))
                    throw NativeBackendFailure("profile_unqualified", false)
                result = Header(extent, codec, rate, channels)
            }
            at = end
        }
        return result ?: throw NativeBackendFailure("profile_unqualified", false)
    }
    override fun requiredPrefixBytes(prefix: ByteArray) = maxOf(prefix.size, needed(prefix))
    override fun prepare(request: NativeBackendRequest): PreparedNativeAudioInput {
        val host = OwnedHostInput(request.input, request.cancelled)
        var prefix = ByteArray(minOf(host.size(), 42).toInt())
        readExactly(host, prefix)
        while (true) {
            val size = needed(prefix)
            if (size > host.size()) throw NativeFormatException("RealMedia header truncated")
            if (size <= prefix.size) break
            val suffix = ByteArray(size - prefix.size); readExactly(host, suffix)
            prefix += suffix
        }
        val info = inspect(prefix) ?: throw NativeBackendFailure("profile_unqualified", false)
        host.seek(0)
        return create(host, prefix.copyOf(info.size), info)
    }
    override fun prepareHost(request: NativeHostBackendRequest): PreparedNativeAudioInput {
        val prefix = request.prefix(); val info = inspect(prefix) ?: throw NativeBackendFailure("profile_unqualified", false)
        return create(request.input, prefix.copyOf(info.size), info)
    }
    private fun create(host: NativeHostInput, prefix: ByteArray, info: Header): PreparedNativeAudioInput {
        val guarded = VerifiedHeaderHost(host, prefix)
        return ClearDemuxInput(guarded, id, "rm", info.codec, info.rate, info.channels, guarded::verify,
            integer = info.codec == "ralf" || info.codec == "ra_144", integerLossless = info.codec == "ralf",
            expectedExtraData = info.extraData, allowMissingPts = info.allowMissingPts)
    }
    private fun readExactly(host: NativeHostInput, bytes: ByteArray) {
        var offset = 0
        while (offset < bytes.size) {
            val count = host.read(bytes, offset, bytes.size - offset)
            if (count <= 0 || count > bytes.size - offset) throw IOException("RealMedia header truncated")
            offset += count
        }
    }
}
