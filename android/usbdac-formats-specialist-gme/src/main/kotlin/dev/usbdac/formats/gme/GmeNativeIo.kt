package dev.usbdac.formats.gme

import androidx.annotation.OptIn
import androidx.media3.common.util.UnstableApi
import dev.usbdac.sourceio.OwnedLocalInputLease
import dev.usbdac.sourceio.SourceChangedException
import java.util.concurrent.atomic.AtomicBoolean

@OptIn(UnstableApi::class)
internal class GmeNativeIo(val owner: OwnedLocalInputLease) {
    val receipt = owner.resourceReceipt().also {
        require(it.token.isNotBlank() && it.token.length <= 256 && it.grantOffset >= 0 &&
            it.grantLength > 0 && it.grantLength == owner.grantedLength())
    }
    private val cancelled = AtomicBoolean(false)
    fun cancel() { cancelled.set(true); owner.cancel() }
    @Suppress("unused") fun cancelledNative(): Boolean = cancelled.get() || owner.isCancelled()
    @Suppress("unused") fun validateNative(): Int = try {
        if (cancelledNative()) 3 else { owner.validateIdentity(); if (owner.resourceReceipt() == receipt) 0 else 4 }
    } catch (_: SourceChangedException) { 4 } catch (_: Exception) { 2 }
    @Suppress("unused") fun readNative(offset: Long, data: ByteArray, count: Int): Int = try {
        if (validateNative() != 0 || count !in 1..65536 || count > data.size) -1 else {
            val n = owner.readAt(offset, data, 0, count)
            if (validateNative() != 0 || n <= 0 || n > count) -1 else n
        }
    } catch (_: Exception) { -1 }
}
