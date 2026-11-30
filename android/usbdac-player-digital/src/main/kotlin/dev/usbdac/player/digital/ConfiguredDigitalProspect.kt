package dev.usbdac.player.digital

import android.media.AudioDeviceInfo
import androidx.media3.common.util.UnstableApi
import androidx.media3.exoplayer.audio.AudioOutputProvider
import androidx.media3.exoplayer.audio.AudioTrackAudioOutputProvider

/** A prospective result is only a candidate; it is never an output admission. */
@UnstableApi
sealed interface ConfiguredDigitalProspect {
    data class Eligible(val plan: DigitalPlaybackPlan, val policyRevision: Long, val format: androidx.media3.common.Format) : ConfiguredDigitalProspect
    data object Ineligible : ConfiguredDigitalProspect
}

/** Query the stock Media3 output configuration and route without opening an AudioTrack. */
@UnstableApi
fun DigitalCapabilities.queryProspectiveEncoded(stock: AudioTrackAudioOutputProvider, device: AudioDeviceInfo, route: DigitalRouteSnapshot,
    config: AudioOutputProvider.FormatConfig, confirmation: RouteConfirmation, policyRevision: Long): ConfiguredDigitalProspect {
    require(policyRevision > 0)
    val format = config.format
    val encoding = digitalEncoding(format.sampleMimeType) ?: return ConfiguredDigitalProspect.Ineligible
    if (generation() != route.generation || DigitalDeviceIdentity.from(device) != route.requested ||
        config.enableOffload || config.enableTunneling) return ConfiguredDigitalProspect.Ineligible
    val tuple = try {
        if (stock.getFormatSupport(config).supportLevel != AudioOutputProvider.FORMAT_SUPPORTED_DIRECTLY) return ConfiguredDigitalProspect.Ineligible
        stock.getOutputConfig(config)
    } catch (_: Exception) { return ConfiguredDigitalProspect.Ineligible }
    // The exact source encoding is mandatory; a base/core substitute is a separate policy choice.
    if (tuple.encoding != encoding || tuple.isOffload || tuple.isTunneling || tuple.sampleRate <= 0 || tuple.channelMask == 0 ||
        route.profiles.none { it.encapsulationType == 0 && it.proves(tuple.encoding, tuple.sampleRate, tuple.channelMask) })
        return ConfiguredDigitalProspect.Ineligible
    val direct = try { directSupport(tuple.encoding, tuple.sampleRate, tuple.channelMask, config.audioAttributes.platformAudioAttributes) }
        catch (_: IllegalStateException) { return ConfiguredDigitalProspect.Ineligible }
    val support = direct as? DirectSupport.Queried ?: return ConfiguredDigitalProspect.Ineligible
    if (!support.bitstreamEligible || support.routeGeneration != route.generation || generation() != route.generation)
        return ConfiguredDigitalProspect.Ineligible
    return ConfiguredDigitalProspect.Eligible(DigitalPlaybackPlan(route.generation, route, confirmation,
        DigitalTransport.PLATFORM_ENCODED, tuple.encoding, tuple.sampleRate, tuple.channelMask, format.sampleMimeType!!, directSupport = support), policyRevision, format)
}
