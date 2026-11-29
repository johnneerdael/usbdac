package dev.usbdac.player

import dev.usbdac.UsbHostHandBack
import kotlinx.coroutines.CoroutineScope
import kotlinx.coroutines.Dispatchers
import kotlinx.coroutines.SupervisorJob
import kotlinx.coroutines.cancel
import kotlinx.coroutines.flow.StateFlow
import kotlinx.coroutines.flow.first
import kotlinx.coroutines.launch

/** Keeps each protected USB attempt until the exact host hand-back reaches a terminal state. */
internal class ProtectedUsbRetirementOwner(private val registry: PlaybackRetirementRegistry) {
    private val root = registry.register("AUDIO_OUTPUT")
    private val scope = CoroutineScope(SupervisorJob() + Dispatchers.IO)
    private var closed = false
    private val settled = mutableSetOf<Long>()
    private var outstanding = 0
    private var failed = false
    private var unresolved = false

    @Synchronized fun begin(): PlaybackRetirementTicket {
        check(!closed) { "protected USB admission closed" }
        val ticket = registry.register("PROTECTED_USB_OPEN")
        outstanding = Math.addExact(outstanding, 1)
        return ticket
    }
    @Synchronized fun closeAdmission() {
        if (closed) return
        closed = true; root.releaseRequested(); settle()
    }
    private fun settle() {
        if (!closed) return
        when {
            failed -> root.failed("protected USB hand-back failed")
            unresolved -> root.unknown("protected USB retirement unresolved")
            outstanding == 0 -> { root.quiescent(); scope.cancel() }
        }
    }
    private fun complete(ticket: PlaybackRetirementTicket, outcome: Int) = synchronized(this) {
        if (!settled.add(ticket.id)) return@synchronized
        when (outcome) {
            0 -> { ticket.releaseRequested(); ticket.quiescent(); outstanding-- }
            1 -> { ticket.failed("protected USB hand-back failed"); failed = true; outstanding-- }
            else -> { ticket.unknown("protected USB retirement unresolved"); unresolved = true }
        }
        settle()
    }
    fun clean(ticket: PlaybackRetirementTicket) = complete(ticket, 0)
    fun unknown(ticket: PlaybackRetirementTicket) = complete(ticket, 2)
    fun watch(ticket: PlaybackRetirementTicket, receipt: StateFlow<UsbHostHandBack>) {
        scope.launch {
            try {
                val result = receipt.first { it is UsbHostHandBack.Released || it is UsbHostHandBack.Detached || it is UsbHostHandBack.Failed }
                complete(ticket, when (result) {
                    UsbHostHandBack.Released -> 0
                    is UsbHostHandBack.Detached -> if (result.detail == null) 0 else 1
                    else -> 1
                })
            } catch (_: Throwable) { unknown(ticket) }
        }
    }
}
