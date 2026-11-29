package dev.usbdac.formats.essential

/** A bounded proof over serialized bytes from the same owner as the WAVE header. */
internal object DtsWaveCarrier {
    const val WINDOW_BYTES = 65536

    enum class Packing { BE16, LE16, BE14, LE14 }
    data class Header(val offset: Int, val wireLength: Int, val packing: Packing,
                      val sampleRateCode: Int, val audioMode: Int, val blocks: Int, val lfe: Int)
    sealed interface Verdict
    data class NoCarrierFoundInWindow(val start: Int, val endExclusive: Int) : Verdict
    data class DtsCoreCarrier(val first: Header, val second: Header) : Verdict
    data class Indeterminate(val reason: String, val offset: Int) : Verdict
    data class Corrupt(val reason: String) : Verdict

    private val syncs = arrayOf(
        byteArrayOf(0x7f, 0xfe.toByte(), 0x80.toByte(), 0x01),
        byteArrayOf(0xfe.toByte(), 0x7f, 0x01, 0x80.toByte()),
        byteArrayOf(0x1f, 0xff.toByte(), 0xe8.toByte(), 0x00),
        byteArrayOf(0xff.toByte(), 0x1f, 0x00, 0xe8.toByte())
    )
    private sealed interface Parse
    private data class Valid(val header: Header) : Parse
    private data object Invalid : Parse
    private data class Unresolved(val reason: String) : Parse

    /** [data] is the retained prefix, not a reopened source. A short read is never a clear result. */
    fun classify(data: ByteArray, dataBytes: Long, cancelled: () -> Boolean = { false }): Verdict {
        if (dataBytes < 0 || data.size > WINDOW_BYTES || data.size.toLong() > dataBytes)
            return Corrupt("invalid data bounds")
        val required = minOf(dataBytes, WINDOW_BYTES.toLong()).toInt()
        if (data.size != required) return Indeterminate("incomplete window", data.size)
        var unresolved: Indeterminate? = null
        for (offset in data.indices) {
            if ((offset and 255) == 0 && cancelled()) return Indeterminate("cancelled or deadline", offset)
            val remaining = data.size - offset
            val packing = syncs.indexOfFirst { sync ->
                remaining >= 4 && (0 until 4).all { data[offset + it] == sync[it] }
            }
            if (packing < 0) {
                // A prefix of a sync at the window boundary cannot be resolved.
                if (dataBytes > data.size.toLong() && remaining < 4 && syncs.any { sync -> (0 until remaining).all { data[offset + it] == sync[it] } })
                    unresolved = unresolved ?: Indeterminate("partial sync", offset)
                continue
            }
            when (val first = parse(data, offset, Packing.entries[packing])) {
                Invalid -> Unit
                is Unresolved -> unresolved = unresolved ?: Indeterminate(first.reason, offset)
                is Valid -> {
                    var next = offset.toLong() + first.header.wireLength
                    if (next > data.size || next > dataBytes) {
                        unresolved = unresolved ?: Indeterminate("incomplete first frame", offset)
                        continue
                    }
                    val extension = DtsExtension.inspect(data, next.toInt())
                    if (extension != null) {
                        if (!DtsExtension.valid(data, next.toInt(), extension) || extension.frameBytes.toLong() > dataBytes - next ||
                            extension.frameBytes.toLong() > data.size - next) {
                            unresolved = unresolved ?: Indeterminate("incomplete or invalid DTS extension", next.toInt())
                            continue
                        }
                        next += extension.frameBytes
                    }
                    val secondOffset = next.toInt()
                    if (data.size - secondOffset < 4) {
                        unresolved = unresolved ?: Indeterminate("missing second header", secondOffset)
                        continue
                    }
                    val sync = syncs[packing]
                    if (!(0 until 4).all { data[secondOffset + it] == sync[it] }) {
                        unresolved = unresolved ?: Indeterminate("second frame not at predicted offset", secondOffset)
                        continue
                    }
                    when (val second = parse(data, secondOffset, first.header.packing)) {
                        Invalid -> unresolved = unresolved ?: Indeterminate("invalid second header", secondOffset)
                        is Unresolved -> unresolved = unresolved ?: Indeterminate(second.reason, secondOffset)
                        is Valid -> {
                            if (second.header.sampleRateCode != first.header.sampleRateCode)
                                unresolved = unresolved ?: Indeterminate("second frequency differs", secondOffset)
                            else if (secondOffset.toLong() + second.header.wireLength > data.size ||
                                secondOffset.toLong() + second.header.wireLength > dataBytes)
                                unresolved = unresolved ?: Indeterminate("incomplete second frame", secondOffset)
                            else return DtsCoreCarrier(first.header, second.header)
                        }
                    }
                }
            }
        }
        if (cancelled()) return Indeterminate("cancelled or deadline", data.size)
        return unresolved ?: NoCarrierFoundInWindow(0, data.size)
    }

