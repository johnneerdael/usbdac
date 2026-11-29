package dev.usbdac.formats.essential

import dev.usbdac.sourceio.OwnedLocalInputLease
import java.io.IOException
import java.security.MessageDigest

/** A positional view of the already admitted WAVE data, rooted in the same owner. */
@androidx.annotation.OptIn(androidx.media3.common.util.UnstableApi::class)
internal class DtsWaveSliceHost(
    private val owner: OwnedLocalInputLease,
    private val start: Long,
    private val length: Long,
    private val prefixLength: Int,
    digest: ByteArray,
    private val cancelled: () -> Boolean,
) : NativeHostInput {
    private val receipt = owner.resourceReceipt()
    private val prefixDigest = digest.copyOf()
    private var cursor = 0L
    init {
        require(start >= 0 && length > 0 && start <= owner.grantedLength() && length <= owner.grantedLength() - start)
        require(prefixLength in 1..262144 && prefixLength.toLong() <= owner.grantedLength() && prefixDigest.size == 32)
        verify()
    }
    private fun active() {
        if (cancelled() || owner.isCancelled()) throw IOException("DTS WAVE source cancelled")
        owner.validateIdentity()
        if (owner.resourceReceipt() != receipt) throw SourceChangedException("DTS WAVE owner changed")
    }
    private fun verify() {
        val digest = MessageDigest.getInstance("SHA-256")
        val bytes = ByteArray(8192)
        var position = 0
        while (position < prefixLength) {
            active()
            val wanted = minOf(bytes.size, prefixLength - position)
            val count = owner.readAt(position.toLong(), bytes, 0, wanted)
            if (count <= 0 || count > wanted) throw IOException("DTS WAVE proof truncated")
            digest.update(bytes, 0, count); position += count
        }
        active()
        if (!MessageDigest.isEqual(digest.digest(), prefixDigest)) throw SourceChangedException("DTS WAVE proof changed")
    }
    override fun read(destination: ByteArray, offset: Int, count: Int): Int {
        active()
        if (offset < 0 || count < 0 || offset > destination.size - count) throw IOException("DTS WAVE read bounds")
        if (count == 0) return 0
        if (cursor == length) return -1
        val allowed = minOf(count.toLong(), length - cursor).toInt()
        val read = owner.readAt(Math.addExact(start, cursor), destination, offset, allowed)
        active()
        if (read <= 0 || read > allowed) throw IOException("DTS WAVE data truncated")
        cursor = Math.addExact(cursor, read.toLong())
        return read
    }
    override fun position(): Long = cursor
    override fun size(): Long = length
    override fun access(): NativeHostAccess = NativeHostAccess.STABLE_POSITIONAL
    override fun seek(position: Long) {
        if (position !in 0..length) throw IOException("DTS WAVE seek bounds")
        verify(); cursor = position
    }
    override fun isCancelled(): Boolean = cancelled() || owner.isCancelled()
}
