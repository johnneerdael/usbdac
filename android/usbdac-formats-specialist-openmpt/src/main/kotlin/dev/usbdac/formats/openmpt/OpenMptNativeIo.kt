package dev.usbdac.formats.openmpt

import androidx.annotation.OptIn
import androidx.media3.common.util.UnstableApi
import dev.usbdac.sourceio.OwnedLocalInputLease
import dev.usbdac.sourceio.SourceChangedException

/** Same opened source for preparation, activation and every replay. */
@OptIn(UnstableApi::class)
internal class OpenMptNativeIo(val owner: OwnedLocalInputLease, private val cancelled: () -> Boolean) {
    private val receipt = owner.resourceReceipt()
    @Suppress("unused") fun readNative(offset: Long, buffer: ByteArray, count: Int): Int {
        return try {
            if (cancelled() || owner.isCancelled()) return -3
            if (count !in 1..65536 || count > buffer.size) return -5
            owner.validateIdentity(); if (owner.resourceReceipt() != receipt) return -4
            val n = owner.readAt(offset, buffer, 0, count)
            if (cancelled() || owner.isCancelled()) return -3
            owner.validateIdentity(); if (owner.resourceReceipt() != receipt) return -4
            if (n <= 0 || n > count) -2 else n
        } catch (_: SourceChangedException) { -4 } catch (_: Exception) { -2 }
    }
    @Suppress("unused") fun validateNative(): Int = try {
        if (cancelled() || owner.isCancelled()) 3 else {
            owner.validateIdentity(); if (owner.resourceReceipt() == receipt) 0 else 4
        }
    } catch (_: SourceChangedException) { 4 } catch (_: Exception) { 2 }
}
