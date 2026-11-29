package dev.usbdac.player

import android.net.Uri
import androidx.annotation.OptIn
import androidx.media3.common.C
import androidx.media3.common.util.UnstableApi
import androidx.media3.datasource.DataSource
import androidx.media3.datasource.DataSpec
import androidx.media3.exoplayer.hls.HlsDataSourceFactory
import java.util.concurrent.atomic.AtomicLong

/** Actual stock open/read receipts; no open by itself authorizes a selected load. */
@OptIn(UnstableApi::class)
internal class HlsObservedOpens(private val currentEpoch: () -> Long) {
    data class Open(val sourceEpoch: Long, val owner: Long, val session: Long, val type: Int, val request: DataSpec,
        val effectiveUri: Uri?, val responseHeaders: Map<String, List<String>>, val retainedPosition: Long, val bytes: HlsByteView,
        val startedMs: Long, val complete: Boolean, val closed: Boolean, val failed: Boolean)
    private class MutableOpen(val sourceEpoch: Long, val owner: Long, val session: Long, val type: Int,
        val request: DataSpec, val effectiveUri: Uri?, val responseHeaders: Map<String, List<String>>, val startedMs: Long) {
        val chunks = ArrayList<HlsRetainedChunk>()
        var size = 0
        var retainedPosition = request.position
        var complete = false
        var closed = false
        var unavailable = false
        var failed = false
    }
    private val next = AtomicLong()
    private val records = ArrayList<MutableOpen>()
    private var unavailable = false
    private var retainedBytes = 0
    fun epoch(): Long = currentEpoch()
    fun token(): Long = next.incrementAndGet().also { check(it > 0) }
    @Synchronized fun begin(epoch: Long, owner: Long, session: Long, type: Int, request: DataSpec,
        uri: Uri?, headers: Map<String, List<String>>, startedMs: Long) {
        if (unavailable || type != C.DATA_TYPE_MEDIA) return
        if (records.size >= 128) { unavailable = true; return }
        records.add(MutableOpen(epoch, owner, session, type, request, uri, headers, startedMs))
    }
    @Synchronized fun bytes(owner: Long, session: Long, value: ByteArray, offset: Int, length: Int) {
        if (unavailable || length <= 0) return
        val open = records.lastOrNull { it.owner == owner && it.session == session } ?: return
        if (open.closed || open.unavailable || offset < 0 || length > value.size - offset ||
            length > 2 * 1024 * 1024 - open.size || length > 8 * 1024 * 1024 - retainedBytes) {
            open.unavailable = true; return
        }
        val copy = value.copyOfRange(offset, offset + length)
        retainedBytes += length
        open.chunks.add(HlsRetainedChunk(copy) { freed -> synchronized(this) { retainedBytes -= freed } })
        open.size += length
    }
    @Synchronized fun end(owner: Long, session: Long, complete: Boolean, failed: Boolean) {
        val open = records.lastOrNull { it.owner == owner && it.session == session } ?: return
        open.complete = complete && !failed; open.closed = true; open.failed = open.failed || failed
        // A failed attempt's already delivered bytes remain evidence for a later verified retry.
    }
    @Synchronized fun snapshot(): List<Open> {
        if (unavailable) return emptyList()
        val result = ArrayList<Open>()
        try {
            for (open in records) if (!open.unavailable) result.add(Open(open.sourceEpoch, open.owner, open.session, open.type,
                open.request, open.effectiveUri, open.responseHeaders, open.retainedPosition, HlsChunkByteView(open.chunks.toList(), open.size.toLong()),
                open.startedMs, open.complete, open.closed, open.failed))
            return result
        } catch (failure: Throwable) { result.forEach { it.bytes.close() }; throw failure }
    }
    /** Retire only whole delivered chunks whose exact prefix is no longer needed. */
    @Synchronized fun compactThrough(owner: Long, session: Long, absoluteEnd: Long) {
        val open = records.lastOrNull { it.owner == owner && it.session == session } ?: return
        while (open.chunks.isNotEmpty()) {
            val chunk = open.chunks.first()
            val end = try { Math.addExact(open.retainedPosition, chunk.bytes.size.toLong()) } catch (_: ArithmeticException) { open.unavailable = true; return }
            if (end > absoluteEnd) break
            open.chunks.removeAt(0); open.retainedPosition = end; open.size -= chunk.bytes.size
            chunk.release() // Accounting drops only when borrowed views release their references too.
        }
    }
    @Synchronized fun discard(owner: Long, session: Long) {
        val iterator = records.iterator()
        while (iterator.hasNext()) {
            val open = iterator.next()
            if (open.owner == owner && open.session == session && open.closed) {
                iterator.remove(); open.chunks.forEach(HlsRetainedChunk::release); open.chunks.clear()
            }
        }
    }
    @Synchronized fun clear() {
        val old = records.toList(); records.clear(); old.forEach { it.chunks.forEach(HlsRetainedChunk::release); it.chunks.clear() }
        unavailable = false
    }
}

/** Forward every actual source operation; never fetch or read additional bytes. */
@OptIn(UnstableApi::class)
internal class ObservedHlsDataSourceFactory(
    private val delegate: HlsDataSourceFactory,
    private val observations: HlsObservedOpens,
    private val scopes: HlsProducerScopes,
) : HlsDataSourceFactory {
    override fun createDataSource(dataType: Int): DataSource {
        val owner = observations.token()
        val source = delegate.createDataSource(dataType)
        return object : DataSource by source {
            private var session = 0L
            private var sourceEpoch = 0L
            private var request: DataSpec? = null
            private var complete = false
            private var unavailable = false
            private var received = 0L
            override fun open(dataSpec: DataSpec): Long {
                sourceEpoch = observations.epoch(); session = observations.token(); request = dataSpec
                val startedMs = android.os.SystemClock.elapsedRealtime()
                complete = false; unavailable = false; received = 0
                return try {
                    source.open(dataSpec).also {
                        if (dataType == C.DATA_TYPE_MEDIA) runCatching {
                            val headers = source.responseHeaders.mapValues { it.value.toList() }
                            require(headers.entries.sumOf { (key, values) -> key.length.toLong() + values.sumOf { v -> v.length.toLong() } } <= 65536)
                            observations.begin(sourceEpoch, owner, session, dataType, dataSpec, source.uri, headers, startedMs)
                        }.onFailure { unavailable = true }
                    }
                } catch (failure: Throwable) { unavailable = true; request = null; throw failure }
            }
            override fun read(buffer: ByteArray, offset: Int, length: Int): Int {
                val count = try { source.read(buffer, offset, length) } catch (failure: Throwable) {
                    unavailable = true; runCatching { observations.end(owner, session, false, true) }; throw failure
                }
                if (count < 0) complete = true
                if (count > 0) {
                    val spec = request
                    if (dataType == C.DATA_TYPE_MEDIA && spec != null && !unavailable) runCatching {
                        scopes.producerRead(owner, session, Math.addExact(spec.position, received), buffer, offset, count)
                        observations.bytes(owner, session, buffer, offset, count)
                    }.onFailure { unavailable = true }
                    received += count
                }
                return count
            }
            override fun close() {
                val spec = request
                try { source.close() } catch (failure: Throwable) { unavailable = true; throw failure }
                finally {
                    if (spec != null && dataType == C.DATA_TYPE_MEDIA) runCatching {
                        observations.end(owner, session, complete || spec.length != C.LENGTH_UNSET.toLong() && received == spec.length, unavailable)
                    }
                    request = null
                }
            }
        }
    }
}
