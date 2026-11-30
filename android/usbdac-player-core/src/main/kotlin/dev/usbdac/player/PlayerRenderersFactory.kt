package dev.usbdac.player

import android.content.Context
import androidx.annotation.OptIn
import androidx.media3.common.util.UnstableApi
import androidx.media3.exoplayer.DefaultRenderersFactory
import androidx.media3.exoplayer.Renderer
import androidx.media3.exoplayer.audio.AudioSink
import androidx.media3.exoplayer.audio.DefaultAudioSink
import dev.usbdac.media3.OutputSource
import dev.usbdac.media3.UsbDacAudioSink

@OptIn(UnstableApi::class)
internal class PlayerRenderersFactory(context: Context, private val source: OutputSource?, private val onUnavailable: (() -> Unit)?, private val onConfigure: (androidx.media3.common.Format) -> Unit, private val extension: PlaybackExtension? = null, private val onDecoder: (String, String, Int) -> Unit = { _, _, _ -> }, private val digital: DigitalPlaybackComponent? = null, private val outputAudit: OutputFactoryAudit? = null, private val iecSource: IecSourceCoordinator? = null, private val onDigitalFailure: (String, () -> Boolean) -> Unit = { _, _ -> }, private val terminalTracker: NativeTerminalPositionTracker? = null, private val drainStartGate: NativeDrainStartGate? = null, private val onLayout: ((dev.usbdac.media3.PcmLayoutReport?) -> Unit)? = null,
    private val onNativeLayout: ((dev.usbdac.media3.NativePcmLayoutSnapshot?) -> Unit)? = null,
    private val onAudioTrackInitialized: ((AudioSink.AudioTrackConfig) -> Unit)? = null,
    private val onDsdEvidence: ((dev.usbdac.media3.DsdOccurrenceKey, DsdPlaybackEvidence?) -> Unit)? = null,
    private val onDsdConversion: ((dev.usbdac.media3.DsdOccurrenceKey, dev.usbdac.media3.DsdConvertedPcmSnapshot?) -> Unit)? = null,
    private val retirement: PlaybackRetirementRegistry? = null,
    private val drmController: PlayerOutputController? = null,
    private val rolloverController: PlayerOutputController? = drmController,
    private val protectedOnlyUsb: Boolean = false,
    private val widevinePolicy: PlatformWidevinePcmPolicy = PlatformWidevinePcmPolicy(),
    private val onDrmAndroidFallback: () -> Unit = {},
    private val boundaryPlayIntent: () -> Boolean = { false },
    private val drmVisits: PlatformDrmSelectedVisitTracker? = null,
    private val encodedRoutes: PlaybackRouteProvider? = null,
    private val onDrmReport: (PlatformDrmPlaybackReport, PlatformDrmReportContext) -> Unit = { _, _ -> },
    private val configured: ConfiguredOutputCoordinator? = null,
    private val onConfiguredCheckpoint: ((Long, Long, ConfiguredSignalPhysicalFacts?, Boolean) -> Unit)? = null,
    private val onConfiguredLegChanged: (Boolean) -> Unit = {},
    private val onConfiguredEncodedPeriod: (ConfiguredEncodedOccurrence?) -> Unit = {},
    private val onConfiguredPcmConfigure: (androidx.media3.common.Format) -> Unit = {},
    private val onConfiguredPcmTrack: (AudioSink.AudioTrackConfig) -> Unit = {},
    private val initialAudioAttributes: androidx.media3.common.AudioAttributes = androidx.media3.common.AudioAttributes.DEFAULT,
    private val pcmEndpointFactory: PcmContinuationEndpointFactory? = null,
    private val configuredProtectedPolicy: ConfiguredProtectedPcmPolicy? = null,
    private val onStockEncodedBlocked: ((() -> Boolean) -> Unit) = {},
    private val configurePlatformRenderer: (LayoutMediaCodecAudioRenderer) -> Unit = {}) : DefaultRenderersFactory(context) {
    private val stockEncodedGuard = if (configuredProtectedPolicy != null && source == null && digital == null)
        ConfiguredStockEncodedGuard(onStockEncodedBlocked) else null
    private val digitalLease = SinkLease()
    private val digitalBridge = RouterDigitalLeaseBridge(digitalLease)
    private val sourceLayouts = PcmSourceLayoutRegistry()
    private var protectedAndroidObserver: ObservedAndroidAudioOutputProvider? = null
    private var floatOutput = false
    private var playbackParams = false
    private fun platformAndroidSink(context: Context, enableFloat: Boolean = true, capture: ((ObservedAndroidAudioOutputProvider) -> Unit)? = null): AudioSink {
        val original = androidx.media3.exoplayer.audio.AudioTrackAudioOutputProvider.Builder(context).build()
        val routeObserver = ObservedAndroidAudioOutputProvider(original) { }
        capture?.invoke(routeObserver)
        val guarded = stockEncodedGuard?.wrap(routeObserver, routeObserver) ?: routeObserver
        val observed = retirement?.let { RetirementAudioOutputProviders(it, guarded) }
        val builder = DefaultAudioSink.Builder(context)
            .setAudioOutputProvider(observed?.initial ?: guarded)
            .setEnableFloatOutput(enableFloat)
            .setEnableAudioOutputPlaybackParameters(playbackParams)
        val sink = builder.build()
        return if (retirement == null) sink else RetirementAudioSink(sink, retirement.register("AUDIO_SINK"))
    }
    private fun platformStockSink(context: Context, direct: AudioSink): AudioSink {
        if (protectedOnlyUsb) {
            val controller = checkNotNull(drmController)
            val observer = checkNotNull(protectedAndroidObserver)
            val usb = PolicyAudioSink(UsbDacAudioSink(controller), false, onUnavailable, sourceLayouts, onLayout, onAudioTrackInitialized, onConfigure)
            return PlatformDrmPcmRoutingSink(usb, { direct to observer }, controller, widevinePolicy,
                onDrmAndroidFallback, onConfigure, onDrmReport,
                initialAndroid = true,
                pcmEndpointFactory = pcmEndpointFactory, configuredProtectedPolicy = configuredProtectedPolicy)
        }
        if (source == null && !digitalOwnsPcm || digital is IecCustomPlaybackComponent) return direct
        return PlatformDrmPcmRoutingSink(direct, {
            outputAudit?.beforeFactory(OutputFactoryAudit.Factory.ANDROID_AUDIO_OUTPUT)
            var observer: ObservedAndroidAudioOutputProvider? = null
            val android = platformAndroidSink(context) { observer = it }
            android to checkNotNull(observer)
        }, drmController, widevinePolicy, onDrmAndroidFallback, onConfigure, onDrmReport, pcmEndpointFactory = pcmEndpointFactory,
            configuredProtectedPolicy = configuredProtectedPolicy)
    }
    private val mixedDigital: Boolean get() = digital != null && extension != null && digital is PerItemDigitalRouting && digital !is IecCustomPlaybackComponent
    private val digitalOwnsPcm: Boolean get() = (digital as? PerItemDigitalRouting)?.ownsPcm == true
    private fun reportDigitalFailure(reason: String) {
        val key = digitalBridge.ownedConfiguration()
        onDigitalFailure(reason) { if (key != null) digitalBridge.isOwnedConfiguration(key) else iecSource != null }
    }
    override fun buildAudioSink(context: Context, enableFloatOutput: Boolean, enableAudioTrackPlaybackParams: Boolean): AudioSink {
        floatOutput = enableFloatOutput; playbackParams = enableAudioTrackPlaybackParams
        if (digital != null && (!mixedDigital || digitalOwnsPcm)) {
            retirement?.register("AUDIO_SINK")?.unknown("digital sink lifecycle is not instrumented")
            iecSource?.bindRouter(digitalBridge)
            outputAudit?.beforeFactory(OutputFactoryAudit.Factory.DIGITAL_OUTPUT)
            val sink = digital.createSink(context, digitalBridge, onUnavailable ?: {}, ::reportDigitalFailure)
            if (digitalOwnsPcm) return PolicyAudioSink(sink, false, null, sourceLayouts, onLayout, onAudioTrackInitialized, onConfigure)
            return object : androidx.media3.exoplayer.audio.ForwardingAudioSink(sink), dev.usbdac.media3.PcmLayoutSink {
                override fun configure(config: AudioSink.AudioSinkConfig) { super.configure(config); onConfigure(config.format) }
                override fun supportsPcmLayout(format: androidx.media3.common.Format, layout: dev.usbdac.media3.PcmLayoutDescriptor) =
                    (sink as? dev.usbdac.media3.PcmLayoutSink)?.supportsPcmLayout(format, layout) == true
                override fun configurePcmLayout(config: AudioSink.AudioSinkConfig, layout: dev.usbdac.media3.PcmLayoutDescriptor) {
                    val target = sink as? dev.usbdac.media3.PcmLayoutSink ?: throw AudioSink.ConfigurationException("PCM layout unsupported", config.format)
                    target.configurePcmLayout(config, layout); onConfigure(config.format)
                }
            }
        }
        var providers: RetirementAudioOutputProviders? = null
        var androidObserver: ObservedAndroidAudioOutputProvider? = null
        val sink = if (source != null) {
            outputAudit?.beforeFactory(OutputFactoryAudit.Factory.SUPPLIED_PCM)
            UsbDacAudioSink(source)
        } else {
            outputAudit?.beforeFactory(OutputFactoryAudit.Factory.ANDROID_AUDIO_OUTPUT)
            if (rolloverController != null && (extension is DsdPlaybackComponent || protectedOnlyUsb))
                platformAndroidSink(context, enableFloatOutput) { androidObserver = it; if (protectedOnlyUsb) protectedAndroidObserver = it }
            else if (stockEncodedGuard != null) platformAndroidSink(context, enableFloatOutput)
            else if (retirement == null) super.buildAudioSink(context, enableFloatOutput, enableAudioTrackPlaybackParams)!!
            else {
                val providerAttempt = retirement.register("AUDIO_PROVIDER_CONSTRUCTION")
                val observed = try {
                    val original = androidx.media3.exoplayer.audio.AudioTrackAudioOutputProvider.Builder(context).build()
                    RetirementAudioOutputProviders(retirement, original)
                } catch (error: Throwable) {
                    providerAttempt.unknown("provider construction disposition unknown: ${error.javaClass.simpleName}"); throw error
                }
                providerAttempt.releaseRequested(); providerAttempt.quiescent(); providers = observed
                val sinkTicket = retirement.register("AUDIO_SINK")
                val stock = try { DefaultAudioSink.Builder(context).setAudioOutputProvider(observed.initial)
                    .setEnableFloatOutput(enableFloatOutput)
                    .setEnableAudioOutputPlaybackParameters(enableAudioTrackPlaybackParams).build() }
                catch (error: Throwable) { sinkTicket.unknown("sink construction disposition unknown: ${error.javaClass.simpleName}"); throw error }
                RetirementAudioSink(stock, sinkTicket)
            }
        }
        val observer = androidObserver
        val routed = if (observer != null) AndroidContinuityAudioSink(sink, observer, checkNotNull(rolloverController)) else sink
        val wrapped = if (source != null && retirement != null)
            RetirementPolicyAudioSink(routed, false, onUnavailable, sourceLayouts, onLayout, onAudioTrackInitialized, onConfigure, retirement.register("AUDIO_SINK"))
        else PolicyAudioSink(routed, source == null, onUnavailable, sourceLayouts, onLayout, onAudioTrackInitialized, onConfigure,
            stockEncodedGuard = if (source == null) stockEncodedGuard else null)
        providers?.let(wrapped::bindRetirementProviders)
        return wrapped
    }
    override fun buildAudioRenderers(context: Context, extensionRendererMode: Int,
        mediaCodecSelector: androidx.media3.exoplayer.mediacodec.MediaCodecSelector, enableDecoderFallback: Boolean,
        audioSink: AudioSink, eventHandler: android.os.Handler,
        eventListener: androidx.media3.exoplayer.audio.AudioRendererEventListener, out: java.util.ArrayList<androidx.media3.exoplayer.Renderer>) {
        val makeConfigured = object : ConfiguredRendererFactory {
          override fun prepareSink(leg: ConfiguredOutputLeg, lease: SinkLease, binding: PcmEndpointBinding?): PreparedConfiguredSink {
            val bridge = RouterDigitalLeaseBridge(lease)
            (leg as? CoreConfiguredIecLeg)?.bindBridge(bridge)
            if (!leg.carriesEncoded) (leg.component as? ConfiguredPcmBridgeBinding)?.bindPcmBridge(bridge, onUnavailable ?: {}, { reason ->
                val owner = bridge.captureOwner()
                onDigitalFailure(reason) { owner != null && bridge.isOwner(owner) }
            })
            val endpoint = if (!leg.carriesEncoded && binding != null)
                (leg.component as? ConfiguredPcmContinuationEndpointProvider)?.pcmEndpointFactory()?.create(binding) else null
            val raw = if (endpoint != null) endpoint.audioSink else leg.component.createSink(context, bridge, onUnavailable ?: {}, { reason ->
                val owner = bridge.captureOwner()
                onDigitalFailure(reason) { owner != null && bridge.isOwner(owner) }
            })
            val policySink = if (leg.carriesEncoded) raw else PolicyAudioSink(raw, false, null, sourceLayouts, onLayout, null, onConfiguredPcmConfigure,
                configuredFacts = endpoint?.let { selectedEndpoint -> { visit, revision -> selectedEndpoint.captureSignalFacts(visit, revision) } })
            val routed = if (!leg.carriesEncoded && endpoint != null && binding != null &&
                configuredProtectedPolicy?.target == ConfiguredProtectedTarget.SELECTED_DIGITAL)
                ConfiguredProtectedPcmGate(policySink, binding) else policySink
            val trackListener: (AudioSink.AudioTrackConfig) -> Unit = { value ->
                onAudioTrackInitialized?.invoke(value)
                if (!leg.carriesEncoded) onConfiguredPcmTrack(value)
            }
            val sink = LeaseAudioSink(routed, lease, bridge, trackListener)
            return object : PreparedConfiguredSink {
                override val sink = sink
                override val leg = leg
                override fun preparationCurrent() = binding?.isPreparationCurrent() ?: true
                override fun commitActivation(binding: PcmPlaybackBinding) { sink.bindPcmPlayback(binding) }
                override fun retirementProved() = endpoint?.retirement()?.status()?.let { it == PlayerAndroidRetirementState.RELEASED } ?: true
                override fun close() { sink.release() }
            }
          }
          override fun createNativeRenderer(prepared: PreparedConfiguredSink): Renderer =
              checkNotNull(extension).createNativeRenderer(prepared.sink, onDecoder)
          override fun createStockRenderer(prepared: PreparedConfiguredSink): Renderer {
            val sink = prepared.sink
            val leg = prepared.leg
            return if (!leg.carriesEncoded) LayoutMediaCodecAudioRenderer(context, mediaCodecSelector, enableDecoderFallback,
                    eventHandler, eventListener, sink, sourceLayouts, widevinePolicy, drmVisits).also(configurePlatformRenderer)
                else leg.component.createRenderer(context, mediaCodecSelector, eventHandler, eventListener, sink)
          }
        }
        val startIndex = out.size
        var releaseEncoded: () -> Unit = {}
        var encodedOwnershipTransferred = false
        try {
        if (digital != null && !mixedDigital) {
            val encodedSink = LeaseAudioSink(audioSink, digitalLease, digitalBridge, onAudioTrackInitialized)
            val encoded = if (digitalOwnsPcm) LayoutMediaCodecAudioRenderer(context, mediaCodecSelector, enableDecoderFallback,
                eventHandler, eventListener, encodedSink, sourceLayouts, widevinePolicy, drmVisits)
                else digital.createRenderer(context, mediaCodecSelector, eventHandler, eventListener, encodedSink)
            val androidSink = LeaseAudioSink(platformAndroidSink(context), digitalLease, null, onAudioTrackInitialized)
            val stock = LayoutMediaCodecAudioRenderer(context, mediaCodecSelector, enableDecoderFallback,
                eventHandler, eventListener, androidSink, sourceLayouts, widevinePolicy, drmVisits)
            configurePlatformRenderer(stock)
            out.add(AudioRendererRouter(stock, null, androidSink, null, digitalLease, { false }, sourceLayouts = sourceLayouts,
                digital = encoded, digitalSink = encodedSink, isDigital = { true }, boundaryPlayIntent = boundaryPlayIntent, nativeRetired = { true }))
            return
        }
        val component = extension
        if (component == null) {
            val lease = SinkLease()
            val sink = LeaseAudioSink(platformStockSink(context, audioSink), lease)
            val renderer = LayoutMediaCodecAudioRenderer(context, mediaCodecSelector, enableDecoderFallback, eventHandler, eventListener, sink, sourceLayouts, widevinePolicy, drmVisits)
            configurePlatformRenderer(renderer)
            out.add(AudioRendererRouter(renderer, null, sink, null, lease, { false }, sourceLayouts = sourceLayouts, boundaryPlayIntent = boundaryPlayIntent, rolloverController = rolloverController, configured = configured, onConfiguredCheckpoint = onConfiguredCheckpoint, onConfiguredLegChanged = onConfiguredLegChanged, onConfiguredEncodedPeriod = onConfiguredEncodedPeriod, configuredRenderer = makeConfigured, initialAudioAttributes = initialAudioAttributes, configuredProtectedPolicy = configuredProtectedPolicy, nativeRetired = { true }))
            return
        }
        val encodedComponent = component as? EncodedPcmCandidateProvider
        val encodedOwner = encodedComponent?.let { provider ->
            val owner = EncodedPcmLifecycleOwner()
            try { if (provider.bindEncodedPcmLifecycle(owner)) owner else { owner.revoke(); null } }
            catch (failure: Throwable) { owner.revoke(); throw failure }
        }
        if (encodedOwner != null && encodedComponent != null) {
            val once = java.util.concurrent.atomic.AtomicBoolean(false)
            releaseEncoded = { if (once.compareAndSet(false, true)) {
                try { encodedComponent.releaseEncodedPcmLifecycle(encodedOwner) } finally { encodedOwner.revoke() }
            } }
        }
        val lease = if(mixedDigital) digitalLease else SinkLease()
        val stockSink = LeaseAudioSink(platformStockSink(context, audioSink), lease, if (digitalOwnsPcm) digitalBridge else null, if (digitalOwnsPcm) onAudioTrackInitialized else null)
        val nativePcmSink = if (digitalOwnsPcm) audioSink else platformStockSink(context, buildAudioSink(context, floatOutput, playbackParams))
        val otherSink = LeaseAudioSink(nativePcmSink, lease,
            if (digitalOwnsPcm) digitalBridge else null, if (digitalOwnsPcm) onAudioTrackInitialized else null)
        val stock = LayoutMediaCodecAudioRenderer(context, mediaCodecSelector, enableDecoderFallback, eventHandler, eventListener, stockSink, sourceLayouts, widevinePolicy, drmVisits)
        configurePlatformRenderer(stock)
        val native = component.createNativeRenderer(otherSink, onDecoder)
        val dsdComponent = component as? DsdPlaybackComponent
        val dsdOutput = dsdComponent?.let { RouterDsdOutput(lease, rolloverController?.playerDsdBinding) }
        val dsdRenderer = if (dsdComponent != null) dsdComponent.createDsdRenderer(context, checkNotNull(dsdOutput)) else null
        if(mixedDigital && !digitalOwnsPcm) {
            val componentDigital=checkNotNull(digital)
            val route = componentDigital as PerItemDigitalRouting
            val rawDigital = componentDigital.createSink(context,digitalBridge,onUnavailable?:{},::reportDigitalFailure)
            val reported = object:androidx.media3.exoplayer.audio.ForwardingAudioSink(rawDigital) {
                override fun configure(config:AudioSink.AudioSinkConfig) { super.configure(config); onConfigure(config.format) }
            }
            val encodedSink=LeaseAudioSink(reported,lease,digitalBridge,onAudioTrackInitialized)
            val encodedRenderer=componentDigital.createRenderer(context,mediaCodecSelector,eventHandler,eventListener,encodedSink)
            out.add(AudioRendererRouter(stock,native,stockSink,otherSink,lease,
                component::isNativeFormat,terminalTracker,drainStartGate,component as? dev.usbdac.media3.NativePreparationEvidenceSource,
                sourceLayouts,onNativeLayout,digital=encodedRenderer,digitalSink=encodedSink,isDigital=route::isEncodedCandidate,
                dsd=dsdRenderer, dsdOutput=dsdOutput, isDsd={ dsdComponent?.isDsdFormat(it) == true },
                dsdRetired={ dsdRenderer == null || dsdComponent?.isDsdRendererRetired(dsdRenderer) == true }, onDsdEvidence=onDsdEvidence, onDsdConversion=onDsdConversion, boundaryPlayIntent=boundaryPlayIntent,
                encodedProvider = component as? EncodedPcmCandidateProvider, encodedRoutes = encodedRoutes, encodedRetirement = retirement, encodedVisits = drmVisits,
                encodedRendererRetired = component::isRendererRetired, releaseEncodedOwner = releaseEncoded, rolloverController = rolloverController, configured = configured, onConfiguredCheckpoint = onConfiguredCheckpoint, onConfiguredLegChanged = onConfiguredLegChanged, onConfiguredEncodedPeriod = onConfiguredEncodedPeriod, configuredRenderer = makeConfigured, initialAudioAttributes = initialAudioAttributes, configuredProtectedPolicy = configuredProtectedPolicy) { component.isRendererRetired(native) })
            encodedOwnershipTransferred = true
            return
        }
        out.add(AudioRendererRouter(stock, native, stockSink, otherSink, lease,
            component::isNativeFormat, terminalTracker, drainStartGate, component as? dev.usbdac.media3.NativePreparationEvidenceSource, sourceLayouts, onNativeLayout,
            dsd=dsdRenderer, dsdOutput=dsdOutput, isDsd={ dsdComponent?.isDsdFormat(it) == true },
            dsdRetired={ dsdRenderer == null || dsdComponent?.isDsdRendererRetired(dsdRenderer) == true }, onDsdEvidence=onDsdEvidence, onDsdConversion=onDsdConversion, boundaryPlayIntent=boundaryPlayIntent,
            encodedProvider = component as? EncodedPcmCandidateProvider, encodedRoutes = encodedRoutes, encodedRetirement = retirement, encodedVisits = drmVisits,
            encodedRendererRetired = component::isRendererRetired, releaseEncodedOwner = releaseEncoded, rolloverController = rolloverController, configured = configured, onConfiguredCheckpoint = onConfiguredCheckpoint, onConfiguredLegChanged = onConfiguredLegChanged, onConfiguredEncodedPeriod = onConfiguredEncodedPeriod, configuredRenderer = makeConfigured, initialAudioAttributes = initialAudioAttributes, configuredProtectedPolicy = configuredProtectedPolicy) { component.isRendererRetired(native) })
        encodedOwnershipTransferred = true
        } catch (failure: Throwable) {
            if (!encodedOwnershipTransferred) releaseEncoded()
            throw failure
        } finally {
            val registry = retirement
            if (registry != null) for (index in startIndex until out.size) {
                val ticket = registry.register("AUDIO_RENDERER")
                out[index] = RetirementRenderer(out[index], ticket)
            }
        }
    }

}
