package dev.usbdac.player

import androidx.annotation.OptIn
import androidx.media3.common.C
import androidx.media3.common.MediaItem
import androidx.media3.common.util.UnstableApi
import androidx.media3.common.util.Util
import androidx.media3.datasource.DataSource
import androidx.media3.exoplayer.drm.DrmSessionManagerProvider
import androidx.media3.exoplayer.source.MediaSource
import androidx.media3.exoplayer.upstream.LoadErrorHandlingPolicy
import androidx.media3.exoplayer.util.ReleasableExecutor
import com.google.common.base.Supplier

internal interface AdaptiveProtocolAdapter { fun factory(dataSources: DataSource.Factory, state: AdaptiveManifestProvenance): MediaSource.Factory }

/** Uses explicit optional adapters only for items whose stock composition can be preserved. */
@OptIn(UnstableApi::class)
internal class AdaptiveProvenanceDispatcher(
    private val stock: MediaSource.Factory,
    private val dataSources: DataSource.Factory,
    private val executor: Supplier<ReleasableExecutor>,
    private val sourceEpochAvailable: () -> Boolean,
) : MediaSource.Factory {
    private var drm: DrmSessionManagerProvider? = null
    private var loadPolicy: LoadErrorHandlingPolicy? = null
    private var subtitles: androidx.media3.extractor.text.SubtitleParser.Factory? = null
    private var cmcd: androidx.media3.exoplayer.upstream.CmcdConfiguration.Factory? = null
    private var parseSubtitles: Boolean? = null
    private var codecsWithinGop: Int? = null
    override fun getSupportedTypes(): IntArray = stock.supportedTypes
    override fun setDrmSessionManagerProvider(provider: DrmSessionManagerProvider): MediaSource.Factory { drm = provider; stock.setDrmSessionManagerProvider(provider); return this }
    override fun setLoadErrorHandlingPolicy(policy: LoadErrorHandlingPolicy): MediaSource.Factory { loadPolicy = policy; stock.setLoadErrorHandlingPolicy(policy); return this }
    override fun setSubtitleParserFactory(factory: androidx.media3.extractor.text.SubtitleParser.Factory): MediaSource.Factory { subtitles = factory; stock.setSubtitleParserFactory(factory); return this }
    override fun setCmcdConfigurationFactory(factory: androidx.media3.exoplayer.upstream.CmcdConfiguration.Factory): MediaSource.Factory { cmcd = factory; stock.setCmcdConfigurationFactory(factory); return this }
    override fun experimentalParseSubtitlesDuringExtraction(value: Boolean): MediaSource.Factory { parseSubtitles = value; stock.experimentalParseSubtitlesDuringExtraction(value); return this }
    override fun experimentalSetCodecsToParseWithinGopSampleDependencies(value: Int): MediaSource.Factory { codecsWithinGop = value; stock.experimentalSetCodecsToParseWithinGopSampleDependencies(value); return this }
    override fun createMediaSource(mediaItem: MediaItem): MediaSource {
        val local = mediaItem.localConfiguration ?: return stock.createMediaSource(mediaItem)
        if (mediaItem.clippingConfiguration != MediaItem.ClippingConfiguration.UNSET || local.adsConfiguration != null || local.subtitleConfigurations.isNotEmpty())
            return stock.createMediaSource(mediaItem)
        val type = Util.inferContentTypeForUriAndMimeType(local.uri, local.mimeType)
        val pair = when (type) {
            C.CONTENT_TYPE_HLS -> "androidx.media3.exoplayer.hls.HlsMediaSource" to "dev.usbdac.player.HlsAdaptiveProvenanceAdapter"
            C.CONTENT_TYPE_DASH -> "androidx.media3.exoplayer.dash.DashMediaSource" to "dev.usbdac.player.DashAdaptiveProvenanceAdapter"
            else -> return stock.createMediaSource(mediaItem)
        }
        val loader = javaClass.classLoader
        val adapter = try {
            Class.forName(pair.first, false, loader)
            Class.forName(pair.second, true, loader).getDeclaredConstructor().newInstance() as AdaptiveProtocolAdapter
        } catch (_: ReflectiveOperationException) { return stock.createMediaSource(mediaItem) }
          catch (_: ClassCastException) { return stock.createMediaSource(mediaItem) }
          catch (_: SecurityException) { return stock.createMediaSource(mediaItem) }
          catch (_: LinkageError) { return stock.createMediaSource(mediaItem) }
        val state = AdaptiveManifestProvenance(if (type == C.CONTENT_TYPE_HLS) "hls" else "dash", local.uri)
        val factory = try {
            adapter.factory(dataSources, state).also { actual ->
                drm?.let(actual::setDrmSessionManagerProvider)
                loadPolicy?.let(actual::setLoadErrorHandlingPolicy)
                subtitles?.let(actual::setSubtitleParserFactory)
                cmcd?.let(actual::setCmcdConfigurationFactory)
                parseSubtitles?.let(actual::experimentalParseSubtitlesDuringExtraction)
                codecsWithinGop?.let(actual::experimentalSetCodecsToParseWithinGopSampleDependencies)
                actual.setDownloadExecutor(executor)
            }
        } catch (_: RuntimeException) { return stock.createMediaSource(mediaItem) }
          catch (_: LinkageError) { return stock.createMediaSource(mediaItem) }
        val child = factory.createMediaSource(mediaItem)
        return AdaptiveOwnedMediaSource(child, state, sourceEpochAvailable)
    }
}
