package dev.usbdac.formats.essential

import androidx.media3.common.C
import java.io.IOException

/** Precommit sniff and child reads share the same underlying connection and contiguous prefix. */
internal class ReplayHostIo(private val upstream: NativeHostIo, limit: Int = 1024 * 1024) : NativeHostIo {
    private val window = ReplayWindow(limit)
    private var cursor = 0L
    private var committed = false
    private var terminal: IOException? = null
    private fun checkHealthy() { terminal?.let { throw it } }
    fun rewindForCandidate() {
        check(!committed) { "Selection already committed" }
        window.rewind(); cursor = 0
    }
    fun commit() { check(!committed); committed = true; window.commit() }
    override fun size(): Long = upstream.size()
    override fun position(): Long = cursor
    override fun isSeekable(): Boolean = upstream.isSeekable()
    override fun isCancelled(): Boolean = upstream.isCancelled()
    override fun read(bytes: ByteArray, offset: Int, count: Int): Int {
        checkHealthy()
        if (isCancelled()) throw IOException("Input cancelled")
        if (window.hasReplay()) {
            val n = window.read(bytes, offset, count)
            cursor += n
            return n
        }
        if (count > 0 && size() >= 0 && cursor >= size()) return C.RESULT_END_OF_INPUT
        val allowed = if (committed) count else minOf(count, window.remainingCapacity())
        if (!committed && count > 0 && allowed == 0) throw IOException("PROBE_LIMIT: replay prefix is full")
        val result = upstream.read(bytes, offset, allowed)
        if (result == C.RESULT_END_OF_INPUT || result == 0) return result
        if (result < 0 || result > allowed) throw IOException("Invalid host read result")
        if (!committed) window.append(bytes, offset, result)
        cursor = Math.addExact(cursor, result.toLong())
        return result
    }
    /** A committed stock loader may reopen with its validated original request semantics. */
    fun seekForStock(relative: Long, reopen: () -> Unit) {
        checkHealthy()
        if (!committed) { seek(relative); return }
        if (!upstream.isSeekable()) throw IOException("Input is not seekable")
        try { reopen() } catch (error: IOException) { terminal = error; throw error }
        window.discardCommitted()
        cursor = relative
    }
    override fun seek(relative: Long) {
        checkHealthy()
        if (relative < 0 || (size() >= 0 && relative > size())) throw IOException("Seek outside granted range")
        if (!committed) {
            if (relative > window.size().toLong()) throw IOException("PROBE_LIMIT: precommit seek outside retained prefix")
            window.seek(relative.toInt()); cursor = relative
        } else {
            if (!upstream.isSeekable()) throw IOException("Input is not seekable")
            try { upstream.seek(relative) } catch (error: IOException) { terminal = error; throw error }
            window.discardCommitted()
            cursor = relative
        }
    }
}
