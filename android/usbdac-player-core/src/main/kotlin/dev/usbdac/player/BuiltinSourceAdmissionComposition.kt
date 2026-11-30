package dev.usbdac.player

import androidx.annotation.RestrictTo
import androidx.media3.common.util.UnstableApi
import androidx.media3.exoplayer.source.MediaPeriod
import androidx.media3.exoplayer.source.MediaSource
import androidx.media3.exoplayer.source.SampleStream

@UnstableApi @RestrictTo(RestrictTo.Scope.LIBRARY_GROUP)
interface BuiltinSourceAdmissionAdapter { fun bindExact(extension: PlaybackExtension, scope: BuiltinSourceAdmissionScope): Boolean }
@UnstableApi @RestrictTo(RestrictTo.Scope.LIBRARY_GROUP)
interface BuiltinSourceAdmissionScope { fun routedSource(source: MediaSource): RoutedSourceAdmission? }
@UnstableApi @RestrictTo(RestrictTo.Scope.LIBRARY_GROUP)
interface RoutedSourceAdmission {
    fun commitOwnedPeriod(period: MediaPeriod): CommittedPeriodAdmission?
    fun commitStockPeriod(period: MediaPeriod, receipt: StockPeriodReceipt): CommittedPeriodAdmission?
    fun releaseRequested()
    fun retired()
}
@UnstableApi @RestrictTo(RestrictTo.Scope.LIBRARY_GROUP)
interface CommittedPeriodAdmission {
    fun selected(stream: SampleStream, reset: Boolean)
    fun deselected(stream: SampleStream)
    fun releaseRequested()
    fun retired()
    fun pinnedProgressiveExtractor(): PinnedProgressiveExtractorReceipt? = null
}
@UnstableApi @RestrictTo(RestrictTo.Scope.LIBRARY_GROUP)
class PinnedProgressiveExtractorReceipt internal constructor()
@UnstableApi @RestrictTo(RestrictTo.Scope.LIBRARY_GROUP)
class StockPeriodReceipt internal constructor(internal val issuer: SourceStreamAdmissionIssuer, internal val period: SourceStreamAdmissionIssuer.Period,
    internal val pinnedProgressive: PinnedProgressiveExtractorReceipt? = null)
@UnstableApi @RestrictTo(RestrictTo.Scope.LIBRARY_GROUP)
interface StockPeriodReceiptCarrier { fun stockPeriodReceipt(): StockPeriodReceipt? }

internal class BuiltinSourceAdmissionConfigurationException(message: String, cause: Throwable? = null) : IllegalStateException(message, cause)

/** Fixed SDK adapter list; custom extensions are never offered the scope. */
@UnstableApi
internal class BuiltinSourceAdmissionComposition(private val issuer: SourceStreamAdmissionIssuer) : BuiltinSourceAdmissionScope {
    override fun routedSource(source: MediaSource): RoutedSourceAdmission? = issuer.source(source)?.let { Source(it) }
    fun bind(extension: PlaybackExtension?): Boolean {
        if (extension == null) return false
        val name = extension.javaClass.name
        val adapterName = when (name) {
            "dev.usbdac.formats.essential.EssentialFormats" -> "dev.usbdac.formats.essential.EssentialSourceAdmissionAdapter"
            "dev.usbdac.formats.archive.ArchiveBoundExtension", "dev.usbdac.formats.archive.ArchiveDsdExtension" -> "dev.usbdac.formats.archive.ArchiveSourceAdmissionAdapter"
            else -> return false
        }
        val adapter = try { Class.forName(adapterName, true, extension.javaClass.classLoader).getDeclaredConstructor().newInstance() as BuiltinSourceAdmissionAdapter }
        catch (error: ReflectiveOperationException) { throw BuiltinSourceAdmissionConfigurationException("Built-in source admission adapter unavailable", error) }
        catch (error: ClassCastException) { throw BuiltinSourceAdmissionConfigurationException("Built-in source admission adapter has incompatible type", error) }
        catch (error: SecurityException) { throw BuiltinSourceAdmissionConfigurationException("Built-in source admission adapter access refused", error) }
        catch (error: LinkageError) { throw BuiltinSourceAdmissionConfigurationException("Built-in source admission adapter cannot link", error) }
        if (!adapter.bindExact(extension, this)) throw BuiltinSourceAdmissionConfigurationException("Built-in source admission composition mismatch")
        return true
    }
    private inner class Source(private val lease: SourceStreamAdmissionIssuer.Source) : RoutedSourceAdmission {
        private var revoked = false
        private var retirementRequested = false
        private val children = linkedSetOf<Period>()
        private fun childRetired(child: Period) { children.remove(child); if (retirementRequested && children.isEmpty()) issuer.retire(lease) }
        override fun commitOwnedPeriod(period: MediaPeriod): CommittedPeriodAdmission? = commit(period, SourceStreamAdmissionIssuer.Contract.OWNED_NATIVE)
        override fun commitStockPeriod(period: MediaPeriod, receipt: StockPeriodReceipt): CommittedPeriodAdmission? {
            if (receipt.issuer !== issuer || !issuer.matches(receipt.period, period) || receipt.period.contract != SourceStreamAdmissionIssuer.Contract.STOCK_METADATA_PEEK) return null
            if (revoked) return null
            return Period(receipt.period, false, ::childRetired, receipt.pinnedProgressive).also { children.add(it) }
        }
        private fun commit(period: MediaPeriod, contract: SourceStreamAdmissionIssuer.Contract): CommittedPeriodAdmission? {
            if (revoked) return null
            return issuer.period(lease, period, contract)?.let { Period(it, true, ::childRetired).also(children::add) }
        }
        override fun releaseRequested() { revoked = true; issuer.revoke(lease); children.toList().forEach { it.releaseRequested() } }
        override fun retired() { retirementRequested = true; if (children.isEmpty()) issuer.retire(lease) }
    }
    private inner class Period(private val lease: SourceStreamAdmissionIssuer.Period, private val ownsPeriod: Boolean,
        private val onRetired: (Period) -> Unit, private val pinnedProgressive: PinnedProgressiveExtractorReceipt? = null) : CommittedPeriodAdmission {
        private val streams = java.util.IdentityHashMap<SampleStream, SourceStreamAdmissionIssuer.Stream>()
        private var revoked = false
        override fun pinnedProgressiveExtractor(): PinnedProgressiveExtractorReceipt? = if (revoked) null else pinnedProgressive
        override fun selected(stream: SampleStream, reset: Boolean) {
            if (revoked) return
            if (reset) streams.remove(stream)?.let(issuer::retire)
            if (!streams.containsKey(stream)) issuer.stream(lease, stream)?.let { streams[stream] = it }
        }
        override fun deselected(stream: SampleStream) { streams.remove(stream)?.let(issuer::retire) }
        override fun releaseRequested() { revoked = true; streams.values.toList().forEach(issuer::retire); streams.clear() }
        override fun retired() { if (ownsPeriod) issuer.retire(lease); onRetired(this) }
    }
}
