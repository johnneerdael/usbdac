package dev.usbdac.player

import androidx.annotation.OptIn
import androidx.media3.common.MediaItem
import androidx.media3.common.util.UnstableApi
import androidx.media3.exoplayer.drm.DrmSessionManagerProvider
import androidx.media3.exoplayer.source.MediaPeriod
import androidx.media3.exoplayer.source.MediaSource
import androidx.media3.exoplayer.source.ProgressiveMediaSource
import androidx.media3.exoplayer.source.WrappingMediaSource
import androidx.media3.exoplayer.upstream.Allocator
import androidx.media3.exoplayer.upstream.LoadErrorHandlingPolicy
import java.util.IdentityHashMap
import kotlinx.coroutines.launch
import kotlinx.coroutines.flow.collect

/** Associates only actual progressive child createPeriod calls with their synchronous factories. */
@OptIn(UnstableApi::class)
internal class StockSourceRetirement(private val registry: PlaybackRetirementRegistry) {
    private val adaptiveScope = kotlinx.coroutines.CoroutineScope(kotlinx.coroutines.SupervisorJob() + kotlinx.coroutines.Dispatchers.Default)
    private val libraryDrmProviders = IdentityHashMap<DrmSessionManagerProvider, Boolean>()
    @Synchronized fun bindLibraryDrmProvider(provider: DrmSessionManagerProvider) { libraryDrmProviders[provider] = true }
    @Synchronized fun isLibraryDrmProvider(provider: DrmSessionManagerProvider): Boolean = libraryDrmProviders.containsKey(provider)
    private val root = registry.register("STOCK_SOURCE")
    private val local = ThreadLocal<Scope?>()
    private var closing = false
    private var uncertain = false
    private var outstanding = 0
    private var factoryCalls = 0
    @Synchronized fun beginFactory() { check(!closing); factoryCalls++ }
    @Synchronized fun endFactory() { check(factoryCalls > 0); factoryCalls--; settle() }
    @Synchronized fun unknown(reason: String) { uncertain = true; root.unknown(reason) }
    @Synchronized fun begin(defaultLazySource: Boolean): Scope {
        check(!closing)
        val ticket = registry.register("STOCK_PERIOD")
        outstanding++
        return Scope(this, ticket, defaultLazySource)
    }
    @Synchronized fun observeAdaptive(attempt: StockAttemptRetirement?) {
        if (closing || attempt == null) { unknown("adaptive source attempt ownership unavailable"); return }
        val ticket = registry.register("STOCK_ADAPTIVE_ATTEMPT"); outstanding++
        adaptiveScope.launch {
            attempt.snapshots.collect { state ->
                when (state) {
                    StockAttemptRetirement.State.RETIRED -> { ticket.releaseRequested(); ticket.quiescent(); synchronized(this@StockSourceRetirement) { outstanding--; settle() }; throw AdaptiveAttemptFinished() }
                    StockAttemptRetirement.State.UNRESOLVED -> { ticket.unknown("adaptive source attempt retirement unresolved"); unknown("adaptive source attempt retirement unresolved"); throw AdaptiveAttemptFinished() }
                    else -> Unit
                }
            }
        }
    }
    private class AdaptiveAttemptFinished : kotlinx.coroutines.CancellationException()
    fun current(): Scope? = local.get()
    fun <T> during(scope: Scope, call: () -> T): T {
        val previous = local.get(); local.set(scope)
        return try { call() } finally { local.set(previous) }
    }
    @Synchronized fun finish(scope: Scope) {
        if (!scope.finished) { scope.finished = true; outstanding--; settle() }
    }
    @Synchronized fun closeAdmission() { closing = true; root.releaseRequested(); settle() }
    @Synchronized private fun settle() { if (closing && !uncertain && outstanding == 0 && factoryCalls == 0) root.quiescent() }

    class Scope(private val owner: StockSourceRetirement, private val ticket: PlaybackRetirementTicket, val defaultLazySource: Boolean) {
        var finished = false
        private var releaseReturned = false
        private var loaderCount = 0; private var loadersEnded = 0
        private var sourceCount = 0; private var sourcesClosed = 0; private var openAttempts = 0; private var closedAttempts = 0
        private var onLoaderEnd: (() -> Unit)? = null
        private var sourceOpened = false; private var failed = false
        @Synchronized fun loaderCreated() { loaderCount++ }
        @Synchronized fun loaderTerminated() { loadersEnded++; onLoaderEnd?.invoke(); settle() }
        @Synchronized fun sourceCreated(onEnd: () -> Unit) { sourceCount++; onLoaderEnd = onEnd }
        @Synchronized fun sourceOpened() { sourceOpened = true; openAttempts++ }
        @Synchronized fun sourceClosed(hadOpen: Boolean) {
            sourcesClosed++; if (hadOpen) closedAttempts++; settle()
        }
        @Synchronized fun sourceFailure(reason: String) { failed = true; ticket.failed(reason); owner.unknown(reason) }
        @Synchronized fun releaseRequested() = ticket.releaseRequested()
        @Synchronized fun released() { releaseReturned = true; settle() }
        @Synchronized fun creationFailed(error: Throwable) { failed = true; ticket.unknown("progressive period construction uncertain: ${error.javaClass.simpleName}"); owner.unknown("progressive period construction uncertain") }
        @Synchronized private fun settle() {
            if (finished || failed || !releaseReturned || loaderCount != 1 || loadersEnded != loaderCount || sourceCount != 1) return
            val closed = sourcesClosed > 0 && closedAttempts == openAttempts
            if (!closed && (sourceOpened || !defaultLazySource)) { owner.unknown("progressive DataSource disposition unavailable"); return }
            ticket.quiescent(); owner.finish(this)
        }
    }
}

