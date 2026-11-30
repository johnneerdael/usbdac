package dev.usbdac.formats.essential

import androidx.media3.common.C
import java.io.ByteArrayOutputStream
import java.nio.ByteBuffer
import java.nio.ByteOrder
import org.junit.Assert.*
import org.junit.Test

class FlacLayoutEvidenceTest {
    private fun input(channels: Int, comments: List<String>): NativeHostIo {
        val streaminfo = ByteArray(34)
        ByteBuffer.wrap(streaminfo, 10, 8).order(ByteOrder.BIG_ENDIAN).putLong((48000L shl 44) or ((channels - 1L) shl 41) or (31L shl 36) or 147L)
        val comment = ByteArrayOutputStream()
        fun intLE(value: Int) { comment.write(ByteBuffer.allocate(4).order(ByteOrder.LITTLE_ENDIAN).putInt(value).array()) }
        intLE(0); intLE(comments.size)
        comments.forEach { val b = it.toByteArray(Charsets.US_ASCII); intLE(b.size); comment.write(b) }
        val bytes = ByteArrayOutputStream().apply {
            write("fLaC".toByteArray()); write(byteArrayOf(0, 0, 0, 34)); write(streaminfo)
            val fields = comment.toByteArray(); write(byteArrayOf(0x84.toByte(), (fields.size shr 16).toByte(), (fields.size shr 8).toByte(), fields.size.toByte())); write(fields)
        }.toByteArray()
        return object : NativeHostIo {
            var at = 0
            override fun read(bytesOut: ByteArray, offset: Int, count: Int): Int { if (at == bytes.size) return C.RESULT_END_OF_INPUT; val n = minOf(count, bytes.size - at); bytes.copyInto(bytesOut, offset, at, at + n); at += n; return n }
            override fun seek(relative: Long) { at = relative.toInt() }
            override fun size() = bytes.size.toLong(); override fun position() = at.toLong(); override fun isSeekable() = true; override fun isCancelled() = false
        }
    }
    @Test fun strictExplicitMaskAcceptsCaseInsensitiveHexAndRejectsDuplicatesOrMalformedValues() {
        assertEquals(0x060f, FlacLayoutEvidence.inspect(input(6, listOf("waveformatextensible_channel_mask=0X060F")), 6))
        assertEquals(0x063f, FlacLayoutEvidence.inspect(input(8, listOf("WAVEFORMATEXTENSIBLE_CHANNEL_MASK=0x063f")), 8))
        for (fields in listOf(listOf("WAVEFORMATEXTENSIBLE_CHANNEL_MASK=0x003f "),
            listOf("WAVEFORMATEXTENSIBLE_CHANNEL_MASK=0x003f", "waveformatextensible_channel_mask=0x003f"),
            listOf("WAVEFORMATEXTENSIBLE_CHANNEL_MASK=0x063f"))) {
            try { FlacLayoutEvidence.inspect(input(6, fields), 6); fail("invalid mask") } catch (_: NativeFormatException) { }
        }
        try { FlacLayoutEvidence.inspect(input(8, emptyList()), 8); fail("missing") } catch (_: FlacLayoutMissing) { }
    }
}
