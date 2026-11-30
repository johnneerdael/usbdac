package dev.usbdac.formats.essential

import java.io.IOException
import java.nio.ByteBuffer
import java.nio.ByteOrder

/** Selects ATRAC only after its actual RIFF format tag and data extent are known. */
@androidx.annotation.OptIn(androidx.media3.common.util.UnstableApi::class)
internal class AtracWaveRegistration : NativeAudioBackendRegistration, NativeHostBackendRegistration {
    override val id = "ffmpeg-atrac-wave"
    private data class Header(val bytes: Int, val codec: String, val rate: Int, val channels: Int,
        val blockAlign: Int, val extraData: ByteArray)
    private val plusGuid = byteArrayOf(0xbf.toByte(), 0xaa.toByte(), 0x23, 0xe9.toByte(), 0x58, 0xcb.toByte(), 0x71, 0x44,
        0xa1.toByte(), 0x19, 0xff.toByte(), 0xfa.toByte(), 0x01, 0xe4.toByte(), 0xce.toByte(), 0x62)
    private val nineGuid = byteArrayOf(0xd2.toByte(), 0x42, 0xe1.toByte(), 0x47, 0xba.toByte(), 0x36, 0x8d.toByte(), 0x4d,
        0x88.toByte(), 0xfc.toByte(), 0x61, 0x65, 0x4f, 0x8c.toByte(), 0x83.toByte(), 0x6c)
    private fun riff(prefix: ByteArray) = prefix.size >= 12 && String(prefix, 0, 4, Charsets.US_ASCII) == "RIFF" &&
        String(prefix, 8, 4, Charsets.US_ASCII) == "WAVE"
    private fun possible(prefix: ByteArray): Boolean {
        if (!riff(prefix)) return false
        val bytes = ByteBuffer.wrap(prefix).order(ByteOrder.LITTLE_ENDIAN)
        var at = 12
        while (at <= prefix.size - 8) {
            val size = bytes.getInt(at + 4).toLong() and 0xffffffffL
            val tag = String(prefix, at, 4, Charsets.US_ASCII)
            if (tag == "data") return false
            if (tag == "fmt ") {
                if (size < 2 || prefix.size - at < 10) return false
                val format = bytes.getShort(at + 8).toInt() and 65535
                if (format == 0x0270) return true
                if (format != 0xfffe || size < 40 || prefix.size - at < 48) return false
                val guid = prefix.copyOfRange(at + 32, at + 48)
                return guid.contentEquals(plusGuid) || guid.contentEquals(nineGuid)
            }
            val next = at.toLong() + 8 + size + (size and 1)
            if (next > prefix.size || next > 1048576) return false
            at = next.toInt()
        }
        return false
    }
    private fun needed(prefix: ByteArray): Int {
        if (!riff(prefix)) return prefix.size
        val bytes = ByteBuffer.wrap(prefix).order(ByteOrder.LITTLE_ENDIAN)
        val extent = (bytes.getInt(4).toLong() and 0xffffffffL) + 8
        var at = 12
        var candidate = false
        for (count in 0 until 256) {
            if (at > 1048576 - 8) return prefix.size
            if (prefix.size < at + 8) return at + 8
            val size = bytes.getInt(at + 4).toLong() and 0xffffffffL
            if (size > extent - at - 8) {
                if (candidate) throw NativeFormatException("RIFF chunk extent")
                return prefix.size
            }
            val tag = String(prefix, at, 4, Charsets.US_ASCII)
            if (tag == "data") return if (candidate) at + 8 else prefix.size
            if (tag == "fmt ") {
                if (size < 2) return prefix.size
                if (prefix.size < at + 10) return at + 10
                val format = bytes.getShort(at + 8).toInt() and 65535
                if (format == 0xfffe) {
                    if (size < 40) return prefix.size
                    if (prefix.size < at + 48) return at + 48
                }
                if (!possible(prefix)) return prefix.size
                candidate = true
            }
            val next = at.toLong() + 8 + size + (size and 1)
            if (next > 1048576) return prefix.size
            at = next.toInt()
            if (prefix.size < at) return at
        }
        throw NativeBackendFailure("resource_limit", false)
    }
    private fun inspect(prefix: ByteArray): Header? {
        if (!possible(prefix)) return null
        val extent = needed(prefix)
        if (extent > prefix.size) return null
        val b = ByteBuffer.wrap(prefix).order(ByteOrder.LITTLE_ENDIAN)
        var at = 12
        var selected: Header? = null
        while (at + 8 <= extent) {
            val tag = String(prefix, at, 4, Charsets.US_ASCII)
            val size = b.getInt(at + 4).toLong() and 0xffffffffL
            if (tag == "data") return selected?.copy(bytes = at + 8)
            if (tag == "fmt ") {
                if (size < 18 || size > 4096 || at + 8L + size > prefix.size) return null
                val start = at + 8
                val format = b.getShort(start).toInt() and 65535
                val channels = b.getShort(start + 2).toInt() and 65535
                val rate = b.getInt(start + 4)
                val blockAlign = b.getShort(start + 12).toInt() and 65535
                val extra = b.getShort(start + 16).toInt() and 65535
                if (extra > size - 18 || channels !in 1..2 || rate !in 1..384000 || blockAlign == 0) return null
                val codec = when {
                    format == 0x0270 && extra >= 14 -> "atrac3"
                    format == 0xfffe && extra >= 22 && size >= 40 && prefix.copyOfRange(start + 24, start + 40).contentEquals(plusGuid) -> "atrac3p"
                    format == 0xfffe && extra >= 22 && size >= 40 && prefix.copyOfRange(start + 24, start + 40).contentEquals(nineGuid) -> "atrac9"
                    else -> return null
                }
                if (codec == "atrac9" && (extra != 34 || size < 52))
                    throw NativeBackendFailure("profile_unqualified", false)
                if (selected != null) throw NativeFormatException("Duplicate WAVE format")
                val extraOffset = if (format == 0xfffe) start + 40 else start + 18
                val extraEnd = start + 18 + extra
                selected = Header(0, codec, rate, channels, blockAlign, prefix.copyOfRange(extraOffset, extraEnd))
            }
            at += 8 + size.toInt() + (size.toInt() and 1)
        }
        return null
    }
    override fun recognizes(prefix: ByteArray) = inspect(prefix) != null
    override fun requiredPrefixBytes(prefix: ByteArray) = maxOf(prefix.size, needed(prefix))
    override fun prepare(request: NativeBackendRequest): PreparedNativeAudioInput {
        val host = OwnedHostInput(request.input, request.cancelled)
        var prefix = ByteArray(minOf(host.size(), 42).toInt()); readExactly(host, prefix)
        while (true) {
            val size = needed(prefix)
            if (size > host.size()) throw NativeFormatException("WAVE header truncated")
            if (size <= prefix.size) break
            val suffix = ByteArray(size - prefix.size); readExactly(host, suffix); prefix += suffix
        }
        val info = inspect(prefix) ?: throw NativeBackendFailure("profile_unqualified", false)
        host.seek(0)
        return create(host, prefix.copyOf(info.bytes), info)
    }
    override fun prepareHost(request: NativeHostBackendRequest): PreparedNativeAudioInput {
        val prefix = request.prefix(); val info = inspect(prefix) ?: throw NativeBackendFailure("profile_unqualified", false)
        return create(request.input, prefix.copyOf(info.bytes), info)
    }
    private fun create(host: NativeHostInput, prefix: ByteArray, info: Header): PreparedNativeAudioInput {
        val guarded = VerifiedHeaderHost(host, prefix)
        return ClearDemuxInput(guarded, id, "wav", info.codec, info.rate, info.channels, guarded::verify,
            expectedBlockAlign = info.blockAlign, expectedExtraData = info.extraData)
    }
    private fun readExactly(host: NativeHostInput, bytes: ByteArray) {
        var offset = 0
        while (offset < bytes.size) {
            val count = host.read(bytes, offset, bytes.size - offset)
            if (count <= 0 || count > bytes.size - offset) throw IOException("WAVE header truncated")
            offset += count
        }
    }
}
