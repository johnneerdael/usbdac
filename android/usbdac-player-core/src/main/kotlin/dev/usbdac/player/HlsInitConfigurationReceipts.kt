package dev.usbdac.player

import android.net.Uri

/** Compact original init receipts retained across extractor reuse; no raw moov bytes. */
internal class HlsInitConfigurationReceipts {
    data class Key(val sourceEpoch: Long, val extractorGeneration: Long, val map: HlsInitMapIdentity)
    data class Receipt(val key: Key, val effectiveUri: Uri, val digest: ByteArray,
        val validator: String?, val configurations: List<AdaptiveEac3Initialization.Configuration>)
    private val receipts = LinkedHashMap<Key, Receipt>()
    private val quarantined = HashSet<Key>()
    @Synchronized fun find(key: Key): Receipt? = if (key in quarantined) null else receipts[key]
    @Synchronized fun offer(value: Receipt): Boolean {
        if (value.key in quarantined) return false
        val prior = receipts[value.key]
        if (prior != null) {
            if (prior.effectiveUri != value.effectiveUri || prior.validator != value.validator || !prior.digest.contentEquals(value.digest)) {
                quarantined.add(value.key); receipts.remove(value.key); return false
            }
            return true
        }
        if (receipts.size >= 64) return false
        receipts[value.key] = value
        return true
    }
    @Synchronized fun clear() { receipts.clear(); quarantined.clear() }
}
