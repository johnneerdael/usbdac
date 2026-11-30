package dev.usbdac.player.standard

import androidx.media3.common.MediaItem
import androidx.media3.common.util.UnstableApi
import androidx.media3.exoplayer.drm.DrmSessionManagerProvider
import dev.usbdac.OutputPolicy
import dev.usbdac.formats.archive.dsd.DsdTransportPlan
import dev.usbdac.player.CustomIecPolicy
import dev.usbdac.player.digital.DigitalRouteSnapshot
import dev.usbdac.player.digital.RouteConfirmation

/** The attachment and its generation are bound by the Android host. */
data class DigitalRouteReference(val route: DigitalRouteSnapshot)
sealed interface StandardAndroidPcmEndpoint {
    data object SystemDefault : StandardAndroidPcmEndpoint
    data class SelectedDigital(val route: DigitalRouteReference, val allowPcm16Conversion: Boolean = false) : StandardAndroidPcmEndpoint
}
sealed interface StandardPcmOutput {
    data class Android(val endpoint: StandardAndroidPcmEndpoint = StandardAndroidPcmEndpoint.SystemDefault) : StandardPcmOutput
    data class SelectedUsb(val policy: OutputPolicy) : StandardPcmOutput
}
enum class DigitalPreservation { REQUIRE_ORIGINAL, ALLOW_LISTED_FALLBACKS }
enum class DigitalFallback { DECODED_PCM, CORE, DOWNMIX }
sealed interface StandardDigitalPolicy {
    data object Disabled : StandardDigitalPolicy
    data class AndroidEncoded(val route: DigitalRouteReference, val confirmation: RouteConfirmation,
        val preservation: DigitalPreservation, val fallbacks: Set<DigitalFallback> = emptySet(),
        val allowPcm16Conversion: Boolean = false) : StandardDigitalPolicy {
        init { require(preservation != DigitalPreservation.REQUIRE_ORIGINAL || fallbacks.isEmpty()) }
    }
}
enum class ConfiguredIecCodec { AC3, EAC3_BASE }
sealed interface ConfiguredIecSelection {
    data object Disabled : ConfiguredIecSelection
    data class PreferPlatformThenIec(val codecs: Set<ConfiguredIecCodec>) : ConfiguredIecSelection
    data class PreferIecThenPlatform(val codecs: Set<ConfiguredIecCodec>) : ConfiguredIecSelection
    data class RequireIec(val codecs: Set<ConfiguredIecCodec>) : ConfiguredIecSelection
}
sealed interface ConfiguredDsdInput {
    data object StandardPcmDefault : ConfiguredDsdInput
    data object ConvertPcm : ConfiguredDsdInput
    data class Preserve(val plan: DsdTransportPlan) : ConfiguredDsdInput
    data class NativeOnly(val plan: DsdTransportPlan) : ConfiguredDsdInput
    data class DopOnly(val plan: DsdTransportPlan) : ConfiguredDsdInput
}
enum class PlatformDrmRoute { ANDROID, DIRECT_USB_PREFER_PLATFORM_SECURITY, DIRECT_USB_PREFER_L3, FOLLOW_PCM }
data class ConfiguredDrmPcmPolicy(val allowConversion: Boolean = false, val allowWidening: Boolean = false,
    val requireHardwareVolume: Boolean = false, val allowFloatTo24: Boolean = false)
@UnstableApi
interface ConfiguredDrmBinding {
    val provider: DrmSessionManagerProvider?
    fun configureMediaItem(item: MediaItem): MediaItem
}
sealed interface ConfiguredDrmInput {
    data object FollowPcm : ConfiguredDrmInput
    @Deprecated("Configured PlatformDefault follows the selected PCM output; use FollowPcm")
    data object PlatformDefault : ConfiguredDrmInput
    data class Configured(val binding: ConfiguredDrmBinding?, val route: PlatformDrmRoute,
        val pcmPolicy: ConfiguredDrmPcmPolicy, val directAudioMimeTypes: Set<String>) : ConfiguredDrmInput
}
data class StandardInputSettings(val dsd: ConfiguredDsdInput = ConfiguredDsdInput.StandardPcmDefault,
    val drm: ConfiguredDrmInput = ConfiguredDrmInput.FollowPcm)
