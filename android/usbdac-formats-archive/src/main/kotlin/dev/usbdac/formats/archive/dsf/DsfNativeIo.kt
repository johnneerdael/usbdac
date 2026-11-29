package dev.usbdac.formats.archive.dsf

import androidx.annotation.OptIn
import androidx.media3.common.util.UnstableApi
import dev.usbdac.sourceio.OwnedLocalInputLease
import dev.usbdac.sourceio.SourceChangedException

/** Borrowed positional callbacks. The surrounding player remains the owner. */
@OptIn(UnstableApi::class)
internal class DsfNativeIo(val owner: OwnedLocalInputLease, private val cancelled: () -> Boolean) {
    @Suppress("unused")
    fun readNative(offset: Long, buffer: ByteArray, count: Int): Int = try {
        if (cancelled() || owner.isCancelled()) -4
        else if (offset < 0 || count !in 1..65536 || count > buffer.size) -1
        else {
            owner.validateIdentity()
            val n = owner.readAt(offset, buffer, 0, count)
            if (cancelled() || owner.isCancelled()) -4
            else { owner.validateIdentity(); if (n in 1..count) n else -2 }
        }
    } catch (_: SourceChangedException) { -3 } catch (_: Exception) {
        if (cancelled() || owner.isCancelled()) -4 else -2
    }

    @Suppress("unused")
    fun validateNative(): Int = try {
        if (cancelled() || owner.isCancelled()) 4 else { owner.validateIdentity(); 0 }
    } catch (_: SourceChangedException) { 3 } catch (_: Exception) {
        if (cancelled() || owner.isCancelled()) 4 else 2
    }
}
