package dev.usbdac.player

import android.content.Context
import android.os.Handler
import android.os.Looper
import androidx.annotation.OptIn
import androidx.media3.common.AudioAttributes
import androidx.media3.common.C
import androidx.media3.common.Player
import androidx.media3.common.util.UnstableApi
import androidx.media3.datasource.DataSource
import androidx.media3.datasource.DefaultDataSource
import androidx.media3.exoplayer.ExoPlayer
import androidx.media3.exoplayer.source.DefaultMediaSourceFactory
import androidx.media3.exoplayer.source.MediaSource
import dev.usbdac.DacEvent
import dev.usbdac.OutputPolicy
import dev.usbdac.media3.DacVolumePlayer
import dev.usbdac.media3.OutputSource
import kotlinx.coroutines.*
import kotlinx.coroutines.flow.*

internal fun validateOutputComponents(hasDigital: Boolean, hasNative: Boolean, hasSupplied: Boolean, hasSdk: Boolean, hasIec: Boolean = false) {
    require(!hasDigital || hasNative && !hasIec || (!hasSupplied && !hasSdk && (!hasNative || hasIec))) {
        "Digital output cannot be combined with native, supplied or SDK output in this milestone"
    }
}

@OptIn(UnstableApi::class, FlowPreview::class)
object UsbDacPlayer {
    class Builder(private val context: Context) {
        fun applicationContext(): Context = context.applicationContext
        internal var selectorFactory: (Context, OutputPolicy) -> dev.usbdac.OutputSelector = { context, policy -> dev.usbdac.OutputSelector(context, policy) }
        private var configuredFactory: ((Context, Handler) -> ConfiguredOutputCoordinator)? = null
        private var configuredProtectedUsbPolicy: OutputPolicy? = null
        private var captureConfiguredIecSource = false
        private var configuredProtectedPolicy: ConfiguredProtectedPcmPolicy? = null
        private var configuredSignalIntent: ConfiguredSignalIntent? = null
        private var configuredInstalled = false
        private var configuredMediaItemTransform: ((androidx.media3.common.MediaItem) -> androidx.media3.common.MediaItem)? = null
        private var outputConfigurationTouched = false
        private fun requireUnconfigured() { check(!configuredInstalled) { "Configured playback owns output and format selection" }; outputConfigurationTouched = true }
        /** Installs the complete standard binding atomically. */
        fun installConfiguredPlayback(component: PlaybackExtension, pcmPolicy: OutputPolicy?,
            coordinator: ((Context, Handler) -> ConfiguredOutputCoordinator)? = null,
            mediaItemTransform: ((androidx.media3.common.MediaItem) -> androidx.media3.common.MediaItem)? = null,
            provider: androidx.media3.exoplayer.drm.DrmSessionManagerProvider? = null,
            protectedPolicy: PlatformWidevinePcmPolicy? = null, protectedUsbPolicy: OutputPolicy? = null,
            captureIecSource: Boolean = false) = apply {
            check(!configuredInstalled && !outputConfigurationTouched && source == null && sdkPolicy == null && extension == null && digital == null && installedIec == null) {
                "Configured playback conflicts with existing output or extension"
            }
            check(drmProvider == null) { "Configured playback conflicts with a supplied DRM provider" }
            extension = component; sdkPolicy = pcmPolicy; configuredFactory = coordinator
            require(protectedUsbPolicy == null || pcmPolicy == null)
            configuredProtectedUsbPolicy = protectedUsbPolicy; captureConfiguredIecSource = captureIecSource
            configuredMediaItemTransform = mediaItemTransform; drmProvider = provider
            if (protectedPolicy != null) widevinePcmPolicy = protectedPolicy.copy(directAudioMimeTypes = protectedPolicy.directAudioMimeTypes.toSet())
            configuredInstalled = true
        }
        @androidx.annotation.RestrictTo(androidx.annotation.RestrictTo.Scope.LIBRARY_GROUP)
        fun installConfiguredProtectedPolicy(policy: ConfiguredProtectedPcmPolicy) = apply {
            check(configuredInstalled && configuredProtectedPolicy == null)
            configuredProtectedPolicy = policy.copy(restrictedMimeTypes = java.util.Collections.unmodifiableSet(policy.restrictedMimeTypes.toSet()))
        }
        @androidx.annotation.RestrictTo(androidx.annotation.RestrictTo.Scope.LIBRARY_GROUP)
        fun installConfiguredSignalIntent(intent: ConfiguredSignalIntent) = apply {
            check(configuredInstalled && configuredSignalIntent == null); configuredSignalIntent = intent
        }
        private var source: OutputSource? = null
        private var pcmProfile: dev.passage.profiles.PlayerPcmProfileBinding? = null
        /** Explicitly processes Player-owned PCM before its selected output conversion. */
        fun setPcmProfile(binding: dev.passage.profiles.PlayerPcmProfileBinding) = apply { check(pcmProfile == null); pcmProfile = binding }
        private var retirementCommands: PlaybackCommandRetirementAuthority? = null
        private var sdkPolicy: OutputPolicy? = null
        private var dataSourceFactory: DataSource.Factory = DefaultDataSource.Factory(context)
        private var defaultDataSourceOrigin: DefaultDataSourceOrigin? = DefaultDataSourceOrigin(dataSourceFactory)
        private var looper: Looper = Looper.getMainLooper()
        private var enginePolicy = EnginePolicy()
        private var widevinePcmPolicy = PlatformWidevinePcmPolicy()
        private var drmProvider: androidx.media3.exoplayer.drm.DrmSessionManagerProvider? = null
        private var wakeMode = C.WAKE_MODE_NONE
        private var extension: PlaybackExtension? = null
        private var digital: DigitalPlaybackComponent? = null
        private var installedIec: IecCustomPlaybackComponent? = null
        private var outputAudit: OutputFactoryAudit? = null
        private var iecStableFacts: (() -> IecStableRoute?)? = null
        private var permissionCallback: ((dev.usbdac.DacDeviceInfo, (Boolean) -> Unit) -> Unit)? = null
        fun setAndroidPcmOutput() = apply { requireUnconfigured(); source = null; sdkPolicy = null }
        fun setSdkOutputPolicy(policy: OutputPolicy) = apply { requireUnconfigured(); source = null; sdkPolicy = policy }
        /** Installs the host command/callback authority and an owned playback Looper. */
        fun setRetirementCommandAuthority(authority: PlaybackCommandRetirementAuthority) = apply { retirementCommands = authority }
        fun setPcmOutputSource(source: OutputSource) = apply { requireUnconfigured(); this.source = source; sdkPolicy = null }
        fun setDataSourceFactory(factory: DataSource.Factory) = apply { dataSourceFactory = factory; defaultDataSourceOrigin = null }
        fun setLooper(looper: Looper) = apply { this.looper = looper }
        fun setPermissionCallback(callback: (dev.usbdac.DacDeviceInfo, (Boolean) -> Unit) -> Unit) = apply { permissionCallback = callback }
        fun setPlaybackExtension(component: PlaybackExtension) = apply { requireUnconfigured(); extension = component }
        fun setDigitalPlaybackComponent(component: DigitalPlaybackComponent) = apply { requireUnconfigured(); digital = component }
        /** Installation is inert; explicit selection plus the frozen enabled policy is required. */
        fun installIecComponent(component: IecCustomPlaybackComponent) = apply { requireUnconfigured(); installedIec = component }
        fun selectInstalledIec() = apply { requireUnconfigured(); digital = checkNotNull(installedIec) { "IEC component is not installed" } }
        fun setOutputFactoryAudit(audit: OutputFactoryAudit) = apply { outputAudit = audit }
        fun setIecStableRouteFacts(facts: () -> IecStableRoute?) = apply { iecStableFacts = facts }
        fun setWakeMode(mode: Int) = apply { wakeMode = mode }
        fun setEnginePolicy(policy: EnginePolicy) = apply { enginePolicy = policy }
        fun setPlatformWidevinePcmPolicy(policy: PlatformWidevinePcmPolicy) = apply {
            check(!configuredInstalled) { "Configured playback owns DRM policy" }
            widevinePcmPolicy = policy.copy(directAudioMimeTypes = policy.directAudioMimeTypes.toSet())
        }
        fun setDrmSessionManagerProvider(provider: androidx.media3.exoplayer.drm.DrmSessionManagerProvider) = apply { check(!configuredInstalled) { "Configured playback owns DRM provider" }; drmProvider = provider }
        fun build(): UsbDacPlayback {
            check(Looper.myLooper() == looper) { "Build must run on the application looper" }
            val iec=digital as? IecCustomPlaybackComponent
            validateOutputComponents(digital != null, extension != null, source != null, sdkPolicy != null, iec != null)
            if (digital != null && extension != null && iec == null) {
                val routing = digital as? PerItemDigitalRouting
                require(routing?.supportsMixedPcmRouting == true) { "Digital component cannot arbitrate encoded and PCM routes" }
                require(routing?.ownsPcm != true || (source == null && sdkPolicy == null)) { "Digital PCM cannot share a selected PCM output owner" }
            }
            val frozenPolicy=enginePolicy.copy(customIec=enginePolicy.customIec.copy(codecs=java.util.Collections.unmodifiableSet(enginePolicy.customIec.codecs.toSet())))
            val iecPolicyState=java.util.concurrent.atomic.AtomicReference(frozenPolicy.customIec)
            if(iec!=null) require(frozenPolicy.customIec.enabled && iec.iecRequest.codec.name in frozenPolicy.customIec.codecs) { "IEC policy disabled" }
            val routeMonitor=iec?.let { component -> IecRouteMonitor(context.applicationContext,component.iecRequest,
                { iecPolicyState.get() }, { iecStableFacts?.invoke() }, Handler(looper)) }
            val iecSource=if(iec!=null) try {
                val authority=IecCoreAuthority.issue(frozenPolicy,iec.iecRequest,android.os.SystemClock.elapsedRealtime(),{ requireNotNull(routeMonitor).refresh() },requireNotNull(routeMonitor)::snapshot)
                IecSourceCoordinator(IecLifecycle(authority)).also { iec.bindCore(authority,it) }
            } catch(error: Throwable) { routeMonitor?.close(); digital?.close(); throw error } else null
            var pendingProtectedRetirement: ProtectedUsbRetirementOwner? = null
            var pendingConfigured: ConfiguredOutputCoordinator? = null
            var pendingScope: CoroutineScope? = null
            var pendingBinding: PlayerExtensionBinding? = null
            var pendingPlayer: ExoPlayer? = null
            var pendingActive: java.util.concurrent.atomic.AtomicBoolean? = null
            var pendingRetirement: PlaybackRetirementRegistry? = null
            var pendingPlaybackLooper: OwnedPlaybackLooper? = null
            try {
            if (sdkPolicy != null) outputAudit?.beforeFactory(OutputFactoryAudit.Factory.SDK_SELECTOR)
            if (digital != null) outputAudit?.beforeFactory(OutputFactoryAudit.Factory.DIGITAL_OUTPUT)
            if (source == null && sdkPolicy == null && digital == null) outputAudit?.beforeFactory(OutputFactoryAudit.Factory.ANDROID_AUDIO_OUTPUT)
            outputAudit?.verifyComposition(source, extension)
            val selectedSpecification = extension?.takeIf { digital == null || iec == null }
            val binding = (selectedSpecification as? PlayerScopedPlaybackExtension)?.bindForPlayer()
            pendingBinding = binding
            val selectedExtension = binding?.extension ?: selectedSpecification
            val sourceAdmission = SourceStreamAdmissionIssuer()
            val builtinSourceAdmission = BuiltinSourceAdmissionComposition(sourceAdmission).bind(selectedExtension)
            val routeMode = when {
                iec != null -> PlaybackRouteMode.IEC
                digital != null && selectedExtension != null -> PlaybackRouteMode.MIXED_DIGITAL
                digital != null -> PlaybackRouteMode.ENCODED
                source != null -> PlaybackRouteMode.SUPPLIED_PCM
                sdkPolicy != null -> PlaybackRouteMode.SDK_PCM
                else -> PlaybackRouteMode.ANDROID_PCM
            }
            val routeState = PlaybackRouteState(routeMode, source, sdkPolicy, iecSource)
            if (binding != null) (selectedExtension as? NativeEncodedPcmSelection)?.bindNativeEncodedPcm(
                routeState)
            val retirement = PlaybackRetirementRegistry(PlaybackRetirementIds.next())
            pendingRetirement = retirement
            val releaseTicket = retirement.register("PLAYER_RELEASE")
            val cleanupTicket = retirement.register("CLEANUP_CALLS")
            if (retirementCommands == null) retirement.fixed("COMMAND_CALLBACKS", PlaybackParticipantState.UNKNOWN, "command and callback quiescence not instrumented")
            else retirementCommands?.bindCommandTicket(retirement.register("COMMAND_CALLBACKS"))
            // The stock source root is registered by StockSourceRetirement below.
            val rendererRoot = retirement.register("RENDERER_SINK")
            val suppliedRetirement = source as? PlaybackRetirementRegistryConsumer
            val protectedRetirement = if (configuredProtectedUsbPolicy != null) ProtectedUsbRetirementOwner(retirement).also { pendingProtectedRetirement = it } else null
            val audioRoot = if (protectedRetirement != null) null else if (suppliedRetirement != null) { suppliedRetirement.bindPlaybackRetirement(retirement); null }
                else if (source == null && sdkPolicy == null && digital == null && configuredProtectedUsbPolicy == null) retirement.register("AUDIO_OUTPUT")
                else { retirement.fixed("AUDIO_OUTPUT", PlaybackParticipantState.UNKNOWN, "output release authority not installed"); null }
            val ownedPlaybackLooper = if (retirementCommands != null) OwnedPlaybackLooper(retirement, checkNotNull(retirementCommands).readyPlaybackThread()).also { pendingPlaybackLooper = it } else {
                retirement.fixed("PLAYBACK_LOOP", PlaybackParticipantState.UNKNOWN, "playback loop termination authority not installed"); null
            }
            val bindingTicket = if (binding == null) retirement.fixed("EXTENSION_BINDING", PlaybackParticipantState.NOT_APPLICABLE)
                else retirement.register("EXTENSION_BINDING")
            if (binding != null) {
                (selectedExtension as? PlaybackRetirementRegistryConsumer)?.bindPlaybackRetirement(retirement)
                (selectedExtension as? PlaybackRetirementBindingConsumer)?.bindBindingRetirement(bindingTicket)
            }
            if (binding != null) outputAudit?.verifyBoundComposition(checkNotNull(selectedSpecification), binding, checkNotNull(selectedExtension))
            val scope = CoroutineScope(SupervisorJob() + Dispatchers.Main.immediate)
            pendingScope=scope
            val controller = sdkPolicy?.let { PlayerOutputController(context.applicationContext, it, scope, selectorFactory, routeState) }
            pcmProfile?.let { checkNotNull(controller) { "A PCM profile requires the SDK-selected output" }.installPcmProfile(it) }
            // Original DSD needs a logical owner even when ordinary PCM remains Android-managed.
            val protectedController = controller ?: configuredProtectedUsbPolicy?.let {
                PlayerOutputController(context.applicationContext, it, scope, selectorFactory, null)
            }
            if (protectedRetirement != null) checkNotNull(protectedController).bindProtectedRetirement(protectedRetirement)
            val continuityController = protectedController ?: if (selectedExtension is DsdPlaybackComponent)
                PlayerOutputController(context.applicationContext, dev.usbdac.OutputPolicy(), scope, selectorFactory, routeState) else null
            continuityController?.bindOriginalOwnerRetirement(retirement)
            val output = controller ?: source
            val pcmMode = if (controller != null) "SDK" else if (source != null) "SUPPLIED" else "ANDROID"
            val mode = if (digital != null && selectedExtension == null) "DIGITAL" else pcmMode
            val report = MutableStateFlow(SignalPathReport(mode, "Stock Media3; output not yet configured"))
            (digital as? PerItemDigitalRouting)?.setPcmOutputEvidenceListener { evidence ->
                report.update { current ->
                    current.copy(outputMode = "DIGITAL", digitalPcmInputEncoding = evidence.inputEncoding,
                        digitalPcmOutputEncoding = evidence.outputEncoding, outputPcmEncoding = evidence.outputEncoding,
                        digitalPcmConversion = if (evidence.inputEncoding == evidence.outputEncoding)
                            "PCM encoding unchanged; stock processing may alter samples"
                        else "Stock PCM conversion from ${evidence.inputEncoding} to ${evidence.outputEncoding}")
                }
            }
            val active = java.util.concurrent.atomic.AtomicBoolean(true)
            pendingActive = active
            val generation = PermissionGeneration()
            val terminalTracker = NativeTerminalPositionTracker()
            val drmSelectedVisit = MutableStateFlow<PlatformDrmSelectedVisit?>(null)
            val drmVisits = PlatformDrmSelectedVisitTracker { selected ->
                report.update { it.copy(platformDrm = null) }
                drmSelectedVisit.value = selected?.let { PlatformDrmSelectedVisit(it.visitId, it.revision) }
            }
            val drainStartGate = NativeDrainStartGate()
            val boundaryPlayIntent = java.util.concurrent.atomic.AtomicBoolean(false)
            val drmAttemptOwner = java.util.concurrent.atomic.AtomicReference<PlatformDrmSessionManagerProvider?>()
            val restartBridgeRef = java.util.concurrent.atomic.AtomicReference<NormalPlatformRestartBridge?>()
            val internalRestartPermit = java.util.concurrent.atomic.AtomicReference<NormalPlatformRestartOwner.Transaction?>()
            var exo: ExoPlayer? = null
            val handler = Handler(looper)
            val pause = { handler.post { if (active.get()) { exo?.pause(); controller?.explain("Attenuation unavailable; playback paused.") } }; Unit }
            controller?.onAttenuationUnavailable = pause
            val attrs = AudioAttributes.Builder().setUsage(C.USAGE_MEDIA).setContentType(C.AUDIO_CONTENT_TYPE_MUSIC).build()
            val pcmEndpointFactory = CoreAndroidPcmEndpointFactory(context, retirement, outputAudit, attrs,
                onMedia3Volume = { value -> continuityController?.setProtectedVolumeMultiplier(value, notify = false) },
                effectiveGain = { value -> continuityController?.fallbackGain(false, null)?.gain ?: value })
            val configuredSignalOwner = configuredSignalIntent?.let(::ConfiguredSignalOwner)
            val configuredEncodedActive = java.util.concurrent.atomic.AtomicBoolean(false)
            val configuredEncodingRevision = java.util.concurrent.atomic.AtomicLong(0)
            val configuredEncodedPeriod = java.util.concurrent.atomic.AtomicReference<ConfiguredEncodedOccurrence?>()
            val controlsRef = java.util.concurrent.atomic.AtomicReference<PlayerOutputControls?>()
            val configured = configuredFactory?.let { factory ->
                val ticket = retirement.register("CONFIGURED_QUERY")
                val owner = try { factory(context.applicationContext, handler) }
                catch (failure: Throwable) { ticket.unknown("configured capability construction disposition unknown"); throw failure }
                ConfiguredCoordinatorLifetime(owner, ticket)
            }
            controller?.onDeviceLost = { opened -> handler.post {
                if (active.get() && controller.isCurrent(opened) && !controller.isProtectedOpened(opened) &&
                    (!controller.allowsClearFailureFallback(opened) || configured?.wantsPcm() == true)) {
                    exo?.pause(); controller.explain("The DAC was unplugged. Playback is paused; select an output before resuming.")
                }
            } }
            pendingConfigured = configured
            val renderers = PlayerRenderersFactory(context, output, if (configuredInstalled || digital != null || (controller == null && output != null)) pause else null,
                { format -> report.update { current ->
                    val isDigital = (digital != null || configured != null && format.sampleMimeType != androidx.media3.common.MimeTypes.AUDIO_RAW) && (selectedExtension == null || (digital as? PerItemDigitalRouting)?.ownsPcm == true || format.sampleMimeType != androidx.media3.common.MimeTypes.AUDIO_RAW)
                    val pcm = format.sampleMimeType == androidx.media3.common.MimeTypes.AUDIO_RAW
                    current.copy(outputMode = if (isDigital) "DIGITAL" else pcmMode,
                        description = if (pcm) "Configured PCM input" else "Configured encoded output: ${format.sampleMimeType}",
                        outputPcmEncoding = if (pcm && !isDigital) format.pcmEncoding else null, outputSampleRate = format.sampleRate,
                        digitalPcmInputEncoding = null, digitalPcmOutputEncoding = null, digitalPcmConversion = null,
                        audioTrackEncoding = null, audioTrackSampleRate = null, audioTrackChannelConfig = null, observedRoute = null)
                } }, selectedExtension, { name, mime, bits -> report.update { it.copy(decoderName = name, sourceMime = mime, sourceValidBits = bits.takeIf { it > 0 }) } }, digital, outputAudit, iecSource, { reason, stillCurrent ->
                    handler.post {
                        if (active.get() && stillCurrent()) {
                            digital?.setPlayWhenReady(false)
                            report.update { it.copy(description = "Digital route stopped: $reason", digitalPcmInputEncoding = null,
                                digitalPcmOutputEncoding = null, digitalPcmConversion = null, outputPcmEncoding = null,
                                audioTrackEncoding = null, audioTrackSampleRate = null, audioTrackChannelConfig = null, observedRoute = null) }
                            exo?.stop()
                        }
                    }
                }, terminalTracker, drainStartGate, { layout -> report.update { it.copy(sourcePcmLayout = layout?.source, producerPcmLayout = layout?.producer,
                    wirePcmLayout = layout?.wire, wireToInput = layout?.wireToInput, layoutOutputIdentity = layout?.outputIdentity) } },
                { layout -> report.update { it.copy(nativePcmLayout = layout?.layout, nativeLayoutOccurrence = layout?.occurrence?.occurrenceToken) } },
                { config -> if (active.get()) report.update { current ->
                    if (current.outputMode == "DIGITAL") current else current.copy(audioTrackEncoding = config.encoding,
                        audioTrackSampleRate = config.sampleRate, audioTrackChannelConfig = config.channelConfig,
                        audioTrackGeneration = current.audioTrackGeneration + 1)
                } }, { key, evidence -> if (active.get()) report.update { current ->
                    if (evidence != null && evidence.key == key) current.copy(dsdEvidence = evidence,
                        outputMode = if (evidence.transport == null) "DSD_PENDING" else "DIRECT_USB_DSD",
                        description = if (evidence.transport == null) "Original DSD source admitted" else "Original DSD through ${evidence.transport.target}",
                        sourceMime = "audio/x-dsd", sourceValidBits = null, outputPcmEncoding = null, outputSampleRate = null,
                        audioTrackEncoding = null, audioTrackSampleRate = null, audioTrackChannelConfig = null,
                        selectedOutput = null, observedRoute = null)
                    else if (evidence == null && current.dsdEvidence?.key == key) current.copy(dsdEvidence = null,
                        outputMode = pcmMode, description = "Output not configured", sourceMime = null)
                    else current
                } }, { key, conversion -> if (active.get()) report.update { current ->
                    if (conversion != null && conversion.original.key == key) current.copy(dsdConvertedPcm = conversion)
                    else if (conversion == null && current.dsdConvertedPcm?.original?.key == key) current.copy(dsdConvertedPcm = null)
                    else current
                } }, retirement = retirement, pcmEndpointFactory = pcmEndpointFactory, drmController = protectedController, rolloverController = continuityController,
                configuredProtectedPolicy = configuredProtectedPolicy, onStockEncodedBlocked = { stillCurrent ->
                    handler.post { if (active.get() && stillCurrent()) { exo?.pause(); continuityController?.explain("Encoded output cannot apply the requested attenuation; playback is paused.") } }
                }, protectedOnlyUsb = configuredProtectedUsbPolicy != null, widevinePolicy = widevinePcmPolicy,
                boundaryPlayIntent = { boundaryPlayIntent.get() }, drmVisits = drmVisits,
                onDrmReport = { snapshot, context ->
                    val selected = context.selected
                    if (selected != null && drmVisits.matches(selected.visitId, selected.period, selected.revision, context.binding)) {
                        report.update { current ->
                            if (drmVisits.matches(selected.visitId, selected.period, selected.revision, context.binding)) current.copy(platformDrm = snapshot)
                            else current
                        }
                    }
                }, encodedRoutes = routeState, configured = configured, onConfiguredCheckpoint = configuredSignalOwner?.let { owner -> { visit, revision, facts, terminal ->
                    owner.capture(visit, revision, facts, terminal)
                } }, onConfiguredLegChanged = { encoded ->
                    if (configuredInstalled) {
                        configuredEncodedActive.set(encoded)
                        val revision = configuredEncodingRevision.incrementAndGet()
                        handler.post { if (active.get() && configuredEncodingRevision.get() == revision && configuredEncodedActive.get() == encoded) controlsRef.get()?.onEncodedLegChanged(encoded) }
                    }
                }, onConfiguredEncodedPeriod = { configuredEncodedPeriod.set(it) }, onConfiguredPcmConfigure = { format ->
                    if (active.get()) report.update { it.copy(outputMode = "DIGITAL", description = "Selected digital PCM configured",
                        digitalPcmInputEncoding = format.pcmEncoding, digitalPcmOutputEncoding = null, digitalPcmConversion = null,
                        outputPcmEncoding = null, outputSampleRate = format.sampleRate, audioTrackEncoding = null,
                        audioTrackSampleRate = null, audioTrackChannelConfig = null, observedRoute = null) }
                }, onConfiguredPcmTrack = { config ->
                    if (active.get()) report.update { current -> current.copy(audioTrackEncoding = config.encoding,
                        audioTrackSampleRate = config.sampleRate, audioTrackChannelConfig = config.channelConfig,
                        outputPcmEncoding = config.encoding, digitalPcmOutputEncoding = config.encoding,
                        digitalPcmConversion = if (current.digitalPcmInputEncoding == config.encoding) "PCM encoding unchanged" else "PCM encoding changed; processing detail unavailable",
                        audioTrackGeneration = current.audioTrackGeneration + 1) }
                }, initialAudioAttributes = attrs, configurePlatformRenderer = { renderer ->
                    configuredProtectedPolicy?.let { renderer.setConfiguredProtectedPolicy(it); renderer.bindConfiguredRetirement(retirement) }
                    renderer.lookupDrmAttempt = { session -> drmAttemptOwner.get()?.receiptFor(session) }
                    renderer.onPlatformFailure = { failure -> restartBridgeRef.get()?.offer(renderer, failure) == true }
                    renderer.onPlatformRestartTick = { failure -> restartBridgeRef.get()?.tick(renderer, failure) }
                })
            val stockRetirement = StockSourceRetirement(retirement)
            val stockPlaybackLooper = java.util.concurrent.atomic.AtomicReference<Looper?>()
            val stockDrmProvider = java.util.concurrent.atomic.AtomicReference<androidx.media3.exoplayer.drm.DrmSessionManagerProvider?>()
            val stockFactorySettings = SharedStockFactorySettings()
            fun attemptFactory(sourceFactory: DataSource.Factory, lazy: Boolean, admit: Boolean = true): MediaSource.Factory {
                val supported = DefaultMediaSourceFactory(sourceFactory).supportedTypes
                return PerSourceStockFactory({ checkNotNull(stockPlaybackLooper.get()) }, { attempt ->
                    val inputs = RetirementDataSourceFactory(sourceFactory, retirement, stockRetirement, { attempt.current() }, lazy)
                    val executor = com.google.common.base.Supplier<androidx.media3.exoplayer.util.ReleasableExecutor> { TrackedSourceExecutor(retirement, stockRetirement, attempt.current()) }
                    val factory = DefaultMediaSourceFactory(inputs).setDownloadExecutor(executor)
                    val routed = AdaptiveProvenanceDispatcher(factory, inputs, executor) { attempt.current() != null }
                    TrackedStockFactory(routed, stockRetirement, lazy, sourceAdmission.takeIf { admit }, { attempt.current() }, pinnedDefaultExtractors = true, enableProtectedFlac = { uri -> attempt.enableProtectedFlac(uri) })
                }, supported, { stockDrmProvider.get() }, { attempt -> stockRetirement.observeAdaptive(attempt) }, stockFactorySettings)
            }
            val routedStock = if (binding != null || builtinSourceAdmission) selectedExtension as? StockSourceRetirementConsumer else null
            if (selectedExtension != null && routedStock == null) stockRetirement.unknown("routed stock fallback construction is not associated")
            routedStock?.bindStockSourceFactory { sourceFactory ->
                attemptFactory(sourceFactory, false, builtinSourceAdmission)
            }
            val stockFactory = attemptFactory(dataSourceFactory, defaultDataSourceOrigin?.authorizes(dataSourceFactory) == true)
            val extensionStockFactory = if (selectedExtension != null && !builtinSourceAdmission)
                attemptFactory(dataSourceFactory, defaultDataSourceOrigin?.authorizes(dataSourceFactory) == true, false) else stockFactory
            val origin = defaultDataSourceOrigin
            val onDecision: (SourceDecision) -> Unit = { decision -> report.update { it.copy(lastSourceDecision = decision) } }
            val routedFactory = when {
                selectedExtension is DefaultSourcePlaybackExtension && origin != null && origin.authorizes(dataSourceFactory) ->
                    selectedExtension.wrapSourceFactory(extensionStockFactory, dataSourceFactory, origin, onDecision)
                selectedExtension != null -> selectedExtension.wrapSourceFactory(extensionStockFactory, dataSourceFactory, onDecision)
                else -> stockFactory
            }
            val admittedFactory = PlayerMediaSourceFactory(routedFactory, iec?.iecRequest, terminalTracker, stockFactory,
                platformOutputReady = true,
                stockOnly = false,
                visitTracker = drmVisits, admission = sourceAdmission, captureConfiguredIecSource = captureConfiguredIecSource)
            val platformDrmProviders = PlatformDrmSessionManagerProvider(drmProvider, widevinePcmPolicy, configuredPolicy = configuredProtectedPolicy)
            drmAttemptOwner.set(platformDrmProviders)
            val platformProvider = if (configuredProtectedPolicy != null) {
                if (configuredProtectedPolicy?.security == PlatformWidevineSecurityPreference.PREFER_L3 && protectedController != null)
                    platformDrmProviders.scoped { runCatching { protectedController.directUsbAdmission() == dev.usbdac.OutputSelector.DirectUsbAdmission.PERMITTED_CANDIDATE }.getOrDefault(false) }
                else platformDrmProviders.normal
            } else if (controller != null && digital == null) platformDrmProviders.scoped {
                val applied = routeState.appliedRoute()
                applied.mode == PlaybackRouteMode.SDK_PCM && dev.usbdac.OutputKind.DIRECT_USB in applied.permittedKinds &&
                    runCatching { controller.directUsbAdmission() == dev.usbdac.OutputSelector.DirectUsbAdmission.PERMITTED_CANDIDATE }.getOrDefault(false)
            } else platformDrmProviders.normal
            stockDrmProvider.set(platformProvider)
            if (drmProvider == null) { stockRetirement.bindLibraryDrmProvider(platformProvider); stockRetirement.bindLibraryDrmProvider(platformDrmProviders.normal) }
            admittedFactory.setDrmSessionManagerProvider(platformProvider)
            val playerBuilder = ExoPlayer.Builder(context, renderers)
                .setLooper(looper)
                .setMediaSourceFactory(admittedFactory)
                .setAudioAttributes(attrs, true).setHandleAudioBecomingNoisy(true).setWakeMode(wakeMode)
            ownedPlaybackLooper?.let { playerBuilder.setPlaybackLooper(it.looper) }
            if (selectedExtension != null) playerBuilder.setLoadControl(NativeDrainStartLoadControl(androidx.media3.exoplayer.DefaultLoadControl(), drainStartGate))
            val player = playerBuilder.build()
            stockPlaybackLooper.set(player.playbackLooper)
            val restartLedger = RestartIntentLedger(looper)
            val restartCoordinator = PlatformFallbackCoordinator(player.playbackLooper)
            val restartOwner = NormalPlatformRestartOwner(player.playbackLooper, looper, drmVisits, restartCoordinator)
            val restartBridge = NormalPlatformRestartBridge(player, looper, restartLedger, drmVisits, drmSelectedVisit,
                restartCoordinator, restartOwner, platformDrmProviders, admittedFactory, scope,
                { transaction, active -> if (active) internalRestartPermit.set(transaction) else internalRestartPermit.compareAndSet(transaction, null) },
                { reason, cause ->
                    val category = when (reason) {
                        "output_retirement_unavailable" -> PlatformRestartFailure.Reason.OUTPUT_RETIREMENT_UNAVAILABLE
                        "output_retirement_deadline_exceeded", "output_retirement_deadline_unavailable" -> PlatformRestartFailure.Reason.OUTPUT_RETIREMENT_DEADLINE
                        "stop_dispatch_unavailable" -> PlatformRestartFailure.Reason.STOP_DISPATCH_UNAVAILABLE
                        "resource_retirement_unavailable" -> PlatformRestartFailure.Reason.RESOURCE_RETIREMENT_UNAVAILABLE
                        "decoder_retirement_failed" -> PlatformRestartFailure.Reason.DECODER_RETIREMENT_FAILED
                        "retirement_deadline_exceeded", "retirement_deadline_unavailable" -> PlatformRestartFailure.Reason.RETIREMENT_DEADLINE
                        "restart_rebuild_unavailable" -> PlatformRestartFailure.Reason.REBUILD_UNAVAILABLE
                        "track_restoration_unavailable" -> PlatformRestartFailure.Reason.TRACK_RESTORATION_UNAVAILABLE
                        "source_continuation_unavailable" -> PlatformRestartFailure.Reason.SOURCE_CONTINUATION_UNAVAILABLE
                        else -> PlatformRestartFailure.Reason.OTHER
                    }
                    report.update { it.copy(platformRestartFailure = PlatformRestartFailure(category, cause)) }
                })
            restartBridgeRef.set(restartBridge)
            pendingPlayer = player
            if (selectedSpecification is DisablePlaylistPreloading) player.setPreloadConfiguration(ExoPlayer.PreloadConfiguration.DEFAULT)
            exo = player
            var pendingIecSeek: Pair<Long,Long>? = null
            var observedIecItem=false
            player.addListener(object : Player.Listener {
                override fun onEvents(player: Player, events: Player.Events) {
                    val shouldPlay = player.playWhenReady && player.playbackSuppressionReason == Player.PLAYBACK_SUPPRESSION_REASON_NONE
                    boundaryPlayIntent.set(shouldPlay)
                    digital?.setPlayWhenReady(shouldPlay)
                }
                override fun onMediaItemTransition(mediaItem: androidx.media3.common.MediaItem?, reason: Int) {
                    val permit = internalRestartPermit.get()
                    val internal = permit != null && permit.active.get() && permit.queue.revision == restartLedger.currentRevision() &&
                        reason == Player.MEDIA_ITEM_TRANSITION_REASON_PLAYLIST_CHANGED && player.currentMediaItemIndex == permit.queue.currentIndex &&
                        mediaItem === (permit.queue.entries[permit.queue.currentIndex] as? RestartQueueEntry.Item)?.mediaItem
                    if (!internal) {
                        internalRestartPermit.set(null); restartLedger.invalidate(); Handler(player.playbackLooper).post { restartBridge.invalidate(); restartOwner.invalidateIntent() }
                        if (reason == Player.MEDIA_ITEM_TRANSITION_REASON_AUTO || reason == Player.MEDIA_ITEM_TRANSITION_REASON_REPEAT) restartLedger.clearPosition()
                    }
                    generation.invalidate()
                    if(iecSource!=null && mediaItem!=null) {
                        if(pendingIecSeek!=null && iecSource.isActive()) pendingIecSeek=null
                        if(observedIecItem && pendingIecSeek==null) iecSource.fail() else observedIecItem=true
                    }
                }
                override fun onPositionDiscontinuity(oldPosition: Player.PositionInfo, newPosition: Player.PositionInfo, reason: Int) {
                    generation.invalidate()
                    // SEEK/SEEK_ADJUSTMENT notifications are optimistic masks, not source-reset acknowledgement.
                    if(pendingIecSeek!=null && iecSource?.isActive()==true) pendingIecSeek=null
                    if(iecSource!=null && observedIecItem && pendingIecSeek==null &&
                        reason!=Player.DISCONTINUITY_REASON_SEEK && reason!=Player.DISCONTINUITY_REASON_SEEK_ADJUSTMENT) iecSource.fail()
                }
            })
            player.addAnalyticsListener(object : androidx.media3.exoplayer.analytics.AnalyticsListener {
                private fun select(eventTime: androidx.media3.exoplayer.analytics.AnalyticsListener.EventTime) {
                    terminalTracker.select(eventTime.currentMediaPeriodId)
                    drmVisits.selectRegistered(eventTime)
                }
                override fun onPlaybackStateChanged(eventTime: androidx.media3.exoplayer.analytics.AnalyticsListener.EventTime, state: Int) = select(eventTime)
                override fun onMediaItemTransition(eventTime: androidx.media3.exoplayer.analytics.AnalyticsListener.EventTime, mediaItem: androidx.media3.common.MediaItem?, reason: Int) = select(eventTime)
                override fun onPositionDiscontinuity(eventTime: androidx.media3.exoplayer.analytics.AnalyticsListener.EventTime, oldPosition: Player.PositionInfo, newPosition: Player.PositionInfo, reason: Int) = select(eventTime)
                override fun onTimelineChanged(eventTime: androidx.media3.exoplayer.analytics.AnalyticsListener.EventTime, reason: Int) = select(eventTime)
                override fun onAudioDecoderInitialized(eventTime: androidx.media3.exoplayer.analytics.AnalyticsListener.EventTime, decoderName: String, initializedTimestampMs: Long, initializationDurationMs: Long) {
                    report.update { it.copy(decoderName = "MediaCodec: $decoderName", sourceValidBits = null) }
                }
                override fun onAudioInputFormatChanged(eventTime: androidx.media3.exoplayer.analytics.AnalyticsListener.EventTime, format: androidx.media3.common.Format, decoderReuseEvaluation: androidx.media3.exoplayer.DecoderReuseEvaluation?) {
                    report.update { it.copy(sourceMime = format.sampleMimeType, sourceValidBits = null) }
                }
            })
            if (controller != null) {
                controller.selected.onEach { selected ->
                    report.update { current ->
                        if (selected == null || (current.layoutOutputIdentity != null && current.layoutOutputIdentity !== selected)) {
                            current.copy(selectedOutput = selected?.decision?.toString(), sourcePcmLayout = null,
                                producerPcmLayout = null, wirePcmLayout = null, wireToInput = null, layoutOutputIdentity = null)
                        } else current.copy(selectedOutput = selected.decision.toString())
                    }
                }.launchIn(scope)
                controller.changes.onEach { generation.invalidate() }.debounce(500).onEach { controller.onChanged() }.launchIn(scope)

            }
            val sessionPlayer = continuityController?.let {
                LogicalVolumePlayer(DacVolumePlayer(player, it.volume, scope), it.logicalVolume, scope, it::applyLogicalVolumeIntent)
            } ?: player
            val outputControls = PlayerOutputControls(sessionPlayer, continuityController, { done ->
                try { player.createMessage { _, _ -> handler.post { done() } }.send(); true }
                catch (_: RuntimeException) { false }
            }) { configuredEncodedActive.get() }
            controlsRef.set(outputControls)
            fun cancelRestart() { internalRestartPermit.set(null); Handler(player.playbackLooper).post { restartBridge.invalidate(); restartOwner.invalidateIntent() } }
            fun invalidateRestart() { restartLedger.invalidate(); cancelRestart() }
            fun invalidateUnpositionedRestart() { invalidateRestart(); restartLedger.clearPosition() }
            fun replaceRestart(items: List<androidx.media3.common.MediaItem>) { restartLedger.replaceAll(items, admittedFactory); cancelRestart() }
            lateinit var playback: UsbDacPlayback
            val seekIds=java.util.concurrent.atomic.AtomicLong()
            fun invalidateDrmSource() {
                drmVisits.clear(); drmSelectedVisit.value = null; report.update { it.copy(platformDrm = null, platformRestartFailure = null) }
            }
            fun beginIecSeek(positionMs: Long) {
                if(iec==null || iecSource==null) return
                routeMonitor?.refresh()
                val action=iecSource.nextSeekAction(positionMs,seekIds.incrementAndGet()) ?: throw IllegalStateException("IEC seek not issued")
                val epoch=iecSource.beginSeek(action,positionMs,android.os.SystemClock.elapsedRealtime())
                    ?: throw IllegalStateException("IEC seek unavailable")
                pendingIecSeek=epoch to positionMs
                iec.onExplicitSeek(epoch,positionMs)
            }
            fun explicitSeek(index: Int, positionMs: Long, action: () -> Unit) {
                invalidateRestart()
                drmVisits.invalidateSeek(); drmSelectedVisit.value = null; report.update { it.copy(platformDrm = null) }
                val fence = terminalTracker.invalidate()
                val tag = try {
                    val timeline = player.currentTimeline
                    if (player.isPlayingAd || index != player.currentMediaItemIndex || positionMs < 0 || timeline.isEmpty) null
                    else {
                        val window = timeline.getWindow(index, androidx.media3.common.Timeline.Window())
                        if (window.isDynamic || window.isLive || window.firstPeriodIndex != window.lastPeriodIndex || window.durationUs == C.TIME_UNSET) null
                        else {
                            val resolved = timeline.getPeriodPositionUs(androidx.media3.common.Timeline.Window(), androidx.media3.common.Timeline.Period(), index, Math.multiplyExact(positionMs, 1000L))
                            val candidate = resolved?.let { terminalTracker.prepareIntent(fence, it.second) }
                            candidate?.takeIf { it.outerPeriodId.periodUid == resolved?.first }
                        }
                    }
                } catch (_: RuntimeException) { null }
                var armed = false
                if (tag != null) try {
                    player.createMessage { _, _ -> terminalTracker.arm(tag) }.send(); armed = true
                } catch (_: RuntimeException) { terminalTracker.invalidate(false) }
                try { action(); restartLedger.recordPosition(index, positionMs) } finally {
                    if (armed) try { player.createMessage { _, _ -> terminalTracker.disarm(fence) }.send() }
                    catch (_: RuntimeException) { terminalTracker.invalidate(false) }
                }
            }
            fun configuredItem(item: androidx.media3.common.MediaItem): androidx.media3.common.MediaItem {
                val transformed = configuredMediaItemTransform?.invoke(item) ?: return item
                require(transformed.mediaId == item.mediaId && transformed.localConfiguration?.uri == item.localConfiguration?.uri &&
                    transformed.localConfiguration?.mimeType == item.localConfiguration?.mimeType &&
                    transformed.localConfiguration?.customCacheKey == item.localConfiguration?.customCacheKey &&
                    transformed.localConfiguration?.streamKeys == item.localConfiguration?.streamKeys) { "Configured DRM changed source identity" }
                return transformed
            }
            val facade = object : androidx.media3.common.ForwardingPlayer(sessionPlayer) {
                override fun setVolume(volume: Float) {
                    if (configuredInstalled) outputControls.setPlayerGainFromPlayer(volume) else super.setVolume(volume)
                }
                override fun getVolume(): Float = if (configuredInstalled) outputControls.snapshots.value.playerGain else super.getVolume()
                override fun getCurrentPosition(): Long = terminalTracker.cap(player, super.getCurrentPosition())
                override fun getContentPosition(): Long = terminalTracker.cap(player, super.getContentPosition())
                override fun seekTo(positionMs: Long) { explicitSeek(currentMediaItemIndex, positionMs) { beginIecSeek(positionMs); super.seekTo(positionMs) } }
                override fun seekTo(mediaItemIndex: Int, positionMs: Long) {
                    if(iec!=null && mediaItemIndex!=currentMediaItemIndex) { iecSource?.fail(); throw IllegalStateException("IEC occurrence replacement requires fresh selection") }
                    explicitSeek(mediaItemIndex, positionMs) { beginIecSeek(positionMs); super.seekTo(mediaItemIndex,positionMs) }
                }
                override fun seekToDefaultPosition() { invalidateUnpositionedRestart(); terminalTracker.invalidate(); super.seekToDefaultPosition() }
                override fun seekToDefaultPosition(mediaItemIndex: Int) { invalidateUnpositionedRestart(); terminalTracker.invalidate(); super.seekToDefaultPosition(mediaItemIndex) }
                override fun seekBack() { invalidateUnpositionedRestart(); terminalTracker.invalidate(); super.seekBack() }
                override fun seekForward() { invalidateUnpositionedRestart(); terminalTracker.invalidate(); super.seekForward() }
                override fun seekToPrevious() { invalidateUnpositionedRestart(); terminalTracker.invalidate(); super.seekToPrevious() }
                override fun seekToPreviousMediaItem() { invalidateUnpositionedRestart(); terminalTracker.invalidate(); super.seekToPreviousMediaItem() }
                override fun seekToNext() { invalidateUnpositionedRestart(); terminalTracker.invalidate(); super.seekToNext() }
                override fun seekToNextMediaItem() { invalidateUnpositionedRestart(); terminalTracker.invalidate(); super.seekToNextMediaItem() }
                override fun setMediaItem(mediaItem: androidx.media3.common.MediaItem) { val configured = configuredItem(mediaItem); invalidateRestart(); invalidateDrmSource(); terminalTracker.invalidate(sourceChange = true); super.setMediaItem(configured); replaceRestart(listOf(configured)); restartLedger.recordDefaultStart() }
                override fun setMediaItem(mediaItem: androidx.media3.common.MediaItem, startPositionMs: Long) { val configured = configuredItem(mediaItem); invalidateRestart(); invalidateDrmSource(); terminalTracker.invalidate(sourceChange = true); super.setMediaItem(configured, startPositionMs); replaceRestart(listOf(configured)); restartLedger.recordPosition(0, startPositionMs) }
                override fun setMediaItem(mediaItem: androidx.media3.common.MediaItem, resetPosition: Boolean) { val configured = configuredItem(mediaItem); invalidateRestart(); invalidateDrmSource(); terminalTracker.invalidate(sourceChange = true); super.setMediaItem(configured, resetPosition); replaceRestart(listOf(configured)); if (resetPosition) restartLedger.recordDefaultStart() }
                override fun setMediaItems(mediaItems: List<androidx.media3.common.MediaItem>) { val configured = mediaItems.map(::configuredItem); invalidateRestart(); invalidateDrmSource(); terminalTracker.invalidate(sourceChange = true); super.setMediaItems(configured); replaceRestart(configured); restartLedger.recordDefaultStart() }
                override fun setMediaItems(mediaItems: List<androidx.media3.common.MediaItem>, resetPosition: Boolean) { val configured = mediaItems.map(::configuredItem); invalidateRestart(); invalidateDrmSource(); terminalTracker.invalidate(sourceChange = true); super.setMediaItems(configured, resetPosition); replaceRestart(configured); if (resetPosition) restartLedger.recordDefaultStart() }
                override fun setMediaItems(mediaItems: List<androidx.media3.common.MediaItem>, startMediaItemIndex: Int, startPositionMs: Long) { val configured = mediaItems.map(::configuredItem); invalidateRestart(); invalidateDrmSource(); terminalTracker.invalidate(sourceChange = true); super.setMediaItems(configured, startMediaItemIndex, startPositionMs); replaceRestart(configured); restartLedger.recordPosition(startMediaItemIndex, startPositionMs) }
                override fun addMediaItem(mediaItem: androidx.media3.common.MediaItem) { val configured = configuredItem(mediaItem); invalidateRestart(); super.addMediaItem(configured); restartLedger.insert(restartLedger.queue().size, listOf(configured), admittedFactory); restartLedger.verifyCount(mediaItemCount) }
                override fun addMediaItem(index: Int, mediaItem: androidx.media3.common.MediaItem) { val configured = configuredItem(mediaItem); invalidateRestart(); super.addMediaItem(index, configured); restartLedger.insert(index.coerceAtMost(restartLedger.queue().size), listOf(configured), admittedFactory); restartLedger.verifyCount(mediaItemCount) }
                override fun addMediaItems(mediaItems: List<androidx.media3.common.MediaItem>) { val configured = mediaItems.map(::configuredItem); invalidateRestart(); super.addMediaItems(configured); restartLedger.insert(restartLedger.queue().size, configured, admittedFactory); restartLedger.verifyCount(mediaItemCount) }
                override fun addMediaItems(index: Int, mediaItems: List<androidx.media3.common.MediaItem>) { val configured = mediaItems.map(::configuredItem); invalidateRestart(); super.addMediaItems(index, configured); restartLedger.insert(index.coerceAtMost(restartLedger.queue().size), configured, admittedFactory); restartLedger.verifyCount(mediaItemCount) }
                override fun removeMediaItem(index: Int) { invalidateRestart(); super.removeMediaItem(index); restartLedger.remove(index, (index + 1).coerceAtMost(restartLedger.queue().size)); restartLedger.verifyCount(mediaItemCount) }
                override fun removeMediaItems(fromIndex: Int, toIndex: Int) { invalidateRestart(); super.removeMediaItems(fromIndex, toIndex); restartLedger.remove(fromIndex, toIndex.coerceAtMost(restartLedger.queue().size)); restartLedger.verifyCount(mediaItemCount) }
                override fun clearMediaItems() { continuityController?.cancelPlayerRollover(finalize = true); invalidateRestart(); super.clearMediaItems(); replaceRestart(emptyList()) }
                override fun moveMediaItem(currentIndex: Int, newIndex: Int) { invalidateRestart(); super.moveMediaItem(currentIndex, newIndex); restartLedger.move(currentIndex, (currentIndex + 1).coerceAtMost(restartLedger.queue().size), newIndex); restartLedger.verifyCount(mediaItemCount) }
                override fun moveMediaItems(fromIndex: Int, toIndex: Int, newIndex: Int) { invalidateRestart(); super.moveMediaItems(fromIndex, toIndex, newIndex); restartLedger.move(fromIndex, toIndex.coerceAtMost(restartLedger.queue().size), newIndex); restartLedger.verifyCount(mediaItemCount) }
                override fun replaceMediaItem(index: Int, mediaItem: androidx.media3.common.MediaItem) { val configured = configuredItem(mediaItem); invalidateRestart(); super.replaceMediaItem(index, configured); restartLedger.replace(index, (index + 1).coerceAtMost(restartLedger.queue().size), listOf(configured), admittedFactory); restartLedger.verifyCount(mediaItemCount) }
                override fun replaceMediaItems(fromIndex: Int, toIndex: Int, mediaItems: List<androidx.media3.common.MediaItem>) { val configured = mediaItems.map(::configuredItem); invalidateRestart(); super.replaceMediaItems(fromIndex, toIndex, configured); restartLedger.replace(fromIndex, toIndex.coerceAtMost(restartLedger.queue().size), configured, admittedFactory); restartLedger.verifyCount(mediaItemCount) }
                override fun setRepeatMode(repeatMode: Int) { invalidateRestart(); super.setRepeatMode(repeatMode) }
                override fun setShuffleModeEnabled(shuffleModeEnabled: Boolean) { invalidateRestart(); super.setShuffleModeEnabled(shuffleModeEnabled) }
                override fun setTrackSelectionParameters(parameters: androidx.media3.common.TrackSelectionParameters) { invalidateRestart(); super.setTrackSelectionParameters(parameters) }
                override fun play() { invalidateRestart(); super.play() }
                override fun pause() { invalidateRestart(); boundaryPlayIntent.set(false); digital?.setPlayWhenReady(false); super.pause() }
                override fun stop() { continuityController?.cancelPlayerRollover(finalize = true); invalidateRestart(); boundaryPlayIntent.set(false); terminalTracker.invalidate(false); digital?.setPlayWhenReady(false); iecSource?.fail(); super.stop() }
                override fun setPlayWhenReady(playWhenReady: Boolean) {
                    invalidateRestart()
                    if (!playWhenReady) { boundaryPlayIntent.set(false); digital?.setPlayWhenReady(false) }
                    super.setPlayWhenReady(playWhenReady)
                }
                override fun release() = playback.release()
            }
            playback = UsbDacPlayback(player, facade, continuityController, outputControls, scope, report, active, generation, looper, enginePolicy, context.applicationContext, permissionCallback, selectedExtension != null,
                selectedExtension != null && output is dev.usbdac.media3.LayoutAwareOutputSource, digital, iecSource, routeMonitor, iecPolicyState, binding, terminalTracker, retirement, releaseTicket, bindingTicket, suppliedRetirement, audioRoot, cleanupTicket,
                selectedExtension is PlaybackRetirementBindingConsumer, stockRetirement, rendererRoot, retirementCommands, ownedPlaybackLooper, drmSelectedVisit, restartLedger, restartOwner, restartBridge, internalRestartPermit, configuredEncodedActive, configuredEncodedPeriod, protectedRetirement, configured, configuredSignalOwner)
            pendingProtectedRetirement = null; pendingConfigured = null; pendingPlayer = null; pendingBinding = null; pendingActive = null; pendingScope = null; pendingPlaybackLooper = null; pendingRetirement = null
            return playback
            } catch(error: Throwable) {
                pendingActive?.set(false)
                pendingProtectedRetirement?.closeAdmission()
                pendingRetirement?.seal()
                pendingPlaybackLooper?.stopAfterParticipants()
                cleanupFailedConstruction(error, listOf(
                    { pendingPlayer?.release() }, { pendingConfigured?.close() }, { pendingBinding?.close() }, { pendingScope?.cancel() },
                    { iecSource?.close() }, { routeMonitor?.close() }, { digital?.close() },
                ))
                throw error
            }
        }
    }
}

