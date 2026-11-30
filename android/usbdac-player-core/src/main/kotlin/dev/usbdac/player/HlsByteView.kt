package dev.usbdac.player

import java.io.Closeable
import java.util.concurrent.atomic.AtomicBoolean
import java.util.concurrent.atomic.AtomicInteger

/** A copied producer chunk is charged until its source owner and every view release it. */
internal class HlsRetainedChunk(val bytes: ByteArray, private val onFree: (Int) -> Unit) {
    private val references = AtomicInteger(1)
    fun retain() {
        while (true) {
            val old = references.get()
            check(old > 0 && old < Int.MAX_VALUE)
            if (references.compareAndSet(old, old + 1)) return
        }
    }
    fun release() {
        val next = references.decrementAndGet()
        check(next >= 0)
        if (next == 0) onFree(bytes.size)
    }
}

/** Long logical offsets never allocate historical gaps; each read length remains bounded. */
internal interface HlsByteView : Closeable {
    val size: Long
    fun read(offset: Long, length: Int): ByteArray?
    fun matchesObserved(offset: Long, expected: ByteArray): Boolean
    fun retained(): HlsByteView
}
internal class HlsChunkByteView(chunks: List<HlsRetainedChunk>, override val size: Long) : HlsByteView {
    private val closed = AtomicBoolean(false)
    private var chunks = ArrayList<HlsRetainedChunk>().also { retained ->
        try { chunks.forEach { chunk -> chunk.retain(); try { retained.add(chunk) } catch (failure: Throwable) { chunk.release(); throw failure } } }
        catch (failure: Throwable) { retained.forEach(HlsRetainedChunk::release); throw failure }
    }
    @Synchronized override fun retained(): HlsByteView { check(!closed.get()); return HlsChunkByteView(chunks, size) }
    @Synchronized override fun close() { if (closed.compareAndSet(false, true)) { val owned = chunks; chunks = ArrayList(); owned.forEach(HlsRetainedChunk::release) } }
    @Synchronized override fun matchesObserved(offset: Long, expected: ByteArray): Boolean {
        if (closed.get() || offset < 0) return false
        if (offset >= size) return true
        val count = minOf(expected.size.toLong(), size - offset).toInt()
        val actual = read(offset, count) ?: return false
        return (0 until count).all { actual[it] == expected[it] }
    }
    @Synchronized override fun read(offset: Long, length: Int): ByteArray? {
        if (closed.get() || offset < 0 || length !in 0..(2 * 1024 * 1024) || offset > size || length.toLong() > size - offset) return null
        val result = ByteArray(length); var sourceOffset = 0L; var written = 0
        for (entry in chunks) {
            val chunk = entry.bytes
            val start = maxOf(offset, sourceOffset); val end = minOf(offset + length, sourceOffset + chunk.size)
            if (end > start) {
                val count = (end - start).toInt()
                chunk.copyInto(result, written, (start - sourceOffset).toInt(), (end - sourceOffset).toInt()); written += count
            }
            sourceOffset += chunk.size
            if (written == length) break
        }
        return result.takeIf { written == length }
    }
}
internal class HlsCombinedByteView(pieces: List<Pair<Long, HlsByteView>>, override val size: Long) : HlsByteView {
    private val closed = AtomicBoolean(false)
    private var pieces = ArrayList<Pair<Long, HlsByteView>>().also { retained ->
        try {
            pieces.forEach { piece ->
                val child = piece.second.retained()
                try { retained.add(piece.first to child) } catch (failure: Throwable) { child.close(); throw failure }
            }
        } catch (failure: Throwable) { retained.forEach { it.second.close() }; throw failure }
    }
    @Synchronized override fun retained(): HlsByteView { check(!closed.get()); return HlsCombinedByteView(pieces, size) }
    @Synchronized override fun close() { if (closed.compareAndSet(false, true)) { val owned = pieces; pieces = ArrayList(); owned.forEach { it.second.close() } } }
    @Synchronized override fun matchesObserved(offset: Long, expected: ByteArray): Boolean {
        if (closed.get() || offset < 0) return false
        val end = try { Math.addExact(offset, expected.size.toLong()) } catch (_: ArithmeticException) { return false }
        for ((base, view) in pieces) {
            val first = maxOf(offset, base); val pieceEnd = try { Math.addExact(base, view.size) } catch (_: ArithmeticException) { return false }
            val last = minOf(end, pieceEnd)
            if (last <= first) continue
            val count = (last - first).toInt()
            val actual = view.read(first - base, count) ?: return false
            val expectedAt = (first - offset).toInt()
            if ((0 until count).any { actual[it] != expected[expectedAt + it] }) return false
        }
        return true
    }
    @Synchronized override fun read(offset: Long, length: Int): ByteArray? {
        if (closed.get() || offset < 0 || length !in 0..(2 * 1024 * 1024) || offset > size || length.toLong() > size - offset) return null
        val end = offset + length
        // Prove the entire requested span is covered before allocating its output.
        var covered = offset
        while (covered < end) {
            val piece = pieces.filter { covered >= it.first && covered - it.first < it.second.size }
                .maxByOrNull { it.first + it.second.size } ?: return null
            covered = minOf(end, piece.first + piece.second.size)
        }
        val result = ByteArray(length); var at = offset
        while (at < end) {
            val piece = pieces.filter { at >= it.first && at - it.first < it.second.size }
                .maxByOrNull { it.first + it.second.size } ?: return null
            val count = minOf(end - at, piece.first + piece.second.size - at).toInt()
            val data = piece.second.read(at - piece.first, count) ?: return null
            data.copyInto(result, (at - offset).toInt()); at += count
        }
        return result
    }
}
