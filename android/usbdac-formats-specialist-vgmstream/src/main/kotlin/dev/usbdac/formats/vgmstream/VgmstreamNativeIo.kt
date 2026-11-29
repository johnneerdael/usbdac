package dev.usbdac.formats.vgmstream

import androidx.annotation.OptIn
import androidx.media3.common.util.UnstableApi
import dev.usbdac.sourceio.OwnedLocalInputLease
import dev.usbdac.sourceio.SourceChangedException
import java.util.concurrent.atomic.AtomicBoolean
import java.util.concurrent.atomic.AtomicReference

@OptIn(UnstableApi::class)
internal class VgmstreamNativeIo(val owner: OwnedLocalInputLease) {
    val receipt = owner.resourceReceipt().also { require(it.grantOffset >= 0 && it.grantLength == owner.grantedLength() && it.token.isNotBlank() && it.token.length <= 256) }
    val failure = AtomicReference<String?>(null)
    private val cancelled = AtomicBoolean(false)
    private val released = AtomicBoolean(false)
    private val lifetime = Any()
    @Suppress("unused") fun readNative(offset: Long, buffer: ByteArray, count: Int): Int = try {
        if (cancelled.get() || owner.isCancelled() || offset < 0 || count !in 1..65536 || count > buffer.size ||
            offset > receipt.grantLength || count.toLong() > receipt.grantLength - offset) -1
        else {
            owner.validateIdentity()
            if (owner.resourceReceipt() != receipt) { failure.set("source_changed"); -1 } else {
                val n = owner.readAt(offset, buffer, 0, count)
                owner.validateIdentity()
                if (cancelled.get() || owner.isCancelled()) { failure.set("cancelled"); -1 }
                else if (owner.resourceReceipt() != receipt) { failure.set("source_changed"); -1 }
                else if (n <= 0 || n > count) { failure.set("source_io"); -1 } else n
            }
        }
    } catch (_: SourceChangedException) { failure.set("source_changed"); -1 }
      catch (_: Exception) { failure.set("source_io"); -1 }
    @Suppress("unused") fun cancelNative() { synchronized(lifetime) { if (!released.get() && cancelled.compareAndSet(false, true)) try { owner.cancel() } catch (_: Exception) { failure.set("cancel_failed") } } }
    @Suppress("unused") fun releaseNative() { synchronized(lifetime) { if (released.compareAndSet(false, true)) try { owner.close() } catch (_: Exception) { failure.set("retirement_failed") } } }
}
