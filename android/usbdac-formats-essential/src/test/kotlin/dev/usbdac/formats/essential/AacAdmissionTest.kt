package dev.usbdac.formats.essential

import org.junit.Assert.*
import org.junit.Test
import java.nio.ByteBuffer
import java.nio.ByteOrder
import dev.usbdac.sourceio.LocalResourceReceipt
import dev.usbdac.sourceio.OwnedLocalInputLease

class AacAdmissionTest {
    private fun frame(channels: Int = 2, crcAbsent: Boolean = true, blocks: Int = 0): ByteArray {
        val size = 16
        return ByteArray(size).also {
            it[0] = 0xff.toByte(); it[1] = if (crcAbsent) 0xf1.toByte() else 0xf0.toByte()
            it[2] = (0x4c or (channels ushr 2)).toByte()
            it[3] = (((channels and 3) shl 6) or (size ushr 11)).toByte()
            it[4] = (size ushr 3).toByte(); it[5] = ((size and 7) shl 5 or 0x1f).toByte(); it[6] = (0xfc or blocks).toByte()
        }
    }
    private fun scan(bytes: ByteArray) = AacAdtsAdmission.inspect(ContainerHeaderCursor(bytes.size.toLong(), { pos, dst, offset, count ->
        val n = minOf(count, bytes.size - pos.toInt()); if (n <= 0) -1 else { bytes.copyInto(dst, offset, pos.toInt(), pos.toInt() + n); n }
    }, {}, { 0L }, 1000))
    @Test fun clearFramesHaveExactCodedAndAudibleInterval() {
        val result = scan(frame() + frame()) as AacAdmissionResult.Qualified
        assertEquals(2048L, result.ledger.codedFrames); assertEquals(0L, result.ledger.audibleStart)
        assertEquals(2048L, result.ledger.audibleFrames); assertEquals(listOf(0L, 16L), result.ledger.packets.map { it.position })
        assertArrayEquals(byteArrayOf(0x11, 0x90.toByte()), result.ledger.codecConfig)
        val wire = ByteBuffer.wrap(result.ledger.descriptor()).order(ByteOrder.LITTLE_ENDIAN)
        assertEquals("UFA1", String(ByteArray(4).also(wire::get))); assertEquals(2, wire.int); assertEquals(48000, wire.int)
    }
    @Test fun lcEsdsRequiresExactChannelAndNoSbr() {
        val esds = "000000000380808025000100048080801740150000000003e8000003bebb0580808005119056e500068080800102"
            .chunked(2).map { it.toInt(16).toByte() }.toByteArray()
        assertArrayEquals(byteArrayOf(0x11, 0x90.toByte(), 0x56, 0xe5.toByte(), 0), AacMovAdmission.parseEsds(esds, 0, esds.size, 2))
        try { AacMovAdmission.parseEsds(esds, 0, esds.size, 1); fail("channel mismatch") } catch (_: Exception) { }
        esds[esds.indexOf(0x56.toByte())] = 0x7f
        try { AacMovAdmission.parseEsds(esds, 0, esds.size, 2); fail("unsupported extension") } catch (_: Exception) { }
    }
    @Test fun crcAndMultipleRawBlocksAreNotGuessed() {
        assertTrue(scan(frame(crcAbsent = false)) is AacAdmissionResult.Unqualified)
        assertTrue(scan(frame(blocks = 1)) is AacAdmissionResult.Unqualified)
        assertTrue(scan(frame().copyOf(9)) is AacAdmissionResult.Corrupt)
        assertTrue(scan(frame(1) + frame(2)) is AacAdmissionResult.Unqualified)
    }
    @Test fun localProofRejectsChangedOwnerBeforeQualification() {
        val bytes = frame(); var changed = false
        val owner = object : OwnedLocalInputLease {
            override fun grantedLength() = bytes.size.toLong()
            override fun readAt(relative: Long, buffer: ByteArray, offset: Int, count: Int): Int {
                bytes.copyInto(buffer, offset, relative.toInt(), relative.toInt() + count); changed = true; return count
            }
            override fun validateIdentity() = Unit
            override fun resourceReceipt() = LocalResourceReceipt(if (changed) "changed" else "original", 0, bytes.size.toLong(), "test")
            override fun cancel() = Unit
            override fun isCancelled() = false
            override fun close() = Unit
        }
        try { AacLocalPreflight(owner, { 0L }, { false }, 1000).inspectAdts(); fail("changed owner") }
        catch (_: SourceChangedException) { }
    }
    @Test fun packetPayloadIsUnavailableUntilOneUseCommitAndKeepsOriginalOwner() {
        val bytes = frame() + frame(); val reads = mutableListOf<Pair<Long, Int>>()
        val owner = object : OwnedLocalInputLease {
            override fun grantedLength() = bytes.size.toLong()
            override fun readAt(relative: Long, buffer: ByteArray, offset: Int, count: Int): Int {
                reads += relative to count
                val n = minOf(count, bytes.size - relative.toInt())
                if (n <= 0) return -1
                bytes.copyInto(buffer, offset, relative.toInt(), relative.toInt() + n); return n
            }
            override fun validateIdentity() = Unit
            override fun resourceReceipt() = LocalResourceReceipt("one-owner", 0, bytes.size.toLong(), "test")
            override fun cancel() = Unit
            override fun isCancelled() = false
            override fun close() = Unit
        }
        val prepared = AacLocalPreflight(owner, { 0L }, { false }, 1000)
        val ledger = (prepared.inspectAdts() as AacAdmissionResult.Qualified).ledger
        assertTrue(reads.all { (start, count) -> (start == 0L || start == 16L) && count <= 7 })
        val input = prepared.commit(ledger)
        try { prepared.commit(ledger); fail("duplicate commit") } catch (_: IllegalStateException) { }
        assertArrayEquals(bytes.copyOfRange(7, 16), input.nextPacket()!!.payload)
        input.seek(1024)
        assertEquals(1024L, input.nextPacket()!!.codedStart)
        assertNull(input.nextPacket()); input.close()
        try { input.nextPacket(); fail("closed") } catch (_: IllegalStateException) { }
    }
    @Test fun committedInputFailsClosedOnIdentityChangeAndHeaderMutation() {
        val bytes = frame() + frame(); var token = "original"
        val owner = object : OwnedLocalInputLease {
            override fun grantedLength() = bytes.size.toLong()
            override fun readAt(relative: Long, buffer: ByteArray, offset: Int, count: Int): Int {
                bytes.copyInto(buffer, offset, relative.toInt(), relative.toInt() + count); return count
            }
            override fun validateIdentity() = Unit
            override fun resourceReceipt() = LocalResourceReceipt(token, 0, bytes.size.toLong(), "test")
            override fun cancel() = Unit
            override fun isCancelled() = false
            override fun close() = Unit
        }
        val preflight = AacLocalPreflight(owner, { 0L }, { false }, 1000)
        val ledger = (preflight.inspectAdts() as AacAdmissionResult.Qualified).ledger
        val input = preflight.commit(ledger)
        bytes[2] = (bytes[2].toInt() xor 1).toByte()
        try { input.seek(1024); fail("changed header") } catch (_: SourceChangedException) { }
        token = "changed"
        try { input.nextPacket(); fail("changed owner") } catch (_: SourceChangedException) { }
    }
    @Test fun replaySeekClipsCodedFramesInAudibleDomain() {
        val bytes = frame() + frame()
        val owner = object : OwnedLocalInputLease {
            override fun grantedLength() = bytes.size.toLong()
            override fun readAt(relative: Long, buffer: ByteArray, offset: Int, count: Int): Int {
                bytes.copyInto(buffer, offset, relative.toInt(), relative.toInt() + count); return count
            }
            override fun validateIdentity() = Unit
            override fun resourceReceipt() = LocalResourceReceipt("owner", 0, bytes.size.toLong(), "test")
            override fun cancel() = Unit
            override fun isCancelled() = false
            override fun close() = Unit
        }
        val preflight = AacLocalPreflight(owner, { 0L }, { false }, 1000)
        val original = (preflight.inspectAdts() as AacAdmissionResult.Qualified).ledger
        val raw = preflight.commit(original)
        var creates = 0
        val input = AacPreparedInput(raw, "audio/aac") {
            creates++
            object : DecoderBackend {
                override fun decode(packet: ByteArray?): ByteArray {
                    if (packet == null) return ByteBuffer.allocate(8).order(ByteOrder.LITTLE_ENDIAN).put("UFB3".toByteArray()).putInt(0).array()
                    val pts = ByteBuffer.wrap(packet).order(ByteOrder.LITTLE_ENDIAN).getLong(4)
                    return ByteBuffer.allocate(24 + 1024 * 8).order(ByteOrder.LITTLE_ENDIAN).put("UFB3".toByteArray()).putInt(1)
                        .putLong(pts).putInt(1024).putInt(1024 * 8).put(ByteArray(1024 * 8)).array()
                }
                override fun flush() = Unit
                override fun close() = Unit
            }
        }
        input.activate()
        assertEquals(0L, input.next()!!.sourceFrameStart)
        val seek = input.seek(1500, 1)
        assertEquals(1500L, seek.actualFrame); assertEquals(2, creates)
        val suffix = input.next()!!
        assertEquals(1500L, suffix.sourceFrameStart); assertEquals(548, suffix.frameCount); assertNull(input.next())
        input.close()
    }
    @Test fun clearMovieHasPacketAndEditLedgerAndEncryptedEntryRefuses() {
        fun i(value: Int) = ByteBuffer.allocate(4).putInt(value).array()
        fun box(type: String, vararg data: ByteArray): ByteArray {
            val body = data.fold(ByteArray(0)) { a, b -> a + b }
            return i(body.size + 8) + type.toByteArray(Charsets.ISO_8859_1) + body
        }
        val esds = "000000000380808025000100048080801740150000000003e8000003bebb0580808005119056e500068080800102"
            .chunked(2).map { it.toInt(16).toByte() }.toByteArray()
        val entry = ByteBuffer.allocate(28).order(ByteOrder.BIG_ENDIAN).apply {
            putShort(6, 1); putShort(16, 2); putShort(18, 16); putInt(24, 48000 shl 16)
        }.array()
        val stsd = box("stsd", i(0), i(1), box("mp4a", entry, box("esds", esds)))
        val stts = box("stts", i(0), i(1), i(2), i(1024))
        val stsc = box("stsc", i(0), i(1), i(1), i(2), i(1))
        val stsz = box("stsz", i(0), i(8), i(2))
        val stco = box("stco", i(0), i(1), i(24))
        val dref = box("dref", i(0), i(1), box("url ", i(1)))
        val minf = box("minf", box("dinf", dref), box("stbl", stsd, stts, stsc, stsz, stco))
        val mdhd = box("mdhd", i(0), i(0), i(0), i(48000), i(2048))
        val hdlr = box("hdlr", i(0), i(0), "soun".toByteArray())
        val elst = box("elst", i(0), i(1), i(1024), i(1024), i(0x10000))
        val mvhd = box("mvhd", i(0), i(0), i(0), i(48000), i(1024))
        val file = box("ftyp", ByteArray(8)) + box("mdat", ByteArray(16)) + box("moov", mvhd, box("trak", box("tkhd", i(0), i(0), i(0), i(1), i(0), i(1024)), box("edts", elst), box("mdia", mdhd, hdlr, minf)))
        fun inspect(data: ByteArray) = AacMovAdmission.inspect(ContainerHeaderCursor(data.size.toLong(), { pos, dst, off, count ->
            val n = minOf(count, data.size - pos.toInt()); if (n <= 0) -1 else { data.copyInto(dst, off, pos.toInt(), pos.toInt() + n); n }
        }, {}, { 0L }, 1000))
        val result = inspect(file) as AacAdmissionResult.Qualified
        assertEquals(2048L, result.ledger.codedFrames); assertEquals(1024L, result.ledger.audibleStart)
        assertEquals(1024L, result.ledger.audibleFrames); assertEquals(listOf(24L, 32L), result.ledger.packets.map { it.position })
        val encrypted = file.copyOf(); val entryOffset = encrypted.indices.first { p -> p + 4 <= encrypted.size && encrypted.copyOfRange(p, p + 4).contentEquals("mp4a".toByteArray()) }
        "enca".toByteArray().copyInto(encrypted, entryOffset)
        assertTrue(inspect(encrypted) is AacAdmissionResult.Protected)
    }
}
