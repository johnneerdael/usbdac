package dev.usbdac.player

import android.os.Looper
import androidx.annotation.OptIn
import androidx.media3.common.MediaItem
import androidx.media3.common.util.UnstableApi
import androidx.media3.exoplayer.drm.DrmSessionManagerProvider
import androidx.media3.exoplayer.source.MediaPeriod
import androidx.media3.exoplayer.source.MediaSource
import androidx.media3.exoplayer.source.WrappingMediaSource
import androidx.media3.exoplayer.upstream.Allocator
import androidx.media3.exoplayer.upstream.LoadErrorHandlingPolicy

/** Every created source receives its own immutable loader/DataSource attempt closure. */
internal interface StockAttemptOwner { fun stockAttempt(): StockAttemptRetirement? }
@OptIn(UnstableApi::class)
internal class SharedStockFactorySettings {
    @Volatile var drm: DrmSessionManagerProvider? = null
    @Volatile var loadPolicy: LoadErrorHandlingPolicy? = null
    @Volatile var subtitles: androidx.media3.extractor.text.SubtitleParser.Factory? = null
    @Volatile var cmcd: androidx.media3.exoplayer.upstream.CmcdConfiguration.Factory? = null
    @Volatile var parseSubtitles: Boolean? = null
    @Volatile var codecsWithinGop: Int? = null
}
internal class StockAttemptSlot(private val playbackLooper: () -> Looper) {
    private var first = true
    private var current: StockAttemptRetirement? = StockAttemptRetirement(playbackLooper())
    private var protectedFlacUri: android.net.Uri? = null
    @Synchronized fun current(): StockAttemptRetirement? = current
    @Synchronized fun enableProtectedFlac(uri: android.net.Uri) { protectedFlacUri = uri; current?.enableProtectedFlac(uri) }
    @Synchronized fun prepare(): StockAttemptRetirement? {
        if (first) { first = false; return current }
        current = if (current?.state() == StockAttemptRetirement.State.RETIRED) StockAttemptRetirement(playbackLooper()).also { next -> protectedFlacUri?.let(next::enableProtectedFlac) } else null
        return current
    }
}
@OptIn(UnstableApi::class)
internal class PerSourceStockFactory(
    private val playbackLooper: () -> Looper,
    private val createFactory: (StockAttemptSlot) -> MediaSource.Factory,
    private val supported: IntArray,
    private val inheritedDrm: () -> DrmSessionManagerProvider? = { null },
    private val observeAdaptiveAttempt: (StockAttemptRetirement?) -> Unit = {},
    private val settings: SharedStockFactorySettings = SharedStockFactorySettings(),
) : MediaSource.Factory {
    override fun getSupportedTypes(): IntArray = supported.clone()
    override fun setDrmSessionManagerProvider(provider: DrmSessionManagerProvider): MediaSource.Factory { settings.drm = provider; return this }
    override fun setLoadErrorHandlingPolicy(policy: LoadErrorHandlingPolicy): MediaSource.Factory { settings.loadPolicy = policy; return this }
    override fun setSubtitleParserFactory(factory: androidx.media3.extractor.text.SubtitleParser.Factory): MediaSource.Factory { settings.subtitles = factory; return this }
    override fun setCmcdConfigurationFactory(factory: androidx.media3.exoplayer.upstream.CmcdConfiguration.Factory): MediaSource.Factory { settings.cmcd = factory; return this }
    override fun experimentalParseSubtitlesDuringExtraction(value: Boolean): MediaSource.Factory { settings.parseSubtitles = value; return this }
    override fun experimentalSetCodecsToParseWithinGopSampleDependencies(value: Int): MediaSource.Factory { settings.codecsWithinGop = value; return this }
    override fun createMediaSource(mediaItem: MediaItem): MediaSource {
        return create(mediaItem, settings.drm ?: inheritedDrm())
    }
    /** Fresh failed-row factory; does not mutate the provider used by other queue entries. */
    fun createNormalRestartSource(mediaItem: MediaItem, provider: DrmSessionManagerProvider): MediaSource = create(mediaItem, provider)
    private fun create(mediaItem: MediaItem, provider: DrmSessionManagerProvider?): MediaSource {
        val attempt = StockAttemptSlot(playbackLooper)
        val factory = createFactory(attempt)
        provider?.let(factory::setDrmSessionManagerProvider)
        settings.loadPolicy?.let(factory::setLoadErrorHandlingPolicy)
        settings.subtitles?.let(factory::setSubtitleParserFactory)
        settings.cmcd?.let(factory::setCmcdConfigurationFactory)
        settings.parseSubtitles?.let(factory::experimentalParseSubtitlesDuringExtraction)
        settings.codecsWithinGop?.let(factory::experimentalSetCodecsToParseWithinGopSampleDependencies)
        val child = factory.createMediaSource(mediaItem)
        return AttemptSource(child, attempt, (child as? StockAdaptiveCarrier)?.sdkClearAdaptive == true, observeAdaptiveAttempt)
    }
    private class AttemptSource(child: MediaSource, private val slot: StockAttemptSlot, private val adaptive: Boolean,
        private val observeAdaptiveAttempt: (StockAttemptRetirement?) -> Unit) : WrappingMediaSource(child), StockAttemptOwner {
        private var attempt: StockAttemptRetirement? = null
        override fun stockAttempt(): StockAttemptRetirement? = attempt
        private val periods = java.util.Collections.newSetFromMap(java.util.IdentityHashMap<MediaPeriod, Boolean>())
        private var sourceReleased = false
        override fun prepareSourceInternal() {
            attempt = slot.prepare(); sourceReleased = false
            if (adaptive) observeAdaptiveAttempt(attempt)
            super.prepareSourceInternal()
        }
        override fun createPeriod(id: MediaSource.MediaPeriodId, allocator: Allocator, startPositionUs: Long): MediaPeriod =
            super.createPeriod(id, allocator, startPositionUs).also(periods::add)
        override fun releasePeriod(mediaPeriod: MediaPeriod) {
            try { super.releasePeriod(mediaPeriod); periods.remove(mediaPeriod); finishIfReleased() }
            catch (error: Throwable) { attempt?.unresolved(null); throw error }
        }
        override fun releaseSourceInternal() {
            try { super.releaseSourceInternal(); sourceReleased = true; finishIfReleased() }
            catch (error: Throwable) { attempt?.unresolved(null); throw error }
        }
        private fun finishIfReleased() { if (sourceReleased && periods.isEmpty()) attempt?.sourceReleased() }
    }
}
