package dev.usbdac.formats.archive

import androidx.annotation.OptIn
import androidx.media3.common.util.UnstableApi
import dev.usbdac.sourceio.OwnedLocalInputLease
import dev.usbdac.sourceio.SourceChangedException

/** JNI callback boundary; never exposes a path or a pending Java exception. */
@OptIn(UnstableApi::class)
internal class WavPackNativeIo(val owner: OwnedLocalInputLease, private val attempt: String,
    private val cancelled: () -> Boolean, private val correctionRole: Boolean) {
    private var pair: VerifiedWavPackPair? = null
    fun authorize(receipt: VerifiedWavPackPair) { pair = receipt }

    @Suppress("unused") // Called by the native bridge.
    fun readNative(offset: Long, buffer: ByteArray, count: Int): Int {
        return try {
            if (cancelled() || owner.isCancelled()) return -2
            if (count !in 1..65536 || count > buffer.size) return -4
            owner.validateIdentity()
            val n = owner.readAt(offset, buffer, 0, count)
            if (cancelled() || owner.isCancelled()) return -2
            owner.validateIdentity()
            if (n <= 0 || n > count) -1 else n
        } catch (_: SourceChangedException) { -3 } catch (_: Exception) { -1 }
    }

    @Suppress("unused")
    fun validateNative(): Int = try {
        if (cancelled() || owner.isCancelled()) 2 else { owner.validateIdentity(); 0 }
    } catch (_: SourceChangedException) { 3 } catch (_: Exception) { 1 }

    @Suppress("unused")
    fun verifyNative(expected: ByteArray): Int = try {
        if (cancelled() || owner.isCancelled()) 2
        else if (pair?.matches(owner, attempt, expected, correctionRole) == true) 0 else 6
    } catch (_: SourceChangedException) { 3 } catch (_: Exception) { 1 }
}
