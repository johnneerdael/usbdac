package dev.usbdac.player.digital

import android.content.Context
import android.content.BroadcastReceiver
import android.content.Intent
import android.content.IntentFilter
import android.database.ContentObserver
import android.provider.Settings
import android.media.AudioAttributes
import android.media.AudioDeviceCallback
import android.media.AudioDeviceInfo
import android.media.AudioFormat
import android.media.AudioManager
import android.media.AudioTrack
import android.os.Build
import android.os.Handler
import android.os.SystemClock
import java.util.concurrent.atomic.AtomicLong
import java.util.concurrent.atomic.AtomicBoolean

/** A process-local cache. A device generation is invalidated by actual device changes or explicit recheck. */
class DigitalCapabilities(context: Context, private val handler: Handler, private val onInvalidated: (Long) -> Unit) : AutoCloseable {
    private val app = context.applicationContext
    private val manager = app.getSystemService(Context.AUDIO_SERVICE) as AudioManager
    private val generation = AtomicLong(1)
    private val closed = AtomicBoolean(false)
    private val callback = object : AudioDeviceCallback() {
        override fun onAudioDevicesAdded(addedDevices: Array<out AudioDeviceInfo>) = invalidate()
        override fun onAudioDevicesRemoved(removedDevices: Array<out AudioDeviceInfo>) = invalidate()
    }
    private val hdmi = object : BroadcastReceiver() {
        override fun onReceive(context: Context, intent: Intent) { if (intent.action == AudioManager.ACTION_HDMI_AUDIO_PLUG) invalidate() }
    }
    private val settings = object : ContentObserver(handler) { override fun onChange(selfChange: Boolean) = invalidate() }
    init {
        manager.registerAudioDeviceCallback(callback, handler)
        val filter = IntentFilter(AudioManager.ACTION_HDMI_AUDIO_PLUG)
        if (Build.VERSION.SDK_INT >= 33) app.registerReceiver(hdmi, filter, Context.RECEIVER_EXPORTED)
        else @Suppress("DEPRECATION") app.registerReceiver(hdmi, filter)
        app.contentResolver.registerContentObserver(Settings.Global.CONTENT_URI, true, settings)
    }
    fun generation(): Long = generation.get()
    fun invalidate() { if (!closed.get()) { val next = generation.incrementAndGet(); onInvalidated(next) } }
    fun snapshot(device: AudioDeviceInfo, attrs: AudioAttributes = AudioAttributes.Builder()
        .setUsage(AudioAttributes.USAGE_MEDIA).setContentType(AudioAttributes.CONTENT_TYPE_MUSIC).build()): DigitalRouteSnapshot {
        val queryGeneration = generation.get()
        require(device.isSink && DigitalDeviceIdentity.isDigital(device.type))
        val identity = DigitalDeviceIdentity.from(device)
        require(manager.getDevices(AudioManager.GET_DEVICES_OUTPUTS).any { DigitalDeviceIdentity.from(it) == identity })
        val profiles = if (Build.VERSION.SDK_INT >= 31) device.audioProfiles.map {
            DigitalProfile(it.format, it.sampleRates.toSet(), it.channelMasks.toSet(), it.channelIndexMasks.toSet(),
                it.encapsulationType, "AudioDeviceInfo.audioProfiles")
        } else device.encodings.map {
            DigitalProfile(it, emptySet(), emptySet(), emptySet(), null, "AudioDeviceInfo.encodings; tuple unspecified")
        }
        val platformProfiles = if (Build.VERSION.SDK_INT >= 33) manager.getDirectProfilesForAttributes(attrs).map {
            DigitalProfile(it.format, it.sampleRates.toSet(), it.channelMasks.toSet(), it.channelIndexMasks.toSet(),
                it.encapsulationType, "AudioManager.directProfilesForAttributes; global, not device-specific")
        } else emptyList()
        check(generation.get() == queryGeneration && !closed.get()) { "Digital capability generation changed during snapshot" }
        return DigitalRouteSnapshot(queryGeneration, identity, device.productName.toString(), Build.VERSION.SDK_INT,
            SystemClock.elapsedRealtime(), profiles, "Android output device; topology and receiver rendering unknown",
            platformProfiles = platformProfiles)
    }
    /** Full-tuple global platform query; it does not prove that a particular device is routed. */
    fun directSupport(encoding: Int, rate: Int, mask: Int, attrs: AudioAttributes): DirectSupport {
        val queryGeneration = generation.get()
        if (Build.VERSION.SDK_INT < 29) return DirectSupport.Unavailable("No platform full-format query")
        val format = AudioFormat.Builder().setEncoding(encoding).setSampleRate(rate).setChannelMask(mask).build()
        val result = if (Build.VERSION.SDK_INT >= 33) {
            val flags = AudioManager.getDirectPlaybackSupport(format, attrs)
            DirectSupport.Queried(flags, flags and AudioManager.DIRECT_PLAYBACK_BITSTREAM_SUPPORTED != 0,
                encoding, rate, mask, attrs.usage, attrs.contentType, queryGeneration, attrs)
        } else {
            val supported = AudioTrack.isDirectPlaybackSupported(format, attrs)
            DirectSupport.Queried(if (supported) 1 else 0, supported, encoding, rate, mask, attrs.usage, attrs.contentType, queryGeneration, attrs)
        }
        check(generation.get() == queryGeneration && !closed.get()) { "Digital capability generation changed during query" }
        return result
    }
    override fun close() {
        if (!closed.compareAndSet(false, true)) return
        manager.unregisterAudioDeviceCallback(callback)
        app.unregisterReceiver(hdmi)
        app.contentResolver.unregisterContentObserver(settings)
        onInvalidated(generation.incrementAndGet())
    }
}

sealed interface DirectSupport {
    data class Queried(val rawFlags: Int, val bitstreamEligible: Boolean, val encoding: Int, val sampleRate: Int,
        val channelMask: Int, val usage: Int, val contentType: Int, val routeGeneration: Long,
        val platformAttributes: AudioAttributes? = null) : DirectSupport {
        fun proves(plan: DigitalPlaybackPlan) = bitstreamEligible && encoding == plan.encoding && sampleRate == plan.sampleRate &&
            channelMask == plan.channelMask && routeGeneration == plan.generation
    }
    data class Unavailable(val reason: String) : DirectSupport
}
