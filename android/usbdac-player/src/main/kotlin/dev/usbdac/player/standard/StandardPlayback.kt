package dev.usbdac.player.standard

import android.content.Context
import android.media.AudioDeviceInfo
import android.os.Handler
import androidx.media3.common.C
import androidx.media3.common.util.UnstableApi
import androidx.media3.exoplayer.RendererCapabilities
import androidx.media3.exoplayer.audio.AudioOutputProvider
import dev.usbdac.player.*
import dev.usbdac.player.digital.*

/** Supplies the actual selected attachment and its live capability authority. */
@UnstableApi
interface StandardPlaybackHost {
    fun selectedDigitalDevice(route: DigitalRouteReference): AudioDeviceInfo
    fun digitalCapabilities(context: Context, handler: Handler): DigitalCapabilities
    /** A non-authoritative route-generation hint for pre-selection capability only. */
    fun iecProspectiveRequest(codec: IecCodec): IecRequest? = null
    /** Returns a fresh inert library component carrying reviewed route/qualification records. */
    fun createIecComponent(codec: IecCodec, source: ConfiguredIecSourceReference): dev.usbdac.player.iec.IecPlaybackComponent? = null
    fun currentIecStableRoute(): IecStableRoute? = null
    fun onDigitalOutputChanged() {}
    fun onDigitalFailure(failure: DigitalFailure) {}
    fun onDigitalEvidence(evidence: DigitalRouteEvidence) {}
}

