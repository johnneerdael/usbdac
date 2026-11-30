package dev.usbdac.formats.essential

import java.io.IOException
import java.nio.ByteBuffer
import java.nio.ByteOrder

/** 64-bit RF64/BW64/Wave64 source geometry; data bytes are separately checked for DTS carriers. */
internal object Riff64HeaderScan {
    data class Evidence(val container: String, val channels: Int, val rate: Int, val bits: Int, val floating: Boolean,
        val waveMask: Int?, val dataOffset: Long, val dataBytes: Long, val frames: Long)
    sealed interface Result {
        data class Qualified(val value: Evidence) : Result
        data class Unqualified(val reason: String) : Result
        data class Corrupt(val reason: String) : Result
    }
    private fun guid(hex: String) = hex.chunked(2).map { it.toInt(16).toByte() }.toByteArray()
    private val riffGuid = guid("726966662e91cf11a5d628db04c10000")
    private val waveGuid = guid("77617665f3acd3118cd100c04f8edb8a")
    private val fmtGuid = guid("666d7420f3acd3118cd100c04f8edb8a")
    private val dataGuid = guid("64617461f3acd3118cd100c04f8edb8a")
    private val pcmTail = guid("000000001000800000aa00389b71")
    fun isWave64Data(header: ByteArray): Boolean = header.size >= 16 && header.copyOfRange(0, 16).contentEquals(dataGuid)
    fun isWave64Format(header: ByteArray): Boolean = header.size >= 16 && header.copyOfRange(0, 16).contentEquals(fmtGuid)
    fun inspect(cursor: ContainerHeaderCursor, stopAtData: Boolean = false): Result {
        fun u32(bytes: ByteArray, at: Int) = ByteBuffer.wrap(bytes, at, 4).order(ByteOrder.LITTLE_ENDIAN).int.toLong() and 0xffffffffL
        fun u64(bytes: ByteArray, at: Int) = ByteBuffer.wrap(bytes, at, 8).order(ByteOrder.LITTLE_ENDIAN).long
        try {
            if (cursor.length < 12) return Result.Corrupt("64-bit WAVE header")
            val first = cursor.read(0, 12); val kind = String(first, 0, 4, Charsets.US_ASCII)
            val wave64 = kind == "riff"
            var pos: Long; var container: String; var dsData = -1L; var dsSamples = -1L
            if (wave64) {
                if (cursor.length < 40) return Result.Corrupt("Wave64 header")
                val root = cursor.read(0, 40)
                if (!root.copyOfRange(0, 16).contentEquals(riffGuid) || !root.copyOfRange(24, 40).contentEquals(waveGuid)) return Result.Unqualified("not Wave64")
                if (u64(root, 16) != cursor.length) return Result.Corrupt("Wave64 extent")
                pos = 40; container = "W64"
            } else {
                if (kind !in setOf("RF64", "BW64") || String(first, 8, 4, Charsets.US_ASCII) != "WAVE") return Result.Unqualified("not RF64/BW64")
                if (u32(first, 4) != 0xffffffffL || cursor.length < 48) return Result.Corrupt("RF64 header")
                val chunk = cursor.read(12, 8); if (String(chunk, 0, 4, Charsets.US_ASCII) != "ds64") return Result.Corrupt("missing ds64")
                val size = u32(chunk, 4); if (size < 28 || size > 65536 || size > cursor.length - 20) return Result.Corrupt("ds64 bounds")
                val ds = cursor.read(20, size.toInt()); val riffSize = u64(ds, 0); dsData = u64(ds, 8); dsSamples = u64(ds, 16); val entries = u32(ds, 24)
                if (riffSize < 0 || riffSize != cursor.length - 8 || dsData < 0 || dsSamples < 0 || entries != 0L) return Result.Unqualified("ds64 table or extent")
                pos = Math.addExact(20L, Math.addExact(size, size and 1)); container = kind
            }
            var fmt: ByteArray? = null; var dataStart = -1L; var dataSize = -1L; var chunks = 0
            while (pos < cursor.length) {
                cursor.node(0); if (++chunks > 256) return Result.Unqualified("WAVE chunk limit")
                val headerSize = if (wave64) 24 else 8
                if (cursor.length - pos < headerSize) return Result.Corrupt("WAVE chunk header")
                val h = cursor.read(pos, headerSize); val total: Long; val body: Long; val type: String
                if (wave64) {
                    val guid = h.copyOfRange(0, 16); total = u64(h, 16); body = pos + 24
                    type = when { guid.contentEquals(fmtGuid) -> "fmt "; guid.contentEquals(dataGuid) -> "data"; else -> "other" }
                    if (total < 24) return Result.Corrupt("Wave64 chunk size")
                } else {
                    type = String(h, 0, 4, Charsets.US_ASCII); val raw = u32(h, 4)
                    val size = if (type == "data" && raw == 0xffffffffL) dsData else raw
                    if (size < 0) return Result.Corrupt("RF64 data size")
                    total = Math.addExact(8L, size); body = pos + 8
                }
                val payload = total - headerSize
                if (total > cursor.length - pos) return Result.Corrupt("WAVE chunk extent")
                when (type) {
                    "fmt " -> { if (fmt != null || payload !in 16..4096) return Result.Corrupt("WAVE format"); fmt = cursor.read(body, payload.toInt()) }
                    "data" -> {
                        if (dataStart >= 0) return Result.Unqualified("multiple data chunks")
                        dataStart = body; dataSize = payload
                        if (stopAtData) {
                            if (fmt == null) return Result.Unqualified("streaming WAVE requires format before data")
                            val padding = if (wave64) (8 - total % 8) % 8 else payload and 1
                            if (Math.addExact(total, padding) > cursor.length - pos) return Result.Corrupt("WAVE data padding")
                            break
                        }
                    }
                }
                val aligned = if (wave64) Math.addExact(total, (8 - total % 8) % 8) else Math.addExact(total, payload and 1)
                if (aligned > cursor.length - pos) return Result.Corrupt("WAVE chunk padding")
                pos = Math.addExact(pos, aligned)
            }
            val f = fmt ?: return Result.Corrupt("WAVE missing format")
            if (dataStart < 0) return Result.Corrupt("WAVE missing data")
            val b = ByteBuffer.wrap(f).order(ByteOrder.LITTLE_ENDIAN); var tag = b.short.toInt() and 65535
            val channels = b.short.toInt() and 65535; val rate = b.int; val byteRate = b.int.toLong() and 0xffffffffL
            val align = b.short.toInt() and 65535; val bits = b.short.toInt() and 65535
            var mask: Int? = null
            if (tag == 0xfffe) {
                if (f.size < 40 || (b.short.toInt() and 65535) != 22 || (b.short.toInt() and 65535) != bits) return Result.Unqualified("WAVE extensible precision")
                mask = b.int; val subtype = ByteArray(16).also(b::get)
                if (!subtype.copyOfRange(2, 16).contentEquals(pcmTail) || subtype[1] != 0.toByte()) return Result.Unqualified("WAVE subtype")
                tag = subtype[0].toInt() and 255
            }
            if (tag !in setOf(1, 3) || channels !in 1..8 || rate !in 1..384000 || bits !in setOf(8, 16, 24, 32) ||
                tag == 3 && (bits != 32 || channels > 2) || channels > 2 && (mask == null || bits == 8)) return Result.Unqualified("WAVE format profile")
            if (align != channels * (bits / 8) || byteRate != rate.toLong() * align || dataSize <= 0 || dataSize % align != 0L) return Result.Corrupt("WAVE frame geometry")
            val frames = dataSize / align
            if (dsSamples > 0 && dsSamples != frames) return Result.Corrupt("ds64 sample count")
            if (channels > 2) {
                val android = Math.multiplyExact(checkNotNull(mask), 4)
                if (dev.usbdac.media3.PcmLayouts.fromAndroidMask(android, dev.usbdac.media3.PcmLayoutEvidence.WAVE_HEADER)?.orderedChannels?.size != channels)
                    return Result.Unqualified("WAVE named layout")
            }
            return Result.Qualified(Evidence(container, channels, rate, bits, tag == 3, mask, dataStart, dataSize, frames))
        } catch (e: ContainerHeaderCursor.Limit) { return Result.Unqualified(e.message ?: "WAVE metadata limit") }
        catch (_: ArithmeticException) { return Result.Corrupt("WAVE arithmetic") }
        catch (_: IndexOutOfBoundsException) { return Result.Corrupt("WAVE truncated") }
    }
}
