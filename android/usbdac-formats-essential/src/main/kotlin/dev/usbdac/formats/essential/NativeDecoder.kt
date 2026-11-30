package dev.usbdac.formats.essential

import java.io.Closeable
import java.io.IOException

/** Single-worker integer decoder, retaining its own native state and no input-session handle. */
internal class NativeDecoder private constructor(private var handle: Long, private val ticket: dev.usbdac.player.PlaybackRetirementTicket?) : DecoderBackend {
    @Synchronized override fun flush() = nativeFlush(requireHandle())
    @Synchronized override fun decode(packet: ByteArray?): ByteArray = nativeDecode(requireHandle(), packet)
    @Synchronized fun decodePresentation(packet: ByteArray?, plan: ByteArray?): ByteArray =
        nativeDecodePresentation(requireHandle(), packet, plan)
    private fun requireHandle(): Long = handle.takeIf { it != 0L } ?: throw IOException("Decoder is closed")
    @Synchronized override fun close() {
        val previous = handle; handle = 0
        if (previous != 0L) {
            ticket?.releaseRequested()
            try { nativeClose(previous); ticket?.quiescent() }
            catch (failure: Throwable) { ticket?.failed("FFmpeg decoder close failed"); throw failure }
        }
    }
    companion object {
        init { System.loadLibrary("usbdac_formats") }
        @JvmStatic private external fun nativeCreate(descriptor: ByteArray): Long
        @JvmStatic private external fun nativeFlush(handle: Long)
        @JvmStatic private external fun nativeDecode(handle: Long, packet: ByteArray?): ByteArray
        @JvmStatic private external fun nativeDecodePresentation(handle: Long, packet: ByteArray?, plan: ByteArray?): ByteArray
        @JvmStatic private external fun nativeClose(handle: Long)
        @JvmStatic private external fun nativeCodecId(name: String): Int
        @JvmStatic private external fun nativePresentationIdentity(): String
        fun presentationIdentity(): String = nativePresentationIdentity()
        fun codecId(name: String): Int = nativeCodecId(name).takeIf { it > 0 } ?: throw IOException("Native codec unavailable")
        fun create(descriptor: ByteArray, registry: dev.usbdac.player.PlaybackRetirementRegistry? = null): NativeDecoder {
            val ticket = registry?.register("FFMPEG_DECODER_CONTEXT")
            val handle = try { nativeCreate(descriptor) } catch (failure: Throwable) {
                if (failure is IOException || failure is LinkageError) { ticket?.releaseRequested(); ticket?.quiescent() }
                else ticket?.unknown("decoder initialization cleanup uncertain")
                throw failure
            }
            if (handle == 0L) { ticket?.releaseRequested(); ticket?.quiescent(); throw IOException("Native decoder initialization failed") }
            return try { NativeDecoder(handle, ticket) } catch (failure: Throwable) {
                ticket?.releaseRequested()
                try { nativeClose(handle); ticket?.quiescent() } catch (cleanup: Throwable) { ticket?.failed("decoder construction cleanup failed"); failure.addSuppressed(cleanup) }
                throw failure
            }
        }
    }
}
