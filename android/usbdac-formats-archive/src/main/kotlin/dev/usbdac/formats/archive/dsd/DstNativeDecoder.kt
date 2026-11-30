package dev.usbdac.formats.archive.dsd

import java.io.Closeable
import java.io.IOException

internal class DsdNativeException(message: String) : IOException(message)
/** One worker, one independently reset DST frame at a time. */
internal class DstNativeDecoder(rate: Int, channels: Int, frameRate: Int,
    registry: dev.usbdac.player.PlaybackRetirementRegistry? = null) : Closeable {
    private val ticket = registry?.register("DST_CONTEXT")
    private var handle = try { nativeCreate(rate, channels, frameRate) } catch (error: Throwable) {
        ticket?.unknown("DST context open disposition unknown: ${error.javaClass.simpleName}"); throw error
    }.also { if (it == 0L) { ticket?.unknown("DST context open returned no handle"); throw DsdNativeException("dst_create_failed") } }
    fun decode(packet: ByteArray): ByteArray = nativeDecode(handle.takeIf { it != 0L } ?: throw DsdNativeException("closed"), packet)
    override fun close() {
        val old = handle; handle = 0
        if (old != 0L) {
            ticket?.releaseRequested()
            try { nativeClose(old); ticket?.quiescent() }
            catch (error: Throwable) { ticket?.failed("DST context close failed: ${error.javaClass.simpleName}"); throw error }
        }
    }
    companion object {
        init { System.loadLibrary("usbdac_dsf_private") }
        @JvmStatic private external fun nativeCreate(rate: Int, channels: Int, frameRate: Int): Long
        @JvmStatic private external fun nativeDecode(handle: Long, packet: ByteArray): ByteArray
        @JvmStatic private external fun nativeClose(handle: Long)
    }
}
