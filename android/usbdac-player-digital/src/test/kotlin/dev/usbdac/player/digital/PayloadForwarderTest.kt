package dev.usbdac.player.digital

import android.media.AudioDeviceInfo
import android.media.AudioFormat
import androidx.media3.common.C
import org.junit.Assert.*
import org.junit.Test
import java.nio.ByteBuffer

class PayloadForwarderTest {
    @Test fun noWriteBeforeConfirmationAndNoWriteAfterMismatch() {
        val device = DigitalDeviceIdentity(2, AudioDeviceInfo.TYPE_HDMI, "port")
        val route = DigitalRouteSnapshot(1, device, "HDMI", 34, 0, emptyList(), "test")
        val plan = DigitalPlaybackPlan(1, route, RouteConfirmation.STRICT_BEFORE_PAYLOAD, DigitalTransport.PLATFORM_ENCODED,
            AudioFormat.ENCODING_AC3, 48000, 12, "audio/ac3")
        val gate = RouteGate(plan, { 1 }); val forwarder = PayloadForwarder(gate)
        val data = ByteBuffer.allocateDirect(8); var writes = 0
        gate.play(0)
        assertFalse(forwarder.write(data, 1, 7, gate.check(null, 1), {}) { writes++; true })
        assertEquals(0, writes); assertEquals(0, data.position())
        assertFalse(forwarder.write(data, 1, 7, gate.check(device, 2), {}) { writes++; data.position(4); false })
        assertEquals(1, writes); assertEquals(4, data.position())
        try { forwarder.write(data, 1, 7, gate.check(null, 3), {}) { writes++; true }; fail("expected refusal") }
        catch (_: RouteWriteRefused) { }
        assertEquals(1, writes); assertEquals(4, data.position()); assertEquals(4L, gate.acceptedBytes)
    }
    @Test fun drainMarkerPreservesOriginalTimestampAndPartialBytes() {
        val device = DigitalDeviceIdentity(2, AudioDeviceInfo.TYPE_HDMI, "port")
        val route = DigitalRouteSnapshot(1, device, "HDMI", 34, 0, emptyList(), "test")
        val plan = DigitalPlaybackPlan(1, route, RouteConfirmation.STRICT_BEFORE_PAYLOAD, DigitalTransport.PLATFORM_PCM,
            AudioFormat.ENCODING_PCM_16BIT, 48000, 12, "audio/raw")
        val gate = RouteGate(plan, { 1 }); gate.play(0); val forwarder = PayloadForwarder(gate)
        val data = ByteBuffer.allocateDirect(8); val pts = mutableListOf<Long>()
        assertFalse(forwarder.write(data, 1, 1234, gate.check(device, 1), {}) { stamp -> pts += stamp; data.position(4); false })
        assertTrue(forwarder.write(data, 1, C.TIME_END_OF_SOURCE, gate.check(device, 2), {}) { stamp -> pts += stamp; data.position(8); true })
        assertEquals(listOf(1234L, 1234L), pts); assertEquals(8L, gate.acceptedBytes)
    }
    @Test fun aWriteFailureStillAccountsOnlyTheBytesActuallyAccepted() {
        val device = DigitalDeviceIdentity(2, AudioDeviceInfo.TYPE_HDMI, "port")
        val route = DigitalRouteSnapshot(1, device, "HDMI", 34, 0, emptyList(), "test")
        val plan = DigitalPlaybackPlan(1, route, RouteConfirmation.STRICT_BEFORE_PAYLOAD, DigitalTransport.PLATFORM_PCM,
            AudioFormat.ENCODING_PCM_16BIT, 48000, 12, "audio/raw")
        val gate = RouteGate(plan, { 1 }); gate.play(0); val data = ByteBuffer.allocateDirect(8)
        try { PayloadForwarder(gate).write(data, 1, 1, gate.check(device, 1), {}) { data.position(4); error("write failure") }; fail("Expected error") }
        catch (_: IllegalStateException) { }
        assertEquals(4, data.position()); assertEquals(4L, gate.acceptedBytes)
    }
}
