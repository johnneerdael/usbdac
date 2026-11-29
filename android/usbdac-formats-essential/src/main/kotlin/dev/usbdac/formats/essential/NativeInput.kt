package dev.usbdac.formats.essential

import java.io.Closeable
import java.io.IOException

class NativeFormatException(message: String) : IOException(message)

/** Loader-owned native state. Close only after the loader's outstanding JNI call has returned. */
internal class NativeInput private constructor(private var handle: Long, private val input: NativeHostIo,
    private val ticket: dev.usbdac.player.PlaybackRetirementTicket?) : Closeable {
    @Synchronized fun descriptor(): ByteArray = nativeDescriptor(requireHandle())
    @Synchronized fun seekTo(timestamp: Long) { (input as? NativePositionalView)?.verifyBeforeSeek(); nativeSeek(requireHandle(), timestamp) }
    @Synchronized fun nextPacket(): ByteArray? = nativeNextPacket(requireHandle())
    private fun requireHandle(): Long = handle.takeIf { it != 0L } ?: throw IOException("Native input is closed")
    @Synchronized override fun close() {
        val previous = handle
        handle = 0
        if (previous != 0L) { ticket?.releaseRequested(); try { nativeClose(previous); ticket?.quiescent() }
            catch (failure: Throwable) { ticket?.failed("native demux close failed"); throw failure } }
    }
    companion object {
        init { System.loadLibrary("usbdac_formats") }
        @JvmStatic private external fun nativeOpen(input: NativeHostIo, container: Int, validFrames: Long, remainder: Int, packetCount: Long, framesPerPacket: Int, positional: Boolean, packetSizes: IntArray?, packetPositions: LongArray?, packetTimestamps: LongArray?, flacMask: Int): Long
        @JvmStatic private external fun nativeClose(handle: Long)
        @JvmStatic private external fun nativeDescriptor(handle: Long): ByteArray
        @JvmStatic private external fun nativeSeek(handle: Long, timestamp: Long)
        @JvmStatic private external fun nativeNextPacket(handle: Long): ByteArray?
        fun open(input: NativeHostIo, candidate: NativeCandidate, packetSizes: IntArray? = null,
            packetPositions: LongArray? = null, packetTimestamps: LongArray? = null,
            registry: dev.usbdac.player.PlaybackRetirementRegistry? = null): NativeInput {
            val trim = candidate.cafTrim
            val ticket = registry?.register("NATIVE_DEMUX_CONTEXT")
            val pointer = try { nativeOpen(input, candidate.container.wireId, trim?.validFrames ?: -1, trim?.remainder ?: 0,
                trim?.packetCount ?: 0, trim?.framesPerPacket ?: 0, input is NativePositionalView, packetSizes, packetPositions, packetTimestamps, candidate.flacMask ?: 0) }
            catch (failure: Throwable) {
                if (failure is IOException || failure is LinkageError) { ticket?.releaseRequested(); ticket?.quiescent() }
                else ticket?.unknown("native demux initialization cleanup uncertain")
                throw failure
            }
            if (pointer == 0L) { ticket?.releaseRequested(); ticket?.quiescent(); throw IOException("Native source preparation failed") }
            return try { NativeInput(pointer, input, ticket) } catch (failure: Throwable) {
                ticket?.releaseRequested()
                try { nativeClose(pointer); ticket?.quiescent() } catch (cleanup: Throwable) { ticket?.failed("native demux construction cleanup failed"); failure.addSuppressed(cleanup) }
                throw failure
            }
        }
    }
}
