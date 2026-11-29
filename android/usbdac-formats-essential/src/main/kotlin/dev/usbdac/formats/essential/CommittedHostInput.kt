package dev.usbdac.formats.essential

import java.io.IOException
import java.util.concurrent.atomic.AtomicBoolean

/** Same Media3-owned host/replay lease; no reads before the selected child commits. */
@androidx.annotation.OptIn(androidx.media3.common.util.UnstableApi::class)
internal class CommittedHostInput(private val reader: NativeHostIo, private val stablePositional: Boolean, private val cancelled: () -> Boolean = { false }) : NativeHostInput {
    private val committed = AtomicBoolean(false)
    fun commit() { check(committed.compareAndSet(false, true)) }
    private fun active() {
        if (!committed.get()) throw IOException("Native host input is not committed")
        if (cancelled() || reader.isCancelled()) throw IOException("Native host input cancelled")
    }
    override fun read(destination: ByteArray, offset: Int, count: Int): Int {
        active()
        if (offset < 0 || count < 0 || offset > destination.size - count) throw IOException("Invalid native host read")
        if (count == 0) return 0
        val n = reader.read(destination, offset, count)
        active()
        if (n == 0 || n < -1 || n > count) throw IOException("Invalid native host read result")
        return n
    }
    override fun position(): Long = reader.position()
    override fun size(): Long = reader.size()
    override fun access(): NativeHostAccess = when {
        stablePositional -> NativeHostAccess.STABLE_POSITIONAL
        reader.isSeekable() -> NativeHostAccess.REOPENABLE_UNVERIFIED
        else -> NativeHostAccess.SEQUENTIAL_ONLY
    }
    override fun seek(position: Long) { active(); if (!reader.isSeekable()) throw IOException("Native host source is not seekable"); reader.seek(position); active() }
    override fun isCancelled(): Boolean = cancelled() || reader.isCancelled()
}
