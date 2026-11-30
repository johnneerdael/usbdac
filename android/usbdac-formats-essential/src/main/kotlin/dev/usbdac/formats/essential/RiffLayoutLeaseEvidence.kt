package dev.usbdac.formats.essential

import android.os.SystemClock
import java.io.IOException
import java.security.MessageDigest
import java.util.concurrent.atomic.AtomicReference

/** Raw metadata+payload-prefix proof stays with the original source owner. */
@androidx.annotation.OptIn(androidx.media3.common.util.UnstableApi::class)
internal class RiffLayoutLeaseEvidence(private val owner: () -> dev.usbdac.sourceio.OwnedLocalInputLease?, private val cancelled: () -> Boolean,
    private val prefixBytes: Int, digest: ByteArray, private val clock: () -> Long = { SystemClock.elapsedRealtime() }) {
    constructor(host: HostInputSession, prefixBytes: Int, digest: ByteArray) : this({ host.stableLocalOwner() }, { host.isCancelled() }, prefixBytes, digest)
    private val originalDigest = digest.copyOf()
    private val originalOwner = owner()
    private val originalReceipt = originalOwner?.resourceReceipt()
    init { require(prefixBytes in 0..262144 && originalDigest.size == 32) }
    private enum class State { UNARMED, ARMED, VERIFYING_UNARMED, VERIFYING_ARMED, INVALID_UNARMED, INVALID_ARMED }
    private val state = AtomicReference(State.UNARMED)
    private val firstFailure = AtomicReference<IOException?>(null)
    fun isValid(): Boolean = when (state.get()) { State.UNARMED, State.ARMED -> true; else -> false }
    fun canRead(): Boolean = when (state.get()) { State.VERIFYING_ARMED, State.INVALID_ARMED -> false; else -> true }
    fun maybeThrowError() { if (state.get() == State.INVALID_ARMED) throw firstFailure.get() ?: IOException("PCM layout source proof invalidated") }
    fun authorize(): Boolean {
        while (true) when (state.get()) {
            State.UNARMED -> if (state.compareAndSet(State.UNARMED, State.ARMED)) return true
            State.ARMED -> return true
            State.VERIFYING_UNARMED, State.VERIFYING_ARMED, State.INVALID_UNARMED, State.INVALID_ARMED -> return false
        }
    }
    fun beforeReposition(position: Long? = null, relative: Long? = null, length: Long? = null) {
        var prior = State.UNARMED
        while (true) {
            val value = state.get()
            if (value == State.INVALID_UNARMED) return
            if (value == State.INVALID_ARMED) throw firstFailure.get() ?: IOException("PCM layout evidence is no longer valid")
            if (value == State.VERIFYING_UNARMED || value == State.VERIFYING_ARMED) throw IOException("PCM layout evidence is no longer valid")
            val verifying = if (value == State.ARMED) State.VERIFYING_ARMED else State.VERIFYING_UNARMED
            if (state.compareAndSet(value, verifying)) { prior = value; break }
        }
        try {
            val current = owner()
            val owner = current?.takeIf { it === originalOwner } ?: throw IOException("PCM layout rebind requires same owner")
            val deadline = clock() + 2000
            if (owner.resourceReceipt() != originalReceipt) throw IOException("PCM layout owner changed")
            owner.validateIdentity()
            val digest = MessageDigest.getInstance("SHA-256"); val buffer = ByteArray(8192); var at = 0
            while (at < prefixBytes) {
                if (cancelled() || clock() > deadline) throw IOException("PCM layout revalidation cancelled")
                val requested = minOf(buffer.size, prefixBytes - at)
                val n = owner.readAt(at.toLong(), buffer, 0, requested)
                if (n <= 0 || n > requested) throw IOException("PCM layout revalidation truncated")
                digest.update(buffer, 0, n); at += n
            }
            owner.validateIdentity()
            if (owner.resourceReceipt() != originalReceipt) throw IOException("PCM layout owner changed")
            if (!MessageDigest.isEqual(originalDigest, digest.digest())) throw IOException("PCM layout source changed")
            state.set(prior)
        } catch (error: Exception) {
            val failure = recordFailure(if (error is IOException) error else IOException("PCM layout revalidation failed", error), position, relative, length)
            state.set(if (prior == State.ARMED) State.INVALID_ARMED else State.INVALID_UNARMED)
            if (prior == State.ARMED) throw failure
        }
    }
    private fun recordFailure(error: IOException, position: Long?, relative: Long?, length: Long?): IOException {
        val detailed = if (position != null && relative != null && length != null) stockRepositionFailure(position, relative, length, error) else error
        firstFailure.compareAndSet(null, detailed)
        return checkNotNull(firstFailure.get())
    }
}