@UnstableApi
object StandardPlayback {
    fun configure(builder: UsbDacPlayer.Builder, configuration: StandardPlaybackConfiguration, host: StandardPlaybackHost): UsbDacPlayer.Builder {
        val config = configuration.freeze()
        val selectedPcm = (config.pcm as? StandardPcmOutput.Android)?.endpoint as? StandardAndroidPcmEndpoint.SelectedDigital
        val pcmEndpoint = selectedPcm?.route
        val digital = config.digital as? StandardDigitalPolicy.AndroidEncoded
        require(digital == null || digital.fallbacks.all { it == DigitalFallback.DECODED_PCM }) { "Configured core/downmix fallback is not available" }
        require(digital == null || DigitalFallback.DECODED_PCM !in digital.fallbacks || selectedPcm != null) {
            "Decoded fallback requires a precision-enforcing selected digital PCM endpoint"
        }
        val transport = when (val dsd = config.input.dsd) {
            ConfiguredDsdInput.StandardPcmDefault, ConfiguredDsdInput.ConvertPcm -> null
            is ConfiguredDsdInput.Preserve -> dsd.plan.also { require(it.policy == dev.usbdac.formats.archive.dsd.DsdPlaybackPolicy.Preserve) }
            is ConfiguredDsdInput.NativeOnly -> dsd.plan.also { require(it.policy == dev.usbdac.formats.archive.dsd.DsdPlaybackPolicy.NativeOnly) }
            is ConfiguredDsdInput.DopOnly -> dsd.plan.also { require(it.policy == dev.usbdac.formats.archive.dsd.DsdPlaybackPolicy.DopOnly) }
        }
        val drm = config.input.drm as? ConfiguredDrmInput.Configured
        val pcm = (config.pcm as? StandardPcmOutput.SelectedUsb)?.policy
        val effective = EffectiveConfiguredProtectedPcmPolicy.fromFrozenConfiguration(config)
        val requestedPcm = when (val output = config.pcm) {
            is StandardPcmOutput.SelectedUsb -> if (output.policy.force == dev.usbdac.OutputKind.DIRECT_USB) ConfiguredRequestedPcm.USB_REQUIRED else ConfiguredRequestedPcm.USB_PREFERRED
            is StandardPcmOutput.Android -> if (output.endpoint is StandardAndroidPcmEndpoint.SelectedDigital) ConfiguredRequestedPcm.SELECTED_DIGITAL else ConfiguredRequestedPcm.ANDROID_SYSTEM
        }
        val requestedDrm = when (drm?.route ?: PlatformDrmRoute.FOLLOW_PCM) {
            PlatformDrmRoute.FOLLOW_PCM -> ConfiguredRequestedDrm.FOLLOW_PCM; PlatformDrmRoute.ANDROID -> ConfiguredRequestedDrm.ANDROID
            PlatformDrmRoute.DIRECT_USB_PREFER_PLATFORM_SECURITY -> ConfiguredRequestedDrm.USB_PLATFORM_SECURITY; PlatformDrmRoute.DIRECT_USB_PREFER_L3 -> ConfiguredRequestedDrm.USB_PREFER_L3
        }
        val signalIntent = ConfiguredSignalIntent(requestedPcm, requestedDrm,
            if (effective.security == PlatformWidevineSecurityPreference.PREFER_L3) ConfiguredSecurity.PREFER_L3 else ConfiguredSecurity.PLATFORM_DEFAULT,
            when (effective.target) { ConfiguredProtectedTarget.ANDROID -> ConfiguredDrmTarget.ANDROID; ConfiguredProtectedTarget.USB_PREFERRED -> ConfiguredDrmTarget.USB_PREFERRED
                ConfiguredProtectedTarget.USB_REQUIRED -> ConfiguredDrmTarget.USB_REQUIRED; ConfiguredProtectedTarget.SELECTED_DIGITAL -> ConfiguredDrmTarget.SELECTED_DIGITAL },
            if (effective.security == PlatformWidevineSecurityPreference.PREFER_L3) ConfiguredSecurity.PREFER_L3 else ConfiguredSecurity.PLATFORM_DEFAULT)
        val actualProtectedPolicy = PlatformWidevinePcmPolicy(effective.security, effective.restrictedMimeTypes, effective.allowFloatTo24)
        val protectedUsb = if (effective.target == ConfiguredProtectedTarget.USB_PREFERRED && pcm == null)
            dev.usbdac.OutputPolicy(force = null, allowConversion = effective.allowConversion, allowWidening = effective.allowWidening,
                dacConfig = dev.usbdac.DacConfig(requireHardwareVolume = effective.requireHardwareVolume)) else null
        val extension = StandardFormats(builder.applicationContext(), dsdTransport = transport)
        val selectionPolicy = config.iecSelection
        val iecEnabled = selectionPolicy != ConfiguredIecSelection.Disabled
        val configuredFactory: ((Context, Handler) -> ConfiguredOutputCoordinator)? = if (digital == null && pcmEndpoint == null && !iecEnabled) null else { context, handler ->
            val capabilities = host.digitalCapabilities(context, handler)
            try {
                val encodedDevice = digital?.let { host.selectedDigitalDevice(it.route) }
                val pcmDevice = pcmEndpoint?.let(host::selectedDigitalDevice)
                val queries = ConfiguredDigitalCapabilityCoordinator(context, capabilities)
                val iecFactory = if (iecEnabled) ConfiguredIecFactory(context, config.customIec, handler, host::currentIecStableRoute) else null
                object : ConfiguredOutputCoordinator {
                    private val revision = java.util.concurrent.atomic.AtomicLong(1L)
                    private fun prospect(format: AudioOutputProvider.FormatConfig): ConfiguredDigitalProspect {
                        val policy = digital ?: return ConfiguredDigitalProspect.Ineligible
                        val device = checkNotNull(encodedDevice)
                        if (format.preferredDevice != null && DigitalDeviceIdentity.from(format.preferredDevice!!) != DigitalDeviceIdentity.from(device))
                            return ConfiguredDigitalProspect.Ineligible
                        val exact = AudioOutputProvider.FormatConfig.Builder(format.format)
                            .setAudioAttributes(format.audioAttributes).setPreferredDevice(device)
                            .setEnableHighResolutionPcmOutput(format.enableHighResolutionPcmOutput)
                            .setEnablePlaybackParameters(format.enablePlaybackParameters)
                            .setEnableOffload(format.enableOffload).setAudioSessionId(format.audioSessionId)
                            .setVirtualDeviceId(format.virtualDeviceId).setEnableTunneling(format.enableTunneling)
                            .setPreferredBufferSize(format.preferredBufferSize).build()
                        return queries.query(device, policy.route.route, exact, policy.confirmation, revision.get())
                    }
                    override fun wantsPcm() = pcmEndpoint != null
                    override fun pcmCandidate(): ProspectiveOutputCandidate? {
                        val selected = pcmEndpoint ?: return null
                        val device = pcmDevice ?: return null
                        if (capabilities.generation() != selected.route.generation || DigitalDeviceIdentity.from(device) != selected.route.requested) return null
                        return ProspectiveOutputCandidate(RendererCapabilities.create(C.FORMAT_HANDLED), revision.get(), selected.route.generation)
                    }
                    override fun admitPcm(admission: ConfiguredOutputAdmission): ConfiguredOutputDecision {
                        val selected = pcmEndpoint ?: return ConfiguredOutputDecision.Unavailable("pcm_endpoint_missing")
                        val device = pcmDevice ?: return ConfiguredOutputDecision.Unavailable("pcm_endpoint_missing")
                        if (!admission.isCurrent() || admission.policyRevision != revision.get() ||
                            admission.routeGeneration != selected.route.generation || capabilities.generation() != selected.route.generation ||
                            DigitalDeviceIdentity.from(device) != selected.route.requested) return ConfiguredOutputDecision.Unavailable("pcm_route_changed")
                        val session = DeferredDigitalPcmPlaybackComponent(context.applicationContext, device, selected.route, config.pcmConfirmation,
                            capabilities::generation, handler, queries, admission::isCurrent,
                            selectedPcm?.allowPcm16Conversion == true &&
                                (digital == null || !isDigitalCodedCandidate(admission.format.sampleMimeType) || digital.allowPcm16Conversion),
                            host::onDigitalOutputChanged, host::onDigitalFailure, host::onDigitalEvidence)
                        return ConfiguredOutputDecision.Prepared(object : ConfiguredOutputLeg {
                            override val component: DigitalPlaybackComponent = session
                            override val carriesEncoded = false
                            override fun retirementProved() = session.retirementProved()
                            override fun onRetirementProved(callback: () -> Unit) = session.onRetirementProved(callback)
                            override fun close() = session.close()
                        })
                    }
                    private fun selectedCodec(format: androidx.media3.common.Format): IecCodec? {
                        val codec = when (format.sampleMimeType) {
                            androidx.media3.common.MimeTypes.AUDIO_AC3 -> IecCodec.AC3
                            androidx.media3.common.MimeTypes.AUDIO_E_AC3 -> IecCodec.EAC3_BASE
                            else -> return null
                        }
                        val codecs = when (val selection = config.iecSelection) {
                            ConfiguredIecSelection.Disabled -> emptySet()
                            is ConfiguredIecSelection.PreferPlatformThenIec -> selection.codecs
                            is ConfiguredIecSelection.PreferIecThenPlatform -> selection.codecs
                            is ConfiguredIecSelection.RequireIec -> selection.codecs
                        }
                        return codec.takeIf { value -> codecs.any { it.name == value.name } }
                    }
                    private fun platformCandidate(format: AudioOutputProvider.FormatConfig): ProspectiveOutputCandidate? =
                        (prospect(format) as? ConfiguredDigitalProspect.Eligible)?.let {
                            ProspectiveOutputCandidate(RendererCapabilities.create(C.FORMAT_HANDLED), it.policyRevision, it.plan.generation)
                        }
                    private fun iecCandidate(format: androidx.media3.common.Format): ProspectiveOutputCandidate? {
                        val codec = selectedCodec(format) ?: return null
                        if (format.sampleRate != 48000) return null
                        val request = host.iecProspectiveRequest(codec) ?: return null
                        val generation = request.routeGeneration
                        if (request.codec != codec || generation <= 0 || generation != capabilities.generation() ||
                            iecFactory?.prospective(request) != true) return null
                        return ProspectiveOutputCandidate(RendererCapabilities.create(C.FORMAT_HANDLED), revision.get(), generation)
                    }
                    override fun claims(format: androidx.media3.common.Format) =
                        (selectionPolicy is ConfiguredIecSelection.RequireIec && selectedCodec(format) != null) ||
                            digital != null && DigitalFallback.DECODED_PCM !in digital.fallbacks && isDigitalCodedCandidate(format.sampleMimeType)
                    override fun query(config: AudioOutputProvider.FormatConfig): ProspectiveOutputCandidate? {
                        val platform = platformCandidate(config)
                        val iec = iecCandidate(config.format)
                        return when (selectionPolicy) {
                            ConfiguredIecSelection.Disabled -> platform
                            is ConfiguredIecSelection.PreferPlatformThenIec -> platform ?: iec
                            is ConfiguredIecSelection.PreferIecThenPlatform -> iec ?: platform
                            is ConfiguredIecSelection.RequireIec -> if (selectedCodec(config.format) == null) platform else iec
                        }
                    }
                    override fun admit(admission: ConfiguredOutputAdmission, config: AudioOutputProvider.FormatConfig): ConfiguredOutputDecision {
                        if (admission.policyRevision != revision.get() || !admission.isCurrent()) return ConfiguredOutputDecision.Unavailable("policy_changed")
                        val codec = selectedCodec(admission.format)
                        val platform = platformCandidate(config)?.takeIf { it.routeGeneration == admission.routeGeneration }
                        fun platformLeg(): ConfiguredOutputDecision = if (platform == null || encodedDevice == null)
                            ConfiguredOutputDecision.Unavailable("platform_encoded_unavailable") else
                            ConfiguredDigitalPlaybackComponent(encodedDevice, capabilities::generation, handler, RendererClockObserver { },
                                host::onDigitalOutputChanged, host::onDigitalFailure, host::onDigitalEvidence).admit(admission, prospect(config))
                        fun iecLeg(): ConfiguredOutputDecision {
                            val actualCodec = codec ?: return ConfiguredOutputDecision.Unavailable("iec_codec_unavailable")
                            if (iecCandidate(admission.format)?.routeGeneration != admission.routeGeneration) return ConfiguredOutputDecision.Unavailable("iec_route_changed")
                            if (iecFactory?.canAdmit() != true) return ConfiguredOutputDecision.Unavailable("iec_cleanup_unresolved")
                            val reference = admission.iecSourceReference() ?: return ConfiguredOutputDecision.Unavailable("iec_source_unavailable")
                            val component = host.createIecComponent(actualCodec, reference) ?: return ConfiguredOutputDecision.Unavailable("iec_host_unavailable")
                            val result = checkNotNull(iecFactory).admit(admission, reference, component)
                            return result
                        }
                        return when (selectionPolicy) {
                            ConfiguredIecSelection.Disabled -> platformLeg()
                            is ConfiguredIecSelection.PreferPlatformThenIec -> if (platform != null) platformLeg() else iecLeg()
                            is ConfiguredIecSelection.PreferIecThenPlatform -> if (codec == null) platformLeg() else {
                                val result = iecLeg()
                                if (result is ConfiguredOutputDecision.Unavailable && result.reasonCode != "iec_cleanup_unresolved" && platform != null) platformLeg() else result
                            }
                            is ConfiguredIecSelection.RequireIec -> if (codec == null) platformLeg() else iecLeg()
                        }
                    }
                    override fun revokeIec() { iecFactory?.revoke(); revision.incrementAndGet(); queries.invalidate() }
                    override fun isCurrent(policyRevision: Long, routeGeneration: Long) = revision.get() == policyRevision && capabilities.generation() == routeGeneration
                    override fun invalidate() { revision.incrementAndGet(); queries.invalidate() }
                    override fun close() { try { iecFactory?.close() } finally { try { queries.close() } finally { capabilities.close() } } }
                }
            } catch (error: Throwable) { capabilities.close(); throw error }
        }
        return builder.installConfiguredPlayback(extension, pcm, configuredFactory, mediaItemTransform = drm?.binding?.let { binding -> { item -> binding.configureMediaItem(item) } },
            provider = drm?.binding?.provider, protectedPolicy = actualProtectedPolicy, protectedUsbPolicy = protectedUsb,
            captureIecSource = iecEnabled).installConfiguredProtectedPolicy(effective).installConfiguredSignalIntent(signalIntent)
    }
}
