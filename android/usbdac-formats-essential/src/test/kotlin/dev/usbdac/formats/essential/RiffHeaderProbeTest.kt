package dev.usbdac.formats.essential

import java.nio.ByteBuffer
import java.nio.ByteOrder
import org.junit.Assert.*
import org.junit.Test

class RiffHeaderProbeTest {
    @Test fun completeWaveHeaderIsEstablishedWithoutReadingAudio() {
        val b = ByteBuffer.allocate(52).order(ByteOrder.LITTLE_ENDIAN)
        b.put("RIFF".toByteArray()).putInt(44).put("WAVEfmt ".toByteArray()).putInt(16)
            .putShort(1).putShort(2).putInt(48000).putInt(192000).putShort(4).putShort(16)
            .put("data".toByteArray()).putInt(8).put(ByteArray(8))
        val bytes = b.array(); var highest = 0L
        val accepted = RiffHeaderProbe.established(bytes.size.toLong(), { offset, dst, start, n ->
            highest = maxOf(highest, offset + n); bytes.copyInto(dst, start, offset.toInt(), offset.toInt() + n); n
        }, { false })
        assertTrue(accepted); assertEquals(44L, highest)
    }
    @Test fun riffTitleWithoutACompleteWaveStructureDoesNotWinClassification() {
        val title = ByteArray(64); "RIFF".toByteArray().copyInto(title); "WAVE".toByteArray().copyInto(title, 8)
        assertFalse(RiffHeaderProbe.established(title.size.toLong(), { offset, dst, start, n ->
            title.copyInto(dst, start, offset.toInt(), offset.toInt() + n); n
        }, { false }))
    }
}
