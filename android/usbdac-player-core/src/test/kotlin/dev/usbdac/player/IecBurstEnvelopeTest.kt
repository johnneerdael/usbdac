package dev.usbdac.player

import java.io.File
import java.nio.ByteBuffer
import java.security.MessageDigest
import org.junit.Assert.*
import org.junit.Test

class IecBurstEnvelopeTest {
    private fun corpus(name: String): ByteArray {
        var dir=File(System.getProperty("user.dir")).absoluteFile
        repeat(6) { val f=File(dir,"native/iec/corpus/$name"); if(f.isFile) return f.readBytes(); dir=dir.parentFile ?: dir }
        error("accepted IEC corpus unavailable")
    }
    private fun hash(data: ByteArray)=MessageDigest.getInstance("SHA-256").digest(data).joinToString("") { "%02x".format(it.toInt() and 255) }
    @Test fun ac3BsmodIsBoundToAdmittedPayloadAndCarrier() {
        val au=corpus("ac3-first-au.bin"); val carrier=corpus("ac3-ffmpeg-spdif.bin").copyOf(6144)
        au[5]=((au[5].toInt() and 0xf8) or 5).toByte()
        carrier[8+4]=au[5]; carrier[5]=5
        val original=carrier.copyOf(); val returned=IecBurstEnvelope.copyAndCheck(ByteBuffer.wrap(carrier),IecCodec.AC3,hash(au))
        carrier[10]=0; assertArrayEquals(original,returned)
        returned[5]=0
        assertThrows(IllegalStateException::class.java) { IecBurstEnvelope.copyAndCheck(ByteBuffer.wrap(returned),IecCodec.AC3,hash(au)) }
    }
    @Test fun rejectsOversizeAndPayloadMutationBeforeOwnership() {
        val au=corpus("ac3-first-au.bin"); val carrier=corpus("ac3-ffmpeg-spdif.bin").copyOf(6144)
        assertThrows(IllegalStateException::class.java) { IecBurstEnvelope.copyAndCheck(ByteBuffer.allocate(6148),IecCodec.AC3,hash(au)) }
        carrier[20]=(carrier[20].toInt() xor 1).toByte()
        assertThrows(IllegalStateException::class.java) { IecBurstEnvelope.copyAndCheck(ByteBuffer.wrap(carrier),IecCodec.AC3,hash(au)) }
    }
}
