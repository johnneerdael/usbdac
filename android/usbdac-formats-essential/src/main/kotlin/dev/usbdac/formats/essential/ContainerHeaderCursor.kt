package dev.usbdac.formats.essential

import java.io.IOException
import java.security.MessageDigest

/** Budgeted metadata-only read-at cursor; offsets are relative to the granted source. */
internal class ContainerHeaderCursor(
    val length: Long,
    private val readAt: (Long, ByteArray, Int, Int) -> Int,
    private val checkActive: () -> Unit,
    private val nowMillis: () -> Long,
    private val deadlineMillis: Long,
) {
    private data class Evidence(val offset: Long, val size: Int, val digest: ByteArray)
    private val evidence = LinkedHashMap<Pair<Long, Int>, Evidence>()
    private var bytes = 0L
    private var operations = 0
    private var positions = 0
    private var lastEnd = 0L
    private var nodes = 0
    private var work = 0L

    init { require(length >= 0) }

    fun node(depth: Int) {
        checkActive()
        if (nowMillis() > deadlineMillis || depth > 16 || ++nodes > 8192) throw Limit("Header traversal limit")
        consumeWork(1)
    }

    fun consumeWork(amount: Long) {
        checkActive()
        if (nowMillis() > deadlineMillis) throw Limit("Header deadline")
        if (amount < 0 || amount > 1_000_000 - work) throw Limit("Header work limit")
        work += amount
    }

    fun read(offset: Long, size: Int): ByteArray {
        if (offset < 0 || size < 0 || offset > length || size.toLong() > length - offset) throw IOException("Header extent outside source")
        checkActive()
        if (nowMillis() > deadlineMillis || size.toLong() > 4L * 1024 * 1024 - bytes)
            throw Limit("Header read limit")
        if (offset != lastEnd && ++positions > 256) throw Limit("Header positioning limit")
        val out = ByteArray(size)
        var done = 0
        while (done < size) {
            checkActive()
            if (nowMillis() > deadlineMillis || ++operations > 8192) throw Limit("Header deadline or read operation limit")
            val n = readAt(offset + done, out, done, size - done)
            checkActive()
            if (n <= 0 || n > size - done) throw IOException("Truncated or invalid header read")
            done += n; bytes += n
        }
        lastEnd = offset + size
        val digest = MessageDigest.getInstance("SHA-256").digest(out)
        val key = offset to size
        val prior = evidence[key]
        if (prior != null && !MessageDigest.isEqual(prior.digest, digest)) throw SourceChangedException("Header changed during scan")
        if (prior == null) evidence[key] = Evidence(offset, size, digest)
        return out
    }

    /** Re-read original bytes at commit; callers must also validate the owning descriptor identity. */
    fun verifyRawEvidence(verifyDeadline: Long = if (nowMillis() > Long.MAX_VALUE - 2000) Long.MAX_VALUE else nowMillis() + 2000, admission: Boolean = false) {
        var verifyBytes = if (admission) bytes else 0L; var verifyOps = if (admission) operations else 0
        var verifyPositions = if (admission) positions else 0; var verifyEnd = if (admission) lastEnd else 0L
        for (item in evidence.values) {
            if (item.offset != verifyEnd && ++verifyPositions > 256) throw Limit("Header verification positioning limit")
            if (item.size.toLong() > 4L * 1024 * 1024 - verifyBytes) throw Limit("Header verification byte limit")
            val digest = MessageDigest.getInstance("SHA-256"); val chunk = ByteArray(minOf(item.size, 8192)); var done = 0
            while (done < item.size) {
                checkActive()
                if (nowMillis() > verifyDeadline || ++verifyOps > 8192) throw Limit("Header verification limit")
                val n = readAt(item.offset + done, chunk, 0, minOf(chunk.size, item.size - done))
                checkActive()
                if (n <= 0 || n > minOf(chunk.size, item.size - done)) throw IOException("Invalid header verification read")
                digest.update(chunk, 0, n); done += n; verifyBytes += n
                if (admission) { bytes = verifyBytes; operations = verifyOps }
            }
            if (!MessageDigest.isEqual(item.digest, digest.digest()))
                throw SourceChangedException("Admitted header bytes changed")
            verifyEnd = item.offset + item.size
            if (admission) { positions = verifyPositions; lastEnd = verifyEnd }
        }
    }

    fun reserveNativeRead(requested: Int): Int {
        checkActive()
        if (nowMillis() > deadlineMillis || ++operations > 8192) throw Limit("Combined header operation limit")
        val allowed = minOf(requested.toLong(), 4L * 1024 * 1024 - bytes).toInt()
        if (allowed <= 0) throw Limit("Combined header byte limit")
        return allowed
    }
    fun recordNativeRead(count: Int) { bytes += count }
    fun recordNativeSeek() { checkActive(); if (nowMillis() > deadlineMillis || ++positions > 256) throw Limit("Combined header positioning limit") }

    /** Only bytes actually inspected may be supplied to header-stage native parsing. */
    fun authorizedExtents(): List<LongRange> {
        val sorted = evidence.values.filter { it.size > 0 }.sortedBy { it.offset }
        val ranges = ArrayList<LongRange>()
        for (item in sorted) {
            val end = item.offset + item.size - 1
            val last = ranges.lastOrNull()
            if (last != null && item.offset <= last.last + 1) ranges[ranges.lastIndex] = last.first..maxOf(last.last, end)
            else ranges += item.offset..end
        }
        return ranges
    }

    fun evidenceDigest(): ByteArray {
        val digest = MessageDigest.getInstance("SHA-256")
        for (entry in evidence.values) {
            val header = java.nio.ByteBuffer.allocate(12).order(java.nio.ByteOrder.BIG_ENDIAN).putLong(entry.offset).putInt(entry.size).array()
            digest.update(header); digest.update(entry.digest)
        }
        return digest.digest()
    }

    class Limit(message: String) : IOException(message)
}
