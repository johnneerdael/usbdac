package dev.usbdac.formats.fluidsynth

internal object FluidSynthNativeInput {
    init { System.loadLibrary("usbdac_fluidsynth") }
    @JvmStatic external fun newContext(): Long
    @JvmStatic external fun resourceOk(): Boolean
    @JvmStatic external fun identity(fd: Int): LongArray?
    @JvmStatic external fun prepare(handle: Long, fd: Int, base: Long, length: Long, identity: LongArray, midi: ByteArray, lease: Long): Int
    @JvmStatic external fun pull(handle: Long): FloatArray?
    @JvmStatic external fun ack(handle: Long, frames: Int): Boolean
    @JvmStatic external fun emitted(handle: Long): Long
    @JvmStatic external fun timeline(handle: Long): LongArray?
    @JvmStatic external fun inspectScore(midi: ByteArray): LongArray?
    @JvmStatic external fun retirementInfo(handle: Long): LongArray?
    @JvmStatic external fun resourceLimit(handle: Long): Boolean
    @JvmStatic external fun cancel(handle: Long)
    @JvmStatic external fun retire(handle: Long): Boolean
    @JvmStatic external fun releaseContext(handle: Long): Boolean
}
