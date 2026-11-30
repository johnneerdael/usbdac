package dev.usbdac.formats.essential

import java.nio.ByteBuffer
import java.nio.ByteOrder
import org.junit.Assert.*
import org.junit.Test

class MovHeaderScanTest {
    @Test fun observedProtectionOutranksLaterMalformedSibling() {
        val movie = byteArrayOf(0,0,0,20, 'm'.code.toByte(),'o'.code.toByte(),'o'.code.toByte(),'v'.code.toByte(),
            0,0,0,8, 'p'.code.toByte(),'s'.code.toByte(),'s'.code.toByte(),'h'.code.toByte(), 0,0,0,2)
        assertTrue(ContainerAdmission.inspectRawMovie(movie) is ContainerAdmission.Decision.Protected)
    }
    @Test fun unknownCompactMovieMetadataIsUnqualifiedWithoutReadingPackets() {
        val input = checkNotNull(javaClass.classLoader!!.getResourceAsStream("expanded/alac24.m4af")).readBytes()
        var at = 0; var mediaStart = -1; var mediaEnd = -1
        while (at < input.size) {
            val size = ByteBuffer.wrap(input, at, 4).order(ByteOrder.BIG_ENDIAN).int
            require(size >= 8 && at + size <= input.size)
            if (String(input, at + 4, 4, Charsets.US_ASCII) == "mdat") { mediaStart = at + 8; mediaEnd = at + size }
            at += size
        }
        assertTrue(mediaStart >= 0)
        val cursor = ContainerHeaderCursor(input.size.toLong(), { position, dst, offset, count ->
            assertTrue("read crossed audio payload", position + count <= mediaStart || position >= mediaEnd)
            input.copyInto(dst, offset, position.toInt(), position.toInt() + count); count
        }, {}, { 0L }, 10L)
        val result = MovHeaderScan.inspect(cursor)
        assertTrue(result.decision is ContainerAdmission.Decision.Unqualified)
    }

    @Test fun knownTextTagsQualifyAndBinaryTrackTagDoesNot() {
        fun u32(n: Int) = ByteBuffer.allocate(4).order(ByteOrder.BIG_ENDIAN).putInt(n).array()
        fun box(tag: ByteArray, vararg parts: ByteArray): ByteArray {
            val payload = parts.fold(ByteArray(0)) { a, b -> a + b }
            return u32(payload.size + 8) + tag + payload
        }
        fun box(tag: String, vararg parts: ByteArray) = box(tag.toByteArray(Charsets.ISO_8859_1), *parts)
        fun number(target: ByteArray, offset: Int, n: Int) { ByteBuffer.wrap(target).order(ByteOrder.BIG_ENDIAN).putInt(offset, n) }
        fun movie(tag: ByteArray): ByteArray {
            val ftyp = box("ftyp", ByteArray(8)); val data = box("mdat", ByteArray(8))
            fun build(chunkOffset: Int): ByteArray {
                val mvhd = ByteArray(20).also { number(it, 12, 48000); number(it, 16, 4096) }
                val tkhd = ByteArray(24).also { number(it, 20, 4096) }
                val mdhd = ByteArray(20).also { number(it, 12, 48000); number(it, 16, 4096) }
                val hdlr = ByteArray(12).also { "soun".toByteArray().copyInto(it, 8) }
                val cookie = ByteArray(28).also { number(it, 4, 4096); it[9] = 24; it[13] = 2; number(it, 24, 48000) }
                val sampleEntry = ByteArray(28).also { it[7] = 1; it[17] = 2 }
                val stsd = box("stsd", ByteArray(4), u32(1), box("alac", sampleEntry, box("alac", cookie)))
                val stts = box("stts", ByteArray(4), u32(1), u32(1), u32(4096))
                val stsc = box("stsc", ByteArray(4), u32(1), u32(1), u32(1), u32(1))
                val stsz = box("stsz", ByteArray(4), u32(8), u32(1))
                val stco = box("stco", ByteArray(4), u32(1), u32(chunkOffset))
                val dref = box("dref", ByteArray(4), u32(1), box("url ", u32(1)))
                val stbl = box("stbl", stsd, stts, stsc, stsz, stco)
                val minf = box("minf", box("smhd", ByteArray(8)), box("dinf", dref), stbl)
                val mdia = box("mdia", box("mdhd", mdhd), box("hdlr", hdlr), minf)
                val handler = ByteArray(25).also { "mdirappl".toByteArray().copyInto(it, 8) }
                val text = box("data", u32(1), u32(0), "text".toByteArray())
                val metadata = box("udta", box("meta", ByteArray(4), box("hdlr", handler), box("ilst", box(tag, text))))
                return box("moov", box("mvhd", mvhd), box("trak", box("tkhd", tkhd), mdia), metadata)
            }
            val first = build(0); val moov = build(ftyp.size + first.size + 8)
            return ftyp + moov + data
        }
        val known = listOf(0xa96e616dL, 0xa9415254L, 0x61415254L, 0xa9616c62L, 0xa9646179L, 0xa967656eL, 0xa9746f6fL)
        for (tag in known + 0x74726b6eL) {
            val bytes = movie(u32(tag.toInt())); val mediaStart = bytes.size - 8
            val cursor = ContainerHeaderCursor(bytes.size.toLong(), { p, dst, off, n ->
                assertTrue("payload read", p + n <= mediaStart)
                bytes.copyInto(dst, off, p.toInt(), p.toInt() + n); n
            }, {}, { 0L }, 10L)
            val decision = MovHeaderScan.inspect(cursor).decision
            if (tag in known) assertTrue("tag=$tag decision=$decision", decision is ContainerAdmission.Decision.Native)
            else assertTrue(decision is ContainerAdmission.Decision.Unqualified)
        }
    }
}
