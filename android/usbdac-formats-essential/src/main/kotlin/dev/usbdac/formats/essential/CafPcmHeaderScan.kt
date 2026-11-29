package dev.usbdac.formats.essential

import dev.usbdac.media3.PcmLayoutDescriptor
import dev.usbdac.media3.PcmLayoutEvidence
import dev.usbdac.media3.PcmLayouts
import java.io.IOException
import java.nio.ByteBuffer
import java.nio.ByteOrder

/** CAF linear PCM geometry, read only from the existing granted source. */
internal object CafPcmHeaderScan {
    data class Evidence(val rate: Int, val channels: Int, val bits: Int, val floating: Boolean,
        val littleEndian: Boolean, val dataOffset: Long, val dataBytes: Long?, val layout: PcmLayoutDescriptor?) {
        val frameBytes: Int get() = channels * (bits / 8)
        val frames: Long? get() = dataBytes?.div(frameBytes)
    }
    sealed interface Result {
        data class Qualified(val value: Evidence) : Result
        data class Unqualified(val reason: String) : Result
        data class Corrupt(val reason: String) : Result
        data class Protected(val reason: String) : Result
    }
    fun inspect(cursor: ContainerHeaderCursor, stopAtData: Boolean, unknownLength: Boolean = false): Result {
        fun word(b: ByteArray, at: Int) = String(b, at, 4, Charsets.US_ASCII)
        fun be(b: ByteArray) = ByteBuffer.wrap(b).order(ByteOrder.BIG_ENDIAN)
        try {
            if (cursor.length < 8) return Result.Corrupt("CAF header truncated")
            val header = cursor.read(0, 8)
            if (word(header, 0) != "caff" || !header.copyOfRange(4, 8).contentEquals(byteArrayOf(0, 1, 0, 0)))
                return Result.Unqualified("CAF version or flags")
            var position = 8L
            var desc: ByteArray? = null
            var chan: ByteArray? = null
            var dataOffset = -1L
            var dataBytes: Long? = null
            var chunks = 0
            while (position < cursor.length) {
                cursor.node(0)
                if (++chunks > 256) return Result.Unqualified("CAF chunk limit")
                if (cursor.length - position < 12) return Result.Corrupt("CAF chunk header truncated")
                val head = cursor.read(position, 12)
                val kind = word(head, 0)
                val declared = be(head).getLong(4)
                if (declared < -1 || declared == -1L && kind != "data") return Result.Corrupt("CAF chunk size")
                if (desc == null && kind != "desc") return Result.Corrupt("CAF description must be first")
                if (kind in setOf("encr", "drms", "sinf")) return Result.Protected("CAF protection chunk $kind")
                val payload = Math.addExact(position, 12)
                val size = if (declared == -1L && !unknownLength) cursor.length - payload else declared
                if (size != -1L && (size < 0 || size > cursor.length - payload)) return Result.Corrupt("CAF chunk extent")
                when (kind) {
                    "desc" -> {
                        if (desc != null || size != 32L) return Result.Corrupt("CAF description")
                        desc = cursor.read(payload, 32)
                        if (word(desc, 8) != "lpcm") return Result.Unqualified("CAF is not linear PCM")
                    }
                    "chan" -> {
                        if (chan != null || size !in 12..4096) return Result.Unqualified("CAF channel layout")
                        chan = cursor.read(payload, size.toInt())
                    }
                    "data" -> {
                        if (dataOffset >= 0 || size != -1L && size < 4) return Result.Corrupt("CAF data chunk")
                        if (be(cursor.read(payload, 4)).int != 0) return Result.Unqualified("CAF edited data")
                        dataOffset = Math.addExact(payload, 4)
                        dataBytes = if (size == -1L) null else size - 4
                        if (stopAtData || declared == -1L) break
                    }
                    "free" -> Unit
                    "info" -> {
                        if (size !in 4..1048576) return Result.Unqualified("CAF info bounds")
                        val info = cursor.read(payload, size.toInt())
                        val entries = be(info).int.toLong() and 0xffffffffL
                        if (entries > 4096) return Result.Unqualified("CAF info count")
                        var index = 4
                        repeat(entries.toInt()) {
                            fun text(): String {
                                val start = index
                                while (index < info.size && info[index] != 0.toByte()) { cursor.consumeWork(1); index++ }
                                if (index == info.size) throw IOException("Unterminated CAF info")
                                return String(info, start, index++ - start, Charsets.UTF_8)
                            }
                            val key = text().lowercase(java.util.Locale.ROOT); text()
                            if (key == "drm" || key.startsWith("drm-") || key.startsWith("drm_") ||
                                key.startsWith("drm:") || key.startsWith("encryption")) return Result.Protected("CAF protection metadata")
                        }
                        if (index != info.size) return Result.Unqualified("CAF info trailing bytes")
                    }
                    "pakt" -> return Result.Unqualified("CAF packet table requires separate admission")
                    else -> return Result.Unqualified("CAF chunk $kind requires separate admission")
                }
                if (size == -1L) return Result.Corrupt("Invalid CAF unknown chunk")
                position = Math.addExact(payload, size)
            }
            val description = desc ?: return Result.Corrupt("Missing CAF description")
            if (dataOffset < 0) return Result.Corrupt("Missing CAF data")
            val d = be(description)
            val sampleRate = d.getDouble(0)
            val flags = d.getInt(12)
            val packetBytes = d.getInt(16).toLong() and 0xffffffffL
            val packetFrames = d.getInt(20).toLong() and 0xffffffffL
            val channels = d.getInt(24)
            val bits = d.getInt(28)
            if (!sampleRate.isFinite() || sampleRate < 1 || sampleRate > 384000 || sampleRate != sampleRate.toInt().toDouble() ||
                flags !in 0..3 || channels !in 1..8 || bits !in setOf(8, 16, 24, 32) ||
                flags and 1 != 0 && bits != 32 || packetFrames == 0L)
                return Result.Unqualified("CAF PCM format")
            val frameBytes = channels.toLong() * (bits / 8)
            if (packetBytes != Math.multiplyExact(frameBytes, packetFrames)) return Result.Unqualified("CAF PCM packet geometry")
            if (dataBytes != null && (dataBytes == 0L || dataBytes % frameBytes != 0L)) return Result.Corrupt("CAF PCM frame extent")
            var layout: PcmLayoutDescriptor? = null
            chan?.let {
                val b = be(it)
                val tag = b.int; val bitmap = b.int; val descriptions = b.int
                if (descriptions != 0 || it.size != 12) return Result.Unqualified("CAF channel descriptions")
                if (tag == 0x00010000) {
                    val android = Math.multiplyExact(bitmap, 4)
                    layout = PcmLayouts.fromAndroidMask(android, PcmLayoutEvidence.CAF_HEADER)
                    if (layout?.orderedChannels?.size != channels) return Result.Unqualified("CAF channel bitmap")
                } else if (!((channels == 1 && tag == 0x00640001) || (channels == 2 && tag == 0x00650002)))
                    return Result.Unqualified("CAF channel layout tag")
            }
            if (channels > 2 && layout == null) return Result.Unqualified("CAF multichannel layout missing")
            return Result.Qualified(Evidence(sampleRate.toInt(), channels, bits, flags and 1 != 0,
                flags and 2 != 0, dataOffset, dataBytes, layout))
        } catch (e: ContainerHeaderCursor.Limit) { return Result.Unqualified(e.message ?: "CAF metadata limit") }
        catch (_: ArithmeticException) { return Result.Corrupt("CAF arithmetic overflow") }
        catch (_: IndexOutOfBoundsException) { return Result.Corrupt("CAF metadata truncated") }
    }
}