@OptIn(UnstableApi::class)
internal class TrackedStockFactory(private val child: MediaSource.Factory, private val tracker: StockSourceRetirement,
    private val defaultLazySource: Boolean, private val admission: SourceStreamAdmissionIssuer? = null,
    private val attemptSupplier: () -> StockAttemptRetirement? = { null },
    private val pinnedDefaultExtractors: Boolean = false,
    private val enableProtectedFlac: (android.net.Uri) -> Unit = {}) : MediaSource.Factory {
    override fun getSupportedTypes() = child.supportedTypes
    override fun setDrmSessionManagerProvider(provider: DrmSessionManagerProvider): MediaSource.Factory {
        if (!tracker.isLibraryDrmProvider(provider)) tracker.unknown("custom DRM session manager lifecycle is not instrumented")
        child.setDrmSessionManagerProvider(provider); return this
    }
    override fun setLoadErrorHandlingPolicy(policy: LoadErrorHandlingPolicy): MediaSource.Factory { child.setLoadErrorHandlingPolicy(policy); return this }
    override fun setSubtitleParserFactory(factory: androidx.media3.extractor.text.SubtitleParser.Factory): MediaSource.Factory { child.setSubtitleParserFactory(factory); return this }
    override fun setCmcdConfigurationFactory(factory: androidx.media3.exoplayer.upstream.CmcdConfiguration.Factory): MediaSource.Factory { child.setCmcdConfigurationFactory(factory); return this }
    override fun experimentalParseSubtitlesDuringExtraction(value: Boolean): MediaSource.Factory { child.experimentalParseSubtitlesDuringExtraction(value); return this }
    override fun experimentalSetCodecsToParseWithinGopSampleDependencies(value: Int): MediaSource.Factory { child.experimentalSetCodecsToParseWithinGopSampleDependencies(value); return this }
    override fun createMediaSource(mediaItem: MediaItem): MediaSource {
        tracker.beginFactory()
        val source = try {
            child.createMediaSource(mediaItem).also {
                if ((it !is ProgressiveMediaSource && (it !is AdaptiveOwnedMediaSource || admission == null)) || mediaItem.localConfiguration?.drmConfiguration != null)
                    tracker.unknown("stock source is not an instrumented clear progressive period")
            }
        } catch (error: Throwable) {
            tracker.unknown("stock source construction failed: ${error.javaClass.simpleName}"); throw error
        } finally { tracker.endFactory() }
        if (source is ProgressiveMediaSource && mediaItem.localConfiguration?.drmConfiguration != null)
            mediaItem.localConfiguration?.uri?.let(enableProtectedFlac)
        if (source !is ProgressiveMediaSource || mediaItem.localConfiguration?.drmConfiguration != null) return admission?.let {
            StockAdmissionSource(source, it, attemptSupplier, sdkClearAdaptive = source is AdaptiveOwnedMediaSource && mediaItem.localConfiguration?.drmConfiguration == null)
        } ?: source
        val tracked = object : WrappingMediaSource(source) {
            private val periods = IdentityHashMap<MediaPeriod, StockSourceRetirement.Scope>()
            override fun createPeriod(id: MediaSource.MediaPeriodId, allocator: Allocator, startPositionUs: Long): MediaPeriod {
                val scope = tracker.begin(defaultLazySource)
                return try { tracker.during(scope) { super.createPeriod(id, allocator, startPositionUs) }.also { periods[it] = scope } }
                catch (error: Throwable) { scope.creationFailed(error); throw error }
            }
            override fun releasePeriod(mediaPeriod: MediaPeriod) {
                val scope = periods.remove(mediaPeriod) ?: run { tracker.unknown("unknown stock period release"); super.releasePeriod(mediaPeriod); return }
                scope.releaseRequested()
                try { super.releasePeriod(mediaPeriod); scope.released() }
                catch (error: Throwable) { scope.sourceFailure("progressive release failed: ${error.javaClass.simpleName}"); throw error }
            }
        }
        val extractor = if (pinnedDefaultExtractors && (child is androidx.media3.exoplayer.source.DefaultMediaSourceFactory || child is AdaptiveProvenanceDispatcher))
            PinnedProgressiveExtractorReceipt() else null
        return admission?.let { StockAdmissionSource(tracked, it, attemptSupplier, extractor) } ?: tracked
    }
}

/** Scoped extensions use this to instrument the exact stock fallback child factory they construct. */
@OptIn(UnstableApi::class)
interface StockSourceRetirementConsumer {
    fun bindStockSourceFactory(factory: (androidx.media3.datasource.DataSource.Factory) -> MediaSource.Factory)
}
