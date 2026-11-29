package dev.usbdac.formats.essential

import java.io.IOException

/** Bounded DTS-HD extension header and CRC from the admitted source bytes. */
internal object DtsExtension {
    data class Header(val headerBytes: Int, val frameBytes: Int)
    fun inspect(prefix: ByteArray, offset: Int): Header? {
        if (offset < 0 || prefix.size - offset < 12 || prefix[offset] != 0x64.toByte() || prefix[offset + 1] != 0x58.toByte() ||
            prefix[offset + 2] != 0x20.toByte() || prefix[offset + 3] != 0x25.toByte()) return null
        var bit = 42
        fun bits(count: Int): Int {
            var result = 0
            repeat(count) {
                result = (result shl 1) or ((prefix[offset + bit / 8].toInt() ushr (7 - bit % 8)) and 1)
                bit++
            }
            return result
        }
        val wide = bits(1)
        val header = bits(8 + 4 * wide) + 1
        val frame = bits(16 + 4 * wide) + 1
        if (header < 16 || header % 4 != 0 || frame < header || frame % 4 != 0) return null
        return Header(header, frame)
    }
    fun valid(prefix: ByteArray, offset: Int, value: Header): Boolean {
        if (offset < 0 || value.headerBytes > prefix.size - offset) return false
        var crc = 0xffff
        for (i in offset + 5 until offset + value.headerBytes) {
            crc = crc xor ((prefix[i].toInt() and 255) shl 8)
            repeat(8) { crc = if (crc and 0x8000 != 0) ((crc shl 1) xor 0x1021) and 0xffff else (crc shl 1) and 0xffff }
        }
        return crc == 0
    }

}

/** Admits bounded raw DTS core and extension frame sequences. */
@androidx.annotation.OptIn(androidx.media3.common.util.UnstableApi::class)
internal class RawDtsRegistration : NativeAudioBackendRegistration, NativeHostBackendRegistration {
    override val id = "ffmpeg-dts-raw"

    private fun first(prefix: ByteArray): DtsWaveCarrier.Header? = DtsWaveCarrier.Packing.entries.firstNotNullOfOrNull { packing ->
        DtsWaveCarrier.inspectFrame(prefix, packing)
    }

    override fun requiredPrefixBytes(prefix: ByteArray): Int {
        val first = first(prefix)
        val firstExtension = if (first == null) DtsExtension.inspect(prefix, 0) else null
        if (first == null && firstExtension == null) return prefix.size
        var secondStart = first?.wireLength ?: checkNotNull(firstExtension).frameBytes
        if (first != null) {
            if (prefix.size < secondStart + 12) return secondStart + 12
            val extension = DtsExtension.inspect(prefix, secondStart)
            if (extension != null) {
                if (prefix.size < secondStart + extension.headerBytes) return secondStart + extension.headerBytes
                if (!DtsExtension.valid(prefix, secondStart, extension)) return prefix.size
                secondStart += extension.frameBytes
            }
        }
        if (prefix.size < secondStart + 22) return secondStart + 22
        if (first == null) {
            val second = DtsExtension.inspect(prefix, secondStart) ?: return prefix.size
            return maxOf(prefix.size, secondStart + second.headerBytes)
        }
        val second = DtsWaveCarrier.inspectFrame(prefix.copyOfRange(secondStart, prefix.size), first.packing) ?: return prefix.size
        return maxOf(prefix.size, secondStart + second.wireLength)
    }

    override fun recognizes(prefix: ByteArray): Boolean {
        val first = first(prefix)
        if (first == null) {
            val extension = DtsExtension.inspect(prefix, 0) ?: return false
            if (!DtsExtension.valid(prefix, 0, extension) || extension.frameBytes > prefix.size - 12) return false
            val second = DtsExtension.inspect(prefix, extension.frameBytes) ?: return false
            return DtsExtension.valid(prefix, extension.frameBytes, second)
        }
        var secondStart = first.wireLength
        if (secondStart > prefix.size - 12) return false
        DtsExtension.inspect(prefix, secondStart)?.let { extension ->
            if (!DtsExtension.valid(prefix, secondStart, extension)) return false
            secondStart += extension.frameBytes
        }
        if (secondStart > prefix.size - 22) return false
        val second = DtsWaveCarrier.inspectFrame(prefix.copyOfRange(secondStart, prefix.size), first.packing) ?: return false
        return first.sampleRateCode == second.sampleRateCode && first.audioMode == second.audioMode &&
            first.lfe == second.lfe && second.wireLength <= prefix.size - secondStart
    }

    override fun prepare(request: NativeBackendRequest): PreparedNativeAudioInput {
        val host = OwnedHostInput(request.input, request.cancelled)
        var prefix = ByteArray(minOf(host.size(), 22L).toInt())
        var used = 0
        repeat(5) {
            while (used < prefix.size) {
                val count = host.read(prefix, used, prefix.size - used)
                if (count <= 0) throw IOException("DTS source prefix truncated")
                used += count
            }
            val required = requiredPrefixBytes(prefix)
            if (required > 1024 * 1024 || required.toLong() > host.size()) throw NativeBackendFailure("resource_limit", false)
            if (required > prefix.size) prefix = prefix.copyOf(required)
        }
        if (!recognizes(prefix)) throw NativeBackendFailure("profile_unqualified", false)
        host.seek(0)
        return DeferredFfmpegInput(host, id, "dts", "dts", "audio/vnd.dts", prefix)
    }

    override fun prepareHost(request: NativeHostBackendRequest): PreparedNativeAudioInput {
        val prefix = request.prefix()
        if (!recognizes(prefix)) throw NativeBackendFailure("profile_unqualified", false)
        return DeferredFfmpegInput(request.input, id, "dts", "dts", "audio/vnd.dts", prefix)
    }
}
