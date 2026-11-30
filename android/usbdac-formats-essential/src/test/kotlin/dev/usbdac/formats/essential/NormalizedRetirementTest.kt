package dev.usbdac.formats.essential

import androidx.annotation.OptIn
import androidx.media3.common.util.UnstableApi
import androidx.media3.exoplayer.source.MediaSource
import dev.usbdac.media3.NativePcmNumericKind
import dev.usbdac.media3.NativePcmOccurrence
import org.junit.Assert.*
import org.junit.Test

@OptIn(UnstableApi::class)
class NormalizedRetirementTest {
    @Test fun periodStreamCloseBeforeRendererRequestWaitsForActualDecoderClose() {
        val gate = BackendRetirementGate(Any()) {}
        val key = NativePcmOccurrence("run", "period", "queue", MediaSource.MediaPeriodId("uid", 3), "audio:0", 0, 0)
        val descriptor = NativeBackendDescriptor("backend", "WavPack", "audio/wavpack", 48000, 2, 32, 4096,
            NativePcmNumericKind.SIGNED_MSB_INT32, null, false, "pure_lossless", "wavpack_channel_identities", 2, listOf(1, 2))
        val stream = NormalizedPcmSampleStream(descriptor, key, gate)
        assertTrue(stream.markBackendOccurrenceAdmitted(key))
        stream.close(); stream.close()
        assertTrue(stream.requestBackendRetirement(key)); assertFalse(stream.backendRetired(key))
        assertEquals(key, gate.begin()); assertTrue(stream.requestBackendRetirement(key))
        gate.acknowledgeFinalClose(key)
        assertTrue(stream.backendRetired(key)); assertFalse(stream.backendRetired(key.copy(seekGeneration = 1)))
    }
    @Test fun unreadSeekResetDoesNotLoseLastRendererAdmittedCleanupKey() {
        val gate = BackendRetirementGate(Any()) {}
        val key = NativePcmOccurrence("run", "period", "queue", MediaSource.MediaPeriodId("uid", 3), "audio:0", 0, 0)
        val descriptor = NativeBackendDescriptor("backend", "WavPack", "audio/wavpack", 48000, 2, 32, 4096,
            NativePcmNumericKind.SIGNED_MSB_INT32, null, false, "pure_lossless", "wavpack_channel_identities", 2, listOf(1, 2))
        val stream = NormalizedPcmSampleStream(descriptor, key, gate)
        assertTrue(stream.markBackendOccurrenceAdmitted(key)); stream.reset(); stream.close()
        assertEquals(key, stream.lastAdmittedOccurrence()); assertTrue(stream.requestBackendRetirement(key))
        assertFalse(stream.requestBackendRetirement(key.copy(seekGeneration = 2)))
        assertEquals(key, gate.begin()); gate.acknowledgeFinalClose(key); assertTrue(stream.backendRetired(key))
    }
    @Test fun newlyAdmittedResetAuthorizesRetainedOwnerAfterSuccessorHandoff() {
        val gate = BackendRetirementGate(Any()) {}
        val key = NativePcmOccurrence("run", "period", "queue", MediaSource.MediaPeriodId("uid", 3), "audio:0", 0, 0)
        val descriptor = NativeBackendDescriptor("backend", "WavPack", "audio/wavpack", 48000, 2, 32, 4096,
            NativePcmNumericKind.SIGNED_MSB_INT32, null, false, "pure_lossless", "wavpack_channel_identities", 2, listOf(1, 2))
        val stream = NormalizedPcmSampleStream(descriptor, key, gate)
        assertTrue(stream.markBackendOccurrenceAdmitted(key)); assertTrue(stream.requestBackendRetirement(key))
        assertEquals(key, gate.begin()); gate.acknowledge(key)
        assertEquals(dev.usbdac.media3.NativeBackendHandoff.CLAIMED, stream.claimBackendHandoff(key))
        stream.reset(); val next = key.copy(seekGeneration = 1)
        assertTrue(stream.markBackendOccurrenceAdmitted(next)); assertTrue(stream.authorizeBackendReselection(next))
        assertTrue(gate.needsReprepare()); gate.activated(); assertTrue(stream.backendRetired(key))
    }
}
