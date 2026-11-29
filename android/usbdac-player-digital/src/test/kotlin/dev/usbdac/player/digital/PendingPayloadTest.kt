package dev.usbdac.player.digital

import androidx.media3.common.C
import org.junit.Assert.*
import org.junit.Test
import java.nio.ByteBuffer

class PendingPayloadTest {
    @Test fun pendingKeepsBufferIdentityAndAccessUnitMetadata() {
        val payload = PendingPayload()
        val buffer = ByteBuffer.allocateDirect(16)
        val duplicate = buffer.duplicate()
        payload.remember(buffer, 2, 1500)
        assertEquals(1500L, payload.resolvePts(buffer, 2, 1500))
        assertEquals(1500L, payload.resolvePts(buffer, 2, C.TIME_END_OF_SOURCE))
        assertNull(payload.resolvePts(duplicate, 2, 1500))
        assertNull(payload.resolvePts(buffer, 1, 1500))
        assertNull(payload.resolvePts(buffer, 2, 1501))
        assertEquals(0, buffer.position())
        payload.clear()
        assertEquals(1L, payload.resolvePts(duplicate, 1, 1))
        assertNull(payload.resolvePts(duplicate, 1, C.TIME_END_OF_SOURCE))
    }
    @Test fun freshPcmDrainTailCanUseSentinelWithoutInventingTimestamp() {
        val pcm = PendingPayload(allowInitialDrainMarker = true)
        val tail = ByteBuffer.allocateDirect(8)
        assertEquals(C.TIME_END_OF_SOURCE, pcm.resolvePts(tail, 1, C.TIME_END_OF_SOURCE))
        pcm.remember(tail, 1, C.TIME_END_OF_SOURCE)
        assertEquals(C.TIME_END_OF_SOURCE, pcm.resolvePts(tail, 1, C.TIME_END_OF_SOURCE))
        assertNull(pcm.resolvePts(tail, 1, 123))
    }
}
