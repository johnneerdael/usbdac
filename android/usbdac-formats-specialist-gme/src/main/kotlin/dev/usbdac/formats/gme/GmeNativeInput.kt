package dev.usbdac.formats.gme

import java.io.Closeable
import java.util.concurrent.locks.ReentrantReadWriteLock
import kotlin.concurrent.read
import kotlin.concurrent.write

internal class GmeNativeInput private constructor(private var handle: Long) : Closeable {
    private val lifetime = ReentrantReadWriteLock()
    private fun current(): Long = handle.takeIf { it != 0L } ?: throw GmeException("closed")
    fun info(): LongArray = lifetime.read { nativeInfo(current()) }
    fun hashes(): ByteArray = lifetime.read { nativeHashes(current()) }
    fun metadata(): Array<String> = lifetime.read { nativeMetadata(current()) }
    fun programTable(): LongArray = lifetime.read { nativeProgramTable(current()) }
    fun programIdentity(): ByteArray = lifetime.read { nativeProgramIdentity(current()) }
    fun programAuth(): Array<String> = lifetime.read { nativeProgramAuth(current()) }
    fun program(logical: Int): LongArray = lifetime.read { nativeProgram(current(), logical) }
    fun programLabel(logical: Int): String = lifetime.read { nativeProgramLabel(current(), logical) }
    fun select(program: Int, epoch: Long) = lifetime.read { nativeSelect(current(), program, epoch) }
    fun configureTermination(automatic: Boolean, ceiling: Long) = lifetime.read { nativeConfigureTermination(current(), automatic, ceiling) }
    fun termination(): LongArray = lifetime.read { nativeTermination(current()) }
    fun render(frames: Int): ShortArray? = lifetime.read { nativeRender(current(), frames) }
    fun consume(frames: Int) = lifetime.read { nativeConsume(current(), frames) }
    fun seek(frame: Long, epoch: Long) = lifetime.read { nativeSeek(current(), frame, epoch) }
    fun cancel() { val lock = lifetime.readLock(); if (!lock.tryLock()) return; try { if (handle != 0L) nativeCancel(handle) } finally { lock.unlock() } }
    override fun close() = lifetime.write { val old = handle; if (old != 0L) { nativeClose(old); handle = 0 } }
    companion object {
        init { System.loadLibrary("usbdac_gme") }
        @JvmStatic private external fun nativePrepare(io: GmeNativeIo, length: Long, interval: Long): Long
        @JvmStatic private external fun nativeInfo(handle: Long): LongArray
        @JvmStatic private external fun nativeHashes(handle: Long): ByteArray
        @JvmStatic private external fun nativeMetadata(handle: Long): Array<String>
        @JvmStatic private external fun nativeProgramTable(handle: Long): LongArray
        @JvmStatic private external fun nativeProgramIdentity(handle: Long): ByteArray
        @JvmStatic private external fun nativeProgramAuth(handle: Long): Array<String>
        @JvmStatic private external fun nativeProgram(handle: Long, logical: Int): LongArray
        @JvmStatic private external fun nativeProgramLabel(handle: Long, logical: Int): String
        @JvmStatic private external fun nativeSelect(handle: Long, program: Int, epoch: Long)
        @JvmStatic private external fun nativeConfigureTermination(handle: Long, automatic: Boolean, ceiling: Long)
        @JvmStatic private external fun nativeTermination(handle: Long): LongArray
        @JvmStatic private external fun nativeRender(handle: Long, frames: Int): ShortArray?
        @JvmStatic private external fun nativeConsume(handle: Long, frames: Int)
        @JvmStatic private external fun nativeSeek(handle: Long, frame: Long, epoch: Long)
        @JvmStatic private external fun nativeCancel(handle: Long)
        @JvmStatic private external fun nativeClose(handle: Long)
        fun prepare(io: GmeNativeIo, interval: Long): GmeNativeInput {
            val handle = nativePrepare(io, io.owner.grantedLength(), interval)
            if (handle == 0L) throw GmeException("prepare_failed")
            return GmeNativeInput(handle)
        }
    }
}
