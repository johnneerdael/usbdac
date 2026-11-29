package dev.usbdac.formats.essential

/** TAK metadata proof with pinned 24-bit CRC and no media-frame reads. */
internal object TakHeaderScan {
    data class Evidence(val rate: Int, val channels: Int, val bits: Int, val samples: Long, val frameSamples: Int,
        val dataOffset: Long, val dataLength: Long, val streamInfo: ByteArray)
    sealed interface Result {
        data class Qualified(val value: Evidence) : Result
        data class Unqualified(val reason: String) : Result
        data class Corrupt(val reason: String) : Result
    }
    fun inspect(cursor: ContainerHeaderCursor): Result {
        fun crc(data: ByteArray, count: Int): Int {
            val table = IntArray(256) { index ->
                var c = index shl 24
                repeat(8) { c = (c shl 1) xor if (c < 0) 0x864cfb00.toInt() else 0 }
                Integer.reverseBytes(c)
            }
            var value = 0xce04b7
            for (i in 0 until count) value = table[(value xor data[i].toInt()) and 255] xor (value ushr 8)
            return value
        }
        fun checked(data: ByteArray): Boolean {
            if (data.size < 4) return false
            val p = data.size - 3
            val expected = ((data[p].toInt() and 255) shl 16) or ((data[p + 1].toInt() and 255) shl 8) or (data[p + 2].toInt() and 255)
            return crc(data, p) == expected
        }
        fun bits(data: ByteArray, start: Int = 0): (Int) -> Long {
            var at = start
            return { width ->
                if (width !in 1..40 || at > data.size * 8 - width) throw IllegalArgumentException("TAK truncated bits")
                var value = 0L
                repeat(width) { i -> value = value or (((data[at / 8].toInt() ushr (at % 8)) and 1).toLong() shl i); at++ }
                value
            }
        }
        try {
            if (cursor.length < 8 || !cursor.read(0, 4).contentEquals("tBaK".toByteArray())) return Result.Unqualified("not TAK")
            var at = 4L; var info: ByteArray? = null; var lastPosition: Long? = null; var lastSize: Long? = null; var ended = false
            while (at < cursor.length) {
                cursor.node(0); if (cursor.length - at < 4) return Result.Corrupt("TAK metadata header")
                val h = cursor.read(at, 4); val type = h[0].toInt() and 127
                val size = (h[1].toInt() and 255) or ((h[2].toInt() and 255) shl 8) or ((h[3].toInt() and 255) shl 16)
                val body = at + 4
                if (size.toLong() > cursor.length - body) return Result.Corrupt("TAK metadata bounds")
                when (type) {
                    0 -> { if (size != 0) return Result.Corrupt("TAK metadata end"); at = body; ended = true; break }
                    1, 4, 6, 7 -> {
                        if (size !in 4..1048576) return Result.Unqualified("TAK metadata size")
                        val data = cursor.read(body, size); if (!checked(data)) return Result.Corrupt("TAK metadata CRC")
                        if (type == 1) { if (info != null) return Result.Corrupt("duplicate TAK stream info"); info = data.copyOf(size - 3) }
                        if (type == 7) {
                            if (size != 11 || lastPosition != null) return Result.Corrupt("TAK last-frame metadata")
                            val read = bits(data); lastPosition = read(40); lastSize = read(24)
                        }
                    }
                    2, 3, 5 -> { if (size > 1048576) return Result.Unqualified("TAK metadata limit"); cursor.read(body, size) }
                    else -> return Result.Unqualified("TAK metadata type")
                }
                at = body + size
            }
            if (!ended) return Result.Corrupt("TAK missing metadata end")
            val stream = info ?: return Result.Corrupt("TAK missing stream info")
            val get = bits(stream); val codec = get(6); get(4); val frameType = get(4).toInt(); val samples = get(35)
            val dataType = get(3); val rate = get(18).toInt() + 6000; val bps = get(5).toInt() + 8; val channels = get(4).toInt() + 1
            if (get(1) != 0L) return Result.Unqualified("TAK explicit layout")
            if (codec != 2L || dataType != 0L || samples <= 0 || rate !in 6000..384000 || bps !in setOf(8, 16, 24) || channels !in 1..2)
                return Result.Unqualified("TAK stream profile")
            val quant = intArrayOf(3, 4, 6, 8, 4096, 8192, 16384, 512, 1024, 2048)
            if (frameType !in quant.indices) return Result.Unqualified("TAK frame duration")
            val frameSamples = if (frameType <= 3) rate * quant[frameType] / 32 else quant[frameType]
            val max = if (frameType <= 3) 16384 else rate / 4
            if (frameSamples <= 0 || frameSamples > max) return Result.Unqualified("TAK frame size")
            if ((samples + frameSamples - 1) / frameSamples > (1L shl 21)) return Result.Unqualified("TAK frame number wrap")
            val last = lastPosition ?: return Result.Unqualified("TAK last-frame extent unavailable")
            val lastBytes = lastSize ?: return Result.Unqualified("TAK last-frame extent unavailable")
            val length = Math.addExact(last, lastBytes)
            if (lastBytes <= 0 || length > cursor.length - at) return Result.Corrupt("TAK media bounds")
            return Result.Qualified(Evidence(rate, channels, bps, samples, frameSamples, at, length, stream))
        } catch (e: ContainerHeaderCursor.Limit) { return Result.Unqualified(e.message ?: "TAK budget") }
        catch (_: IllegalArgumentException) { return Result.Corrupt("TAK bitstream") }
        catch (_: ArithmeticException) { return Result.Corrupt("TAK arithmetic") }
    }
}
