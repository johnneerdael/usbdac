package dev.usbdac.player

import android.content.BroadcastReceiver
import android.content.Context
import android.content.Intent
import android.content.IntentFilter
import android.database.ContentObserver
import android.media.AudioDeviceCallback
import android.media.AudioDeviceInfo
import android.media.AudioFormat
import android.media.AudioManager
import android.net.Uri
import android.os.Build
import android.os.Handler
import android.provider.Settings
import java.util.concurrent.atomic.AtomicBoolean
import java.util.concurrent.atomic.AtomicLong
import java.util.concurrent.atomic.AtomicReference

/** Cached selected-device evidence. Firmware/topology comes from the explicit integration fact source. */
internal class IecRouteMonitor(private val app: Context, private val request: IecRequest,
    private val policy: () -> CustomIecPolicy, private val stableFacts: () -> IecStableRoute?, private val handler: Handler) : AutoCloseable {
    private val manager=app.getSystemService(Context.AUDIO_SERVICE) as AudioManager
    private val generation=AtomicLong(request.routeGeneration)
    private val closed=AtomicBoolean(false)
    @Volatile private var cleanupFailed=false
    private var deviceRegistered=false
    private var receiverRegistered=false
    private var settingsRegistered=false
    private var hdmiState: String?=null
    private val cached=AtomicReference(IecLiveFacts(policy(),null,null,request.routeGeneration))
    private val devices=object : AudioDeviceCallback() {
        override fun onAudioDevicesAdded(addedDevices: Array<out AudioDeviceInfo>) { refresh() }
        override fun onAudioDevicesRemoved(removedDevices: Array<out AudioDeviceInfo>) { refresh() }
    }
    private val hdmi=object : BroadcastReceiver() {
        override fun onReceive(context: Context,intent: Intent) {
            if(intent.action!=AudioManager.ACTION_HDMI_AUDIO_PLUG) return
            val stamp="${intent.getIntExtra(AudioManager.EXTRA_AUDIO_PLUG_STATE,-1)}:${intent.getIntArrayExtra(AudioManager.EXTRA_ENCODINGS)?.sorted()?.joinToString()}:${intent.getIntExtra(AudioManager.EXTRA_MAX_CHANNEL_COUNT,-1)}"
            val prior=hdmiState; hdmiState=stamp
            refresh(force=prior!=null && prior!=stamp)
        }
    }
    private val settings=object : ContentObserver(handler) {
        override fun onChange(selfChange: Boolean, uri: Uri?) { refresh(force=true) }
    }
    init {
        try {
            refresh(initial=true)
            if(request.purpose!=IecPurpose.VIRTUAL_ONLY) {
                manager.registerAudioDeviceCallback(devices,handler); deviceRegistered=true
                val filter=IntentFilter(AudioManager.ACTION_HDMI_AUDIO_PLUG)
                if(Build.VERSION.SDK_INT>=33) app.registerReceiver(hdmi,filter,Context.RECEIVER_EXPORTED)
                else @Suppress("DEPRECATION") app.registerReceiver(hdmi,filter)
                receiverRegistered=true
                // Android does not expose public constants for these relevant global settings keys.
                listOf("encoded_surround_output","encoded_surround_output_enabled_formats","hdmi_control_enabled").forEach {
                    app.contentResolver.registerContentObserver(Settings.Global.getUriFor(it),false,settings)
                    settingsRegistered=true
                }
            }
        } catch(error: Throwable) { close(); throw error }
    }
    /** Requery only on a relevant callback, open/prepare, or explicit recheck; never on the write path. */
    @Synchronized fun refresh(force: Boolean=false,initial: Boolean=false) {
        if(closed.get()) return
        val current=readMaterial()
        val previous=cached.get()
        val changed=!initial && (force || current.attachment!=previous.attachment || current.stableRoute!=previous.stableRoute || current.selectedProfiles!=previous.selectedProfiles)
        val gen=if(changed) generation.incrementAndGet() else generation.get()
        cached.set(current.copy(routeGeneration=gen))
    }
    private fun readMaterial(): IecLiveFacts {
        if(request.purpose==IecPurpose.VIRTUAL_ONLY) return IecLiveFacts(policy(),null,null,generation.get())
        val wanted=request.attachment
        val actual=manager.getDevices(AudioManager.GET_DEVICES_OUTPUTS).firstOrNull {
            wanted!=null && it.id==wanted.id && it.type==wanted.type && (if(Build.VERSION.SDK_INT>=28) it.address.orEmpty() else null)==wanted.address
        }
        val identity=actual?.let { IecAttachment(it.id,it.type,if(Build.VERSION.SDK_INT>=28) it.address.orEmpty() else null) }
        val rows=if(Build.VERSION.SDK_INT>=31 && actual!=null && identity!=null) {
            val profiles=actual.audioProfiles
            if(profiles.size>64 || profiles.any { it.sampleRates.size>64 || it.channelMasks.size>64 }) emptyList() else {
                val sourceEncoding=if(request.codec==IecCodec.AC3) AudioFormat.ENCODING_AC3 else AudioFormat.ENCODING_E_AC3
                val sourceProved=profiles.any { it.format==sourceEncoding && 48000 in it.sampleRates && it.channelMasks.isNotEmpty() }
                profiles.filter { profile -> profile.format==request.carrier.encoding && profile.encapsulationType==0 &&
                    request.carrier.sampleRate in profile.sampleRates && request.carrier.channelMask in profile.channelMasks }.map { profile ->
                    IecProfileRow(request.carrier,if(sourceProved) setOf(request.codec) else emptySet(),profile.encapsulationType,identity,"Android selected-device AudioProfile tuple")
                }
            }
        } else emptyList()
        return IecLiveFacts(policy(),identity,if(identity!=null) stableFacts() else null,generation.get(),rows)
    }
    fun snapshot(): IecLiveFacts = cached.get().copy(policy=policy())
    fun retirementProved(): Boolean = closed.get() && !cleanupFailed
    override fun close() {
        if(!closed.compareAndSet(false,true)) return
        if(deviceRegistered && runCatching { manager.unregisterAudioDeviceCallback(devices) }.isFailure) cleanupFailed=true
        if(receiverRegistered && runCatching { app.unregisterReceiver(hdmi) }.isFailure) cleanupFailed=true
        if(settingsRegistered && runCatching { app.contentResolver.unregisterContentObserver(settings) }.isFailure) cleanupFailed=true
        deviceRegistered=false; receiverRegistered=false; settingsRegistered=false
        val gen=generation.incrementAndGet(); cached.set(IecLiveFacts(policy(),null,null,gen))
    }
}
