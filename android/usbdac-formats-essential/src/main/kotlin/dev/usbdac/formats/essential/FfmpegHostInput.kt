package dev.usbdac.formats.essential

import java.io.Closeable
import java.io.IOException

/** Explicit-demuxer host callback boundary. A format-specific admission must precede construction. */
@androidx.annotation.OptIn(androidx.media3.common.util.UnstableApi::class)
internal class FfmpegHostInput private constructor(private var handle: Long, private val ticket: dev.usbdac.player.PlaybackRetirementTicket?) : Closeable {
    @Synchronized fun descriptor(): ByteArray = nativeDescriptor(requireHandle())
    @Synchronized fun nextPacket(): ByteArray? = nativeNext(requireHandle())
    @Synchronized fun nextPacketWithSideData(): ByteArray? = nativeNextTyped(requireHandle())
    @Synchronized fun seek(timestamp: Long) = nativeSeek(requireHandle(), timestamp)
    @Synchronized override fun close() {
        val value = handle; handle = 0
        if (value != 0L) { ticket?.releaseRequested(); try { nativeClose(value); ticket?.quiescent() } catch (failure: Throwable) { ticket?.failed("FFmpeg demux close failed"); throw failure } }
    }
    private fun requireHandle() = handle.takeIf { it != 0L } ?: throw IOException("FFmpeg host input closed")
    companion object {
        init { System.loadLibrary("usbdac_formats") }
        @JvmStatic private external fun nativeOpen(host: NativeHostInput, format: String, expectedCodec: String, seekable: Boolean, seekAfterHeader: Boolean, frameSamples: Int, totalSamples: Long): Long
        @JvmStatic private external fun nativeDescriptor(handle: Long): ByteArray
        @JvmStatic private external fun nativeNext(handle: Long): ByteArray?
        @JvmStatic private external fun nativeNextTyped(handle: Long): ByteArray?
        @JvmStatic private external fun nativeSeek(handle: Long, timestamp: Long)
        @JvmStatic private external fun nativeClose(handle: Long)
        internal fun open(host: NativeHostInput, admittedFormat: String, expectedCodec: String, frameSamples: Int = 0, totalSamples: Long = 0, allowNativeSeek: Boolean = true, seekAfterHeader: Boolean = false,
            registry: dev.usbdac.player.PlaybackRetirementRegistry? = null): FfmpegHostInput {
            require(admittedFormat in setOf("aiff", "asf", "ape", "tak", "tta", "shorten", "mpc", "mpc8", "au", "dts", "ac3", "eac3", "truehd", "mlp", "oma", "rm", "ogg", "matroska", "mov", "amr", "w64", "wav"))
            require(expectedCodec.isNotEmpty() && expectedCodec.length <= 64)
            val ticket = registry?.register("FFMPEG_DEMUX_CONTEXT")
            val handle = try { nativeOpen(host, admittedFormat, expectedCodec, allowNativeSeek && host.access() == NativeHostAccess.STABLE_POSITIONAL, seekAfterHeader, frameSamples, totalSamples) }
            catch (failure: Throwable) {
                if (failure is IOException || failure is LinkageError) { ticket?.releaseRequested(); ticket?.quiescent() }
                else ticket?.unknown("demux initialization cleanup uncertain")
                throw failure
            }
            if (handle == 0L) { ticket?.releaseRequested(); ticket?.quiescent(); throw IOException("FFmpeg admitted source open failed") }
            return try { FfmpegHostInput(handle, ticket) } catch (failure: Throwable) {
                ticket?.releaseRequested()
                try { nativeClose(handle); ticket?.quiescent() } catch (cleanup: Throwable) { ticket?.failed("demux construction cleanup failed"); failure.addSuppressed(cleanup) }
                throw failure
            }
        }
    }
}
