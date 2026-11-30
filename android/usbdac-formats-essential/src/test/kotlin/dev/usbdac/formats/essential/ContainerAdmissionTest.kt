package dev.usbdac.formats.essential

import org.junit.Assert.*
import org.junit.Test

class ContainerAdmissionTest {
    private fun asset(name: String): ByteArray = checkNotNull(javaClass.getResourceAsStream("/expanded/$name")).use { it.readBytes() }
    @Test fun independentFlacHeadersIdentifyEachIntegerDepth() {
        for (bits in listOf(8, 12, 16, 20, 24, 32)) {
            val decision = ContainerAdmission.flac(asset("flac$bits.flac").copyOf(42))
            assertEquals(NativeCandidate(NativeContainer.FLAC, NativeCodec.FLAC), (decision as ContainerAdmission.Decision.Native).candidate)
        }
    }
    @Test fun onlyClearAudioAlacContainersBecomeNativeCandidates() {
        for (bits in listOf(16, 24, 32)) {
            val mov = ContainerAdmission.inspectMov(asset("alac$bits.m4af"))
            assertEquals(NativeCandidate(NativeContainer.MOV, NativeCodec.ALAC), (mov as ContainerAdmission.Decision.Native).candidate)
            val caf = ContainerAdmission.inspectCaf(asset("alac$bits.caff"))
            assertEquals(NativeCandidate(NativeContainer.CAF, NativeCodec.ALAC, CafTrim(1, 896, 3200, 4096)), (caf as ContainerAdmission.Decision.Native).candidate)
        }
    }
    @Test fun encryptedSampleEntryIsRejectedBeforeNativeDemux() {
        val bytes = asset("alac24.m4af")
        fun child(start: Int, end: Int, wanted: String): Pair<Int, Int> {
            var at = start
            while (at < end) {
                val size = java.nio.ByteBuffer.wrap(bytes, at, 4).order(java.nio.ByteOrder.BIG_ENDIAN).int
                require(size >= 8 && size <= end - at)
                if (String(bytes, at + 4, 4, Charsets.US_ASCII) == wanted) return at to at + size
                at += size
            }
            error("Missing $wanted")
        }
        var start = 0; var end = bytes.size
        for (name in listOf("moov", "trak", "mdia", "minf", "stbl", "stsd")) {
            val box = child(start, end, name); start = box.first + 8; end = box.second
        }
        val at = start + 8 + 4
        assertEquals("alac", String(bytes, at, 4, Charsets.US_ASCII))
        "enca".toByteArray().copyInto(bytes, at)
        assertTrue(ContainerAdmission.inspectMov(bytes) is ContainerAdmission.Decision.Protected)
    }
    @Test fun plainMetadataWordsAreNotProtectionBoxes() {
        val caf = asset("alac24.caff")
        val old = "bit ".toByteArray(); val at = (0..caf.size - old.size).first { i -> old.indices.all { caf[i + it] == old[it] } }
        "sinf".toByteArray().copyInto(caf, at)
        assertTrue(ContainerAdmission.inspectCaf(caf) is ContainerAdmission.Decision.Native)
        val mov = asset("alac24.m4af")
        val payload = "sinf enca pssh".toByteArray()
        val extra = java.nio.ByteBuffer.allocate(8 + payload.size).order(java.nio.ByteOrder.BIG_ENDIAN)
            .putInt(8 + payload.size).put("free".toByteArray()).put(payload).array()
        assertTrue(ContainerAdmission.inspectMov(mov + extra) is ContainerAdmission.Decision.Native)
    }
    @Test fun sampleGroupAndUuidAreNotFalselyCalledProtected() {
        fun addGroup(group: String): ByteArray {
            val file = asset("alac24.m4af")
            val moov = (0..file.size - 4).first { i -> file.copyOfRange(i, i + 4).contentEquals("moov".toByteArray()) } - 4
            val oldSize = java.nio.ByteBuffer.wrap(file, moov, 4).order(java.nio.ByteOrder.BIG_ENDIAN).int
            val insertAt = moov + oldSize
            val box = java.nio.ByteBuffer.allocate(16).order(java.nio.ByteOrder.BIG_ENDIAN)
                .putInt(16).put("sgpd".toByteArray()).putInt(0).put(group.toByteArray()).array()
            val result = file.copyOfRange(0, insertAt) + box + file.copyOfRange(insertAt, file.size)
            java.nio.ByteBuffer.wrap(result, moov, 4).order(java.nio.ByteOrder.BIG_ENDIAN).putInt(oldSize + box.size)
            return result
        }
        assertTrue(ContainerAdmission.inspectMov(addGroup("roll")) is ContainerAdmission.Decision.Unqualified)
        assertTrue(ContainerAdmission.inspectMov(addGroup("seig")) is ContainerAdmission.Decision.Protected)
        val uuid = java.nio.ByteBuffer.allocate(8).order(java.nio.ByteOrder.BIG_ENDIAN).putInt(8).put("uuid".toByteArray()).array()
        assertTrue(ContainerAdmission.inspectMov(asset("alac24.m4af") + uuid) is ContainerAdmission.Decision.Unqualified)
    }
    @Test fun traversalIsBoundedAndProtectedEvidenceOutranksAmbiguousSiblings() {
        fun box(type: String, payload: ByteArray = byteArrayOf()): ByteArray =
            java.nio.ByteBuffer.allocate(payload.size + 8).order(java.nio.ByteOrder.BIG_ENDIAN)
                .putInt(payload.size + 8).put(type.toByteArray()).put(payload).array()
        val ftyp = box("ftyp", byteArrayOf(0, 0, 0, 0)); val mdat = box("mdat")
        var nested = box("free")
        repeat(30) { nested = box("trak", nested) }
        assertTrue(ContainerAdmission.inspectMov(ftyp + box("moov", nested) + mdat) is ContainerAdmission.Decision.Unqualified)
        val many = ByteArray(8 * 4100)
        repeat(4100) { i -> java.nio.ByteBuffer.wrap(many, i * 8, 8).order(java.nio.ByteOrder.BIG_ENDIAN).putInt(8).put("free".toByteArray()) }
        assertTrue(ContainerAdmission.inspectMov(ftyp + box("moov", many) + mdat) is ContainerAdmission.Decision.Unqualified)
        val mixed = box("uuid") + box("pssh")
        assertTrue(ContainerAdmission.inspectMov(ftyp + box("moov", mixed) + mdat) is ContainerAdmission.Decision.Protected)
    }
    @Test fun protectedFragmentsAndLaterCafChunksOutrankEarlierAmbiguity() {
        fun box(type: String, payload: ByteArray = byteArrayOf()): ByteArray =
            java.nio.ByteBuffer.allocate(payload.size + 8).order(java.nio.ByteOrder.BIG_ENDIAN)
                .putInt(payload.size + 8).put(type.toByteArray()).put(payload).array()
        val mov = asset("alac24.m4af")
        assertTrue(ContainerAdmission.inspectMov(mov + box("moof", box("traf", box("free")))) is ContainerAdmission.Decision.Unqualified)
        assertTrue(ContainerAdmission.inspectMov(mov + box("moof", box("traf", box("senc")))) is ContainerAdmission.Decision.Protected)
        val caf = asset("alac24.caff")
        val info = (0..caf.size - 4).first { i -> caf.copyOfRange(i, i + 4).contentEquals("info".toByteArray()) }
        java.nio.ByteBuffer.wrap(caf, info + 12, 4).order(java.nio.ByteOrder.BIG_ENDIAN).putInt(1)
        val encr = java.nio.ByteBuffer.allocate(12).order(java.nio.ByteOrder.BIG_ENDIAN).put("encr".toByteArray()).putLong(0).array()
        assertTrue(ContainerAdmission.inspectCaf(caf + encr) is ContainerAdmission.Decision.Protected)
    }
    @Test fun cafPacketIntervalRejectsNonzeroPrimingAndAmbiguousRemainder() {
        val valid = asset("alac24.caff")
        val table = (0..valid.size - 4).first { i -> valid.copyOfRange(i, i + 4).contentEquals("pakt".toByteArray()) }
        val primed = valid.copyOf()
        java.nio.ByteBuffer.wrap(primed, table + 12 + 16, 4).order(java.nio.ByteOrder.BIG_ENDIAN).putInt(1)
        assertTrue(ContainerAdmission.inspectCaf(primed) is ContainerAdmission.Decision.Unqualified)
        val wrongRemainder = valid.copyOf()
        java.nio.ByteBuffer.wrap(wrongRemainder, table + 12 + 20, 4).order(java.nio.ByteOrder.BIG_ENDIAN).putInt(3199)
        assertTrue(ContainerAdmission.inspectCaf(wrongRemainder) is ContainerAdmission.Decision.Unqualified)
        assertTrue(ContainerAdmission.inspectCaf(valid) is ContainerAdmission.Decision.Native)
    }
    @Test fun nonAlacCafDoesNotRequireAlacCookieOrPacketTable() {
        val data = java.nio.ByteBuffer.allocate(8 + 12 + 32).order(java.nio.ByteOrder.BIG_ENDIAN)
            .put("caff".toByteArray()).putShort(1).putShort(0).put("desc".toByteArray()).putLong(32)
            .putDouble(48000.0).put("lpcm".toByteArray()).putInt(0).putInt(4).putInt(1).putInt(2).putInt(16).array()
        assertTrue(ContainerAdmission.inspectCaf(data) is ContainerAdmission.Decision.Stock)
    }
    @Test fun truncatedAndVideoTrackCannotBecomeNativeAlac() {
        val bytes = asset("alac24.m4af")
        assertTrue(ContainerAdmission.inspectMov(bytes.copyOf(bytes.size - 1)) is ContainerAdmission.Decision.Corrupt)
        val marker = "soun".toByteArray()
        val at = (0..bytes.size - marker.size).first { i -> marker.indices.all { bytes[i + it] == marker[it] } }
        "vide".toByteArray().copyInto(bytes, at)
        assertTrue(ContainerAdmission.inspectMov(bytes) is ContainerAdmission.Decision.Stock)
    }
}