@OptIn(UnstableApi::class)
class UsbDacPlayback internal constructor(internal val exoPlayer: ExoPlayer, val player: Player,
    val outputController: PlayerOutputController?, val outputControls: PlayerOutputControls, private val scope: CoroutineScope,
    private val report: MutableStateFlow<SignalPathReport>, private val active: java.util.concurrent.atomic.AtomicBoolean, private val generation: PermissionGeneration, private val looper: Looper, val policy: EnginePolicy, private val context: Context,
    private val permissionCallback: ((dev.usbdac.DacDeviceInfo, (Boolean) -> Unit) -> Unit)?, nativeInstalled: Boolean, namedLayoutsInstalled: Boolean,
    private val digital: DigitalPlaybackComponent?, private val iecSource: IecSourceCoordinator?, private val iecMonitor: IecRouteMonitor?,
    private val iecPolicyState: java.util.concurrent.atomic.AtomicReference<CustomIecPolicy>, private val extensionBinding: PlayerExtensionBinding?, private val terminalTracker: NativeTerminalPositionTracker,
    private val retirementRegistry: PlaybackRetirementRegistry, private val releaseTicket: PlaybackRetirementTicket,
    private val bindingTicket: PlaybackRetirementTicket, private val suppliedRetirement: PlaybackRetirementRegistryConsumer?,
    private val audioRoot: PlaybackRetirementTicket?, private val cleanupTicket: PlaybackRetirementTicket,
    private val hasBindingRetirementAuthority: Boolean, private val stockRetirement: StockSourceRetirement,
    private val rendererRoot: PlaybackRetirementTicket, private val retirementCommands: PlaybackCommandRetirementAuthority?,
    private val ownedPlaybackLooper: OwnedPlaybackLooper?, private val drmSelectedVisit: MutableStateFlow<PlatformDrmSelectedVisit?>,
    private val restartLedger: RestartIntentLedger, private val restartOwner: NormalPlatformRestartOwner,
    private val restartBridge: NormalPlatformRestartBridge,
    private val internalRestartPermit: java.util.concurrent.atomic.AtomicReference<NormalPlatformRestartOwner.Transaction?>,
    private val configuredEncodedActive: java.util.concurrent.atomic.AtomicBoolean,
    private val configuredEncodedPeriod: java.util.concurrent.atomic.AtomicReference<ConfiguredEncodedOccurrence?>,
    private val protectedRetirement: ProtectedUsbRetirementOwner?,
    private val configuredCoordinator: ConfiguredOutputCoordinator?,
    private val configuredSignalOwner: ConfiguredSignalOwner?) {
    fun isConfiguredEncodedLegActiveForPeriod(periodUid: Any): Boolean {
        val selected = drmSelectedVisit.value ?: return false
        val occurrence = configuredEncodedPeriod.get() ?: return false
        return configuredEncodedActive.get() && occurrence.periodUid == periodUid && occurrence.visitId == selected.occurrenceId &&
            occurrence.selectionRevision == selected.selectionRevision
    }
    val capabilities: StateFlow<PlaybackCapabilities> = MutableStateFlow(PlaybackCapabilities(nativeFormatBackend = nativeInstalled,
        nativeQualification = if (nativeInstalled) "Native profiles are candidates; qualification is input-specific" else null,
        namedPcmLayouts = namedLayoutsInstalled, namedPcmQualification = if (namedLayoutsInstalled) "Named 5.1/7.1 PCM requires source evidence and a successful constrained output open" else null))
    val signalPath: StateFlow<SignalPathReport> = report.asStateFlow()
    val configuredSignal: StateFlow<ConfiguredSignalSnapshot?> = configuredSignalOwner?.snapshots ?: MutableStateFlow(null)
    @androidx.annotation.RestrictTo(androidx.annotation.RestrictTo.Scope.LIBRARY_GROUP)
    val configuredSignalEvents: kotlinx.coroutines.flow.Flow<ConfiguredSignalSnapshot> = configuredSignalOwner?.events ?: emptyFlow()
    @androidx.annotation.RestrictTo(androidx.annotation.RestrictTo.Scope.LIBRARY_GROUP)
    fun drainConfiguredSignalEvents(): List<ConfiguredSignalSnapshot> = configuredSignalOwner?.drainEvents().orEmpty()
    @androidx.annotation.RestrictTo(androidx.annotation.RestrictTo.Scope.LIBRARY_GROUP)
    fun noteConfiguredRetirement(snapshot: PlaybackRetirementSnapshot) {
        if (!snapshot.admissionSealed) return
        val binding = configuredSignal.value?.binding ?: return
        configuredSignalOwner?.noteTerminalRetirement(binding.visit, binding.selectionRevision, snapshot.outcome)
    }
    @androidx.annotation.RestrictTo(androidx.annotation.RestrictTo.Scope.LIBRARY_GROUP)
    val configuredSignalOverflow: StateFlow<Boolean> = configuredSignalOwner?.overflow ?: MutableStateFlow(false)
    val selectedPlatformDrmVisit: StateFlow<PlatformDrmSelectedVisit?> = drmSelectedVisit.asStateFlow()
    /** Replayable instance-scoped resource evidence; Unknown is never a successful close. */
    val retirementSnapshot: StateFlow<PlaybackRetirementSnapshot> = retirementRegistry.snapshots
    private var released = false
    private fun checkThread() { check(Looper.myLooper() == looper) { "Must be called on the application looper" } }
    /** Receives actual presentation transitions on the player application looper. */
    fun addNativePresentationWitness(listener: (NativePresentationWitness) -> Unit) {
        checkThread(); check(!released)
        exoPlayer.addAnalyticsListener(object : androidx.media3.exoplayer.analytics.AnalyticsListener {
            private fun publish(eventTime: androidx.media3.exoplayer.analytics.AnalyticsListener.EventTime, reason: Int) {
                val id = eventTime.currentMediaPeriodId
                val timeline = eventTime.currentTimeline
                val periodIndex = id?.let { timeline.getIndexOfPeriod(it.periodUid) } ?: C.INDEX_UNSET
                val mapped = periodIndex != C.INDEX_UNSET &&
                    timeline.getPeriod(periodIndex, androidx.media3.common.Timeline.Period(), true).windowIndex == eventTime.currentWindowIndex
                val reading = eventTime.mediaPeriodId
                val readingIndex = reading?.let { eventTime.timeline.getIndexOfPeriod(it.periodUid) } ?: C.INDEX_UNSET
                val readingMapped = readingIndex != C.INDEX_UNSET &&
                    eventTime.timeline.getPeriod(readingIndex, androidx.media3.common.Timeline.Period(), true).windowIndex == eventTime.windowIndex
                listener(NativePresentationWitness(id, eventTime.currentWindowIndex, eventTime.currentPlaybackPositionMs, reason,
                    mapped, reading, eventTime.windowIndex, readingMapped, exoPlayer.playWhenReady, exoPlayer.isPlaying))
            }
            override fun onLoadStarted(eventTime: androidx.media3.exoplayer.analytics.AnalyticsListener.EventTime,
                loadEventInfo: androidx.media3.exoplayer.source.LoadEventInfo, mediaLoadData: androidx.media3.exoplayer.source.MediaLoadData, retryCount: Int) = publish(eventTime, -3)
            override fun onLoadCompleted(eventTime: androidx.media3.exoplayer.analytics.AnalyticsListener.EventTime,
                loadEventInfo: androidx.media3.exoplayer.source.LoadEventInfo, mediaLoadData: androidx.media3.exoplayer.source.MediaLoadData) = publish(eventTime, -4)
            override fun onMediaItemTransition(eventTime: androidx.media3.exoplayer.analytics.AnalyticsListener.EventTime,
                mediaItem: androidx.media3.common.MediaItem?, reason: Int) = publish(eventTime, reason)
            override fun onPlaybackStateChanged(eventTime: androidx.media3.exoplayer.analytics.AnalyticsListener.EventTime, state: Int) = publish(eventTime, -1)
            override fun onIsPlayingChanged(eventTime: androidx.media3.exoplayer.analytics.AnalyticsListener.EventTime, isPlaying: Boolean) = publish(eventTime, -2)
            override fun onPositionDiscontinuity(eventTime: androidx.media3.exoplayer.analytics.AnalyticsListener.EventTime,
                oldPosition: Player.PositionInfo, newPosition: Player.PositionInfo, reason: Int) = publish(eventTime, reason)
        })
    }
    fun requestPermission(device: dev.usbdac.DacDeviceInfo) {
        checkThread()
        val callback = checkNotNull(permissionCallback) { "No host permission callback configured" }
        check(!released) { "Playback is released" }
        val token = generation.invalidate()
        callback(device) { granted ->
            Handler(looper).post {
                if (generation.accepts(token, active.get(), granted) { dev.usbdac.UsbDac.hasPermission(context, device) }) {
                    outputController?.onChanged()
                }
            }
        }
    }
    fun setTrustedClearMediaSource(source: androidx.media3.exoplayer.source.MediaSource) {
        checkThread(); invalidateRestartIntent(); stockRetirement.unknown("external MediaSource retirement is not instrumented"); terminalTracker.invalidate(sourceChange = true); generation.invalidate(); exoPlayer.setMediaSource(PlaybackComponents.admitTrustedClearSource(source, true)); restartLedger.recordOpaque(source)
    }
    /** Play a caller-provided MediaSource through Media3's platform renderer and DRM manager. */
    fun setPlatformMediaSource(source: androidx.media3.exoplayer.source.MediaSource) {
        checkThread(); check(!released)
        invalidateRestartIntent()
        stockRetirement.unknown("external MediaSource retirement is not instrumented")
        terminalTracker.invalidate(sourceChange = true); generation.invalidate()
        val protectedItem = source.mediaItem.localConfiguration?.drmConfiguration != null
        exoPlayer.setMediaSource(AdmittedMediaSource(source, terminalTracker = terminalTracker,
            platformOutputReady = true, platformProtectedItem = protectedItem))
        restartLedger.recordOpaque(source)
    }
    private fun invalidateRestartIntent() { internalRestartPermit.set(null); restartLedger.invalidate(); Handler(exoPlayer.playbackLooper).post { restartBridge.invalidate(); restartOwner.invalidateIntent() } }
    fun updateSdkOutputPolicy(policy: OutputPolicy) { checkThread(); invalidateRestartIntent(); generation.invalidate(); checkNotNull(outputController).apply(policy) }
    fun recheckOutput() { checkThread(); invalidateRestartIntent(); generation.invalidate(); outputController?.onChanged() }
    fun switchOutputNow() { checkThread(); terminalTracker.invalidate(); recheckOutput(); exoPlayer.seekTo(exoPlayer.currentPosition) }
    fun revokeIec() {
        checkThread()
        invalidateRestartIntent()
        terminalTracker.invalidate(false)
        iecPolicyState.updateAndGet { it.copy(enabled=false) }
        configuredCoordinator?.revokeIec()
        iecSource?.fail(); digital?.setPlayWhenReady(false); exoPlayer.stop()
    }
    /** Receives only core-observed successful physical completion, possibly after release. */
    fun onIecPhysicalAttemptCompleted(callback: (IecCompletedPhysicalAttempt) -> Unit) {
        checkThread()
        checkNotNull(iecSource).authorization().physicalLedger.onCompletion { attempt -> Handler(looper).post { callback(attempt) } }
    }
    /** Reviews external receiver evidence separately from the core's physical handoff record. */
    fun reviewIecQualification(attempt: IecCompletedPhysicalAttempt, observation: IecReceiverObservation,
        reviewer: IecQualificationReviewer, complete: (IecQualification?) -> Unit) {
        checkThread()
        IecQualificationAdmission.request(attempt,observation,reviewer,Handler(looper),complete)
    }
    fun release() {
        checkThread(); if (released) return
        invalidateRestartIntent()
        released = true; protectedRetirement?.closeAdmission(); retirementRegistry.seal(); stockRetirement.closeAdmission(); releaseTicket.releaseRequested(); bindingTicket.releaseRequested()
        audioRoot?.releaseRequested(); rendererRoot.releaseRequested(); cleanupTicket.releaseRequested()
        terminalTracker.invalidate(false); generation.invalidate(); active.set(false); scope.cancel()
        var failure: Throwable? = null
        fun attempt(action: () -> Unit) {
            try { action() } catch (error: Throwable) {
                if (failure == null) failure = error else if (failure !== error) failure?.addSuppressed(error)
            }
        }
        attempt { outputController?.disposePlayerRollover() }
        attempt { retirementCommands?.closeCommandAdmission() }
        attempt { suppliedRetirement?.onPlaybackReleaseRequested() }
        try { exoPlayer.release(); releaseTicket.quiescent(); audioRoot?.quiescent(); rendererRoot.quiescent() }
        catch (error: Throwable) {
            releaseTicket.failed("player release failed: ${error.javaClass.simpleName}")
            if (failure == null) failure = error else if (failure !== error) failure?.addSuppressed(error)
        }
        attempt { outputController?.finishLogicalVolume() }
        try {
            extensionBinding?.close()
            if (extensionBinding != null && !hasBindingRetirementAuthority) bindingTicket.unknown("binding close may defer live periods")
        } catch (error: Throwable) {
            bindingTicket.failed("binding close failed: ${error.javaClass.simpleName}")
            if (failure == null) failure = error else if (failure !== error) failure?.addSuppressed(error)
        }
        attempt { configuredCoordinator?.close() }; attempt { digital?.close() }; attempt { iecSource?.close() }; attempt { iecMonitor?.close() }
        ownedPlaybackLooper?.stopAfterParticipants()
        if (failure == null) cleanupTicket.quiescent()
        else cleanupTicket.failed("release cleanup failed: ${failure?.javaClass?.simpleName}")
        failure?.let { throw it }
    }
}