    /** Exact next-frame header; the caller must separately enforce payload bounds. */
    fun inspectFrame(data: ByteArray, packing: Packing): Header? {
        if (data.size < 4 || !(0 until 4).all { data[it] == syncs[packing.ordinal][it] }) return null
        return (parse(data, 0, packing) as? Valid)?.header
    }

    private fun parse(data: ByteArray, offset: Int, packing: Packing): Parse {
        val fourteen = packing == Packing.BE14 || packing == Packing.LE14
        val needed = if (fourteen) 22 else 18
        if (data.size - offset < 6) return Unresolved("incomplete marker")
        val a = data[offset + 4].toInt() and 255
        val b = data[offset + 5].toInt() and 255
        // In 14-bit transport the next word's padding bits must be zero. Do not
        // demand the normal-frame marker here: a valid termination header must
        // remain an unsupported candidate rather than becoming a coincidence.
        if (fourteen) {
            val word = if (packing == Packing.BE14) (a shl 8) or b else (b shl 8) or a
            if ((word and 0xc000) != 0) return Invalid
        }
        if (data.size - offset < needed) return Unresolved("incomplete header")
        val bytes = ByteArray(20)
        if (!fourteen) {
            for (i in 0 until 18) bytes[i] = data[offset + if (packing == Packing.LE16) i xor 1 else i]
        } else {
            var bit = 0
            for (i in 0 until 22 step 2) {
                val x = data[offset + i].toInt() and 255
                val y = data[offset + i + 1].toInt() and 255
                val word = (if (packing == Packing.BE14) x shl 8 or y else y shl 8 or x) and 0x3fff
                for (j in 13 downTo 0) {
                    if ((word and (1 shl j)) != 0) bytes[bit / 8] = (bytes[bit / 8].toInt() or (1 shl (7 - bit % 8))).toByte()
                    bit++
                }
            }
        }
        var pos = 32
        fun read(n: Int): Int {
            var value = 0
            repeat(n) { value = (value shl 1) or ((bytes[pos / 8].toInt() ushr (7 - pos % 8)) and 1); pos++ }
            return value
        }
        val normal = read(1)
        val deficit = read(5) + 1
        val crc = read(1)
        val blocks = read(7) + 1
        val size = read(14) + 1
        val mode = read(6)
        val freq = read(4)
        read(5)
        val reserved = read(1)
        read(4)
        read(3)
        val extension = read(1)
        read(1)
        val lfe = read(2)
        read(1)
        if (crc != 0) read(16)
        read(1); read(4); read(2)
        val resolution = read(3)
        if (deficit != 32 || blocks % 8 != 0 || size !in 96..16384 || mode >= 10 ||
            freq !in setOf(1, 2, 3, 6, 7, 8, 11, 12, 13, 14, 15) || reserved != 0 ||
            lfe == 3 || resolution == 4 || resolution == 7) return Invalid
        if (normal == 0 || extension != 0) return Unresolved("unsupported frame or extension")
        val scaled = size * 16
        if (fourteen && (scaled % 14 != 0 || (scaled / 14) % 2 != 0))
            return Unresolved("ambiguous 14-bit transport geometry")
        val length = if (fourteen) scaled / 14 else size
        if (length % 2 != 0) return Unresolved("incomplete transport word")
        return Valid(Header(offset, length, packing, freq, mode, blocks, lfe))
    }
}
