package dev.usbdac.formats.archive.dsf

import androidx.annotation.OptIn
import androidx.media3.common.util.UnstableApi
import java.io.Closeable
import java.io.IOException
import java.nio.ByteBuffer
import java.nio.ByteOrder
import java.util.concurrent.locks.ReentrantReadWriteLock
import kotlin.concurrent.read
import kotlin.concurrent.write

internal class DsfException(message: String) : IOException(message)

/** One worker serializes calls; close waits for in-flight JNI callbacks. */
@OptIn(UnstableApi::class)
internal class DsfNativeInput private constructor(private var handle: Long) : Closeable {
    private val lifetime = ReentrantReadWriteLock()
    private val serial = Any()
    private val cancelled = java.util.concurrent.atomic.AtomicBoolean(false)
    private var activated = false
    private fun handle(): Long = handle.takeIf { it != 0L } ?: throw DsfException("closed")

    fun descriptor(): DsfDescriptor = synchronized(serial) { lifetime.read {
        val b = ByteBuffer.wrap(nativeDescriptor(handle())).order(ByteOrder.LITTLE_ENDIAN)
        if (b.remaining() != 72 || b.int != 0x31445344) throw DsfException("invalid_descriptor")
        val rate = b.int; val channels = b.int; val type = b.int; val order = b.int
        val bits = b.long; val metadataBytes = b.long; val headerHash = ByteArray(32).also { b.get(it) }
        if (rate !in listOf(2822400, 3072000, 5644800, 6144000, 11289600, 12288000, 22579200, 24576000) || channels !in 1..6 || bits <= 0 || order !in listOf(1, 8))
            throw DsfException("invalid_descriptor")
        val speakers = when (type) {
            1 -> listOf(DsfSpeaker.MONO)
            2 -> listOf(DsfSpeaker.FRONT_LEFT, DsfSpeaker.FRONT_RIGHT)
            3 -> listOf(DsfSpeaker.FRONT_LEFT, DsfSpeaker.FRONT_RIGHT, DsfSpeaker.FRONT_CENTER)
            4 -> listOf(DsfSpeaker.FRONT_LEFT, DsfSpeaker.FRONT_RIGHT, DsfSpeaker.BACK_LEFT, DsfSpeaker.BACK_RIGHT)
            5 -> listOf(DsfSpeaker.FRONT_LEFT, DsfSpeaker.FRONT_RIGHT, DsfSpeaker.FRONT_CENTER, DsfSpeaker.LFE)
            6 -> listOf(DsfSpeaker.FRONT_LEFT, DsfSpeaker.FRONT_RIGHT, DsfSpeaker.FRONT_CENTER, DsfSpeaker.BACK_LEFT, DsfSpeaker.BACK_RIGHT)
            7 -> listOf(DsfSpeaker.FRONT_LEFT, DsfSpeaker.FRONT_RIGHT, DsfSpeaker.FRONT_CENTER, DsfSpeaker.LFE, DsfSpeaker.BACK_LEFT, DsfSpeaker.BACK_RIGHT)
            else -> throw DsfException("unsupported_layout")
        }
        if (speakers.size != channels || b.int != 0) throw DsfException("invalid_descriptor")
        DsfDescriptor(rate, channels, type, order, bits, speakers, headerHash, metadataBytes)
    } }

    fun next(): DsfBlock? = synchronized(serial) { lifetime.read {
        if (cancelled.get()) throw DsfException("cancelled")
        if (!activated) throw DsfException("worker_not_activated")
        val wire = nativeNext(handle())
        if (cancelled.get()) throw DsfException("cancelled")
        if (wire == null) return@read null
        val b = ByteBuffer.wrap(wire).order(ByteOrder.LITTLE_ENDIAN)
        if (b.remaining() < 36 || b.int != 0x31425344) throw DsfException("invalid_block")
        val first = b.long; val valid = b.long; val epoch = b.long; val firstBit = b.int; val bytes = b.int
        if (first < 0 || valid <= 0 || epoch <= 0 || firstBit !in 0..7 || bytes !in 1..65536 || b.remaining() != bytes)
            throw DsfException("invalid_block")
        DsfBlock(first, valid, epoch, firstBit, ByteBuffer.wrap(ByteArray(bytes).also { b.get(it) }).asReadOnlyBuffer())
    } }
    fun activate(bit: Long, epoch: Long) = synchronized(serial) { lifetime.read {
        if (cancelled.get()) throw DsfException("cancelled")
        if (activated) throw DsfException("already_activated")
        nativeActivate(handle(), bit, epoch)
        if (cancelled.get()) throw DsfException("cancelled")
        activated = true
    } }
    fun seek(bit: Long, epoch: Long) = synchronized(serial) { lifetime.read {
        if (!activated) throw DsfException("worker_not_activated")
        if (cancelled.get()) throw DsfException("cancelled")
        nativeSeek(handle(), bit, epoch)
    } }
    fun cancel() {
        cancelled.set(true)
        val read = lifetime.readLock()
        if (!read.tryLock()) return
        try { if (handle != 0L) nativeCancel(handle) } finally { read.unlock() }
    }
    override fun close() = synchronized(serial) { lifetime.write { val old = handle; handle = 0; if (old != 0L) nativeClose(old) } }

    companion object {
        init { System.loadLibrary("usbdac_dsf_private") }
        @JvmStatic private external fun nativeOpen(io: DsfNativeIo, length: Long): Long
        @JvmStatic private external fun nativeDescriptor(handle: Long): ByteArray
        @JvmStatic private external fun nativeNext(handle: Long): ByteArray?
        @JvmStatic private external fun nativeActivate(handle: Long, bit: Long, epoch: Long)
        @JvmStatic private external fun nativeSeek(handle: Long, bit: Long, epoch: Long)
        @JvmStatic private external fun nativeCancel(handle: Long)
        @JvmStatic private external fun nativeClose(handle: Long)
        fun open(io: DsfNativeIo): DsfNativeInput = DsfNativeInput(nativeOpen(io, io.owner.grantedLength()).also {
            if (it == 0L) throw DsfException("open_failed")
        })
    }
}

internal enum class DsfSpeaker { MONO, FRONT_LEFT, FRONT_RIGHT, BACK_LEFT, BACK_RIGHT, FRONT_CENTER, LFE }
internal data class DsfDescriptor(val bitRate: Int, val channels: Int, val rawType: Int, val rawOrder: Int,
    val validBitsPerLane: Long, val speakers: List<DsfSpeaker>, val headerSha256: ByteArray, val metadataBytes: Long) {
    val byteFrameRate: Int get() = bitRate / 8
}
internal data class DsfBlock(val firstSourceBit: Long, val validBitsPerLane: Long, val generation: Long,
    val firstBitInByte: Int, val msbInterleaved: ByteBuffer)
