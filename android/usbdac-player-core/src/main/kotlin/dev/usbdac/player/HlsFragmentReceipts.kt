package dev.usbdac.player

/** Compact, bounded metadata for actual observed moof boxes. */
internal class HlsFragmentReceipts {
    data class Key(val sourceEpoch: Long, val loadTaskId: Long, val absoluteMoof: Long,
        val trackId: Long, val descriptionIndex: Int, val initDigest: String)
    data class Receipt(val key: Key, val originalMoof: ByteArray, val samples: List<AdaptiveEac3Fragment.ResolvedSample>,
        val attempts: List<Pair<Long, Long>>)
    private val receipts = LinkedHashMap<Key, Receipt>()
    private val quarantined = HashSet<Key>()
    private var metadataBytes = 0
    @Synchronized fun find(key: Key, attempts: List<Pair<Long, Long>>, bytes: HlsByteView, relative: Long): Receipt? {
        if (key in quarantined) return null
        val existing = receipts[key] ?: return null
        if (!bytes.matchesObserved(relative, existing.originalMoof)) {
            receipts.remove(key); metadataBytes -= existing.originalMoof.size; quarantined.add(key); return null
        }
        return existing.copy(attempts = attempts.toList()).also { receipts[key] = it }
    }
    @Synchronized fun resolve(key: Key, bytes: ByteArray, config: AdaptiveEac3Initialization.Configuration,
        attempts: List<Pair<Long, Long>>): Receipt? {
        if (key in quarantined) return null
        val existing = receipts[key]
        if (existing != null) {
            if (!existing.originalMoof.contentEquals(bytes)) {
                receipts.remove(key); metadataBytes -= existing.originalMoof.size; quarantined.add(key); return null
            }
            return existing.copy(attempts = attempts.toList()).also { receipts[key] = it }
        }
        if (receipts.size >= 1024 || bytes.size > 2 * 1024 * 1024 - metadataBytes) return null
        val runs = AdaptiveEac3Fragment.inspect(bytes, key.absoluteMoof) ?: return null
        val run = runs.singleOrNull { it.trackId == config.trackId } ?: return null
        val samples = AdaptiveEac3Fragment.resolve(run, config) ?: return null
        metadataBytes += bytes.size
        return Receipt(key, bytes.copyOf(), samples, attempts.toList()).also { receipts[key] = it }
    }
    @Synchronized fun discardLoad(epoch: Long, task: Long) {
        val iterator = receipts.entries.iterator()
        while (iterator.hasNext()) {
            val item = iterator.next()
            if (item.key.sourceEpoch == epoch && item.key.loadTaskId == task) { metadataBytes -= item.value.originalMoof.size; iterator.remove() }
        }
    }
    @Synchronized fun clear() { receipts.clear(); quarantined.clear(); metadataBytes = 0 }
}
