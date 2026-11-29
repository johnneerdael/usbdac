package dev.usbdac.formats.fluidsynth
import org.junit.Assert.assertFalse
import org.junit.Assert.assertEquals
import org.junit.Assert.assertTrue
import org.junit.Assert.assertNotSame
import org.junit.Assert.assertThrows
import org.junit.Test
class FluidSynthStateTest {
    @Test fun operationAdmissionIsBounded() {
        val admission = WorkerAdmission()
        assertTrue(admission.tryAcquire())
        assertFalse(admission.tryAcquire())
        admission.release()
        assertTrue(admission.tryAcquire())
    }
    @Test fun consumerCannotCompletePreparationAuthority() {
        val state = PreparationState()
        val exposed = state.view().toCompletableFuture()
        exposed.complete(Unit)
        assertFalse(state.isReady())
        state.finish(Result.failure(IllegalStateException("failure")))
        assertFalse(state.isReady())
    }
    @Test fun midiSizeIsCheckedBeforeCopy() {
        val input = byteArrayOf(1, 2)
        val copied = copyBoundedMidi(input)
        assertNotSame(input, copied)
        assertThrows(IllegalArgumentException::class.java) { copyBoundedMidi(ByteArray(1048577)) }
    }
    @Test fun descriptorStatesInitialCapabilities() {
        val descriptor = FluidSynthDescriptor()
        assertFalse(descriptor.arbitrarySeekSupported)
        assertEquals(48000, descriptor.sampleRate)
        assertEquals(2, descriptor.channels)
    }
}
