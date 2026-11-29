package dev.usbdac.formats.essential

import dev.usbdac.player.SourceProtectionException
import java.io.IOException

/** The clear EA3 header is checked before FFmpeg can initialize its OMA demuxer. */
@androidx.annotation.OptIn(androidx.media3.common.util.UnstableApi::class)
internal class AtracRegistration : NativeAudioBackendRegistration, NativeHostBackendRegistration {
    override val id = "ffmpeg-atrac-oma"
    private data class Header(val bytes: Int, val codec: String, val rate: Int, val channels: Int)

    private fun required(prefix: ByteArray): Int {
        var position = 0
        repeat(16) {
            if (prefix.size - position < 3) return position + 3
            val marker = String(prefix, position, 3, Charsets.US_ASCII)
            if (marker == "EA3") return position + 96
            if (marker != "ea3") throw NativeFormatException("OMA EA3 header missing")
            if (prefix.size - position < 10) return position + 10
            val version = prefix[position + 3].toInt() and 255
            val flags = prefix[position + 5].toInt() and 255
            if (version !in 3..4 || prefix[position + 4] == 0xff.toByte() || version != 4 && flags and 0x10 != 0)
                throw NativeBackendFailure("profile_unqualified", false)
            var length = 0
            for (index in 6..9) {
                val value = prefix[position + index].toInt() and 255
                if (value and 128 != 0) throw NativeFormatException("Invalid OMA metadata length")
                length = (length shl 7) or value
            }
            val next = position.toLong() + 10 + length + if (version == 4 && flags and 0x10 != 0) 10 else 0
            if (next > 1048576 - 96) throw NativeBackendFailure("resource_limit", false)
            position = next.toInt()
        }
        throw NativeBackendFailure("resource_limit", false)
    }
    private fun inspect(prefix: ByteArray): Header? {
        if (prefix.size < 3 || String(prefix, 0, 3, Charsets.US_ASCII) !in setOf("EA3", "ea3")) return null
        val size = required(prefix)
        if (size < 96 || prefix.size < size) return null
        val at = size - 96
        if (String(prefix, at, 3, Charsets.US_ASCII) != "EA3" || prefix[at + 4] != 0.toByte() ||
            (prefix[at + 5].toInt() and 255) != 96) throw NativeFormatException("Invalid OMA header")
        val protection = ((prefix[at + 6].toInt() and 255) shl 8) or (prefix[at + 7].toInt() and 255)
        if (protection != 0xffff && protection != 0xff80) throw SourceProtectionException("Protected OMA source")
        val codec = when (prefix[at + 32].toInt() and 255) {
            0 -> "atrac3"; 1 -> "atrac3p"; 33 -> "atrac3pal"; 34 -> "atrac3al"
            else -> throw NativeBackendFailure("profile_unqualified", false)
        }
        val parameters = ((prefix[at + 33].toInt() and 255) shl 16) or
            ((prefix[at + 34].toInt() and 255) shl 8) or (prefix[at + 35].toInt() and 255)
        val rate = if (codec == "atrac3al" || codec == "atrac3pal") 44100 else
            intArrayOf(32000, 44100, 48000, 88200, 96000, 0, 0, 0)[(parameters ushr 13) and 7]
        val channels = if (codec == "atrac3p") (parameters ushr 10) and 7 else 2
        if (rate == 0 || channels !in 1..2) throw NativeBackendFailure("profile_unqualified", false)
        return Header(size, codec, rate, channels)
    }
    override fun recognizes(prefix: ByteArray): Boolean = prefix.size >= 3 &&
        String(prefix, 0, 3, Charsets.US_ASCII) in setOf("EA3", "ea3")
    override fun requiredPrefixBytes(prefix: ByteArray): Int =
        if (recognizes(prefix)) maxOf(prefix.size, required(prefix)) else prefix.size
    override fun prepare(request: NativeBackendRequest): PreparedNativeAudioInput {
        val host = OwnedHostInput(request.input, request.cancelled)
        var prefix = ByteArray(minOf(host.size(), 10).toInt())
        readExactly(host, prefix)
        while (true) {
            val size = required(prefix)
            if (size > host.size()) throw NativeFormatException("OMA header truncated")
            if (size <= prefix.size) break
            val next = prefix.copyOf(size)
            val suffix = ByteArray(size - prefix.size)
            readExactly(host, suffix)
            suffix.copyInto(next, prefix.size)
            prefix = next
        }
        val info = inspect(prefix) ?: throw NativeBackendFailure("profile_unqualified", false)
        host.seek(0)
        return create(host, prefix, info)
    }
    override fun prepareHost(request: NativeHostBackendRequest): PreparedNativeAudioInput {
        val prefix = request.prefix()
        val info = inspect(prefix) ?: throw NativeBackendFailure("profile_unqualified", false)
        return create(request.input, prefix.copyOf(info.bytes), info)
    }
    private fun create(host: NativeHostInput, prefix: ByteArray, info: Header): PreparedNativeAudioInput {
        val guarded = VerifiedHeaderHost(host, prefix)
        return ClearDemuxInput(guarded, id, "oma", info.codec, info.rate, info.channels, guarded::verify)
    }
    private fun readExactly(host: NativeHostInput, bytes: ByteArray) {
        var offset = 0
        while (offset < bytes.size) {
            val count = host.read(bytes, offset, bytes.size - offset)
            if (count <= 0 || count > bytes.size - offset) throw IOException("OMA header truncated")
            offset += count
        }
    }
}

/** Replays only a freshly rechecked prefix from the selected host, before any demux call. */
@androidx.annotation.OptIn(androidx.media3.common.util.UnstableApi::class)
internal class VerifiedHeaderHost(private val host: NativeHostInput, private val expected: ByteArray) : NativeHostInput {
    private var replay: ByteArray? = null
    private var offset = 0
    fun verify() {
        val actual = ByteArray(expected.size)
        var read = 0
        while (read < actual.size) {
            if (host.isCancelled()) throw IOException("OMA source cancelled")
            val count = host.read(actual, read, actual.size - read)
            if (count <= 0 || count > actual.size - read) throw IOException("OMA header truncated")
            read += count
        }
        if (!actual.contentEquals(expected)) throw SourceChangedException("OMA header changed")
        replay = actual; offset = 0
    }
    override fun read(destination: ByteArray, offset: Int, count: Int): Int {
        val saved = replay
        if (saved != null && this.offset < saved.size) {
            val amount = minOf(count, saved.size - this.offset)
            saved.copyInto(destination, offset, this.offset, this.offset + amount)
            this.offset += amount
            return amount
        }
        return host.read(destination, offset, count)
    }
    override fun position(): Long = replay?.let { if (offset < it.size) offset.toLong() else host.position() } ?: host.position()
    override fun size() = host.size()
    override fun access() = host.access()
    override fun seek(position: Long) { host.seek(position); replay = null; offset = 0 }
    override fun isCancelled() = host.isCancelled()
}
