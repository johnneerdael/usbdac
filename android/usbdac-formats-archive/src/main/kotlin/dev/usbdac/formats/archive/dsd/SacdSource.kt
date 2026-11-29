package dev.usbdac.formats.archive.dsd

import androidx.annotation.OptIn
import androidx.media3.common.util.UnstableApi
import dev.usbdac.CaptureChannelPosition as P
import dev.usbdac.formats.archive.dsf.DsfNativeIo
import dev.usbdac.sourceio.OwnedLocalInputLease
import java.io.Closeable
import java.util.concurrent.locks.ReentrantReadWriteLock
import kotlin.concurrent.read
import kotlin.concurrent.write

/** Selected SACD area; its native host borrows the existing stable owner. */
@OptIn(UnstableApi::class)
internal class SacdSource private constructor(private val input: SacdNativeInput, owner: OwnedLocalInputLease,
    positions: List<P>, callerLayout: Boolean, program: Int, track: Int?) : DsdSource {
    override val descriptor = DsdSourceDescriptor(2822400, positions, input.bits,
        "SACD_DSD_OR_DST", "${owner.resourceReceipt().token}:area$program:track${track ?: 0}", callerLayout)
    private var epoch = 0L; private var nextBit = 0L
    override fun activate(epoch: Long, firstBit: Long) {
        if (firstBit != 0L || this.epoch != 0L || epoch <= 0) throw DsdSourceFailure("invalid_sacd_activation")
        input.activate(epoch); this.epoch = epoch
    }
    override fun seek(epoch: Long, firstBit: Long) {
        if (firstBit != 0L || epoch <= this.epoch) throw DsdSourceFailure("invalid_sacd_seek")
        input.restart(epoch); this.epoch = epoch; nextBit = 0
    }
    override fun next(): DsdSourceBlock? {
        val bytes = input.next() ?: run { if (nextBit != descriptor.validBitsPerChannel) throw DsdSourceFailure("sacd_truncated"); return null }
        if (bytes.size != 4704 * descriptor.channels) throw DsdSourceFailure("sacd_invalid_frame")
        val first = nextBit; val valid = (bytes.size / descriptor.channels).toLong() * 8
        nextBit = Math.addExact(nextBit, valid)
        if (nextBit > descriptor.validBitsPerChannel) throw DsdSourceFailure("sacd_overrun")
        return DsdSourceBlock(epoch, first, valid, 0, bytes)
    }
    override fun cancel() = input.cancel()
    override fun close() = input.close()
    companion object {
        fun prepare(owner: OwnedLocalInputLease, cancelled: () -> Boolean, program: Int, callerOrder: List<P>?, track: Int?): SacdSource {
            val positions = if (program == 2) listOf(P.FRONT_LEFT, P.FRONT_RIGHT)
                else callerOrder ?: throw DsdSourceFailure("sacd_multichannel_order_required")
            val native = SacdNativeInput.open(DsfNativeIo(owner, cancelled), program, positions.size, track)
            return try { SacdSource(native, owner, positions, program != 2, program, track) }
            catch (failure: Throwable) { try { native.close() } catch (close: Throwable) { failure.addSuppressed(close) }; throw failure }
        }
    }
}

@OptIn(UnstableApi::class)
internal class SacdNativeInput private constructor(private var handle: Long, val bits: Long) : Closeable {
    private val lifetime = ReentrantReadWriteLock(); private val serial = Any()
    private val cancelled = java.util.concurrent.atomic.AtomicBoolean(false)
    private fun live(): Long = handle.takeIf { it != 0L } ?: throw DsdSourceFailure("closed")
    fun activate(epoch: Long) = synchronized(serial) { lifetime.read {
        if (cancelled.get()) throw DsdSourceFailure("cancelled")
        if (epoch == 1L) nativeActivate(live(), epoch) else nativeRestart(live(), epoch)
    } }
    fun restart(epoch: Long) = synchronized(serial) { lifetime.read { if (cancelled.get()) throw DsdSourceFailure("cancelled"); nativeRestart(live(), epoch) } }
    fun next(): ByteArray? = synchronized(serial) { lifetime.read {
        if (cancelled.get()) throw DsdSourceFailure("cancelled")
        val bytes = nativeNext(live())
        if (cancelled.get()) throw DsdSourceFailure("cancelled")
        bytes
    } }
    fun cancel() {
        cancelled.set(true); val lock = lifetime.readLock(); if (!lock.tryLock()) return
        try { if (handle != 0L) nativeCancel(handle) } finally { lock.unlock() }
    }
    override fun close() = synchronized(serial) { lifetime.write { val old = handle; handle = 0; if (old != 0L) nativeClose(old) } }
    companion object {
        init { System.loadLibrary("usbdac_dsf_private") }
        @JvmStatic private external fun nativeOpen(io: DsfNativeIo, length: Long, program: Int, track: Int): Long
        @JvmStatic private external fun nativeBits(handle: Long): Long
        @JvmStatic private external fun nativeChannels(handle: Long): Int
        @JvmStatic private external fun nativeActivate(handle: Long, epoch: Long)
        @JvmStatic private external fun nativeNext(handle: Long): ByteArray?
        @JvmStatic private external fun nativeRestart(handle: Long, epoch: Long)
        @JvmStatic private external fun nativeCancel(handle: Long)
        @JvmStatic private external fun nativeClose(handle: Long)
        fun open(io: DsfNativeIo, program: Int, expectedChannels: Int, track: Int?): SacdNativeInput {
            val handle = nativeOpen(io, io.owner.grantedLength(), program, track ?: 0)
            if (handle == 0L) throw DsdSourceFailure("sacd_open_failed")
            return try {
                if (nativeChannels(handle) != expectedChannels) throw DsdSourceFailure("sacd_channel_mismatch")
                SacdNativeInput(handle, nativeBits(handle).also { require(it > 0) })
            }
            catch (failure: Throwable) { nativeClose(handle); throw failure }
        }
    }
}
