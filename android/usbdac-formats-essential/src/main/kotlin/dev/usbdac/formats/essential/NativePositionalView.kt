package dev.usbdac.formats.essential

import androidx.media3.common.C
import java.io.IOException

/** Retained native AVIO view; commit only changes payload permission, never its cursor. */
internal class NativePositionalView(
    private val length: Long,
    private val readAt: (Long, ByteArray, Int, Int) -> Int,
    private val mediaExtents: List<LongRange>,
    private val headerExtents: List<LongRange>,
    private val overlay: NativeHeaderOverlay?,
    private val verifyIdentity: () -> Unit,
    private val verifyHeaders: () -> Unit,
    private val verifyHeadersForSeek: () -> Unit,
    private val cancelled: () -> Boolean,
    private val nowMillis: () -> Long,
    private val headerDeadlineMillis: Long,
    private val reserveHeaderRead: (Int) -> Int = { it },
    private val recordHeaderRead: (Int) -> Unit = {},
    private val recordHeaderSeek: () -> Unit = {},
) : NativeHostIo {
    private var cursor = 0L
    private var committed = false
    private var denied: IOException? = null
    private var headerReadBytes = 0L
    private var headerOperations = 0
    private var headerSeeks = 0

    init {
        require(length >= 0)
        var previousEnd = 0L
        for (extent in mediaExtents) {
            require(!extent.isEmpty() && extent.first >= previousEnd && extent.last < length)
            previousEnd = Math.addExact(extent.last, 1)
        }
        previousEnd = 0
        for (extent in headerExtents) {
            require(!extent.isEmpty() && extent.first >= previousEnd && extent.last < length)
            previousEnd = Math.addExact(extent.last, 1)
        }
    }

    fun commit() {
        check(!committed)
        checkActive(); checkHeaderBudget(); verifyIdentity(); verifyHeaders(); verifyIdentity(); checkActive(); checkHeaderBudget()
        committed = true
    }

    fun verifyBeforeSeek() {
        check(committed)
        checkActive(); verifyIdentity(); verifyHeadersForSeek(); verifyIdentity(); checkActive()
    }

    override fun read(bytes: ByteArray, offset: Int, count: Int): Int {
        checkActive()
        if (offset < 0 || count < 0 || offset > bytes.size - count) throw IOException("Invalid native view read")
        if (count == 0) return 0
        if (cursor == length) return C.RESULT_END_OF_INPUT
        if (committed) verifyIdentity()
        var allowed = minOf(count.toLong(), length - cursor)
        if (!committed) {
            checkHeaderBudget()
            for (extent in mediaExtents) {
                if (cursor in extent) throw latch(HeaderRequiresPayloadException())
                if (extent.first > cursor) { allowed = minOf(allowed, extent.first - cursor); break }
            }
            val authorized = headerExtents.firstOrNull { cursor in it } ?: throw latch(NativeHeaderUnqualifiedException("header_uninspected"))
            allowed = minOf(allowed, authorized.last - cursor + 1, 4L * 1024 * 1024 - headerReadBytes)
            if (allowed <= 0 || ++headerOperations > 8192) throw latch(NativeHeaderUnqualifiedException("header_read_limit"))
        }
        val start = cursor
        val request = if (committed) allowed.toInt() else reserveHeaderRead(allowed.toInt())
        val n = readAt(start, bytes, offset, request)
        checkActive()
        if (n <= 0 || n > request) throw IOException("Invalid native positional read result")
        if (committed) verifyIdentity()
        if (!committed) { headerReadBytes += n; recordHeaderRead(n) }
        overlay?.apply(start, bytes, offset, n)
        cursor = Math.addExact(cursor, n.toLong())
        return n
    }

    override fun seek(relative: Long) {
        checkActive()
        if (relative < 0 || relative > length) throw IOException("Native view seek outside source")
        if (!committed) { checkHeaderBudget(); if (++headerSeeks > 256) throw latch(NativeHeaderUnqualifiedException("header_seek_limit")); recordHeaderSeek() }
        if (committed) verifyIdentity()
        cursor = relative
    }
    override fun size(): Long = length
    override fun position(): Long = cursor
    override fun isSeekable(): Boolean = true
    override fun isCancelled(): Boolean {
        checkActive()
        if (!committed) checkHeaderBudget()
        return false
    }
    private fun checkActive() { denied?.let { throw it }; if (cancelled()) throw IOException("Input cancelled") }
    private fun checkHeaderBudget() { if (nowMillis() > headerDeadlineMillis) throw latch(NativeHeaderUnqualifiedException("header_deadline")) }
    private fun latch(error: IOException): IOException { if (denied == null) denied = error; return denied!! }
}

internal open class NativeHeaderUnqualifiedException(message: String) : IOException(message)
internal class HeaderRequiresPayloadException : NativeHeaderUnqualifiedException("header_requires_payload")
