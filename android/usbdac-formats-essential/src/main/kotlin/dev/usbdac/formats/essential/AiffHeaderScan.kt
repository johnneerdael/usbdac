package dev.usbdac.formats.essential

import java.math.BigInteger
import java.nio.ByteBuffer
import java.nio.ByteOrder

/** Bounded FORM/COMM/SSND admission. Payload is excluded from header reads. */
internal object AiffHeaderScan {
    data class Evidence(val compression: String, val channels: Int, val bits: Int, val sampleRate: Int,
        val frames: Long, val dataOffset: Long, val dataBytes: Long, val blockSize: Long)
    sealed interface Result {
        data class Qualified(val evidence: Evidence) : Result
        data class Unqualified(val reason: String) : Result
        data class Corrupt(val reason: String) : Result
    }
    fun inspect(cursor: ContainerHeaderCursor, stopAtSound: Boolean = false): Result {
        fun u16(data: ByteArray, p: Int) = ((data[p].toInt() and 255) shl 8) or (data[p + 1].toInt() and 255)
        fun u32(data: ByteArray, p: Int) = ByteBuffer.wrap(data, p, 4).order(ByteOrder.BIG_ENDIAN).int.toLong() and 0xffffffffL
        fun rate(data: ByteArray, p: Int): Int? {
            val exponent = u16(data, p)
            if (exponent and 0x8000 != 0 || exponent == 0 || exponent == 0x7fff) return null
            val mantissa = BigInteger(1, data.copyOfRange(p + 2, p + 10))
            val shift = (exponent and 0x7fff) - 16383 - 63
            val value = if (shift >= 0) mantissa.shiftLeft(shift) else {
                val divisor = BigInteger.ONE.shiftLeft(-shift); val parts = mantissa.divideAndRemainder(divisor)
                if (parts[1] != BigInteger.ZERO) return null else parts[0]
            }
            return try { value.intValueExact().takeIf { it in 1..384000 } } catch (_: ArithmeticException) { null }
        }
        try {
            if (cursor.length < 12) return Result.Corrupt("AIFF form header")
            val head = cursor.read(0, 12)
            if (String(head, 0, 4, Charsets.US_ASCII) != "FORM") return Result.Unqualified("not AIFF")
            val kind = String(head, 8, 4, Charsets.US_ASCII)
            if (kind != "AIFF" && kind != "AIFC") return Result.Unqualified("FORM subtype")
            val end = Math.addExact(8L, u32(head, 4))
            if (end != cursor.length || end < 12) return Result.Corrupt("AIFF FORM extent")
            var pos = 12L; var comm: ByteArray? = null; var dataStart = -1L; var dataSize = -1L; var block = 0L; var fver = kind == "AIFF"; var metadataBytes = 0L; var metadataCount = 0
            while (pos < end) {
                cursor.node(0)
                if (end - pos < 8) return Result.Corrupt("AIFF chunk header")
                val header = cursor.read(pos, 8); val type = String(header, 0, 4, Charsets.ISO_8859_1); val size = u32(header, 4)
                val body = Math.addExact(pos, 8); val next = Math.addExact(body, Math.addExact(size, size and 1))
                if (next > end) return Result.Corrupt("AIFF chunk extent")
                when (type) {
                    "COMM" -> {
                        if (comm != null || size < (if (kind == "AIFC") 22 else 18) || size > 1024) return Result.Corrupt("AIFF COMM")
                        comm = cursor.read(body, size.toInt())
                    }
                    "FVER" -> { if (fver || size != 4L || u32(cursor.read(body, 4), 0) != 0xa2805140L) return Result.Corrupt("AIFC version"); fver = true }
                    "SSND" -> {
                        if (dataStart >= 0 || size < 8) return Result.Corrupt("AIFF SSND")
                        val sound = cursor.read(body, 8); val offset = u32(sound, 0); block = u32(sound, 4)
                        if (offset > size - 8) return Result.Corrupt("AIFF SSND offset")
                        dataStart = Math.addExact(body + 8, offset); dataSize = size - 8 - offset
                        if (stopAtSound) {
                            if (comm == null || !fver) return Result.Unqualified("AIFF streaming metadata follows sound")
                            break
                        }
                    }
                    "ID3 " -> return Result.Unqualified("AIFF ID3 metadata not qualified for native demux")
                    "NAME", "AUTH", "(c) ", "ANNO", "MARK", "INST", "COMT" -> {
                        if (++metadataCount > 64 || size > 1048576 - metadataBytes) return Result.Unqualified("AIFF metadata limit")
                        metadataBytes += size
                        cursor.read(body, size.toInt())
                    }
                    else -> return Result.Unqualified("Unknown AIFF chunk")
                }
                pos = next
            }
            val c = comm ?: return Result.Corrupt("AIFF missing COMM")
            if (!fver || dataStart < 0) return Result.Corrupt("AIFF missing sound or version")
            val channels = u16(c, 0); val headerFrames = u32(c, 2); val bits = u16(c, 6); val sampleRate = rate(c, 8)
                ?: return Result.Unqualified("AIFF rate")
            val compression = if (kind == "AIFF") "NONE" else String(c, 18, 4, Charsets.ISO_8859_1)
            if (channels !in 1..2 || headerFrames <= 0 || bits !in setOf(8, 16, 24, 32, 64)) return Result.Unqualified("AIFF geometry")
            if (compression !in setOf("NONE", "sowt", "fl32", "FL32", "fl64", "FL64", "alaw", "ulaw", "ima4"))
                return Result.Unqualified("AIFF compression")
            val frames = if (compression == "ima4") Math.multiplyExact(headerFrames, 64) else headerFrames
            if (compression == "NONE" || compression == "sowt" || compression == "fl32" || compression == "FL32" || compression == "fl64" || compression == "FL64") {
                val bytes = Math.multiplyExact(Math.multiplyExact(frames, channels.toLong()), ((bits + 7) / 8).toLong())
                if (bytes > dataSize) return Result.Corrupt("AIFF sample extent")
            }
            if (compression in setOf("alaw", "ulaw")) {
                if (bits != 16) return Result.Unqualified("AIFF companded precision")
                if (Math.multiplyExact(frames, channels.toLong()) > dataSize) return Result.Corrupt("AIFF companded sample extent")
            }
            if (compression == "ima4") {
                if (bits != 16) return Result.Unqualified("AIFF IMA4 precision")
                val required = Math.multiplyExact(Math.multiplyExact(headerFrames, channels.toLong()), 34L)
                if (required > dataSize) return Result.Corrupt("AIFF IMA4 sample extent")
            }
            return Result.Qualified(Evidence(compression, channels, bits, sampleRate, frames, dataStart, dataSize, block))
        } catch (e: ContainerHeaderCursor.Limit) { return Result.Unqualified(e.message ?: "AIFF budget") }
        catch (_: ArithmeticException) { return Result.Corrupt("AIFF arithmetic") }
        catch (_: IndexOutOfBoundsException) { return Result.Corrupt("Truncated AIFF") }
    }
}
