package dev.usbdac.formats.vgmstream

/** Available only in the private debug test variant. */
internal object VgmstreamDebugBridge {
    init { VgmstreamNativeInput }
    @JvmStatic external fun hold(handle: Long, parent: String, name: String): Long
    @JvmStatic external fun read(child: Long, offset: Long, output: ByteArray): Int
    @JvmStatic external fun release(child: Long)
    @JvmStatic external fun awaitRetiring(child: Long): Boolean
    @JvmStatic external fun bufferStatus(frames: Int, bytes: Int, stride: Int, done: Boolean): Int
    @JvmStatic external fun stats(handle: Long): LongArray?
    @JvmStatic external fun injectRetirementFailure(handle: Long): Boolean
}
