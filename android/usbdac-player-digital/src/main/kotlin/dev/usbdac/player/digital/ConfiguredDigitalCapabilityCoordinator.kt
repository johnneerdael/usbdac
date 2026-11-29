package dev.usbdac.player.digital

import android.content.Context
import android.media.AudioDeviceInfo
import androidx.media3.common.util.UnstableApi
import androidx.media3.exoplayer.audio.AudioOutputProvider
import androidx.media3.exoplayer.audio.AudioTrackAudioOutputProvider

@androidx.annotation.RestrictTo(androidx.annotation.RestrictTo.Scope.LIBRARY_GROUP)
interface DigitalPcmCapabilityQuery {
    fun pcmSupport(config: AudioOutputProvider.FormatConfig): AudioOutputProvider.FormatSupport
    fun pcmOutputConfig(config: AudioOutputProvider.FormatConfig): AudioOutputProvider.OutputConfig
}

/** Owns one query-only Media3 provider for this configured player. It never opens output. */
@UnstableApi
class ConfiguredDigitalCapabilityCoordinator(context: Context, private val capabilities: DigitalCapabilities) : AutoCloseable, DigitalPcmCapabilityQuery {
    private data class Key(val format: androidx.media3.common.Format, val attributes: androidx.media3.common.AudioAttributes,
        val preferredDevice: DigitalDeviceIdentity?, val highResolution: Boolean, val playbackParameters: Boolean,
        val offload: Boolean, val audioSession: Int, val virtualDevice: Int, val tunneling: Boolean, val bufferSize: Int,
        val route: DigitalRouteSnapshot, val confirmation: RouteConfirmation, val policyRevision: Long)
    private val stock = AudioTrackAudioOutputProvider.Builder(context.applicationContext).build()
    private val cache = object : LinkedHashMap<Key, ConfiguredDigitalProspect>(64, .75f, true) {
        override fun removeEldestEntry(eldest: MutableMap.MutableEntry<Key, ConfiguredDigitalProspect>) = size > 128
    }
    private var closed = false
    private var releaseComplete = false
    private var releaseFailure: Throwable? = null
    @Synchronized fun query(device: AudioDeviceInfo, route: DigitalRouteSnapshot, config: AudioOutputProvider.FormatConfig,
        confirmation: RouteConfirmation, policyRevision: Long): ConfiguredDigitalProspect {
        check(!closed); require(policyRevision > 0)
        if (DigitalDeviceIdentity.from(device) != route.requested || route.generation != capabilities.generation()) return ConfiguredDigitalProspect.Ineligible
        val key = Key(config.format, config.audioAttributes, config.preferredDevice?.let(DigitalDeviceIdentity::from),
            config.enableHighResolutionPcmOutput, config.enablePlaybackParameters, config.enableOffload, config.audioSessionId,
            config.virtualDeviceId, config.enableTunneling, config.preferredBufferSize, route, confirmation, policyRevision)
        return cache.getOrPut(key) { capabilities.queryProspectiveEncoded(stock, device, route, config, confirmation, policyRevision) }
    }
    @Synchronized override fun pcmSupport(config: AudioOutputProvider.FormatConfig): AudioOutputProvider.FormatSupport {
        check(!closed); return stock.getFormatSupport(config)
    }
    @Synchronized override fun pcmOutputConfig(config: AudioOutputProvider.FormatConfig): AudioOutputProvider.OutputConfig {
        check(!closed); return stock.getOutputConfig(config)
    }
    @Synchronized fun addPcmListener(listener: AudioOutputProvider.Listener) { check(!closed); stock.addListener(listener) }
    @Synchronized fun removePcmListener(listener: AudioOutputProvider.Listener) { if (!closed) stock.removeListener(listener) }
    @Synchronized fun invalidate() { cache.clear() }
    @Synchronized override fun close() {
        if (releaseComplete) return
        releaseFailure?.let { throw IllegalStateException("Configured query provider retirement unresolved", it) }
        closed = true
        cache.clear()
        try { stock.release(); releaseComplete = true }
        catch (failure: Throwable) { releaseFailure = failure; throw failure }
    }
}
