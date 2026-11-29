package dev.usbdac.player.runtime

import dev.usbdac.formats.archive.dsd.DsdPlaybackPolicy
import dev.usbdac.OutputKind
import dev.usbdac.OutputPolicy
import dev.usbdac.DacConfig
import dev.usbdac.player.digital.RouteConfirmation
import dev.usbdac.player.standard.*

/** Compare all wire-visible intent before building; route objects remain host-owned authority. */
internal fun ConfiguredWireIntent.matchesConfiguration(c: StandardPlaybackConfiguration, drmBindingObject: RustPlatformDrmBinding?): Boolean {
    val pcm = when (val p = c.pcm) {
        is StandardPcmOutput.Android -> {
            val endpoint = p.endpoint as? StandardAndroidPcmEndpoint.SelectedDigital
            (if (endpoint != null) 2 else 0) to (if (endpoint?.allowPcm16Conversion == true) 1 else 0)
        }
        is StandardPcmOutput.SelectedUsb -> {
            // Only the wire's three PCM flags may differ from the strict direct-USB baseline.
            if (p.policy.force != null && p.policy.force != OutputKind.DIRECT_USB) return false
            val expected = OutputPolicy(force = p.policy.force,
                allowConversion = p.policy.allowConversion, allowWidening = p.policy.allowWidening,
                dacConfig = DacConfig(requireHardwareVolume = p.policy.dacConfig.requireHardwareVolume))
            if (p.policy != expected) return false
            (if (p.policy.force == null) 3 else 1) to ((if (p.policy.allowConversion) 1 else 0) or
            (if (p.policy.allowWidening) 2 else 0) or (if (p.policy.dacConfig.requireHardwareVolume) 4 else 0))
        }
    }
    if (pcm.first != pcmMode || pcm.second != pcmFlags) return false
    val digital = c.digital
    if ((digital is StandardDigitalPolicy.AndroidEncoded) != (digitalMode == 1)) return false
    val expectedConfirmation = if (digital is StandardDigitalPolicy.AndroidEncoded) digital.confirmation else c.pcmConfirmation
    if ((expectedConfirmation == RouteConfirmation.OBSERVATIONAL) != (confirmation == 1)) return false
    if (digital is StandardDigitalPolicy.AndroidEncoded) {
        if (digital.allowPcm16Conversion != ((fallbackMask and 8) != 0)) return false
        if ((digital.preservation == DigitalPreservation.ALLOW_LISTED_FALLBACKS) != (preservation == 1)) return false
        val mask = digital.fallbacks.fold(0) { acc, f -> acc or when (f) { DigitalFallback.DECODED_PCM -> 1; DigitalFallback.CORE -> 2; DigitalFallback.DOWNMIX -> 4 } }
        if (mask != (fallbackMask and 7)) return false
        if (pcmMode == 2 && c.pcmConfirmation != digital.confirmation) return false
    }
    fun codecMask(codecs: Set<ConfiguredIecCodec>) = codecs.fold(0) { acc, codec -> acc or when (codec) { ConfiguredIecCodec.AC3 -> 1; ConfiguredIecCodec.EAC3_BASE -> 2 } }
    val policyMask = c.customIec.codecs.fold(0) { acc, codec -> acc or when (codec) { "AC3" -> 1; "EAC3_BASE" -> 2; else -> return false } }
    if (c.customIec.enabled != iecEnabled || policyMask != iecCodecMask) return false
    val selection = when (val s = c.iecSelection) {
        ConfiguredIecSelection.Disabled -> 0 to 0
        is ConfiguredIecSelection.PreferPlatformThenIec -> 1 to codecMask(s.codecs)
        is ConfiguredIecSelection.PreferIecThenPlatform -> 2 to codecMask(s.codecs)
        is ConfiguredIecSelection.RequireIec -> 3 to codecMask(s.codecs)
    }
    if (selection.first != iecSelection || selection.second != iecSelectionCodecMask) return false
    val dsd = when (val d = c.input.dsd) {
        ConfiguredDsdInput.StandardPcmDefault -> 0
        ConfiguredDsdInput.ConvertPcm -> 1
        is ConfiguredDsdInput.Preserve -> if (d.plan.policy == DsdPlaybackPolicy.Preserve) 2 else return false
        is ConfiguredDsdInput.NativeOnly -> if (d.plan.policy == DsdPlaybackPolicy.NativeOnly) 3 else return false
        is ConfiguredDsdInput.DopOnly -> if (d.plan.policy == DsdPlaybackPolicy.DopOnly) 4 else return false
    }
    if (dsd != dsdIntent) return false
    val drm = c.input.drm
    if (drm is ConfiguredDrmInput.PlatformDefault || drm is ConfiguredDrmInput.FollowPcm)
        return drmRoute == 0 && drmBinding == 0 && drmPcmFlags == 0 && drmMimes.isEmpty() && drmBindingObject == null
    drm as ConfiguredDrmInput.Configured
    val route = when (drm.route) { PlatformDrmRoute.FOLLOW_PCM -> 0; PlatformDrmRoute.ANDROID -> 3; PlatformDrmRoute.DIRECT_USB_PREFER_PLATFORM_SECURITY -> 1; PlatformDrmRoute.DIRECT_USB_PREFER_L3 -> 2 }
    val p = drm.pcmPolicy
    val flags = (if (p.allowConversion) 1 else 0) or (if (p.allowWidening) 2 else 0) or
        (if (p.requireHardwareVolume) 4 else 0) or (if (p.allowFloatTo24) 8 else 0)
    return route == drmRoute && flags == drmPcmFlags && drm.directAudioMimeTypes.sorted() == drmMimes &&
        ((drm.binding != null) == (drmBinding == 1)) && drm.binding === drmBindingObject
}
