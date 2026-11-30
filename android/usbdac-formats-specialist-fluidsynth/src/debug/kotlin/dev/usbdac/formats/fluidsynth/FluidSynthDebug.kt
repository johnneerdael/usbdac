package dev.usbdac.formats.fluidsynth
/** Module-local instrumentation control; this class is absent from release. */
internal object FluidSynthDebug {
    @JvmStatic external fun ownerStats(handle: Long): LongArray?
    @JvmStatic external fun eventTrace(handle: Long): LongArray?
    @JvmStatic external fun delayRetirement(handle: Long, millis: Int)
}
