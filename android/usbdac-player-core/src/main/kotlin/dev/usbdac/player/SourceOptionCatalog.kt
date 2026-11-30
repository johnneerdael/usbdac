package dev.usbdac.player

/** Player-scoped immutable option records. Record bytes are canonical, never mutable caller storage. */
internal class SourceOptionCatalog(private val nowNs: () -> Long = System::nanoTime) {
    data class Key(val sourceId: String, val revision: Long) {
        init { require(sourceId.isNotBlank() && '\u0000' !in sourceId && sourceId.toByteArray(Charsets.UTF_8).size <= 256 && revision > 0) }
    }
    class Record(val key: Key, content: ByteArray) {
        init { require(content.size <= 65_536) }
        private val frozen = content.copyOf()
        fun content(): ByteArray = frozen.copyOf()
        internal fun same(other: Record): Boolean = key == other.key && frozen.contentEquals(other.frozen)
    }
    enum class Outcome { APPLIED, STALE, REJECTED }
    data class Result(val outcome: Outcome, val catalogRevision: Long, val maxOptionsRevision: Long,
        val installed: List<Key>, val reason: String?)
    data class Snapshot(val catalogRevision: Long, val maxOptionsRevision: Long, val recordCount: Int)
    private class Entry(val record: Record, var references: Int, var reservationUntilNs: Long?)
    private val entries = LinkedHashMap<Key, Entry>()
    private var revision = 0L
    private var watermark = 0L
    private var closed = false

    private fun reap(now: Long) {
        val iterator = entries.iterator()
        while (iterator.hasNext()) {
            val entry = iterator.next().value
            if (entry.reservationUntilNs?.let { now - it >= 0 } == true) entry.reservationUntilNs = null
            if (entry.references == 0 && entry.reservationUntilNs == null) iterator.remove()
        }
    }
    @Synchronized fun snapshot(): Snapshot {
        reap(nowNs())
        return Snapshot(revision, watermark, entries.size)
    }
    @Synchronized fun install(expected: Long, records: List<Record>): Result {
        val now = nowNs(); reap(now)
        fun result(outcome: Outcome, reason: String? = null, installed: List<Key> = emptyList()) =
            Result(outcome, revision, watermark, installed, reason)
        if (closed) return result(Outcome.REJECTED, "internal_failure")
        if (expected != revision) return result(Outcome.STALE, "stale_revision")
        if (records.size > 16 || records.map { it.key }.toSet().size != records.size)
            return result(Outcome.REJECTED, "invalid_options")
        for (record in records) {
            val existing = entries[record.key]
            if (existing != null && !existing.record.same(record)) return result(Outcome.REJECTED, "options_collision")
            if (existing == null && record.key.revision <= watermark) return result(Outcome.REJECTED, "options_revision_reclaimed")
        }
        val added = records.count { it.key !in entries }
        if (entries.size + added > 256) return result(Outcome.REJECTED, "catalog_capacity")
        if (revision == Long.MAX_VALUE) return result(Outcome.REJECTED, "internal_failure")
        val until = if (now > Long.MAX_VALUE - 30_000_000_000L) Long.MAX_VALUE else now + 30_000_000_000L
        records.forEach { record ->
            if (record.key !in entries) entries[record.key] = Entry(Record(record.key, record.content()), 0, until)
        }
        watermark = maxOf(watermark, records.maxOfOrNull { it.key.revision } ?: watermark)
        revision++
        return result(Outcome.APPLIED, installed = records.map { it.key })
    }
    /** A borrower holds this handle through actual source/backend retirement. */
    @Synchronized fun retain(key: Key, queueCommit: Boolean = false): Retained? {
        reap(nowNs())
        val entry = entries[key] ?: return null
        if (closed || entry.references == Int.MAX_VALUE) return null
        entry.references++
        if (queueCommit) entry.reservationUntilNs = null
        return Retained(this, entry.record)
    }
    class Retained internal constructor(private val owner: SourceOptionCatalog, val record: Record) : AutoCloseable {
        private var released = false
        override fun close() = synchronized(owner) {
            if (!released) { released = true; owner.release(record.key) }
        }
    }
    private fun release(key: Key) {
        val entry = entries[key] ?: return
        check(entry.references > 0); entry.references--
        reap(nowNs())
    }
    @Synchronized fun close() {
        closed = true
        entries.values.forEach { it.reservationUntilNs = null }
        reap(nowNs())
    }
}
