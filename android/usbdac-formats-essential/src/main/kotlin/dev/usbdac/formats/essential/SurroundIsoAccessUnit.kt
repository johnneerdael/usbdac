package dev.usbdac.formats.essential

/** Bounded ISO access-unit checks, before passing unchanged bytes to FFmpeg. */
internal object SurroundIsoAccessUnit {
    private val rates = intArrayOf(48000, 44100, 32000)
    private val dtsRates = intArrayOf(0, 8000, 16000, 32000, 0, 0, 11025, 22050, 44100, 0, 0, 12000, 24000, 48000, 96000, 192000)

    fun ac3(data: ByteArray, config: ByteArray, rate: Int?): Boolean {
        if (config.size != 3) return false
        val frame = RawDolbyHeader.frame(data) ?: return false
        if (frame.codec != "ac3" || frame.bytes != data.size) return false
        val encoded = ((config[0].toInt() and 255) shl 16) or ((config[1].toInt() and 255) shl 8) or (config[2].toInt() and 255)
        val fscod = (data[4].toInt() and 255) ushr 6
        val bsid = (data[5].toInt() and 255) ushr 3
        val bsmod = data[5].toInt() and 7
        val acmod = (data[6].toInt() and 255) ushr 5
        if (fscod >= 3 || rate != (rates[fscod] shr (bsid - 8).coerceAtLeast(0)) ||
            (encoded ushr 17) and 31 != bsid || (encoded ushr 14) and 7 != bsmod ||
            (encoded ushr 11) and 7 != acmod || (encoded ushr 5) and 31 != ((data[4].toInt() and 63) ushr 1)) return false
        var lfeBit = 51
        if (acmod == 2) lfeBit += 2 else {
            if (acmod and 1 != 0 && acmod != 1) lfeBit += 2
            if (acmod and 4 != 0) lfeBit += 2
        }
        val lfe = (data[lfeBit / 8].toInt() ushr (7 - lfeBit % 8)) and 1
        return (encoded ushr 10) and 1 == lfe
    }

    /** One six-block independent stream and its declared dependent frames. */
    fun eac3(data: ByteArray, config: ByteArray, rate: Int?): Boolean {
        if (config.size < 5) return false
        val frequencyCode = (config[2].toInt() and 255) ushr 6
        if (frequencyCode !in 0..2) return false
        val actualRate = intArrayOf(48000, 44100, 32000)[frequencyCode]
        if (rate != null && rate != actualRate) return false
        return try {
            AdaptiveEac3AccessUnits.parseIso(data, actualRate, actualRate.toLong(), 1536, config, false)
            true
        } catch (_: java.io.IOException) { false }
    }

    /** First DTS subset is the fully bounded core-only StreamConstruction 1. */
    fun dtsCore(data: ByteArray, config: ByteArray, rate: Int?, sampleEntry: String): Boolean {
        if (sampleEntry != "dtsc" || config.size < 20 || ((config[13].toInt() and 255) ushr 1) and 31 != 1) return false
        val frame = DtsWaveCarrier.Packing.entries.firstNotNullOfOrNull { DtsWaveCarrier.inspectFrame(data, it) } ?: return false
        val frames = 512 shl ((config[13].toInt() and 255) ushr 6)
        return frame.wireLength == data.size && frame.blocks * 32 == frames && dtsRates[frame.sampleRateCode] == rate
    }
}
