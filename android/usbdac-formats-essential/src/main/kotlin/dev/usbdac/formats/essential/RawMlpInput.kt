package dev.usbdac.formats.essential

import java.io.IOException

/** Major-sync plus a bounded next access-unit header for raw MLP and TrueHD. */
@androidx.annotation.OptIn(androidx.media3.common.util.UnstableApi::class)
internal class RawMlpRegistration : NativeAudioBackendRegistration, NativeHostBackendRegistration {
    override val id = "ffmpeg-mlp-raw"
    private val checksumTable = IntArray(256) { index ->
        var value = index shl 24
        repeat(8) { value = (value shl 1) xor if (value and Int.MIN_VALUE != 0) 0x002d0000 else 0 }
        Integer.reverseBytes(value)
    }
    private fun accessUnitSize(bytes: ByteArray, offset: Int): Int? {
        if (offset < 0 || bytes.size - offset < 4) return null
        val size = ((((bytes[offset].toInt() and 15) shl 8) or (bytes[offset + 1].toInt() and 255)) * 2)
        return size.takeIf { it in 8..8190 }
    }
    private fun codec(prefix: ByteArray): String? {
        if (prefix.size < 8 || prefix[4] != 0xf8.toByte() || prefix[5] != 0x72.toByte() || prefix[6] != 0x6f.toByte()) return null
        return when (prefix[7].toInt() and 255) { 0xba -> "truehd"; 0xbb -> "mlp"; else -> null }
    }
    private fun majorSyncSize(prefix: ByteArray): Int? {
        val type = codec(prefix) ?: return null
        if (prefix.size < 32) return null
        if (type == "truehd" && (prefix[29].toInt() and 1) != 0)
            return 30 + ((prefix[30].toInt() and 255) ushr 4) * 2
        return 28
    }
    private fun validMajorSync(prefix: ByteArray, firstSize: Int): Boolean {
        val type = codec(prefix) ?: return false
        val size = majorSyncSize(prefix) ?: return false
        if (firstSize < size + 4 || prefix.size < size + 4) return false
        val rateBits = ((prefix[if (type == "truehd") 8 else 9].toInt() and 255) ushr 4)
        if ((rateBits and 7) > 3) return false
        if (type == "mlp" && (((prefix[8].toInt() and 255) ushr 4) > 2 || (prefix[11].toInt() and 31) > 20)) return false
        // ff_mlp_checksum16 runs CRC-16/0x002d on all but the final
        // four header bytes, then XORs the preceding little-endian word.
        var crc = 0
        for (index in 4 until 4 + size - 4) {
            crc = checksumTable[(crc and 255) xor (prefix[index].toInt() and 255)] xor (crc ushr 8)
        }
        fun littleWord(index: Int) = (prefix[index].toInt() and 255) or ((prefix[index + 1].toInt() and 255) shl 8)
        return (crc xor littleWord(size)) == littleWord(size + 2)
    }
    /** Validate the major-sync portion of an owned first access unit. */
    fun inspectFirstAccessUnit(prefix: ByteArray): String? {
        val selected = codec(prefix) ?: return null
        val first = accessUnitSize(prefix, 0) ?: return null
        if (first > prefix.size || !validMajorSync(prefix, first)) return null
        return selected
    }
    override fun requiredPrefixBytes(prefix: ByteArray): Int {
        if (codec(prefix) == null) return prefix.size
        val first = accessUnitSize(prefix, 0) ?: return prefix.size
        if (prefix.size < 32) return maxOf(prefix.size, 32)
        val header = majorSyncSize(prefix) ?: return prefix.size
        return maxOf(prefix.size, first + 4, header + 4)
    }
    override fun recognizes(prefix: ByteArray): Boolean {
        if (codec(prefix) == null) return false
        val first = accessUnitSize(prefix, 0) ?: return false
        return validMajorSync(prefix, first) && accessUnitSize(prefix, first) != null
    }
    override fun prepare(request: NativeBackendRequest): PreparedNativeAudioInput {
        val host = OwnedHostInput(request.input, request.cancelled)
        val prefix = ByteArray(minOf(host.size(), 8194L).toInt())
        var used = 0
        while (used < prefix.size) {
            val count = host.read(prefix, used, prefix.size - used)
            if (count <= 0) throw IOException("MLP source prefix truncated")
            used += count
        }
        if (!recognizes(prefix)) throw NativeBackendFailure("profile_unqualified", false)
        val selected = checkNotNull(codec(prefix))
        host.seek(0)
        return DeferredFfmpegInput(host, id, selected, selected, "audio/$selected", prefix)
    }
    override fun prepareHost(request: NativeHostBackendRequest): PreparedNativeAudioInput {
        val prefix = request.prefix()
        if (!recognizes(prefix)) throw NativeBackendFailure("profile_unqualified", false)
        val selected = checkNotNull(codec(prefix))
        return DeferredFfmpegInput(request.input, id, selected, selected, "audio/$selected", prefix)
    }
}
