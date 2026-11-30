package dev.usbdac.player.runtime

/** Do not convert VM-fatal errors or thread termination into ordinary bridge failures. */
internal fun rethrowFatal(error: Throwable) {
    if (error is VirtualMachineError || error is ThreadDeath) throw error
}