data class StandardPlaybackConfiguration(val pcm: StandardPcmOutput = StandardPcmOutput.Android(),
    val digital: StandardDigitalPolicy = StandardDigitalPolicy.Disabled, val customIec: CustomIecPolicy = CustomIecPolicy(),
    val iecSelection: ConfiguredIecSelection = ConfiguredIecSelection.Disabled, val input: StandardInputSettings = StandardInputSettings(),
    val pcmConfirmation: RouteConfirmation = RouteConfirmation.STRICT_BEFORE_PAYLOAD) {
    init {
        val selected = when (val s = iecSelection) {
            ConfiguredIecSelection.Disabled -> emptySet()
            is ConfiguredIecSelection.PreferPlatformThenIec -> s.codecs
            is ConfiguredIecSelection.PreferIecThenPlatform -> s.codecs
            is ConfiguredIecSelection.RequireIec -> s.codecs
        }
        require(customIec.codecs.all { it == "AC3" || it == "EAC3_BASE" })
        require(customIec.enabled == customIec.codecs.isNotEmpty())
        require(iecSelection == ConfiguredIecSelection.Disabled || selected.isNotEmpty())
        require(selected.all { it.name in customIec.codecs })
        require(pcm is StandardPcmOutput.Android && pcm.endpoint is StandardAndroidPcmEndpoint.SelectedDigital ||
            pcmConfirmation == RouteConfirmation.STRICT_BEFORE_PAYLOAD || digital is StandardDigitalPolicy.AndroidEncoded)
    }
}

/** Snapshot policy collections before a configured binding is admitted. */
fun StandardPlaybackConfiguration.freeze(): StandardPlaybackConfiguration {
    fun <T> frozen(values: Set<T>): Set<T> = java.util.Collections.unmodifiableSet(LinkedHashSet(values))
    fun route(value: DigitalRouteReference): DigitalRouteReference {
        fun profiles(values: List<dev.usbdac.player.digital.DigitalProfile>) =
            java.util.Collections.unmodifiableList(values.map { p -> p.copy(sampleRates = frozen(p.sampleRates),
                channelMasks = frozen(p.channelMasks), channelIndexMasks = frozen(p.channelIndexMasks)) })
        return DigitalRouteReference(value.route.copy(profiles = profiles(value.route.profiles),
            platformProfiles = profiles(value.route.platformProfiles)))
    }
    val frozenPcm = when (val p = pcm) {
        is StandardPcmOutput.SelectedUsb -> p
        is StandardPcmOutput.Android -> when (val endpoint = p.endpoint) {
            StandardAndroidPcmEndpoint.SystemDefault -> p
            is StandardAndroidPcmEndpoint.SelectedDigital -> StandardPcmOutput.Android(endpoint.copy(route = route(endpoint.route)))
        }
    }
    val frozenDigital = when (val d = digital) {
        StandardDigitalPolicy.Disabled -> d
        is StandardDigitalPolicy.AndroidEncoded -> d.copy(route = route(d.route), fallbacks = frozen(d.fallbacks))
    }
    val selection = when (val s = iecSelection) {
        ConfiguredIecSelection.Disabled -> s
        is ConfiguredIecSelection.PreferPlatformThenIec -> s.copy(codecs = frozen(s.codecs))
        is ConfiguredIecSelection.PreferIecThenPlatform -> s.copy(codecs = frozen(s.codecs))
        is ConfiguredIecSelection.RequireIec -> s.copy(codecs = frozen(s.codecs))
    }
    val drm = when (val d = input.drm) {
        ConfiguredDrmInput.PlatformDefault, ConfiguredDrmInput.FollowPcm -> ConfiguredDrmInput.FollowPcm
        is ConfiguredDrmInput.Configured -> d.copy(directAudioMimeTypes = frozen(d.directAudioMimeTypes))
    }
    return copy(pcm = frozenPcm, digital = frozenDigital, customIec = customIec.copy(codecs = frozen(customIec.codecs)),
        iecSelection = selection, input = input.copy(drm = drm))
}
