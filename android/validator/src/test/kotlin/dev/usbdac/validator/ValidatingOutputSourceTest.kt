package dev.usbdac.validator

import dev.usbdac.StreamRequest
import org.junit.Assert.*
import org.junit.Test
import java.io.File
import java.nio.ByteBuffer
import java.nio.ByteOrder

class ValidatingOutputSourceTest {
    private fun reference() = ReferenceCorpus.Case("wav32-2ch", 2, 24000, File("unused"), "media", "reference")
    private fun bytes(vararg samples: Int) = ByteBuffer.allocate(samples.size * 4).order(ByteOrder.LITTLE_ENDIAN).apply {
        samples.forEach { putInt(it) }; flip()
    }
    @Test fun partialFramesRemainUnconsumedAndMatchingFramesAreRecordedOnce() {
        val source = ValidatingOutputSource(reference())
        val output = source.open(StreamRequest.pcm(48000, 2, 32)).output
        val frame = bytes(Int.MAX_VALUE, Int.MIN_VALUE)
        assertEquals(8, output.write(frame)); assertEquals(8, frame.position())
        val partial = ByteBuffer.allocate(4)
        assertEquals(0, output.write(partial)); assertEquals(0, partial.position())
        assertEquals(2L, source.epochs().single().samples)
        assertNull(source.error)
    }
    @Test fun expectedSeekEpochIsNotAppliedUntilFlush() {
        val reference = reference()
        val source = ValidatingOutputSource(reference)
        val output = source.open(StreamRequest.pcm(48000, 2, 32)).output
        source.requestEpoch(100)
        output.write(bytes(reference.sample(0, 0), reference.sample(0, 1)))
        assertEquals(0, source.epochs().single().startFrame)
        output.flush()
        output.write(bytes(reference.sample(100, 0), reference.sample(100, 1)))
        val epochs = source.epochs()
        assertEquals(2, epochs.size); assertEquals(100, epochs.last().startFrame)
        assertNull(epochs.last().error)
    }
    @Test fun drainMustBeObservedAndNewEpochInvalidatesIt() {
        val source = ValidatingOutputSource(reference())
        val output = source.open(StreamRequest.pcm(48000, 2, 32)).output
        assertFalse(source.drained)
        output.drain()
        assertTrue(output.isDrained)
        assertTrue(source.drained)
        output.flush()
        assertFalse(source.drained)
        output.close()
        assertFalse(source.drained)
    }
    @Test fun floatRequiresFloatTargetAndComparesRawBits() {
        val raw = byteArrayOf(0, 0, 0, 0x80.toByte(), 1, 0, 0, 0) // -0 and subnormal
        val reference = ReferenceCorpus.Case("wv-f32", 2, 1, File("unused"), "media", ReferenceCorpus.sha256(raw),
            codec = "WavPack", container = "WAVPACK", expectedPcm = raw, numericKind = ReferenceCorpus.NumericKind.IEEE_FLOAT32)
        val wrong = ValidatingOutputSource(reference)
        try { wrong.open(StreamRequest.pcm(48000, 2, 32)); fail("integer target accepted float") } catch (_: IllegalStateException) { }
        val source = ValidatingOutputSource(reference)
        val output = source.open(StreamRequest.pcmFloat32(48000, 2)).output
        assertEquals(8, output.write(ByteBuffer.wrap(raw.copyOf())))
        assertNull(source.error); assertTrue(source.fullReferenceMatches())
        val different = raw.copyOf().also { it[0] = 1 }
        val altered = ValidatingOutputSource(reference)
        altered.open(StreamRequest.pcmFloat32(48000, 2)).output.write(ByteBuffer.wrap(different))
        assertNotNull(altered.error)
    }

}
