package dev.usbdac.player.standard

import dev.usbdac.OutputKind
import dev.usbdac.player.ConfiguredProtectedPcmPolicy
import dev.usbdac.player.ConfiguredProtectedTarget
import dev.usbdac.player.PlatformWidevineSecurityPreference
import dev.usbdac.player.ProtectedPcmEligibility

/** Only the configured Standard path translates FollowPcm to an effective protected route. */
internal object EffectiveConfiguredProtectedPcmPolicy {
    fun fromFrozenConfiguration(config: StandardPlaybackConfiguration): ConfiguredProtectedPcmPolicy {
        val drm = config.input.drm
        val explicit = drm as? ConfiguredDrmInput.Configured
        val route = explicit?.route ?: PlatformDrmRoute.FOLLOW_PCM
        val pcm = config.pcm
        val follow = route == PlatformDrmRoute.FOLLOW_PCM
        val target = when {
            route == PlatformDrmRoute.ANDROID -> ConfiguredProtectedTarget.ANDROID
            !follow -> {
                require((pcm as? StandardPcmOutput.SelectedUsb)?.policy?.force != OutputKind.DIRECT_USB) {
                    "Explicit protected USB preference cannot weaken a required USB route"
                }
                ConfiguredProtectedTarget.USB_PREFERRED
            }
            pcm is StandardPcmOutput.SelectedUsb -> when (pcm.policy.force) {
                null -> { require(pcm.policy.allowDirectUsb); ConfiguredProtectedTarget.USB_PREFERRED }
                OutputKind.DIRECT_USB -> ConfiguredProtectedTarget.USB_REQUIRED
                else -> throw IllegalArgumentException("FollowPcm cannot use a non-USB forced policy")
            }
            (pcm as? StandardPcmOutput.Android)?.endpoint is StandardAndroidPcmEndpoint.SelectedDigital -> ConfiguredProtectedTarget.SELECTED_DIGITAL
            else -> ConfiguredProtectedTarget.ANDROID
        }
        val provided = explicit?.pcmPolicy ?: ConfiguredDrmPcmPolicy()
        val mimes = explicit?.directAudioMimeTypes.orEmpty()
        if (follow || target == ConfiguredProtectedTarget.ANDROID) require(provided == ConfiguredDrmPcmPolicy() && mimes.isEmpty())
        val selected = (pcm as? StandardPcmOutput.SelectedUsb)?.policy
        val selectedDigital = (pcm as? StandardPcmOutput.Android)?.endpoint as? StandardAndroidPcmEndpoint.SelectedDigital
        if (!follow && target == ConfiguredProtectedTarget.USB_PREFERRED && selected != null) require(
            selected.allowConversion == provided.allowConversion && selected.allowWidening == provided.allowWidening &&
                selected.dacConfig.requireHardwareVolume == provided.requireHardwareVolume
        ) { "Protected and selected USB policies disagree" }
        val conversion = if (follow) selected?.allowConversion ?: selectedDigital?.allowPcm16Conversion ?: false else provided.allowConversion
        val widening = if (follow) selected?.allowWidening ?: false else provided.allowWidening
        val hardware = if (follow) selected?.dacConfig?.requireHardwareVolume ?: false else provided.requireHardwareVolume
        return ConfiguredProtectedPcmPolicy(target,
            if (route == PlatformDrmRoute.DIRECT_USB_PREFER_L3) PlatformWidevineSecurityPreference.PREFER_L3 else PlatformWidevineSecurityPreference.PLATFORM_DEFAULT,
            when { target == ConfiguredProtectedTarget.ANDROID -> ProtectedPcmEligibility.ANDROID_ONLY
                mimes.isNotEmpty() -> ProtectedPcmEligibility.MIME_RESTRICTED
                else -> ProtectedPcmEligibility.READABLE_PLATFORM_AUDIO },
            mimes.toSet(), conversion, widening, hardware,
            if (follow) selected?.allowConversion ?: selectedDigital?.allowPcm16Conversion ?: false else provided.allowFloatTo24)
    }
}
