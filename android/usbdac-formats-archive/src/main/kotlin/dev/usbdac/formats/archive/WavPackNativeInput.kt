package dev.usbdac.formats.archive

import androidx.annotation.OptIn
import androidx.media3.common.util.UnstableApi
import dev.usbdac.media3.NativePcmNumericKind
import java.io.Closeable
import java.io.IOException
import java.nio.ByteBuffer
import java.nio.ByteOrder
import java.util.concurrent.locks.ReentrantReadWriteLock
import kotlin.concurrent.read
import kotlin.concurrent.write

@OptIn(UnstableApi::class)
internal class WavPackException(reason: String) : dev.usbdac.formats.essential.NativeBackendFailure(reason, reason == "source_io" || reason == "integrity_failure")

/** Native callbacks finish before close; cancel can invalidate a concurrent native call. */
@OptIn(UnstableApi::class)
internal class WavPackNativeInput private constructor(private var handle: Long, private val retirement: dev.usbdac.player.PlaybackRetirementTicket?) : Closeable {
    private val lifetime = ReentrantReadWriteLock()
    private val serial = Any()
    private fun requireHandle() = handle.takeIf { it != 0L } ?: throw WavPackException("closed")
    fun hybrid(): Boolean = synchronized(serial) { lifetime.read { nativeHybrid(requireHandle()) } }
    fun finish(correction: WavPackNativeIo?, mainHash: ByteArray?, correctionHash: ByteArray?, lossy: Boolean) = synchronized(serial) {
        lifetime.read { nativeFinish(requireHandle(), correction, correction?.owner?.grantedLength() ?: 0, mainHash, correctionHash, lossy) }
    }
    fun descriptor(): WavPackDescriptor = synchronized(serial) { lifetime.read {
        val b = ByteBuffer.wrap(nativeDescriptor(requireHandle())).order(ByteOrder.LITTLE_ENDIAN)
        if (b.remaining() != 40 || b.int != 0x32445657) throw WavPackException("invalid_descriptor")
        val rate = b.int; val channels = b.int; val bits = b.int; val numeric = b.int; val norm = b.int; val total = b.long
        if (rate !in 1..384000 || channels !in 1..2 || bits !in 1..32 || total <= 0 || numeric !in 0..1) throw WavPackException("invalid_descriptor")
        val mode = b.int; val identities = List(3) { b.get().toInt() and 255 }; if (b.get().toInt() != 0) throw WavPackException("invalid_descriptor")
        WavPackDescriptor(rate, channels, bits, total, if (numeric == 1) NativePcmNumericKind.IEEE_FLOAT32 else NativePcmNumericKind.SIGNED_MSB_INT32,
            if (numeric == 1) norm else null, mode, identities.take(channels))
    } }
    fun dsdDescriptor(): WavPackDsdDescriptor = synchronized(serial) { lifetime.read {
        val b = ByteBuffer.wrap(nativeDescriptor(requireHandle())).order(ByteOrder.LITTLE_ENDIAN)
        if (b.remaining() != 40 || b.int != 0x32445657) throw WavPackException("invalid_descriptor")
        val rate = b.int; val channels = b.int; val bits = b.int; val numeric = b.int; b.int; val total = b.long
        val mode = b.int; val identities = List(3) { b.get().toInt() and 255 }; val reserved = b.get().toInt()
        if (rate <= 0 || rate % 8 != 0 || channels !in 1..2 || bits != 8 || numeric != 0 || total <= 0 || total > Long.MAX_VALUE / 8 || reserved != 0)
            throw WavPackException("invalid_dsd_descriptor")
        val validBits = nativeDsdValidBits(requireHandle())
        if (validBits <= 0 || (validBits - 1) / 8 + 1 != total) throw WavPackException("invalid_dsd_extent")
        WavPackDsdDescriptor(rate, channels, total, validBits, mode, identities.take(channels))
    } }
    fun next(): ByteArray? = synchronized(serial) { lifetime.read { nativeNext(requireHandle()) } }
    fun seek(frame: Long, epoch: Long) = synchronized(serial) { lifetime.read { nativeSeek(requireHandle(), frame, epoch) } }
    fun cancel() {
        val read = lifetime.readLock()
        if (!read.tryLock()) return // Close already owns the handle; never block the playback thread.
        try { if (handle != 0L) nativeCancel(handle) } finally { read.unlock() }
    }
    override fun close() = synchronized(serial) { lifetime.write {
        val previous = handle; handle = 0
        if (previous != 0L) {
            retirement?.releaseRequested()
            try { nativeClose(previous); retirement?.quiescent() }
            catch (error: Throwable) { retirement?.failed("WavPack context close failed: ${error.javaClass.simpleName}"); throw error }
        }
    } }
    companion object {
        init { System.loadLibrary("usbdac_archive") }
        @JvmStatic private external fun nativePrepare(io: WavPackNativeIo, length: Long): Long
        @JvmStatic private external fun nativePrepareDsd(io: WavPackNativeIo, length: Long): Long
        @JvmStatic private external fun nativeHybrid(handle: Long): Boolean
        @JvmStatic private external fun nativeFinish(handle: Long, correction: WavPackNativeIo?, correctionLength: Long, mainHash: ByteArray?, correctionHash: ByteArray?, lossy: Boolean)
        @JvmStatic private external fun nativeDescriptor(handle: Long): ByteArray
        @JvmStatic private external fun nativeDsdValidBits(handle: Long): Long
        @JvmStatic private external fun nativeNext(handle: Long): ByteArray?
        @JvmStatic private external fun nativeSeek(handle: Long, frame: Long, epoch: Long)
        @JvmStatic private external fun nativeCancel(handle: Long)
        @JvmStatic private external fun nativeClose(handle: Long)
        fun prepareDsd(io: WavPackNativeIo, registry: dev.usbdac.player.PlaybackRetirementRegistry? = null): WavPackNativeInput = open(io, registry, true)
        fun prepare(io: WavPackNativeIo, registry: dev.usbdac.player.PlaybackRetirementRegistry? = null): WavPackNativeInput = open(io, registry, false)
        private fun open(io: WavPackNativeIo, registry: dev.usbdac.player.PlaybackRetirementRegistry?, dsd: Boolean): WavPackNativeInput {
            val ticket = registry?.register("WAVPACK_CONTEXT")
            val pointer = try { if (dsd) nativePrepareDsd(io, io.owner.grantedLength()) else nativePrepare(io, io.owner.grantedLength()) }
            catch (error: Throwable) { ticket?.unknown("WavPack open disposition unknown: ${error.javaClass.simpleName}"); throw error }
            if (pointer == 0L) { ticket?.unknown("WavPack open returned no context"); throw WavPackException("prepare_failed") }
            return WavPackNativeInput(pointer, ticket)
        }
    }
}

internal data class WavPackDescriptor(val sampleRate: Int, val channels: Int, val bits: Int, val totalFrames: Long,
    val numericKind: NativePcmNumericKind, val floatNormExp: Int?, val nativeMode: Int, val channelIdentities: List<Int>)

internal data class WavPackDsdDescriptor(val bitRate: Int, val channels: Int, val totalByteFrames: Long, val validBits: Long, val nativeMode: Int, val channelIdentities: List<Int>)
