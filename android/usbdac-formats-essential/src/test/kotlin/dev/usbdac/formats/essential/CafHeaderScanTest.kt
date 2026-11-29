package dev.usbdac.formats.essential

import java.nio.ByteBuffer
import java.nio.ByteOrder
import org.junit.Assert.*
import org.junit.Test

class CafHeaderScanTest {
    @Test fun unspecifiedAlacFlagsUseTheValidatedCookieButConflictsRefuse() {
        val original = checkNotNull(javaClass.classLoader!!.getResourceAsStream("expanded/alac24.caff")).readBytes()
        fun inspect(flags: Int): ContainerAdmission.Decision {
            val output = java.io.ByteArrayOutputStream().apply { write(original, 0, 8) }
            var dataAt = 8
            while (String(original, dataAt, 4, Charsets.US_ASCII) != "data")
                dataAt += 12 + ByteBuffer.wrap(original, dataAt + 4, 8).order(ByteOrder.BIG_ENDIAN).long.toInt()
            val dataSize = ByteBuffer.wrap(original, dataAt + 4, 8).order(ByteOrder.BIG_ENDIAN).long.toInt()
            val packet = original.copyOfRange(dataAt + 16, dataAt + 12 + dataSize)
            fun variableSize(value: Int): ByteArray {
                var remaining = value; val groups = mutableListOf<Int>()
                do { groups.add(0, remaining and 127); remaining = remaining ushr 7 } while (remaining != 0)
                return ByteArray(groups.size) { i -> (groups[i] or if (i < groups.lastIndex) 128 else 0).toByte() }
            }
            var at = 8
            while (at < original.size) {
                val size = ByteBuffer.wrap(original, at + 4, 8).order(ByteOrder.BIG_ENDIAN).long.toInt()
                val name = String(original, at, 4, Charsets.US_ASCII)
                val chunk = original.copyOfRange(at, at + 12 + size)
                if (name == "desc") ByteBuffer.wrap(chunk).order(ByteOrder.BIG_ENDIAN).putInt(12 + 12, flags)
                if (name == "kuki") {
                    assertEquals(24, size)
                    val prefix = ByteBuffer.allocate(24).order(ByteOrder.BIG_ENDIAN)
                        .putInt(12).put("frma".toByteArray()).put("alac".toByteArray())
                        .putInt(36).put("alac".toByteArray()).putInt(0).array()
                    val header = ByteBuffer.allocate(12).order(ByteOrder.BIG_ENDIAN).put("kuki".toByteArray()).putLong(48).array()
                    output.write(header); output.write(prefix); output.write(chunk, 12, 24)
                } else if (name == "pakt") {
                    val encodedSize = variableSize(packet.size)
                    val header = ByteBuffer.allocate(12 + 24).order(ByteOrder.BIG_ENDIAN)
                        .put("pakt".toByteArray()).putLong((24 + 352 * encodedSize.size).toLong())
                        .putLong(352).putLong(1_440_000).putInt(0).putInt(1792).array()
                    output.write(header); repeat(352) { output.write(encodedSize) }
                } else if (name == "data") {
                    val header = ByteBuffer.allocate(16).order(ByteOrder.BIG_ENDIAN)
                        .put("data".toByteArray()).putLong(4L + packet.size.toLong() * 352).putInt(0).array()
                    output.write(header); repeat(352) { output.write(packet) }
                } else output.write(chunk)
                at += 12 + size
            }
            val bytes = output.toByteArray()
            val cursor = ContainerHeaderCursor(bytes.size.toLong(), { p, dst, off, n -> bytes.copyInto(dst, off, p.toInt(), p.toInt() + n); n }, {}, { 0L }, 10L)
            return CafHeaderScan.inspect(cursor).decision
        }
        assertTrue(inspect(0) is ContainerAdmission.Decision.Native)
        assertTrue(inspect(1) is ContainerAdmission.Decision.Unqualified)
        assertTrue(inspect(99) is ContainerAdmission.Decision.Unqualified)
    }
    @Test fun nonzeroPrimingIsNotAdmitted() {
        val original = checkNotNull(javaClass.classLoader!!.getResourceAsStream("expanded/alac24.caff")).readBytes()
        fun inspect(bytes: ByteArray): ContainerAdmission.Decision {
            val cursor = ContainerHeaderCursor(bytes.size.toLong(), { p, dst, off, n -> bytes.copyInto(dst, off, p.toInt(), p.toInt() + n); n }, {}, { 0L }, 10L)
            return CafHeaderScan.inspect(cursor).decision
        }
        val primed = original.copyOf(); var at = 8; var found = false
        while (at < primed.size) {
            val size = ByteBuffer.wrap(primed, at + 4, 8).order(ByteOrder.BIG_ENDIAN).long.toInt()
            if (String(primed, at, 4, Charsets.US_ASCII) == "pakt") { primed[at + 12 + 19] = 1; found = true; break }
            at += 12 + size
        }
        assertTrue(found); assertTrue(inspect(primed) is ContainerAdmission.Decision.Unqualified)
    }
    @Test fun scansPacketTableAroundMediaWithoutReadingAudio() {
        val input = checkNotNull(javaClass.classLoader!!.getResourceAsStream("expanded/alac24.caff")).readBytes()
        val chunks = mutableListOf<Pair<String, ByteArray>>()
        var at = 8
        while (at < input.size) {
            val name = String(input, at, 4, Charsets.US_ASCII)
            val size = ByteBuffer.wrap(input, at + 4, 8).order(ByteOrder.BIG_ENDIAN).long.toInt()
            chunks += name to input.copyOfRange(at, at + 12 + size); at += 12 + size
        }
        val data = chunks.single { it.first == "data" }; val table = chunks.single { it.first == "pakt" }
        val rest = chunks.filter { it.first != "data" && it.first != "pakt" }
        for (unknown in listOf(false, true)) {
            val dataChunk = data.second.copyOf()
            if (unknown) for (i in 4..11) dataChunk[i] = 0xff.toByte()
            val output = java.io.ByteArrayOutputStream().apply {
                write(input, 0, 8); rest.forEach { write(it.second) }; write(table.second); write(dataChunk)
            }.toByteArray()
            val start = output.size - dataChunk.size + 16
            val cursor = ContainerHeaderCursor(output.size.toLong(), { offset, dst, off, count ->
                assertTrue("payload read", offset + count <= start || offset >= output.size)
                output.copyInto(dst, off, offset.toInt(), offset.toInt() + count); count
            }, {}, { 0L }, 10L)
            val result = CafHeaderScan.inspect(cursor)
            assertTrue(result.decision is ContainerAdmission.Decision.Native)
            assertEquals((output.size - start).toLong(), result.packetSizes!!.sumOf { it.toLong() })
            assertEquals(if (unknown) (start - 12).toLong() else null, result.unknownSizeField)
        }
    }
}
