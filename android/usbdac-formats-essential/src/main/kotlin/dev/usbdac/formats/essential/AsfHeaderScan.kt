package dev.usbdac.formats.essential

import java.nio.ByteBuffer
import java.nio.ByteOrder

/** Narrow one-audio-stream ASF header proof; encryption is never a stock/native fallback. */
internal object AsfHeaderScan {
    data class Evidence(val codec: String, val channels: Int, val rate: Int, val codedBits: Int, val decodedBits: Int?,
        val blockAlign: Int, val extra: ByteArray, val fileBytes: Long, val maxFrames: Long,
        val streamNumber: Int, val packetBytes: Int, val packetCount: Long, val dataOffset: Long)
    sealed interface Result {
        data class Qualified(val value: Evidence) : Result
        data class Protected(val reason: String) : Result
        data class Unqualified(val reason: String) : Result
        data class Corrupt(val reason: String) : Result
    }
    private fun guid(hex: String) = hex.chunked(2).map { it.toInt(16).toByte() }.toByteArray()
    private val header = guid("3026b2758e66cf11a6d900aa0062ce6c")
    fun hasHeaderGuid(prefix: ByteArray): Boolean = prefix.size >= 16 && prefix.copyOfRange(0, 16).contentEquals(header)
    private val file = guid("a1dcab8c47a9cf118ee400c00c205365")
    private val stream = guid("9107dcb7b7a9cf118ee600c00c205365")
    private val audio = guid("409e69f84d5bcf11a8fd00805f5c442b")
    private val dataGuid = guid("3626b2758e66cf11a6d900aa0062ce6c")
    private val encrypt = setOf("fbb3112223bdd211b4b700a0c955fc6e", "14e68a292226174cb935dae07ee9289c", "338505438169e6499b74ad12cb86d58c")
    private fun hex(data: ByteArray, at: Int) = (at until at + 16).joinToString("") { "%02x".format(data[it].toInt() and 255) }
    fun inspect(cursor: ContainerHeaderCursor): Result {
        try {
            if (cursor.length < 30) return Result.Corrupt("ASF header truncated")
            val prefix = cursor.read(0, 30)
            if (!prefix.copyOfRange(0, 16).contentEquals(header)) return Result.Unqualified("not ASF")
            val h = ByteBuffer.wrap(prefix).order(ByteOrder.LITTLE_ENDIAN); val size = h.getLong(16); val count = h.getInt(24).toLong() and 0xffffffffL
            if (size !in 30..1048576 || size > cursor.length || count !in 1..128 || prefix[28] != 1.toByte() || prefix[29] != 2.toByte()) return Result.Corrupt("ASF header bounds")
            val all = cursor.read(0, size.toInt()); val b = ByteBuffer.wrap(all).order(ByteOrder.LITTLE_ENDIAN)
            var protected = false
            fun scanProtection(start: Int, end: Int, depth: Int) {
                if (depth > 4) return
                var at = start
                while (at < end) {
                    cursor.node(depth)
                    if (end - at < 24) return
                    val length = b.getLong(at + 16)
                    if (length < 24 || length > end - at) return
                    val kind = hex(all, at); val payload = at + 24; val next = at + length.toInt()
                    if (kind in encrypt) protected = true
                    if (kind == "9107dcb7b7a9cf118ee600c00c205365" && next - payload >= 50 &&
                        b.getShort(payload + 48).toInt() and 0x8000 != 0) protected = true
                    if (kind == "b503bf5f2ea9cf118ee300c00c205365" && next - payload >= 22) {
                        val nested = b.getInt(payload + 18).toLong() and 0xffffffffL
                        if (nested <= next - payload - 22L) scanProtection(payload + 22, payload + 22 + nested.toInt(), depth + 1)
                    }
                    at = next
                }
            }
            scanProtection(30, all.size, 0)
            if (protected) return Result.Protected("ASF encryption")
            var pos = 30; var fileId: ByteArray? = null; var fileSize = -1L; var packetBytes = 0; var packetCount = -1L; var wave: Evidence? = null; var unsupported = false; var seen = 0L
            while (pos < all.size) {
                cursor.node(0); if (all.size - pos < 24) return if (protected) Result.Protected("ASF encryption") else Result.Corrupt("ASF object header")
                val objectSize = b.getLong(pos + 16)
                if (objectSize < 24 || objectSize > all.size - pos) return if (protected) Result.Protected("ASF encryption") else Result.Corrupt("ASF object bounds")
                val kind = all.copyOfRange(pos, pos + 16); val payload = pos + 24; val end = pos + objectSize.toInt(); seen++
                when {
                    hex(all, pos) in encrypt -> protected = true
                    kind.contentEquals(file) -> {
                        if (fileId != null || end - payload < 80) return Result.Corrupt("ASF file properties")
                        fileId = all.copyOfRange(payload, payload + 16)
                        fileSize = b.getLong(payload + 16); packetCount = b.getLong(payload + 32); val preroll = b.getLong(payload + 56)
                        val minPacket = b.getInt(payload + 68).toLong() and 0xffffffffL; val maxPacket = b.getInt(payload + 72).toLong() and 0xffffffffL
                        if (fileSize <= 0 || fileSize > cursor.length || packetCount <= 0 || preroll != 0L || minPacket == 0L || minPacket != maxPacket || maxPacket > 1048576) unsupported = true
                        packetBytes = maxPacket.toInt()
                    }
                    kind.contentEquals(stream) -> {
                        if (wave != null || end - payload < 72 || !all.copyOfRange(payload, payload + 16).contentEquals(audio)) { unsupported = true }
                        else {
                            val n = b.getInt(payload + 40).toLong() and 0xffffffffL; val flags = b.getShort(payload + 48).toInt() and 65535
                            if (flags and 0x8000 != 0) protected = true
                            if (n !in 18..1048576 || n > end - payload - 54L) return Result.Corrupt("ASF audio format extent")
                            val streamNumber = flags and 0x7f
                            if (streamNumber == 0) return Result.Corrupt("ASF stream number")
                            val p = payload + 54; val tag = b.getShort(p).toInt() and 65535; val channels = b.getShort(p + 2).toInt() and 65535
                            val rate = b.getInt(p + 4); val align = b.getShort(p + 12).toInt() and 65535; val bits = b.getShort(p + 14).toInt() and 65535; val extra = b.getShort(p + 16).toInt() and 65535
                            val codec = when (tag) { 0x160 -> "wmav1"; 0x161 -> "wmav2"; 0x162 -> "wmapro"; 0x163 -> "wmalossless"; else -> "" }
                            if (extra != n.toInt() - 18 || channels !in 1..2 || rate !in 1..384000 || align == 0 || codec.isEmpty() || bits !in setOf(8, 16, 24, 32)) unsupported = true
                            else {
                                val codecExtra = all.copyOfRange(p + 18, p + 18 + extra)
                                val decodedBits = if (codec == "wmalossless") {
                                    if (codecExtra.size < 18) return Result.Unqualified("WMA lossless codec configuration")
                                    val config = ByteBuffer.wrap(codecExtra).order(ByteOrder.LITTLE_ENDIAN)
                                    val valid = config.getShort(0).toInt() and 65535; val channelMask = config.getInt(2)
                                    if (valid !in setOf(16, 24) || channelMask !in setOf(0, if (channels == 1) 4 else 3))
                                        return Result.Unqualified("WMA lossless precision or channel map")
                                    valid
                                } else null
                                wave = Evidence(codec, channels, rate, bits, decodedBits, align, codecExtra, 0, rate.toLong() * 86400, streamNumber, 0, 0, 0)
                            }
                        }
                    }
                    // Padding is inert; unreviewed metadata/extension objects do not enter FFmpeg.
                    hex(all, pos) == "74d40618d4cadf4aa4ba9aabcb96aae8" -> Unit
                    else -> unsupported = true
                }
                pos = end
            }
            if (protected) return Result.Protected("ASF encryption")
            if (seen != count || pos != all.size || fileId == null) return Result.Corrupt("ASF required properties")
            if (unsupported) return Result.Unqualified("ASF profile or metadata")
            if (wave == null) return Result.Corrupt("ASF missing audio stream")
            if (size > cursor.length - 50) return Result.Corrupt("ASF data object header")
            val objectHeader = cursor.read(size, 50); val data = ByteBuffer.wrap(objectHeader).order(ByteOrder.LITTLE_ENDIAN)
            val dataSize = data.getLong(16); val dataPackets = data.getLong(40)
            if (!objectHeader.copyOfRange(0, 16).contentEquals(dataGuid) || !objectHeader.copyOfRange(24, 40).contentEquals(fileId) ||
                dataSize < 50 || dataSize > cursor.length - size || size > fileSize || dataSize > fileSize - size || dataPackets != packetCount || objectHeader[48] != 1.toByte() || objectHeader[49] != 1.toByte())
                return Result.Corrupt("ASF data object identity or extent")
            val extent = Math.multiplyExact(packetCount, packetBytes.toLong())
            if (extent != dataSize - 50) return Result.Unqualified("ASF packet extent")
            return Result.Qualified(wave!!.copy(fileBytes = fileSize, packetBytes = packetBytes, packetCount = packetCount, dataOffset = size + 50))
        } catch (e: ContainerHeaderCursor.Limit) { return Result.Unqualified(e.message ?: "ASF budget") }
        catch (_: IndexOutOfBoundsException) { return Result.Corrupt("ASF truncated fields") }
        catch (_: ArithmeticException) { return Result.Corrupt("ASF arithmetic") }
    }
}
