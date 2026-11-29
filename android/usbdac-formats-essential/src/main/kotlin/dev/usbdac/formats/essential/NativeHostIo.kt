package dev.usbdac.formats.essential

/** JNI calls stay on the loader-owned I/O lease. Implementations must not close concurrently with read. */
internal interface NativeHostIo {
    fun read(bytes: ByteArray, offset: Int, count: Int): Int
    fun seek(relative: Long)
    fun size(): Long
    fun position(): Long
    fun isSeekable(): Boolean
    fun isCancelled(): Boolean
}
