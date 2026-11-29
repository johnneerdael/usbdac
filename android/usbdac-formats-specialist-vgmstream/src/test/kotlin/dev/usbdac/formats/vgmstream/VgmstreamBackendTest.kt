package dev.usbdac.formats.vgmstream

import androidx.annotation.OptIn
import androidx.media3.common.util.UnstableApi
import dev.usbdac.formats.essential.NativeBackendFailure
import dev.usbdac.formats.essential.NativeBackendRequest
import dev.usbdac.media3.NativePcmNumericKind
import org.junit.Assert.*
import org.junit.Test
import java.nio.ByteBuffer
import java.nio.ByteOrder

@OptIn(UnstableApi::class)
class VgmstreamBackendTest {
    private fun brstm(): ByteArray {
        val bytes=ByteArray(0x140); val b=ByteBuffer.wrap(bytes).order(ByteOrder.BIG_ENDIAN)
        "RSTM".toByteArray().copyInto(bytes); b.putShort(4,0xfeff.toShort()); b.putShort(6,1)
        b.putInt(8,bytes.size); b.putShort(12,0x40); "HEAD".toByteArray().copyInto(bytes,0x40)
        b.put(0x48,1);b.put(0x49,1);b.put(0x4a,2);b.putShort(0x4c,32000)
        b.putInt(0x50,4);b.putInt(0x54,16);b.putInt(0x58,0x100);b.putInt(0x60,32);b.putInt(0x70,32)
        return bytes
    }
    @Test fun inspectIsDeferredAndRequiresExplicitStereoEvidence() {
        val bytes=brstm(); val root=VgmstreamTestRoot(bytes)
        val request=NativeBackendRequest("qualified", "test", root) { false }
        assertThrows(NativeBackendFailure::class.java) { VgmstreamBackend(emptyMap()).inspect(request) }
        val backend=VgmstreamBackend(mapOf("qualified" to VgmstreamSelection(trustedStereoFlFr=true)))
        assertTrue(backend.recognizes(bytes)); val inspection=backend.inspect(request)
        val prepared=inspection.use { it.commit() }
        assertTrue(prepared.descriptor.requiresActivation)
        assertEquals(32000,prepared.descriptor.sampleRate); assertEquals(16,prepared.descriptor.validBits)
        assertEquals(NativePcmNumericKind.SIGNED_MSB_INT32,prepared.descriptor.numericKind)
        assertEquals(16L,prepared.descriptor.totalFrames)
        root.token="replacement"
        val failure = assertThrows(NativeBackendFailure::class.java) { prepared.reprepare() }
        assertEquals("source_changed",failure.reason)
        prepared.close(); assertEquals(0,root.closes); assertEquals(0,root.cancellations)
    }
    @Test fun stockWaveNeverBecomesGameCandidate() {
        val backend=VgmstreamBackend(emptyMap())
        assertFalse(backend.recognizes("RIFF0000WAVE".toByteArray()))
        assertFalse(backend.recognizes("RIFX0000WAVE".toByteArray()))
    }
    @Test fun fsbProgramIsSelectedFromTheAdmittedAssociation() {
        val bytes=ByteArray(0xb0); val b=ByteBuffer.wrap(bytes).order(ByteOrder.LITTLE_ENDIAN)
        "FSB2".toByteArray().copyInto(bytes);b.putInt(4,2);b.putInt(8,0x80);b.putInt(12,0x20)
        repeat(2){p->val h=0x10+p*0x40;b.putShort(h,0x40);b.putInt(h+0x20,8);b.putInt(h+0x24,16)
            b.putInt(h+0x30,0x111);b.putInt(h+0x34,if(p==0)32000 else 22050);b.putShort(h+0x3e,1)}
        val root=VgmstreamTestRoot(bytes);val request=NativeBackendRequest("program-two","test",root){false}
        val backend=VgmstreamBackend(mapOf("program-two" to VgmstreamSelection(program=2)))
        val prepared=backend.inspect(request).use { it.commit() }
        assertEquals(22050,prepared.descriptor.sampleRate);assertEquals(1,prepared.descriptor.channels)
        assertEquals(8L,prepared.descriptor.totalFrames);prepared.close();assertEquals(0,root.closes)
    }
}
