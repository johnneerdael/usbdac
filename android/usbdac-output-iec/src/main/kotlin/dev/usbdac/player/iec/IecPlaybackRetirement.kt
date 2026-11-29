package dev.usbdac.player.iec

/** Exact output callbacks and worker completion are required; close itself is not proof. */
internal class IecPlaybackRetirement {
    private val pending = mutableSetOf<Long>()
    private var closed = false
    private var uncertain = false
    @Synchronized fun begin(epoch: Long) { check(!closed && pending.add(epoch)) }
    @Synchronized fun noPhysicalOutput(epoch: Long) { pending.remove(epoch) }
    @Synchronized fun retired(epoch: Long) { pending.remove(epoch) }
    @Synchronized fun unknown() { uncertain = true }
    @Synchronized fun closeAdmission() { closed = true }
    @Synchronized fun proved(workerTerminated: Boolean, preparing: Boolean): Boolean =
        closed && !uncertain && pending.isEmpty() && workerTerminated && !preparing
}
