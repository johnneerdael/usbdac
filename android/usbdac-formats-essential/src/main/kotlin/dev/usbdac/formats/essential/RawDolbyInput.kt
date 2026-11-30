package dev.usbdac.formats.essential

import java.io.IOException

/** Frame-boundary identification for raw AC-3 and E-AC-3 on the same source lease. */
internal object RawDolbyHeader {
    data class Frame(val codec: String, val bytes: Int, val dependent: Boolean)
    private val bitRates = intArrayOf(32, 40, 48, 56, 64, 80, 96, 112, 128, 160, 192, 224, 256, 320, 384, 448, 512, 576, 640)
    private val words44100 = intArrayOf(69, 87, 104, 121, 139, 174, 208, 243, 278, 348, 417, 487, 557, 696, 835, 975, 1114, 1253, 1393)

    fun frame(bytes: ByteArray, offset: Int = 0): Frame? {
        if (offset < 0 || bytes.size - offset < 7 || bytes[offset] != 0x0b.toByte() || bytes[offset + 1] != 0x77.toByte()) return null
        val bsid = (bytes[offset + 5].toInt() and 255) ushr 3
        if (bsid > 16) return null
        if (bsid <= 10) {
            val value = bytes[offset + 4].toInt() and 255
            val frequency = value ushr 6
            val code = value and 63
            if (frequency == 3 || code > 37) return null
            val index = code / 2
            val words = when (frequency) {
                0 -> bitRates[index] * 2
                1 -> words44100[index] + (code and 1)
                else -> bitRates[index] * 3
            }
            return Frame("ac3", words * 2, false)
        }
        val value = bytes[offset + 2].toInt() and 255
        val streamType = value ushr 6
        if (streamType == 3) return null
        val length = ((((value and 7) shl 8) or (bytes[offset + 3].toInt() and 255)) + 1) * 2
        val sampleRateCode = (bytes[offset + 4].toInt() and 255) ushr 6
        if (length !in 7..4096 || (sampleRateCode == 3 && (bytes[offset + 4].toInt() and 0x30) == 0x30)) return null
        return Frame("eac3", length, streamType == 1)
    }
}

/** Uses FFmpeg to assemble access units after two structurally consistent sync frames. */
@androidx.annotation.OptIn(androidx.media3.common.util.UnstableApi::class)
internal class RawDolbyRegistration : NativeAudioBackendRegistration, NativeHostBackendRegistration {
    override val id = "ffmpeg-dolby-raw"
    override fun requiredPrefixBytes(prefix: ByteArray): Int {
        val first = RawDolbyHeader.frame(prefix) ?: return prefix.size
        return maxOf(prefix.size, first.bytes + 7)
    }
    override fun recognizes(prefix: ByteArray): Boolean {
        val first = RawDolbyHeader.frame(prefix) ?: return false
        val second = RawDolbyHeader.frame(prefix, first.bytes) ?: return false
        return !first.dependent && first.codec == second.codec
    }
    override fun prepare(request: NativeBackendRequest): PreparedNativeAudioInput {
        val host = OwnedHostInput(request.input, request.cancelled)
        val header = ByteArray(7)
        var used = 0
        while (used < header.size) {
            val count = host.read(header, used, header.size - used)
            if (count <= 0) throw IOException("Dolby sync header truncated")
            used += count
        }
        val first = RawDolbyHeader.frame(header) ?: throw NativeBackendFailure("profile_unqualified", false)
        val prefix = ByteArray(first.bytes + 7)
        header.copyInto(prefix)
        while (used < prefix.size) {
            val count = host.read(prefix, used, prefix.size - used)
            if (count <= 0) throw IOException("Dolby second sync header truncated")
            used += count
        }
        if (!recognizes(prefix)) throw NativeBackendFailure("profile_unqualified", false)
        host.seek(0)
        return DeferredFfmpegInput(host, id, first.codec, first.codec, "audio/${first.codec}", prefix)
    }
    override fun prepareHost(request: NativeHostBackendRequest): PreparedNativeAudioInput {
        val prefix = request.prefix()
        if (!recognizes(prefix)) throw NativeBackendFailure("profile_unqualified", false)
        val first = checkNotNull(RawDolbyHeader.frame(prefix))
        return DeferredFfmpegInput(request.input, id, first.codec, first.codec, "audio/${first.codec}", prefix)
    }
}
