package dev.usbdac.player.digital

import java.nio.ByteBuffer

internal class RouteWriteRefused : Exception()

/** The sole delegate-write call site, shared by the real output and deterministic guard tests. */
internal class PayloadForwarder(private val gate: RouteGate, allowInitialDrainMarker: Boolean = false) {
    private val pending = PendingPayload(allowInitialDrainMarker)
    fun write(buffer: ByteBuffer, units: Int, pts: Long, decision: RouteGate.Decision,
        onIdentityFailure: () -> Unit, delegate: (Long) -> Boolean): Boolean {
        val originalPts = pending.resolvePts(buffer, units, pts)
        if (originalPts == null) { onIdentityFailure(); throw RouteWriteRefused() }
        when (decision) {
            RouteGate.Decision.WAIT -> { pending.remember(buffer, units, originalPts); return false }
            RouteGate.Decision.FAIL -> throw RouteWriteRefused()
            RouteGate.Decision.ALLOW -> Unit
        }
        val before = buffer.position()
        val complete = try { delegate(originalPts) } finally { gate.accepted(buffer.position() - before) }
        if (complete) pending.clear() else pending.remember(buffer, units, originalPts)
        return complete
    }
    fun flush() = pending.clear()
}
