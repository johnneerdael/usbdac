package dev.usbdac.validator

import androidx.annotation.OptIn
import androidx.media3.common.util.UnstableApi
import dev.usbdac.StreamRequest
import dev.usbdac.formats.archive.WavPackCompanionRequest
import dev.usbdac.sourceio.LocalResourceReceipt
import org.junit.Assert.*
import org.junit.Test
import java.io.File
import java.nio.ByteBuffer
import java.nio.ByteOrder

@OptIn(UnstableApi::class)
class WavPackValidatorTest {
    private fun pair(id: String, value: String) = ReferenceCorpus.Case(id, 2, 4096, File("$id.wv"), value.repeat(32), "aa".repeat(32),
        codec = "WavPack", container = "WAVPACK", wavPackAssociation = ReferenceCorpus.WavPackAssociation(File("$id.wvc"), "bb".repeat(32), "association-$id"))
    @Test fun twoOpaqueKeysSelectDistinctTrustedPairsAndUnknownRefuses() {
        val first = pair("one", "01"); val second = pair("two", "02")
        val lookup = WavPackAssociationLookup(mapOf("private-key-one" to first, "private-key-two" to second))
        assertSame(first, lookup.select("private-key-one")); assertSame(second, lookup.select("private-key-two"))
        assertNull(lookup.select(null)); assertNull(lookup.select("unknown"))
        assertArrayEquals(ByteArray(32) { 1 }, WavPackResolver.digest(first.mediaSha256))
        val request = WavPackCompanionRequest("private-key-one", LocalResourceReceipt("opaque-resource", 0, 1, "stable"), "attempt")
        assertFalse(request.toString().contains("private-key"))
    }
    @Test fun mixedTargetProvesStockPcm16AndOnlyOneLease() {
        val target = MixedOutputSource(); val first = target.open(StreamRequest.pcm(48000, 2, 16))
        try { target.open(StreamRequest.pcmFloat32(48000, 2)); fail("overlapping lease accepted") } catch (_: IllegalStateException) { }
        val bytes = ByteBuffer.allocate(8).order(ByteOrder.LITTLE_ENDIAN).putShort(1000).putShort((-2000).toShort()).putShort(0).putShort(0).apply { flip() }
        assertEquals(8, first.output.write(bytes)); target.close(first)
        val float = target.open(StreamRequest.pcmFloat32(48000, 2)); target.close(float)
        val state = target.snapshot()
        assertTrue(state.retired); assertEquals(1, state.maxActive); assertEquals(2, state.opens); assertEquals(2, state.closes)
        assertEquals(2L, state.stockPcm16Frames); assertEquals(2000, state.stockPcm16Peak)
        assertEquals(listOf(dev.usbdac.StreamEncoding.PCM, dev.usbdac.StreamEncoding.PCM_FLOAT32), state.encodings)
    }
}
