package dev.usbdac.formats.essential

import dev.usbdac.media3.PcmLayoutDescriptor
import dev.usbdac.media3.PcmLayoutEvidence
import dev.usbdac.media3.PcmLayouts
import java.nio.ByteBuffer
import java.nio.ByteOrder

/** Bounded same-owner structural evidence; the data payload is never read. */
internal object RiffPcmLayoutEvidence {
    data class Clear(val layout: PcmLayoutDescriptor, val waveMask: Int, val androidMask: Int,
        val sampleRate: Int, val channels: Int, val bits: Int, val dataOffset: Long, val dataBytes: Long)
    sealed interface Result {
        data class Qualified(val value: Clear) : Result
        data class StereoCarrierCandidate(val dataOffset: Long, val dataBytes: Long) : Result
        data class Indeterminate(val reason: String) : Result
        data object Unqualified : Result; data object Corrupt : Result
    }
    private val pcmGuid = byteArrayOf(1, 0, 0, 0, 0, 0, 0x10, 0, 0x80.toByte(), 0, 0, 0xaa.toByte(), 0, 0x38, 0x9b.toByte(), 0x71)
    fun inspect(length: Long, readAt: (Long, ByteArray, Int, Int) -> Int, cancelled: () -> Boolean): Result {
        var work = 0
        fun read(at: Long, size: Int): ByteArray? {
            if (cancelled() || at < 0 || size < 0 || at > length || size.toLong() > length - at || ++work > 256) return null
            val bytes = ByteArray(size); var done = 0
            while (done < size) {
                if (cancelled() || ++work > 256) return null
                val n = try { readAt(at + done, bytes, done, size - done) } catch (changed: SourceChangedException) { throw changed }
                    catch (_: java.io.IOException) { return null }
                if (n <= 0 || n > size - done) return null
                done += n
            }
            return bytes
        }
        fun u32(b: ByteArray, offset: Int) = ByteBuffer.wrap(b, offset, 4).order(ByteOrder.LITTLE_ENDIAN).int.toLong() and 0xffffffffL
        fun text(b: ByteArray, at: Int) = String(b, at, 4, Charsets.US_ASCII)
        val header = read(0, 12) ?: return Result.Corrupt
        if (text(header, 0) != "RIFF" || text(header, 8) != "WAVE") return Result.Unqualified
        if (u32(header, 4) + 8 != length) return Result.Corrupt
        var cursor = 12L; var chunks = 0; var format: Triple<Int, Int, Int>? = null; var mask: Int? = null; var stereoCarrier = false
        var dataOffset = -1L; var dataBytes = -1L
        while (cursor < length) {
            if (++chunks > 128 || length - cursor < 8) return Result.Corrupt
            val chunk = read(cursor, 8) ?: return if (format?.second == 6 || format?.second == 8) Result.Indeterminate("metadata owner or budget") else Result.Corrupt
            val size = u32(chunk, 4); val start = cursor + 8
            if (size > length - start || (size and 1L) > length - start - size) return Result.Corrupt
            when (text(chunk, 0)) {
                "fmt " -> {
                    if (format != null || size < 16 || size > 4096) return Result.Unqualified
                    val basic = read(start, 16) ?: return Result.Corrupt
                    val b = ByteBuffer.wrap(basic).order(ByteOrder.LITTLE_ENDIAN)
                    val tag = b.short.toInt() and 0xffff; val channels = b.short.toInt() and 0xffff; val rate = b.int
                    val byteRate = b.int.toLong() and 0xffffffffL; val align = b.short.toInt() and 0xffff; val bits = b.short.toInt() and 0xffff
                    if (tag == 1 && channels == 2 && bits == 16) {
                        if (rate <= 0 || align != 4 || byteRate != rate.toLong() * 4) return Result.Corrupt
                        stereoCarrier = true; format = Triple(rate, channels, bits)
                        cursor = start + size + (size and 1L); continue
                    }
                    if (tag != 0xfffe || size != 40L) return Result.Unqualified
                    val bytes = read(start, 40) ?: return Result.Corrupt
                    val extensionBuffer = ByteBuffer.wrap(bytes).order(ByteOrder.LITTLE_ENDIAN).apply { position(16) }
                    val extension = extensionBuffer.short.toInt() and 0xffff; val valid = extensionBuffer.short.toInt() and 0xffff; val waveMask = extensionBuffer.int
                    if (bits !in setOf(16, 24, 32) || valid != bits || extension != 22 || !bytes.copyOfRange(24, 40).contentEquals(pcmGuid)) return Result.Unqualified
                    if (rate !in 1..384000 || align != channels * (bits / 8) || byteRate != rate.toLong() * align) return Result.Corrupt
                    if (channels == 2 && bits == 16 && waveMask == 3) { stereoCarrier = true; format = Triple(rate, channels, bits); cursor = start + size + (size and 1L); continue }
                    if (channels !in setOf(6, 8)) return Result.Unqualified
                    val android = when (waveMask) { 0x003f -> 0x00fc; 0x060f -> 0x183c; 0x063f -> 0x18fc; else -> return Result.Unqualified }
                    if (Integer.bitCount(waveMask) != channels || PcmLayouts.fromAndroidMask(android, PcmLayoutEvidence.WAVE_HEADER)?.orderedChannels?.size != channels) return Result.Unqualified
                    format = Triple(rate, channels, bits); mask = waveMask
                }
                "data" -> { if (dataOffset >= 0) return Result.Unqualified; dataOffset = start; dataBytes = size }
            }
            cursor = start + size + (size and 1L)
        }
        val shape = format ?: return Result.Unqualified
        if (cursor != length || dataOffset < 0 || dataBytes < 0 || dataBytes % (shape.second * (shape.third / 8)) != 0L) return Result.Corrupt
        if (stereoCarrier) return Result.StereoCarrierCandidate(dataOffset, dataBytes)
        val wave = checkNotNull(mask); val android = when (wave) { 0x003f -> 0x00fc; 0x060f -> 0x183c; else -> 0x18fc }
        return Result.Qualified(Clear(checkNotNull(PcmLayouts.fromAndroidMask(android, PcmLayoutEvidence.WAVE_HEADER)), wave, android,
            shape.first, shape.second, shape.third, dataOffset, dataBytes))
    }
}
