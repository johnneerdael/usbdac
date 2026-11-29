package dev.usbdac.player

import java.util.concurrent.atomic.AtomicLong

/** Per-handle epoch; a grant is usable only while the request and playback generation remain current. */
internal class PermissionGeneration {
    private val generation = AtomicLong()
    fun invalidate(): Long = generation.incrementAndGet()
    fun accepts(token: Long, active: Boolean, granted: Boolean, hasPermission: () -> Boolean): Boolean =
        active && generation.get() == token && granted && hasPermission()
}

/** Access only under the controller's output lock. */
internal class RouteLossLatch {
    private var lost: Any? = null
    fun markLost(active: Any?, eventOutput: Any): Boolean {
        if (active !== eventOutput) return false
        lost = eventOutput
        return true
    }
    fun blocksOpen(): Boolean = lost != null
    fun isLossOf(output: Any): Boolean = lost === output
    fun reset() { lost = null }
}
