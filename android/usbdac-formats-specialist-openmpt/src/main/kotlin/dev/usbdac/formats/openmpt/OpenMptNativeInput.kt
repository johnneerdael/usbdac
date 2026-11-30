package dev.usbdac.formats.openmpt

import androidx.annotation.OptIn
import androidx.media3.common.util.UnstableApi
import dev.usbdac.formats.essential.NativeBackendFailure
import java.io.Closeable
import java.nio.ByteBuffer
import java.nio.ByteOrder
import java.util.concurrent.locks.ReentrantReadWriteLock
import kotlin.concurrent.read
import kotlin.concurrent.write

@OptIn(UnstableApi::class)
internal class OpenMptException(reason: String) : NativeBackendFailure(reason, false)

internal data class OpenMptInfo(val kind: Int, val tracks: Int, val samples: Int, val title: String)
internal data class OpenMptReplay(val actualFrame: Long, val atEnd: Boolean)

/** No native library loads until this class is reached for a selected tracker candidate. */
internal class OpenMptNativeInput private constructor(private var handle: Long) : Closeable {
    private val lifetime = ReentrantReadWriteLock(); private val serial = Any()
    private fun active() = handle.takeIf { it != 0L } ?: throw OpenMptException("closed")
    fun info(): OpenMptInfo = synchronized(serial) { lifetime.read {
        val wire = nativeInfo(active()); val b = ByteBuffer.wrap(wire).order(ByteOrder.LITTLE_ENDIAN)
        if (b.remaining() < 20 || b.int != 0x31494d4f) throw OpenMptException("invalid_descriptor")
        val kind=b.int; val tracks=b.int; val samples=b.int; val length=b.int
        if (kind !in 1..3 || tracks !in 1..4 || samples !in 0..32 || length !in 0..64 || length != b.remaining()) throw OpenMptException("invalid_descriptor")
        val text=ByteArray(length); b.get(text); OpenMptInfo(kind,tracks,samples,String(text,Charsets.US_ASCII))
    } }
    fun activate(): String = synchronized(serial) { lifetime.read {
        nativeActivate(active()); val version = nativeVersion(active())
        if (!version.startsWith("0.8.10") || version.length > 127) throw OpenMptException("engine_version_mismatch")
        version
    } }
    fun retireModule() = synchronized(serial) { lifetime.read { nativeRetire(active()) } }
    fun setRepeat(count: Int) = synchronized(serial) { lifetime.read { nativeRepeat(active(), count) } }
    fun render(): ByteArray? = synchronized(serial) { lifetime.read { nativeRender(active()) } }
    fun replay(frame: Long, epoch: Long): OpenMptReplay = synchronized(serial) { lifetime.read {
        val result=nativeReplay(active(),frame,epoch+1)
        if (result.size!=2 || result[0]<0 || result[0]>frame || result[1] !in 0L..1L) throw OpenMptException("invalid_seek_ack")
        OpenMptReplay(result[0],result[1]==1L)
    } }
    fun cancel() { val read=lifetime.readLock(); if(!read.tryLock())return; try { if(handle!=0L)nativeCancel(handle) } finally { read.unlock() } }
    override fun close() = synchronized(serial) { lifetime.write { val old=handle; handle=0; if(old!=0L)nativeClose(old) } }
    companion object {
        init { System.loadLibrary("usbdac_openmpt") }
        @JvmStatic private external fun nativePrepare(io: OpenMptNativeIo, length: Long): Long
        @JvmStatic private external fun nativeInfo(handle: Long): ByteArray
        @JvmStatic private external fun nativeActivate(handle: Long)
        @JvmStatic private external fun nativeVersion(handle: Long): String
        @JvmStatic private external fun nativeRetire(handle: Long)
        @JvmStatic private external fun nativeRepeat(handle: Long, count: Int)
        @JvmStatic private external fun nativeRender(handle: Long): ByteArray?
        @JvmStatic private external fun nativeReplay(handle: Long, frame: Long, generation: Long): LongArray
        @JvmStatic private external fun nativeCancel(handle: Long)
        @JvmStatic private external fun nativeClose(handle: Long)
        fun prepare(io: OpenMptNativeIo): OpenMptNativeInput {
            val handle=nativePrepare(io,io.owner.grantedLength()); if(handle==0L)throw OpenMptException("prepare_failed")
            return OpenMptNativeInput(handle)
        }
    }
}
