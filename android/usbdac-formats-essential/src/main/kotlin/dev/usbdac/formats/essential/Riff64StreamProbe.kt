package dev.usbdac.formats.essential

import java.nio.ByteBuffer
import java.nio.ByteOrder

/** Incremental, bounded metadata probe on the host's replayable prefix. */
internal object Riff64StreamProbe {
    private const val MAX_PREFIX = 1024 * 1024
    private fun u32(bytes: ByteArray, at: Int): Long =
        ByteBuffer.wrap(bytes, at, 4).order(ByteOrder.LITTLE_ENDIAN).int.toLong() and 0xffffffffL
    private fun u64(bytes: ByteArray, at: Int): Long =
        ByteBuffer.wrap(bytes, at, 8).order(ByteOrder.LITTLE_ENDIAN).long

    fun required(prefix: ByteArray, includeSamples: Boolean = true): Int {
        if (prefix.size < 12) return prefix.size
        val kind = String(prefix, 0, 4, Charsets.US_ASCII)
        val wave64 = kind == "riff"
        if (kind !in setOf("RF64", "BW64", "riff")) return prefix.size
        fun need(value: Long): Int {
            if (value < 0 || value > MAX_PREFIX) throw NativeBackendFailure("resource_limit", false)
            return maxOf(prefix.size, value.toInt())
        }
        val start: Long
        val dataSize: Long
        if (wave64) {
            if (prefix.size < 40) return need(40)
            start = 40
            dataSize = -1
        } else {
            if (prefix.size < 20) return need(20)
            val dsSize = u32(prefix, 16)
            if (dsSize !in 28..65536) throw NativeFormatException("Invalid ds64 size")
            val dsEnd = 20L + dsSize + (dsSize and 1)
            if (prefix.size.toLong() < dsEnd) return need(dsEnd)
            dataSize = u64(prefix, 28)
            if (dataSize < 0) throw NativeFormatException("Invalid ds64 data size")
            start = dsEnd
        }
        var pos = start
        repeat(256) {
            val header = if (wave64) 24 else 8
            val end = Math.addExact(pos, header.toLong())
            if (prefix.size.toLong() < end) return need(end)
            val at = pos.toInt()
            val id = String(prefix, at, 4, Charsets.US_ASCII)
            val total = if (wave64) u64(prefix, at + 16) else {
                val raw = u32(prefix, at + 4)
                Math.addExact(8, if (id == "data" && raw == 0xffffffffL) dataSize else raw)
            }
            if (total < header) throw NativeFormatException("Invalid WAVE chunk size")
            val isData = if (wave64) Riff64HeaderScan.isWave64Data(prefix.copyOfRange(at, at + header)) else id == "data"
            if (isData) {
                val sampleBytes = if (includeSamples) minOf(total - header, DtsWaveCarrier.WINDOW_BYTES.toLong()) else 0
                return need(Math.addExact(end, sampleBytes))
            }
            val padding = if (wave64) (8 - total % 8) % 8 else (total - header) and 1
            pos = Math.addExact(pos, Math.addExact(total, padding))
        }
        throw NativeBackendFailure("resource_limit", false)
    }

    fun declaredLength(prefix: ByteArray): Long {
        val kind = String(prefix, 0, 4, Charsets.US_ASCII)
        val length = if (kind == "riff") u64(prefix, 16) else Math.addExact(u64(prefix, 20), 8)
        if (length < 0) throw NativeFormatException("Invalid WAVE container length")
        return length
    }
}
