package dev.usbdac.formats.essential

import dev.usbdac.player.PlaybackRetirementRegistry
import dev.usbdac.player.PlaybackRetirementTicket
import java.io.Closeable
import java.io.IOException

/** Private reference-decoder session on one existing source lease. */
internal class MusepackNativeSession private constructor(
    private var handle: Long,
    private val ticket: PlaybackRetirementTicket?,
) : Closeable {
    data class Info(
        val version: Int,
        val sampleRate: Int,
        val channels: Int,
        val trueGapless: Boolean,
        val declaredSamples: Long,
        val beginningSilence: Long,
    )

    @Synchronized fun info(): Info {
        val fields = nativeInfo(requireHandle())
        if (fields.size != 6 || fields[0] !in 7L..8L || fields[1] !in 1L..384000L ||
            fields[2] !in 1L..2L || fields[3] !in 0L..1L || fields[4] <= 0 ||
            fields[5] < 0 || fields[5] > fields[4]) throw IOException("Invalid Musepack stream information")
        return Info(fields[0].toInt(), fields[1].toInt(), fields[2].toInt(), fields[3] == 1L, fields[4], fields[5])
    }

    /** A zero-length result may represent the reference decoder's initial delay. */
    @Synchronized fun decode(): FloatArray? = nativeDecode(requireHandle())

    private fun requireHandle(): Long = handle.takeIf { it != 0L } ?: throw IOException("Musepack session closed")

    @Synchronized override fun close() {
        val value = handle
        if (value == 0L) return
        handle = 0
        ticket?.releaseRequested()
        try { nativeClose(value); ticket?.quiescent() }
        catch (failure: Throwable) { ticket?.failed("Musepack session close failed"); throw failure }
    }

    companion object {
        init { System.loadLibrary("usbdac_musepack") }
        @JvmStatic private external fun nativeOpen(host: NativeHostInput, positional: Boolean): Long
        @JvmStatic private external fun nativeInfo(handle: Long): LongArray
        @JvmStatic private external fun nativeDecode(handle: Long): FloatArray?
        @JvmStatic private external fun nativeClose(handle: Long)

        fun open(host: NativeHostInput, registry: PlaybackRetirementRegistry?): MusepackNativeSession {
            val ticket = registry?.register("MUSEPACK_CONTEXT")
            val handle = try { nativeOpen(host, host.access() == NativeHostAccess.STABLE_POSITIONAL) }
            catch (failure: Throwable) {
                ticket?.unknown("Musepack source initialization disposition unavailable")
                throw failure
            }
            if (handle == 0L) {
                ticket?.unknown("Musepack source initialization disposition unavailable")
                throw IOException("Musepack session did not open")
            }
            return try { MusepackNativeSession(handle, ticket) }
            catch (failure: Throwable) {
                ticket?.releaseRequested()
                try { nativeClose(handle); ticket?.quiescent() }
                catch (cleanup: Throwable) { ticket?.failed("Musepack initialization cleanup failed"); failure.addSuppressed(cleanup) }
                throw failure
            }
        }
    }
}
