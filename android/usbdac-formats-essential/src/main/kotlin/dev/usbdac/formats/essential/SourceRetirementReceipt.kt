package dev.usbdac.formats.essential

import java.util.concurrent.atomic.AtomicBoolean

/** Called only when all reader leases have retired; publication follows the actual close outcome. */
internal class SourceRetirementReceipt(private val publish: (state: String, detail: String) -> Unit) {
    private val started = AtomicBoolean(false)
    fun finish(closeHost: () -> Boolean) {
        if (!started.compareAndSet(false, true)) return
        try {
            val existed = closeHost()
            publish("source_retired", if (existed) "host input closed" else "no host session created")
        } catch (error: Throwable) {
            publish("source_retirement_failed", (error.message ?: error.javaClass.simpleName).take(1024))
        }
    }
}
