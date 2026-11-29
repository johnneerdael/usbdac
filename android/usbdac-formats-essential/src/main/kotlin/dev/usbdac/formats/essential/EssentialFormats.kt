package dev.usbdac.formats.essential

import androidx.annotation.OptIn
import androidx.media3.common.Format
import androidx.media3.common.MediaItem
import androidx.media3.common.MimeTypes
import androidx.media3.common.C
import androidx.media3.common.util.UnstableApi
import androidx.media3.common.util.Util
import androidx.media3.datasource.DataSource
import androidx.media3.exoplayer.Renderer
import androidx.media3.exoplayer.audio.AudioSink
import androidx.media3.exoplayer.drm.DrmSessionManagerProvider
import androidx.media3.exoplayer.source.MediaSource
import androidx.media3.exoplayer.upstream.LoadErrorHandlingPolicy
import dev.usbdac.player.DefaultDataSourceOrigin
import dev.usbdac.player.DefaultSourcePlaybackExtension

/** Internal development registration. Only structurally admitted integer FLAC/ALAC candidate paths are attempted. */
@OptIn(UnstableApi::class)
class EssentialFormats(private val observation: dev.usbdac.media3.NativePcmObservationChannel? = null,
    additionalBackends: List<NativeAudioBackendRegistration> = emptyList(),
    private val periodLifetime: NativePeriodLifetime? = null) : DefaultSourcePlaybackExtension, dev.usbdac.media3.NativePreparationEvidenceSource, dev.usbdac.player.PlaybackRetirementRegistryConsumer, dev.usbdac.player.StockSourceRetirementConsumer, dev.usbdac.player.NativeEncodedPcmSelection, dev.usbdac.player.EncodedPcmCandidateProvider {
    private val usacEncoded = UsacEncodedCandidateProvider()
    private val adaptiveAc3 = AdaptiveAc3CandidateProvider()
    override fun bindEncodedPcmLifecycle(owner: dev.usbdac.player.EncodedPcmLifecycleOwner): Boolean {
        if (!usacEncoded.bindEncodedPcmLifecycle(owner)) return false
        if (!adaptiveAc3.bindEncodedPcmLifecycle(owner)) { usacEncoded.releaseEncodedPcmLifecycle(owner); return false }
        return true
    }
    override fun releaseEncodedPcmLifecycle(owner: dev.usbdac.player.EncodedPcmLifecycleOwner) { usacEncoded.releaseEncodedPcmLifecycle(owner); adaptiveAc3.releaseEncodedPcmLifecycle(owner) }
    override fun queryEncodedPcm(format: Format, route: dev.usbdac.player.PlaybackRouteSnapshot) = usacEncoded.queryEncodedPcm(format, route) ?: adaptiveAc3.queryEncodedPcm(format, route)
    override fun admitEncodedPcm(candidate: dev.usbdac.player.EncodedPcmCandidate, format: Format,
        stream: androidx.media3.exoplayer.source.SampleStream, periodId: MediaSource.MediaPeriodId,
        route: dev.usbdac.player.PlaybackRouteSnapshot, epoch: Long) =
        when (candidate.adapterId) {
            "ffmpeg-adaptive-ac3", "ffmpeg-adaptive-eac3" -> adaptiveAc3.admitEncodedPcm(candidate, format, stream, periodId, route, epoch)
            "libxaac-usac" -> usacEncoded.admitEncodedPcm(candidate, format, stream, periodId, route, epoch)
            else -> dev.usbdac.player.EncodedPcmAdmission.Unavailable("unknown_adapter")
        }
    override fun createEncodedPcmRenderer(admission: dev.usbdac.player.EncodedPcmAdmission.Accepted, sink: AudioSink,
        retirement: dev.usbdac.player.PlaybackRetirementRegistry?): Renderer = when (admission.candidate.adapterId) {
            "ffmpeg-adaptive-ac3", "ffmpeg-adaptive-eac3" -> adaptiveAc3.createEncodedPcmRenderer(admission, sink, retirement)
            "libxaac-usac" -> usacEncoded.createEncodedPcmRenderer(admission, sink, retirement)
            else -> throw IllegalArgumentException("Unknown encoded PCM adapter")
        }
    override fun discardEncodedPcmAdmission(admission: dev.usbdac.player.EncodedPcmAdmission.Accepted) =
        when (admission.candidate.adapterId) {
            "ffmpeg-adaptive-ac3", "ffmpeg-adaptive-eac3" -> adaptiveAc3.discardEncodedPcmAdmission(admission)
            "libxaac-usac" -> usacEncoded.discardEncodedPcmAdmission(admission)
            else -> throw IllegalArgumentException("Unknown encoded PCM adapter")
        }
    @Volatile private var admissionScope: dev.usbdac.player.BuiltinSourceAdmissionScope? = null
    @Synchronized internal fun bindBuiltinAdmission(scope: dev.usbdac.player.BuiltinSourceAdmissionScope) {
        check(admissionScope == null || admissionScope === scope); admissionScope = scope
    }
    @Volatile private var nativeEncodedRoute: dev.usbdac.player.PlaybackRouteProvider? = null
    @Synchronized override fun bindNativeEncodedPcm(provider: dev.usbdac.player.PlaybackRouteProvider) {
        check(nativeEncodedRoute == null || nativeEncodedRoute === provider) { "Playback route already bound" }
        nativeEncodedRoute = provider
    }
    @Volatile private var retirementRegistry: dev.usbdac.player.PlaybackRetirementRegistry? = null
    @Volatile private var stockSourceFactory: ((DataSource.Factory) -> MediaSource.Factory)? = null
    @Synchronized override fun bindStockSourceFactory(factory: (DataSource.Factory) -> MediaSource.Factory) {
        check(stockSourceFactory == null) { "Stock source factory already bound" }; stockSourceFactory = factory
    }
    @Synchronized override fun bindPlaybackRetirement(registry: dev.usbdac.player.PlaybackRetirementRegistry) {
        check(retirementRegistry == null || retirementRegistry === registry) { "Essential playback instance already bound" }
        retirementRegistry = registry
    }
    override fun bindPreparationOwner(occurrence: dev.usbdac.media3.NativePcmOccurrence, outerPeriodId: MediaSource.MediaPeriodId) {
        periodLifetime?.preparationEvidence()?.bindPreparationOwner(occurrence, outerPeriodId)
    }
    override fun preparationSnapshot(): dev.usbdac.media3.NativePreparationSnapshot? = periodLifetime?.preparationEvidence()?.preparationSnapshot()
    private val backends = (listOf(AacAdtsStreamRegistration(), AiffPcmRegistration(), AuPcmRegistration(), CafPcmRegistration(), TtaRegistration(), TakRegistration(), ApeRegistration(), AsfWmaRegistration(), Mpeg12Registration(), ShortenRegistration(), MusepackRegistration(), Riff64Registration(), AmrRegistration(), AtracRegistration(), AtracWaveRegistration(), SpeexRegistration(), RealAudioRegistration()) + additionalBackends).also { list ->
        require(list.all { it.id.isNotBlank() && it.id.length <= 128 } && list.map { it.id }.toSet().size == list.size)
    }
    override fun wrapSourceFactory(stock: MediaSource.Factory, dataSources: DataSource.Factory, onDecision: (dev.usbdac.player.SourceDecision) -> Unit): MediaSource.Factory =
        routingFactory(stock, dataSources, null, onDecision)
    override fun wrapSourceFactory(stock: MediaSource.Factory, dataSources: DataSource.Factory, origin: DefaultDataSourceOrigin,
        onDecision: (dev.usbdac.player.SourceDecision) -> Unit): MediaSource.Factory =
        routingFactory(stock, dataSources, origin.takeIf { it.authorizes(dataSources) }, onDecision)
    private fun routingFactory(stock: MediaSource.Factory, dataSources: DataSource.Factory, origin: DefaultDataSourceOrigin?,
        onDecision: (dev.usbdac.player.SourceDecision) -> Unit): MediaSource.Factory =
        object : MediaSource.Factory {
            override fun getSupportedTypes(): IntArray = stock.supportedTypes
            override fun setDrmSessionManagerProvider(provider: DrmSessionManagerProvider): MediaSource.Factory {
                stock.setDrmSessionManagerProvider(provider); return this
            }
            override fun setLoadErrorHandlingPolicy(policy: LoadErrorHandlingPolicy): MediaSource.Factory {
                stock.setLoadErrorHandlingPolicy(policy); return this
            }
            override fun setSubtitleParserFactory(factory: androidx.media3.extractor.text.SubtitleParser.Factory): MediaSource.Factory { stock.setSubtitleParserFactory(factory); return this }
            override fun setCmcdConfigurationFactory(factory: androidx.media3.exoplayer.upstream.CmcdConfiguration.Factory): MediaSource.Factory { stock.setCmcdConfigurationFactory(factory); return this }
            override fun experimentalParseSubtitlesDuringExtraction(value: Boolean): MediaSource.Factory { stock.experimentalParseSubtitlesDuringExtraction(value); return this }
            override fun experimentalSetCodecsToParseWithinGopSampleDependencies(value: Int): MediaSource.Factory { stock.experimentalSetCodecsToParseWithinGopSampleDependencies(value); return this }
            override fun createMediaSource(mediaItem: MediaItem): MediaSource {
                val local = requireNotNull(mediaItem.localConfiguration)
                val type = Util.inferContentTypeForUriAndMimeType(local.uri, local.mimeType)
                // Adaptive manifests and explicitly audiovisual items retain their stock source/timeline.
                if (type != C.CONTENT_TYPE_OTHER || MimeTypes.isVideo(local.mimeType)) return stock.createMediaSource(mediaItem)
                return RoutingMediaSource(mediaItem, dataSources, onDecision, observation, origin, backends,
                    periodLifetime, retirementRegistry, stockSourceFactory, nativeEncodedRoute, admissionScope)
            }
        }
    override fun createNativeRenderer(sink: AudioSink, onDecodedOutput: (String, String, Int) -> Unit): Renderer = NativeAudioRenderer(sink, onDecodedOutput, observation, backendAvailable = {
        try { System.loadLibrary("usbdac_formats"); true }
        catch (error: LinkageError) { throw IllegalStateException("Required essential native backend is missing", error) }
    }, retirementRegistry = retirementRegistry)
    override fun isNativeFormat(format: Format): Boolean = format.sampleMimeType == NativeSampleStream.MIME || format.sampleMimeType == NormalizedPcmSampleStream.MIME
    override fun isRendererRetired(renderer: Renderer): Boolean = when (renderer) {
        is NativeAudioRenderer -> renderer.isDecoderRetired()
        is UsacEncodedRenderer -> renderer.isDecoderRetired()
        is AdaptiveAc3Renderer -> renderer.isDecoderRetired()
        else -> false
    }
}
