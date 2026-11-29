package dev.usbdac.formats.vgmstream

internal object VgmstreamNativeInput {
    init { System.loadLibrary("usbdac_vgmstream") }
    @JvmStatic external fun nativeCreate(io: Array<VgmstreamNativeIo>, names: Array<String>, offsets: LongArray, lengths: LongArray, generation: Long): Long
    @JvmStatic external fun nativeOpen(handle: Long, name: String, program: Int, loops: Double, fade: Double, delay: Double, flags: Int): Int
    @JvmStatic external fun nativeInfo(handle: Long): LongArray?
    @JvmStatic external fun nativeRender(handle: Long, output: ByteArray, generation: Long): LongArray?
    @JvmStatic external fun nativeSeek(handle: Long, frame: Long): Long
    @JvmStatic external fun nativeSelect(handle: Long, program: Int): Int
    @JvmStatic external fun nativeReset(handle: Long): Int
    @JvmStatic external fun nativeCancel(handle: Long)
    @JvmStatic external fun nativeClose(handle: Long): Int
}
