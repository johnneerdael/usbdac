package dev.usbdac.sourceio

import androidx.media3.common.util.UnstableApi
import java.io.Closeable

/** Borrowed positional access to the source's existing, sole opened resource. */
@UnstableApi
interface OwnedLocalInputLease : Closeable {
    fun readAt(relative: Long, buffer: ByteArray, offset: Int, count: Int): Int
    fun grantedLength(): Long
    fun validateIdentity()
    fun resourceReceipt(): LocalResourceReceipt
    fun cancel()
    fun isCancelled(): Boolean
}
