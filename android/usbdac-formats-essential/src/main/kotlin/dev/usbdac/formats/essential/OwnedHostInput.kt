package dev.usbdac.formats.essential

import dev.usbdac.sourceio.OwnedLocalInputLease
import java.io.IOException

/** Sequential cursor over one already authorized positional owner. */
@androidx.annotation.OptIn(androidx.media3.common.util.UnstableApi::class)
internal class OwnedHostInput(private val owner: OwnedLocalInputLease, private val cancelled: () -> Boolean) : NativeHostInput {
    private val receipt = owner.resourceReceipt(); private var cursor = 0L
    private fun active() { if (cancelled() || owner.isCancelled()) throw IOException("Host input cancelled"); owner.validateIdentity(); if (owner.resourceReceipt() != receipt) throw SourceChangedException("Host owner changed") }
    override fun read(destination: ByteArray, offset: Int, count: Int): Int {
        active(); if (offset < 0 || count < 0 || offset > destination.size - count) throw IOException("Host read bounds")
        if (count == 0) return 0
        val n = owner.readAt(cursor, destination, offset, count); active()
        if (n > count || n == 0 || n < -1) throw IOException("Host read result")
        if (n > 0) cursor = Math.addExact(cursor, n.toLong())
        return n
    }
    override fun position() = cursor
    override fun size() = owner.grantedLength()
    override fun access() = NativeHostAccess.STABLE_POSITIONAL
    override fun seek(position: Long) { active(); if (position < 0 || position > size()) throw IOException("Host seek range"); cursor = position }
    override fun isCancelled() = cancelled() || owner.isCancelled()
}
