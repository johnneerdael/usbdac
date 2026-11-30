package dev.usbdac.formats.essential

import androidx.media3.common.C
import org.junit.Assert.*
import org.junit.Test

class PositionalSniffTest {
    @Test fun shortFtypRetainsAUsablePrefixWithoutReadingTheMedia() {
        val source = byteArrayOf(0,0,0,16, 'f'.code.toByte(),'t'.code.toByte(),'y'.code.toByte(),'p'.code.toByte(),
            0,0,0,0, 0,0,0,0, 0,0,0,16, 'm'.code.toByte(),'d'.code.toByte(),'a'.code.toByte(),'t'.code.toByte(),
            1,2,3,4,5,6,7,8)
        var position = 0
        val host = object : NativeHostIo {
            override fun read(bytes: ByteArray, offset: Int, count: Int): Int {
                if (position == source.size) return C.RESULT_END_OF_INPUT
                val n = minOf(count, source.size - position); source.copyInto(bytes, offset, position, position + n); position += n; return n
            }
            override fun seek(relative: Long) { position = relative.toInt() }
            override fun size() = source.size.toLong()
            override fun position() = position.toLong()
            override fun isSeekable() = true
            override fun isCancelled() = false
        }
        val replay = ReplayHostIo(host); val prefix = ByteArray(12)
        assertEquals(12, PositionalSniff.target(true, prefix, 0)); assertEquals(12, replay.read(prefix, 0, 12))
        assertTrue(PositionalSniff.metadataOnly(prefix, false)); assertEquals(12, position)
        replay.rewindForCandidate(); replay.commit()
        val restored = ByteArray(source.size); var read = 0
        while (read < restored.size) read += replay.read(restored, read, restored.size - read)
        assertArrayEquals(source, restored)
    }

    @Test fun flacExpandsSniffAndMalformedFtypCannotBeVerifiedAsMetadata() {
        val prefix = ByteArray(12); "fLaC".toByteArray().copyInto(prefix)
        assertEquals(42, PositionalSniff.target(true, prefix, 4))
        prefix.fill(0); prefix[3] = 8
        assertFalse(PositionalSniff.metadataOnly(prefix, false))
    }
}
