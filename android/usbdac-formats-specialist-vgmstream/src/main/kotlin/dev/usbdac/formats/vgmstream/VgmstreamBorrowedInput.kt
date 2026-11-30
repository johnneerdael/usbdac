package dev.usbdac.formats.vgmstream

import androidx.annotation.OptIn
import androidx.media3.common.util.UnstableApi
import dev.usbdac.sourceio.LocalResourceReceipt
import dev.usbdac.sourceio.OwnedLocalInputLease
import dev.usbdac.sourceio.SourceChangedException
import java.io.IOException
import java.util.concurrent.atomic.AtomicBoolean

/** Per-decoder capability; its close/cancel never retires the routed root. */
@OptIn(UnstableApi::class)
internal class VgmstreamBorrowedInput(
    private val root: OwnedLocalInputLease,
    private val expected: LocalResourceReceipt,
    private val cancelled: () -> Boolean,
) : OwnedLocalInputLease {
    private val released = AtomicBoolean(false)
    private val revoked = AtomicBoolean(false)
    private fun active() {
        if (released.get() || revoked.get() || cancelled() || root.isCancelled()) throw IOException("borrow_cancelled")
    }
    override fun validateIdentity() {
        active(); root.validateIdentity()
        if (root.resourceReceipt() != expected || root.grantedLength() != expected.grantLength) throw SourceChangedException("vgmstream root changed")
        active()
    }
    override fun readAt(relative: Long, buffer: ByteArray, offset: Int, count: Int): Int {
        validateIdentity()
        if (relative < 0 || offset < 0 || count < 0 || offset > buffer.size || count > buffer.size - offset ||
            relative > expected.grantLength || count.toLong() > expected.grantLength - relative) throw IOException("borrow_bounds")
        val n = root.readAt(relative, buffer, offset, count)
        validateIdentity()
        if (n < -1 || n > count) throw IOException("borrow_read")
        return n
    }
    override fun grantedLength(): Long { active(); return expected.grantLength }
    override fun resourceReceipt(): LocalResourceReceipt { validateIdentity(); return expected }
    override fun cancel() { revoked.set(true) }
    override fun isCancelled(): Boolean = released.get() || revoked.get() || cancelled() || root.isCancelled()
    override fun close() { released.set(true) }
}
