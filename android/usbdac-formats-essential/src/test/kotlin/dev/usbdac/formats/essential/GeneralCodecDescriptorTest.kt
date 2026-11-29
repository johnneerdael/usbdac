package dev.usbdac.formats.essential

import androidx.annotation.OptIn
import androidx.media3.common.util.UnstableApi
import dev.usbdac.media3.NativePcmNumericKind
import java.io.IOException
import java.nio.ByteBuffer
import java.nio.ByteOrder
import org.junit.Assert.*
import org.junit.Test

@OptIn(UnstableApi::class)
class GeneralCodecDescriptorTest {
    @Test fun codedAndDecodedPrecisionRemainDistinctAndPaddingIsNotGuessed() {
        fun demux(initial: Int = 0) = ByteBuffer.allocate(74).order(ByteOrder.LITTLE_ENDIAN).put("UFG1".toByteArray())
            .putInt(123).putInt(48000).putInt(2).putInt(0).putInt(1).putInt(48000).putLong(2048)
            .putInt(2).putInt(68).putInt(4).putInt(-99).putInt(7).putInt(initial).putInt(0).putLong(25500).put(byteArrayOf(1, 2)).array()
        val descriptor = GeneralCodecDescriptor.parse(demux())
        assertEquals(4, descriptor.codedBits); assertEquals(68, descriptor.blockAlign); assertEquals(0, descriptor.bits)
        val wire = ByteBuffer.wrap(descriptor.decoderWire(123, 16, NativePcmNumericKind.SIGNED_MSB_INT32)).order(ByteOrder.LITTLE_ENDIAN)
        assertEquals(0x32474655, wire.int); assertEquals(123, wire.int); wire.position(16); assertEquals(16, wire.int)
        wire.position(44); assertEquals(68, wire.int); assertEquals(4, wire.int)
        try { GeneralCodecDescriptor.parse(demux(1)).decoderWire(123, 16, NativePcmNumericKind.SIGNED_MSB_INT32); fail("unowned trim") } catch (_: IOException) { }
        try { descriptor.decoderWire(124, 16, NativePcmNumericKind.SIGNED_MSB_INT32); fail("codec mismatch") } catch (_: IOException) { }
    }
}
