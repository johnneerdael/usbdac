package dev.usbdac.formats.essential

/** Resolver scope needs retired users, independently from whether root close succeeded. */
internal class BindingRetirementBarrier {
    private var claimed = false
    @Synchronized fun claim(released: Boolean, preflightRetired: Boolean, nativeRetired: Boolean,
        replayLeased: Boolean, terminalReceipt: Boolean): Boolean {
        if (claimed || !released || !preflightRetired || !nativeRetired || replayLeased || !terminalReceipt) return false
        claimed = true; return true
    }
}
