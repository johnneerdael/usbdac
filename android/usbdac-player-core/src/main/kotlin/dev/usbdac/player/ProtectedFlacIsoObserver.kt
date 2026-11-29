package dev.usbdac.player

import android.net.Uri
import java.io.ByteArrayOutputStream

/** Passively captures only a bounded moov from the actual stock DataSource reads. */
internal class ProtectedFlacIsoObserver(private val expectedUri: Uri) {
    internal class Evidence internal constructor(val table: ProtectedFlacIsoTiming.Table, internal val uri: Uri,
        internal val effectiveUri: Uri, internal val strongEtag: String, internal val length: Long) {
        fun sameResource(other: Evidence): Boolean = uri == other.uri && effectiveUri == other.effectiveUri && strongEtag == other.strongEtag && length == other.length
    }
    private var reader: Any? = null
    private var opened = false
    private var active = false
    private var openingOwner: Any? = null
    @Volatile private var failed = false
    private var header = ByteArrayOutputStream(16)
    private var headerLength = 8
    private var boxCount = 0
    private var remaining = 0L
    private var metadata: ByteArrayOutputStream? = null
    @Volatile private var table: ProtectedFlacIsoTiming.Table? = null
    @Volatile private var evidence: Evidence? = null
    private var stableEvidence: Evidence? = null
    private var etag: String? = null
    private var effectiveUri: Uri? = null
    private var resourceLength = -1L
    private var responseRemaining = 0L

    @Synchronized fun opening(owner: Any) {
        if (failed) return
        if (active || openingOwner != null || (opened && table == null)) { invalidate(); return }
        openingOwner = owner
    }

    @Synchronized fun opened(owner: Any, uri: Uri, effective: Uri?, position: Long, requestedLength: Long, length: Long, headers: Map<String, List<String>>) {
        if (failed) return
        if (openingOwner !== owner || active || uri != expectedUri || effective == null || position < 0 || length <= 0) { invalidate(); return }
        if (headers.entries.any { entry ->
                entry.key.equals("Content-Encoding", true) && entry.value.any { !it.equals("identity", true) }
            }) { invalidate(); return }
        val tags = headers.entries.filter { it.key.equals("ETag", ignoreCase = true) }.flatMap { it.value }
        val strong = tags.singleOrNull()?.takeIf { it.length in 2..1024 && !it.startsWith("W/", true) && it.first() == '"' && it.last() == '"' }
        if (strong == null) { invalidate(); return }
        val ranges = headers.entries.filter { it.key.equals("Content-Range", true) }.flatMap { it.value }
        val range = ranges.singleOrNull()?.let { Regex("^bytes ([0-9]+)-([0-9]+)/([0-9]+)$").matchEntire(it) }
        if (ranges.isNotEmpty() && range == null) { invalidate(); return }
        val total = if (range == null) {
            if (position != 0L || requestedLength != androidx.media3.common.C.LENGTH_UNSET.toLong()) { invalidate(); return }
            length
        } else {
            val start = range.groupValues[1].toLongOrNull(); val end = range.groupValues[2].toLongOrNull(); val whole = range.groupValues[3].toLongOrNull()
            if (start == null || end == null || whole == null || start != position || end < start || end >= whole ||
                end - start + 1 != length || (requestedLength != androidx.media3.common.C.LENGTH_UNSET.toLong() && requestedLength != length) ||
                (requestedLength == androidx.media3.common.C.LENGTH_UNSET.toLong() && end != whole - 1)) { invalidate(); return }
            whole
        }
        if (!opened) {
            if (position != 0L || requestedLength != androidx.media3.common.C.LENGTH_UNSET.toLong() || total != length) { invalidate(); return }
            etag = strong; effectiveUri = effective; resourceLength = total
        } else if (table == null || etag != strong || effectiveUri != effective || resourceLength != total) { invalidate(); return }
        opened = true; active = true; openingOwner = null; reader = owner; responseRemaining = length
        evidence = stableEvidence
    }
    @Synchronized fun read(owner: Any, bytes: ByteArray, offset: Int, length: Int) {
        if (failed || !active || reader !== owner) return
        if (offset < 0 || length < 0 || offset > bytes.size - length || length.toLong() > responseRemaining) { invalidate(); return }
        responseRemaining -= length
        if (table != null) return
        var at = offset; val end = offset + length
        while (at < end && !failed && table == null) {
            if (remaining > 0) {
                val count = minOf(remaining, (end - at).toLong()).toInt()
                metadata?.write(bytes, at, count)
                at += count; remaining -= count
                if (remaining == 0L) {
                    val finished = metadata; metadata = null
                    if (finished != null) {
                        table = ProtectedFlacIsoTiming.inspect(finished.toByteArray())
                        val parsed = table
                        val tag = etag; val effective = effectiveUri
                        if (parsed == null || tag == null || effective == null) failed = true
                        else { stableEvidence = Evidence(parsed, expectedUri, effective, tag, resourceLength); evidence = stableEvidence }
                    }
                }
                continue
            }
            val needed = headerLength - header.size()
            val count = minOf(needed, end - at); header.write(bytes, at, count); at += count
            if (header.size() != headerLength) continue
            val raw = header.toByteArray()
            fun u32(index: Int): Long = ((raw[index].toLong() and 255) shl 24) or ((raw[index + 1].toLong() and 255) shl 16) or ((raw[index + 2].toLong() and 255) shl 8) or (raw[index + 3].toLong() and 255)
            val shortSize = u32(0)
            if (shortSize == 1L && headerLength == 8) { headerLength = 16; continue }
            if (++boxCount > 4096) { failed = true; break }
            val boxSize = if (shortSize == 1L) {
                if (u32(8) != 0L) { failed = true; break }; u32(12)
            } else shortSize
            if (boxSize < headerLength || boxSize == 0L) { failed = true; break }
            val type = String(raw, 4, 4, Charsets.ISO_8859_1)
            if (type == "moov") {
                if (boxSize > 4L * 1024 * 1024) { failed = true; break }
                metadata = ByteArrayOutputStream(boxSize.toInt()).also { it.write(raw) }
            }
            remaining = boxSize - headerLength; header = ByteArrayOutputStream(16); headerLength = 8
            if (remaining == 0L && metadata != null) { failed = true; metadata = null }
        }
    }
    @Synchronized fun closed(owner: Any) { if (reader === owner) { active = false; reader = null; if (table == null) invalidate() } }
    @Synchronized fun eof(owner: Any) { if (reader === owner && responseRemaining != 0L) invalidate() }
    fun snapshot(): Evidence? = if (!failed) evidence else null
    @Synchronized fun invalidate() { failed = true; table = null; evidence = null; stableEvidence = null; openingOwner = null }
}
