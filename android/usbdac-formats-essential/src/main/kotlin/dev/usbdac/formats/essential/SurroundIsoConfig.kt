package dev.usbdac.formats.essential

/** ISO sample-entry configuration retained independently of decoded speaker evidence. */
internal class SurroundIsoConfig(val sampleEntry: String, val codec: String, val sampleRate: Int?, data: ByteArray) {
    private val saved = data.copyOf()
    fun bytes(): ByteArray = saved.copyOf()

    companion object {
        fun parse(entry: String, type: String, bytes: ByteArray): SurroundIsoConfig? {
            val codec = when (entry to type) {
                "ac-3" to "dac3" -> "ac3"
                "ec-3" to "dec3" -> "eac3"
                "dtsc" to "ddts", "dtsh" to "ddts", "dtsl" to "ddts", "dtse" to "ddts" -> "dts"
                "mlpa" to "dmlp" -> "truehd"
                else -> return null
            }
            val rate = when (codec) {
                "ac3" -> {
                    if (bytes.size != 3) return null
                    val value = ((bytes[0].toInt() and 255) shl 16) or ((bytes[1].toInt() and 255) shl 8) or (bytes[2].toInt() and 255)
                    val code = value ushr 22
                    val bsid = (value ushr 17) and 31
                    val bitrate = (value ushr 5) and 31
                    if (code >= 3 || bsid > 10 || bitrate > 18 || value and 31 != 0) return null
                    intArrayOf(48000, 44100, 32000)[code] shr (bsid - 8).coerceAtLeast(0)
                }
                "eac3" -> {
                    if (bytes.size !in 5..4096) return null
                    var bit = 0
                    fun read(count: Int): Int {
                        if (count < 0 || bit + count > bytes.size * 8) throw IllegalArgumentException("dec3 bounds")
                        var value = 0
                        repeat(count) { value = (value shl 1) or ((bytes[bit / 8].toInt() ushr (7 - bit++ % 8)) and 1) }
                        return value
                    }
                    try {
                        read(13); val independent = read(3) + 1
                        var firstRate = 0
                        repeat(independent) {
                            val fscod = read(2); val bsid = read(5)
                            read(1); read(1); read(3); read(3); read(1); read(3)
                            val dependents = read(4)
                            if (dependents > 0) read(9) else read(1)
                            if (fscod >= 3 || bsid !in 11..16) return null
                            val current = intArrayOf(48000, 44100, 32000)[fscod]
                            if (firstRate != 0 && current != firstRate) return null
                            firstRate = current
                        }
                        firstRate
                    } catch (_: IllegalArgumentException) { return null }
                }
                "dts" -> {
                    if (bytes.size !in 20..4096) return null
                    val value = ((bytes[0].toLong() and 255) shl 24) or ((bytes[1].toLong() and 255) shl 16) or
                        ((bytes[2].toLong() and 255) shl 8) or (bytes[3].toLong() and 255)
                    val construction = ((bytes[13].toInt() and 255) ushr 1) and 31
                    val representation = bytes[16].toInt() and 7
                    if (value !in 1L..384000L || construction > 21 || representation > 3) return null
                    value.toInt()
                }
                else -> {
                    if (bytes.size != 10 || bytes.sliceArray(6..9).any { it != 0.toByte() }) return null
                    val format = ((bytes[0].toLong() and 255) shl 24) or ((bytes[1].toLong() and 255) shl 16) or
                        ((bytes[2].toLong() and 255) shl 8) or (bytes[3].toLong() and 255)
                    val rateBits = (format ushr 28).toInt()
                    val assignment1 = ((format ushr 15) and 31).toInt()
                    val assignment2 = (format and 8191).toInt()
                    if (rateBits == 15 || rateBits and 7 > 3 || assignment1 == 0 && assignment2 == 0) return null
                    (if (rateBits and 8 != 0) 44100 else 48000) shl (rateBits and 7)
                }
            }
            return SurroundIsoConfig(entry, codec, rate, bytes)
        }
    }
}
