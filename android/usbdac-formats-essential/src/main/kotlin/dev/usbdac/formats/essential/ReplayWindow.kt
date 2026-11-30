package dev.usbdac.formats.essential

import java.io.IOException

/** One contiguous, bounded precommit prefix; no host reopen occurs during replay. */
internal class ReplayWindow(private val limit: Int = 1024 * 1024) {
    init { require(limit > 0) }
    private var buffer = ByteArray(minOf(limit, 4096))
    private var size = 0
    private var position = 0
    private var committed = false
    fun append(bytes: ByteArray, offset: Int, count: Int) {
        check(!committed)
        if (offset < 0 || count < 0 || offset > bytes.size - count) throw IndexOutOfBoundsException()
        if (count > limit - size) throw IOException("PROBE_LIMIT: replay prefix exceeds $limit bytes")
        val wanted = size + count
        if (wanted > buffer.size) buffer = buffer.copyOf(minOf(limit, maxOf(wanted, (buffer.size.toLong() * 2).coerceAtMost(limit.toLong()).toInt())))
        bytes.copyInto(buffer, size, offset, offset + count)
        size = wanted
        position = size
    }
    fun rewind() = seek(0)
    fun seek(target: Int) { check(!committed) { "Source selection is committed" }; require(target in 0..size); position = target }
    fun size(): Int = size
    fun remainingCapacity(): Int = limit - size
    fun read(bytes: ByteArray, offset: Int, count: Int): Int {
        if (offset < 0 || count < 0 || offset > bytes.size - count) throw IndexOutOfBoundsException()
        val n = minOf(count, size - position)
        if (n > 0) { buffer.copyInto(bytes, offset, position, position + n); position += n }
        if (committed && position == size) { buffer = ByteArray(0); size = 0; position = 0 }
        return n
    }
    fun discardCommitted() { check(committed); buffer = ByteArray(0); size = 0; position = 0 }
    fun hasReplay(): Boolean = position < size
    /** Keep unread sniffed bytes until the selected child has consumed them. */
    fun commit() { committed = true; if (position == size) { buffer = ByteArray(0); size = 0; position = 0 } }
}
