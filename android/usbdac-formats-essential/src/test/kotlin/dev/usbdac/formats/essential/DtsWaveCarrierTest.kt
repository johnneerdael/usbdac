package dev.usbdac.formats.essential

import org.junit.Assert.*
import org.junit.Test

class DtsWaveCarrierTest {
    private fun frame(freq: Int = 8, reserved: Int = 0, size: Int = 112, normal: Int = 1, extension: Int = 0): ByteArray {
        val bytes = ByteArray(size)
        var bit = 0
        fun put(value: Long, count: Int) {
            for (i in count - 1 downTo 0) {
                if ((value and (1L shl i)) != 0L) bytes[bit / 8] = (bytes[bit / 8].toInt() or (1 shl (7 - bit % 8))).toByte()
                bit++
            }
        }
        put(0x7ffe8001, 32); put(normal.toLong(), 1); put(31, 5); put(0, 1); put(15, 7)
        put((size - 1).toLong(), 14); put(9, 6); put(freq.toLong(), 4); put(29, 5)
        put(reserved.toLong(), 1); put(0, 4); put(0, 3); put(extension.toLong(), 1); put(0, 1)
        put(0, 2); put(0, 1); put(0, 1); put(0, 4); put(0, 2); put(0, 3)
        return bytes
    }

    private fun encode(input: ByteArray, packing: DtsWaveCarrier.Packing): ByteArray {
        val fourteen = packing == DtsWaveCarrier.Packing.BE14 || packing == DtsWaveCarrier.Packing.LE14
        val big = if (!fourteen) input.copyOf() else {
            require(input.size * 8 % 14 == 0)
            ByteArray(input.size * 8 / 14 * 2).also { out ->
                for (word in 0 until out.size / 2) {
                    var value = 0
                    for (j in 0 until 14) {
                        val bit = word * 14 + j
                        value = (value shl 1) or ((input[bit / 8].toInt() ushr (7 - bit % 8)) and 1)
                    }
                    if (word == 1) value = value or 0xc000
                    out[word * 2] = (value ushr 8).toByte(); out[word * 2 + 1] = value.toByte()
                }
            }
        }
        if (packing == DtsWaveCarrier.Packing.LE14 || packing == DtsWaveCarrier.Packing.LE16)
            for (i in big.indices step 2) { val x = big[i]; big[i] = big[i + 1]; big[i + 1] = x }
        return big
    }

    private fun classify(bytes: ByteArray) = DtsWaveCarrier.classify(bytes, bytes.size.toLong())

    @Test fun confirmsTwoCompleteFramesAtExactOffsetsForAllPackings() {
        for (packing in DtsWaveCarrier.Packing.entries) for (offset in listOf(0, 2)) {
            val encoded = encode(frame(), packing)
            val bytes = ByteArray(offset) + encoded + encoded
            val result = classify(bytes) as DtsWaveCarrier.DtsCoreCarrier
            assertEquals(offset, result.first.offset)
            assertEquals(offset + encoded.size, result.second.offset)
            assertEquals(encoded.size, result.first.wireLength)
            assertEquals(packing, result.first.packing)
        }
    }

    @Test fun rejectsCoincidenceAndReportsIncompleteOrMisplacedPair() {
        assertTrue(classify(frame(reserved = 1) + ByteArray(112)) is DtsWaveCarrier.NoCarrierFoundInWindow)
        assertTrue(classify(frame()) is DtsWaveCarrier.Indeterminate)
        assertTrue(classify(frame() + frame().copyOf(12)) is DtsWaveCarrier.Indeterminate)
        assertTrue(classify(frame() + ByteArray(2) + frame()) is DtsWaveCarrier.Indeterminate)
        assertTrue(classify(frame() + frame(freq = 13)) is DtsWaveCarrier.Indeterminate)
        assertTrue(classify(frame(size = 114) + frame(size = 114)) is DtsWaveCarrier.DtsCoreCarrier)
    }

    @Test fun boundsAndCancellationCannotProduceClearResult() {
        assertTrue(DtsWaveCarrier.classify(ByteArray(3), 4) is DtsWaveCarrier.Indeterminate)
        assertTrue(DtsWaveCarrier.classify(ByteArray(4), 3) is DtsWaveCarrier.Corrupt)
        assertTrue(DtsWaveCarrier.classify(ByteArray(4), 4) { true } is DtsWaveCarrier.Indeterminate)
        val edge = ByteArray(DtsWaveCarrier.WINDOW_BYTES)
        edge[edge.lastIndex] = 0x7f
        assertTrue(classify(edge) is DtsWaveCarrier.NoCarrierFoundInWindow)
        assertTrue(DtsWaveCarrier.classify(edge, edge.size.toLong() + 1) is DtsWaveCarrier.Indeterminate)
        for (packing in DtsWaveCarrier.Packing.entries) {
            assertTrue(classify(encode(frame(normal = 0), packing)) is DtsWaveCarrier.Indeterminate)
            assertTrue(classify(encode(frame(extension = 1), packing)) is DtsWaveCarrier.Indeterminate)
        }
        assertTrue(classify(ByteArray(200)) is DtsWaveCarrier.NoCarrierFoundInWindow)
        val packed = encode(frame(), DtsWaveCarrier.Packing.BE14)
        assertTrue(classify(packed + packed.copyOf(packed.size - 1)) is DtsWaveCarrier.Indeterminate)
    }
}
