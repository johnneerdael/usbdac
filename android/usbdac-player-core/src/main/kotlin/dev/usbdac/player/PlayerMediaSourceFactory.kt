package dev.usbdac.player

import androidx.annotation.OptIn
import androidx.media3.common.MediaItem
import androidx.media3.common.util.UnstableApi
import androidx.media3.exoplayer.drm.DrmSessionManagerProvider
import androidx.media3.exoplayer.source.MediaSource
import androidx.media3.exoplayer.upstream.LoadErrorHandlingPolicy

@OptIn(UnstableApi::class)
internal class PlayerMediaSourceFactory(private val child: MediaSource.Factory, private val iecRequest: IecRequest? = null,
    private val terminalTracker: NativeTerminalPositionTracker? = null,
    private val platformChild: MediaSource.Factory = child, private val platformOutputReady: Boolean = false,
    private val stockOnly: Boolean = false, private val visitTracker: PlatformDrmSelectedVisitTracker? = null,
    private val admission: SourceStreamAdmissionIssuer? = null,
    private val captureConfiguredIecSource: Boolean = false) : MediaSource.Factory {
    internal class RestartSourceContext(val alias: PlatformDrmSelectedVisitTracker.ResetAlias,
        val plan: PlatformFallbackPlan, val fence: PlatformDrmSelectedVisitTracker.SelectionFence, val trackGate: RestartTrackGate)
    /** Only the plan's exact failed item is forced to the fresh normal stock factory. */
    internal fun createNormalRestartSource(item: MediaItem, plan: PlatformFallbackPlan,
        alias: PlatformDrmSelectedVisitTracker.ResetAlias, fence: PlatformDrmSelectedVisitTracker.SelectionFence, trackGate: RestartTrackGate): MediaSource {
        require(plan.snapshot.mediaItems[plan.snapshot.itemIndex] === item && alias.plan === plan)
        val factory = platformChild as? PerSourceStockFactory ?: throw IllegalStateException("Normal stock recreation unavailable")
        val source = factory.createNormalRestartSource(item, plan.normalDrmProvider)
        return AdmittedMediaSource(source, null, terminalTracker, platformOutputReady, true,
            item.localConfiguration?.drmConfiguration != null, visitTracker, fence, admission,
            RestartSourceContext(alias, plan, fence, trackGate))
    }
    /** Rebuild the failed row as normal stock; preserve each other row's routed factory. */
    internal fun createRestartSources(queue: RestartQueueSnapshot, plan: PlatformFallbackPlan,
        alias: PlatformDrmSelectedVisitTracker.ResetAlias, fence: PlatformDrmSelectedVisitTracker.SelectionFence, trackGate: RestartTrackGate): List<MediaSource> {
        require(queue.currentIndex == plan.snapshot.itemIndex && queue.entries.size == plan.snapshot.mediaItems.size)
        return queue.entries.mapIndexed { index, entry ->
            val item = entry as? RestartQueueEntry.Item ?: throw IllegalStateException("Opaque source recreation unavailable")
            require(item.originalFactory === this && item.mediaItem === plan.snapshot.mediaItems[index])
            if (index == queue.currentIndex) createNormalRestartSource(item.mediaItem, plan, alias, fence, trackGate)
            else createMediaSource(item.mediaItem)
        }
    }
    override fun getSupportedTypes(): IntArray = child.supportedTypes
    override fun setDrmSessionManagerProvider(provider: DrmSessionManagerProvider): MediaSource.Factory {
        child.setDrmSessionManagerProvider(provider)
        if (platformChild !== child) platformChild.setDrmSessionManagerProvider(provider)
        return this
    }
    override fun setLoadErrorHandlingPolicy(policy: LoadErrorHandlingPolicy): MediaSource.Factory {
        child.setLoadErrorHandlingPolicy(policy)
        if (platformChild !== child) platformChild.setLoadErrorHandlingPolicy(policy)
        return this
    }
    override fun setSubtitleParserFactory(factory: androidx.media3.extractor.text.SubtitleParser.Factory): MediaSource.Factory {
        child.setSubtitleParserFactory(factory); if (platformChild !== child) platformChild.setSubtitleParserFactory(factory); return this
    }
    override fun setCmcdConfigurationFactory(factory: androidx.media3.exoplayer.upstream.CmcdConfiguration.Factory): MediaSource.Factory {
        child.setCmcdConfigurationFactory(factory); if (platformChild !== child) platformChild.setCmcdConfigurationFactory(factory); return this
    }
    override fun experimentalParseSubtitlesDuringExtraction(value: Boolean): MediaSource.Factory {
        child.experimentalParseSubtitlesDuringExtraction(value); if (platformChild !== child) platformChild.experimentalParseSubtitlesDuringExtraction(value); return this
    }
    override fun experimentalSetCodecsToParseWithinGopSampleDependencies(value: Int): MediaSource.Factory {
        child.experimentalSetCodecsToParseWithinGopSampleDependencies(value); if (platformChild !== child) platformChild.experimentalSetCodecsToParseWithinGopSampleDependencies(value); return this
    }
    override fun createMediaSource(mediaItem: MediaItem): MediaSource {
        val protectedItem = mediaItem.localConfiguration?.drmConfiguration != null
        val origin=iecRequest?.takeUnless { protectedItem }?.let { request ->
            val uri=requireNotNull(mediaItem.localConfiguration?.uri) { "IEC source URI unavailable" }
            IecSourceOrigin.from(request,uri)
        }
        val factory = if (protectedItem) platformChild else child
        return AdmittedMediaSource(factory.createMediaSource(mediaItem), origin, terminalTracker, platformOutputReady, stockOnly, protectedItem,
            visitTracker, visitTracker?.selectionFence(), admission,
            configuredIecUri = if (captureConfiguredIecSource && !protectedItem) mediaItem.localConfiguration?.uri else null)
    }
}
