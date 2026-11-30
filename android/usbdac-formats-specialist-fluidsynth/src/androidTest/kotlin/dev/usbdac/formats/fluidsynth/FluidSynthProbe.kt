package dev.usbdac.formats.fluidsynth
internal object FluidSynthProbe {
    init { System.loadLibrary("usbdac_fluid_probe") }
    @JvmStatic external fun parse(midi: ByteArray): LongArray?
    @JvmStatic external fun canary(fd: Int, base: Long, length: Long): Int
    @JvmStatic external fun probe(fd: Int, base: Long, length: Long): Int
}
